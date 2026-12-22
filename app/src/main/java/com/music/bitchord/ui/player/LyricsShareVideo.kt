package com.music.bitchord.ui.player

import android.content.ClipData
import android.content.ContentValues
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.DebugLog as Log
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GaussianBlur
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.music.bitchord.data.canvas.CanvasArtwork
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The picked lines on the share video's clock: which stretches of the track
 * play, back to back, and when each line is lit in the result.
 */
internal class ShareTimeline(
    /** Start and end of each stretch of the track, in track milliseconds. */
    val segments: List<Pair<Long, Long>>,
    /** Each sung line — its index in the request — and when it is lit, in output μs. */
    val windows: List<LineWindow>,
    val durationMs: Long,
) {
    /** Where in the track the video is at [outputUs]: the stretches laid end to end. */
    fun trackMsAt(outputUs: Long): Long {
        var left = (outputUs / 1000).coerceAtLeast(0L)
        for ((start, end) in segments) {
            val length = end - start
            if (left < length) return start + left
            left -= length
        }
        return segments.lastOrNull()?.second ?: 0L
    }
}

internal class LineWindow(val line: Int, val fromUs: Long, val toUs: Long)

/**
 * The timeline for [lines], or null when they carry no timing (unsynced
 * lyrics). Lines that run on from each other share one stretch, so a verse
 * plays as one take; a skip ("(...)" on the card) cuts straight to the next.
 */
internal fun shareTimeline(lines: List<LyricsShareLine>): ShareTimeline? {
    val segments = mutableListOf<Pair<Long, Long>>()
    val windows = mutableListOf<LineWindow>()
    var cursor = 0L
    lines.forEachIndexed { index, line ->
        val start: Long = line.startMs
            ?: (if (line.isGap) lines.take(index).lastOrNull { !it.isGap && (it.endMs != null || it.startMs != null) }?.let { it.endMs ?: it.startMs } else null)
            ?: return@forEachIndexed

        val rawEnd: Long = line.endMs
            ?: (if (line.isGap) lines.drop(index + 1).firstOrNull { !it.isGap && it.startMs != null }?.startMs else null)
            ?: return@forEachIndexed

        // A safety stop, not a story length: every line a listener realistically
        // picks plays in full (lines past a minute were once left out of the
        // video while still on the card). The card's character budget bounds
        // the words, not the time, and picks spread across a song each bring
        // up to 20s of break, so without one a 60 fps export could run on.
        val room = MAX_SHARE_MS - cursor
        if (room <= MIN_LINE_MS) return@forEachIndexed
        val end = minOf(rawEnd, start + room)
        if (end - start < MIN_LINE_MS) return@forEachIndexed
        val last = segments.lastOrNull()
        if (last != null && last.second == start) {
            segments[segments.lastIndex] = last.first to end
        } else {
            segments += start to end
        }
        windows += LineWindow(index, cursor * 1000, (cursor + end - start) * 1000)
        cursor += end - start
    }
    return if (windows.isEmpty()) null else ShareTimeline(segments, windows, cursor)
}

/** An exact sequence of cover-video slices. A silent clip must end with the
 * selected lyrics, not keep going until the end of the final Canvas loop. */
internal fun coverSlices(durationMs: Long, loopMs: Long): List<Long> {
    if (durationMs <= 0 || loopMs <= 0) return emptyList()
    // Avoid constructing thousands of MediaItems for a corrupt/very short video.
    if (loopMs < 250L || durationMs > MAX_SHARE_MS) return emptyList()
    return buildList {
        var remaining = durationMs
        while (remaining > 0) {
            val slice = minOf(remaining, loopMs)
            add(slice)
            remaining -= slice
        }
    }
}

/** 1080p/30 is the default Story profile; 720p/60 is the lighter fast-motion
 * option for generated lyric frames. A real cover video keeps its native
 * motion if its own frame rate is lower, rather than inventing new frames. */
internal enum class LyricsClipProfile(val maxWidth: Int, val framesPerSecond: Int, val bitrate: Int) {
    STORY(1080, 30, 10_000_000),
    SMOOTH(720, 60, 8_000_000),
    COMPATIBLE(720, 30, 6_000_000),
}

/** [audioUri] is explicitly picked by the listener, not resolved from a
 * streaming service. It must be the same full recording as the timed lyrics. */
@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun exportLyricsVideo(
    context: Context,
    request: LyricsShareRequest,
    clip: CanvasArtwork?,
    painter: LyricsCardPainter,
    portrait: Boolean,
    profile: LyricsClipProfile = LyricsClipProfile.STORY,
    audioUri: Uri? = null,
    onProgress: ((Int) -> Unit)? = null,
): File? {
    val folder = File(context.cacheDir, SHARE_FOLDER).apply { mkdirs() }
    // Don't overwrite yesterday's share while another app is still reading it.
    val out = File.createTempFile("glowtune-lyrics-", ".mp4", folder)
    var backdrop: File? = null
    var success = false
    try {
        val timeline = shareTimeline(request.lines)
        val width = minOf(profile.maxWidth, painter.width) and 1.inv()
        val height = (painter.height.toLong() * width / painter.width).toInt() and 1.inv()
        if (width <= 0 || height <= 0) return null
        val overlay = SyncedOverlay(painter, timeline, width, height)
        val lengthMs = timeline?.durationMs ?: MIN_LENGTH_MS
        val audio = audioUri?.let { uri ->
            // Only allow device documents granted by Android. No automatic
            // network matching, streaming extraction or playback recording.
            if (uri.scheme != "content" && uri.scheme != "file") return null
            val selectedTimeline = timeline ?: return null
            val duration = probeLengthMs(context, uri.toString()) ?: return null
            if (selectedTimeline.segments.any { it.second > duration + 100L }) return null
            ShareAudio(uri, selectedTimeline)
        }
        if (clip == null) {
            backdrop = withContext(Dispatchers.IO) {
                val file = File.createTempFile("lyrics-backdrop-", ".png", folder)
                try {
                    val picture = renderLyricsShareBackdrop(request, painter.height)
                    try {
                        file.outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { picture.recycle() }
                    file
                } catch (e: Throwable) {
                    file.delete()
                    throw e
                }
            }
            val still = EditedMediaItem.Builder(
                MediaItem.Builder().setUri(Uri.fromFile(checkNotNull(backdrop)))
                    .setMimeType(MimeTypes.IMAGE_PNG)
                    .setImageDurationMs(lengthMs)
                    .build(),
            )
                .setFrameRate(profile.framesPerSecond)
                .setEffects(Effects(emptyList(), listOf(fit(width, height))))
                .build()
            success = transform(context, EditedMediaItemSequence.Builder(still).build(), audio, overlay, out, profile, onProgress)
        } else {
            val urls = listOfNotNull(clip.portraitUrl.takeIf { portrait }, clip.url, clip.fallbackUrl).distinct()
            for (url in urls) {
                val loopLength = probeLengthMs(context, url) ?: continue
                val slices = coverSlices(lengthMs, loopLength)
                if (slices.isEmpty()) continue
                val items = slices.map { slice ->
                    val media = MediaItem.Builder().setUri(url).apply {
                        // Don't set an artificial end on full copies; clip only
                        // the last partial copy so video duration stays exact.
                        if (slice < loopLength) {
                            setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(0L).setEndPositionMs(slice).build())
                        }
                    }.build()
                    EditedMediaItem.Builder(media)
                        .setFrameRate(profile.framesPerSecond)
                        .setRemoveAudio(true)
                        .setEffects(clipEffects(width, height))
                        .build()
                }
                if (transform(context, EditedMediaItemSequence.Builder(items).build(), audio, overlay, out, profile, onProgress)) {
                    success = true
                    break
                }
            }
        }
        success = success && withContext(Dispatchers.IO) {
            // A completed Transformer callback does not prove the container
            // includes a video track with actual samples. Check before sharing.
            validClip(out)
        }
        return out.takeIf { success }
    } finally {
        backdrop?.delete()
        if (!success) out.delete()
    }
}

/** Scaled and cropped to fill the card's frame. */
@androidx.annotation.OptIn(UnstableApi::class)
private fun fit(width: Int, height: Int) =
    Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)

/**
 * Blurred at a quarter of the size and scaled back up: the same picture as
 * blurring the full frame with four times the radius, for a sixteenth of the
 * pixels. Then dimmed, under white type.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private fun clipEffects(width: Int, height: Int) = Effects(
    emptyList(),
    listOf(
        fit((width / 4) and 1.inv(), (height / 4) and 1.inv()),
        GaussianBlur(BLUR_SIGMA),
        fit(width, height),
        RgbAdjustment.Builder().setRedScale(DIM).setGreenScale(DIM).setBlueScale(DIM).build(),
    ),
)

/**
 * The card over every frame, drawn at the moment of the song that frame plays —
 * the sweep, the lifts and the held words moving exactly as they do in the
 * player. One bitmap, redrawn in place on the export's GL thread; the redraw
 * changes its generation id, which is what tells the overlay to upload it.
 * Without a timeline (unsynced lyrics) the still card, drawn once.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class SyncedOverlay(
    private val painter: LyricsCardPainter,
    private val timeline: ShareTimeline?,
    width: Int,
    height: Int,
) : BitmapOverlay() {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var drawnAt: Long? = Long.MIN_VALUE

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val at = timeline?.trackMsAt(presentationTimeUs)
        if (at != drawnAt) {
            painter.renderScaled(at, bitmap)
            drawnAt = at
        }
        return bitmap
    }
}

/** Explicit local audio, with the selected track-time windows. */
private class ShareAudio(val uri: Uri, val timeline: ShareTimeline)

/** The clip's length, read off a muted player that is released straight after. */
@androidx.annotation.OptIn(UnstableApi::class)
private suspend fun probeLengthMs(context: Context, url: String): Long? = withContext(Dispatchers.Main) {
    val player = ExoPlayer.Builder(context).build()
    try {
        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY && cont.isActive) {
                            cont.resume(player.duration.takeIf { it != C.TIME_UNSET && it > 0 })
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
                player.volume = 0f
                player.setMediaItem(MediaItem.fromUri(url))
                player.prepare()
            }
        }
    } finally {
        player.release()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private suspend fun transform(
    context: Context,
    video: EditedMediaItemSequence,
    /** User-picked audio and the stretches to cut; null for a silent video. */
    audio: ShareAudio?,
    overlay: BitmapOverlay,
    out: File,
    profile: LyricsClipProfile,
    onProgress: ((Int) -> Unit)? = null,
): Boolean {
    val sequences = mutableListOf(video)
    if (audio != null) {
        val pieces = audio.timeline.segments.map { (start, end) ->
            EditedMediaItem.Builder(
                MediaItem.Builder()
                    .setUri(audio.uri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(start)
                            .setEndPositionMs(end)
                            .build(),
                    )
                    .build(),
            )
                .setRemoveVideo(true)
                .build()
        }
        sequences += EditedMediaItemSequence.Builder(pieces).build()
    }
    // The card goes on over the whole composition, so its clock is the
    // video's own — the same however many times the cover has looped.
    val composition = Composition.Builder(sequences)
        .setEffects(Effects(emptyList(), listOf(OverlayEffect(listOf(overlay)))))
        .build()

    return withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val progressHolder = ProgressHolder()
            val handler = Handler(Looper.getMainLooper())
            var lastProgress = -1
            var transformerRef: Transformer? = null
            val progressRunnable = object : Runnable {
                override fun run() {
                    if (!cont.isActive) return
                    val tf = transformerRef
                    if (tf != null) {
                        val state = tf.getProgress(progressHolder)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            val p = progressHolder.progress
                            if (p != lastProgress) {
                                lastProgress = p
                                onProgress?.invoke(p)
                            }
                        }
                    }
                    handler.postDelayed(this, 100)
                }
            }

            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(
                    DefaultEncoderFactory.Builder(context)
                        .setRequestedVideoEncoderSettings(
                            VideoEncoderSettings.Builder().setBitrate(profile.bitrate).build(),
                        )
                        .build(),
                )
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        handler.removeCallbacks(progressRunnable)
                        onProgress?.invoke(100)
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        handler.removeCallbacks(progressRunnable)
                        Log.w(TAG, "lyrics video export failed (audio=${audio != null})", exportException)
                        if (cont.isActive) cont.resume(false)
                    }
                })
                .build()
            transformerRef = transformer
            out.delete()
            transformer.start(composition, out.path)
            handler.post(progressRunnable)

            // The sheet closed mid-export: stop encoding, on the thread it runs on.
            cont.invokeOnCancellation {
                handler.removeCallbacks(progressRunnable)
                Handler(Looper.getMainLooper()).post { transformer.cancel() }
            }
        }
    }
}

private fun validClip(file: File): Boolean {
    if (!file.isFile || file.length() <= 0) return false
    val extractor = android.media.MediaExtractor()
    return try {
        extractor.setDataSource(file.absolutePath)
        (0 until extractor.trackCount).any { i ->
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(android.media.MediaFormat.KEY_MIME)
            if (mime != MimeTypes.VIDEO_H264) false else {
                extractor.selectTrack(i)
                val hasSample = extractor.sampleTime >= 0L
                extractor.unselectTrack(i)
                hasSample
            }
        }
    } catch (_: Exception) {
        false
    } finally {
        extractor.release()
    }
}

/** [video] handed to another app, through the same FileProvider folder the card goes through. */
internal fun shareVideoIntent(context: Context, video: File): Intent? = runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", video)
    Intent(Intent.ACTION_SEND)
        .setType(VIDEO_MIME)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .also { it.clipData = ClipData.newRawUri("GlowTune clip", uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}.getOrNull()

/** Open the installed Stories editor when it handles this intent. Instagram
 * may require its own approved application ID; a regular share chooser is a
 * reliable fallback and leaves the actual post under the listener's control. */
internal fun shareClipToInstagram(context: Context, video: File): Boolean {
    val share = shareVideoIntent(context, video) ?: return false
    val uri = share.clipData?.getItemAt(0)?.uri ?: return false
    val story = Intent("com.instagram.share.ADD_TO_STORY")
        .setPackage("com.instagram.android")
        .setDataAndType(uri, VIDEO_MIME)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .also { it.clipData = ClipData.newRawUri("GlowTune clip", uri) }
    return try {
        context.startActivity(story)
        true
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(Intent.createChooser(share, null)); true }.getOrDefault(false)
    } catch (_: SecurityException) {
        runCatching { context.startActivity(Intent.createChooser(share, null)); true }.getOrDefault(false)
    }
}

/** Copies [video] into the device's Movies/GlowTune, where a gallery will find it. */
internal suspend fun saveVideoToGallery(context: Context, video: File, label: String): Boolean =
    withContext(Dispatchers.IO) {
        val safeName = label.replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-').take(80).ifBlank { "clip" }
        val name = "glowtune-lyrics-${safeName.lowercase(Locale.ROOT)}-${System.currentTimeMillis()}.mp4"
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                // Pending while it is written: the gallery doesn't list a row
                // until it is cleared, so "Saved" never names a half-copied file.
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, VIDEO_MIME)
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/GlowTune")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri: Uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("no row")
                try {
                    val written = resolver.openOutputStream(uri)?.use { sink ->
                        video.inputStream().use { it.copyTo(sink) }
                    } ?: error("no stream")
                    check(written == video.length()) { "short write" }
                    val published = resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                        null,
                        null,
                    )
                    check(published == 1) { "not published" }
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "GlowTune")
                dir.mkdirs()
                val target = File(dir, name)
                video.copyTo(target, overwrite = false)
                android.media.MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(VIDEO_MIME), null)
            }
            true
        }.getOrDefault(false)
    }

private const val SHARE_FOLDER = "shared"
private const val VIDEO_MIME = "video/mp4"

/** Long enough to read five lines in a story before it loops. */
private const val MIN_LENGTH_MS = 10_000L

/** The longest a share clip runs, as a guard against a runaway export. */
private const val MAX_SHARE_MS = 180_000L

/** Shorter than this and a "line" is a stamp glitch, not something sung. */
private const val MIN_LINE_MS = 300L

private const val TAG = "LyricsShareVideo"
private const val PROBE_TIMEOUT_MS = 10_000L

/** At quarter size: about the blur the preview draws at full size. */
private const val BLUR_SIGMA = 12f

/**
 * The clip at 60%: about as dark as the player's own backdrop, so a bright
 * Canvas sits under the words the way the gradient does.
 */
private const val DIM = 0.6f
