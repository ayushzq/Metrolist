package com.metrolist.android.playback

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import com.metrolist.innertubex.extraction.withStreamCapabilities
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.youtube.extraction.models.toContentHints
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * Saves the video of a song as a normal video file, with sound, optionally into the phone gallery
 * (Movies/Gaana). Songs themselves are still downloaded by the regular song downloader.
 */
object VideoDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val MIN_RANGE_BYTES = 6_000_000L

    fun enqueue(
        context: Context,
        songs: List<SongItem>,
        maxHeight: Int,
        saveToGallery: Boolean,
    ) {
        val app = context.applicationContext
        if (songs.isEmpty()) return
        toast(app, if (songs.size == 1) "Video download started: ${songs.first().title}" else "Video download started for ${songs.size} songs")
        scope.launch {
            var saved = 0
            var failed = 0
            songs.forEach { song ->
                try {
                    downloadOne(app, song, maxHeight, saveToGallery)
                    saved++
                } catch (e: Exception) {
                    failed++
                    toast(app, "Video failed: ${song.title} (${e.message ?: e::class.java.simpleName})")
                }
            }
            if (saved > 0) {
                toast(app, if (saveToGallery) "$saved video(s) saved to gallery (Movies/Gaana)" else "$saved video(s) downloaded")
            }
        }
    }

    private suspend fun downloadOne(
        context: Context,
        song: SongItem,
        maxHeight: Int,
        saveToGallery: Boolean,
    ) {
        val resolver = GlobalYouTubeRepository.streamResolver ?: throw IOException("Player not ready")
        val hints =
            song
                .toContentHints(wantVideo = true)
                .copy(maxVideoHeight = maxHeight)
                .withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true)
        val resource = resolver.resolveRemote(song.id, hints, playbackAudioQuality(), sourceSong = song)
        val videoUrl = resource.videoUrl ?: throw IOException("This song has no video")

        val work = File(context.cacheDir, "video_dl").apply { mkdirs() }
        val videoMime = resource.videoMimeType ?: "video/mp4"
        val isWebm = videoMime.contains("webm")
        val videoFile = File(work, "${song.id}_v.${if (isWebm) "webm" else "mp4"}")
        val audioFile = File(work, "${song.id}_a.bin")
        val outFile = File(work, "${song.id}_out.${if (isWebm) "webm" else "mp4"}")
        try {
            fetchTo(videoFile, videoUrl, resource.headers, resource.videoContentLengthBytes, rangeSize(resource))
            var muxed = false
            // Video and audio come as separate streams; join them so the saved file has sound
            runCatching {
                fetchTo(audioFile, resource.url, resource.headers, resource.contentLengthBytes, rangeSize(resource))
                mux(videoFile, audioFile, outFile, isWebm)
                muxed = outFile.length() > 0L
            }
            val finalFile = if (muxed) outFile else videoFile
            if (!muxed) toast(context, "Saved without sound (formats could not be joined): ${song.title}")
            val height = resource.videoHeight?.let { "${it}p" } ?: "video"
            val name = "${safeName(song.title)} [$height]"
            val mime = if (isWebm) "video/webm" else "video/mp4"
            val ext = if (isWebm) "webm" else "mp4"
            if (saveToGallery) saveToGallery(context, finalFile, "$name.$ext", mime) else saveToAppFolder(context, finalFile, "$name.$ext")
        } finally {
            videoFile.delete()
            audioFile.delete()
            outFile.delete()
        }
    }

    private fun rangeSize(resource: PlaybackResource): Long =
        if (resource.useRangeChunks) resource.rangeChunkSizeBytes.coerceAtLeast(1L) else MIN_RANGE_BYTES

    private fun fetchTo(
        file: File,
        url: String,
        headers: Map<String, String>,
        total: Long?,
        chunk: Long,
    ) {
        FileOutputStream(file).use { out ->
            if (total == null || total <= 0L) {
                val conn = open(url, headers, null)
                try {
                    conn.inputStream.use { it.copyTo(out) }
                } finally {
                    conn.disconnect()
                }
                return
            }
            var position = 0L
            while (position < total) {
                val end = minOf(position + chunk, total) - 1
                val conn = open(url, headers, "bytes=$position-$end")
                try {
                    val code = conn.responseCode
                    if (code != 200 && code != 206) throw IOException("HTTP $code")
                    conn.inputStream.use { it.copyTo(out) }
                    // A server that ignores the range sends everything in one go
                    if (code == 200) return
                } finally {
                    conn.disconnect()
                }
                position = end + 1
            }
        }
    }

    private fun open(
        url: String,
        headers: Map<String, String>,
        range: String?,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (range != null) conn.setRequestProperty("Range", range)
        return conn
    }

    private fun mux(
        videoFile: File,
        audioFile: File,
        out: File,
        webm: Boolean,
    ) {
        val muxer = MediaMuxer(out.absolutePath, if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val videoExtractor = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
        val audioExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
        try {
            val videoTrack = selectTrack(videoExtractor, "video/")
            val audioTrack = selectTrack(audioExtractor, "audio/")
            require(videoTrack >= 0 && audioTrack >= 0) { "Missing track" }
            val outVideo = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val outAudio = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)
            muxer.start()
            copySamples(videoExtractor, muxer, outVideo)
            copySamples(audioExtractor, muxer, outAudio)
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private fun selectTrack(
        extractor: MediaExtractor,
        prefix: String,
    ): Int {
        for (i in 0 until extractor.trackCount) {
            if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        track: Int,
    ) {
        val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = extractor.sampleTime
            info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            muxer.writeSampleData(track, buffer, info)
            extractor.advance()
        }
    }

    private fun saveToGallery(
        context: Context,
        file: File,
        displayName: String,
        mime: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Older Android needs a storage permission for the shared gallery; keep it in the app folder
            saveToAppFolder(context, file, displayName)
            return
        }
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mime)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Gaana")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        val resolver = context.contentResolver
        val uri: Uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Could not create gallery entry")
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw IOException("Could not write to gallery")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun saveToAppFolder(
        context: Context,
        file: File,
        displayName: String,
    ) {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "Gaana").apply { mkdirs() }
        file.copyTo(File(dir, displayName), overwrite = true)
    }

    private fun safeName(title: String): String = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(80).ifBlank { "video" }

    private fun toast(
        context: Context,
        text: String,
    ) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}
