package app.ft.media

import app.ft.FTApp
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import app.ft.core.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** Metadata for an audio or video item queried from Android's [MediaStore]. */
data class Track(
    val id: Long,
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val durationMs: Long,
    val video: Boolean = false
)

/** Metadata for a music album queried from [MediaStore.Audio.Albums]. */
data class Album(val id: Long, val title: String, val artist: String, val songs: Int) {
    val uri: Uri get() = ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, id)
}

/**
 * Queries local music, albums, videos, and thumbnails from [MediaStore] with an in-memory
 * 32 MiB artwork cache and background prefetching.
 */
object MediaLibrary {
    private val art = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    // Negative cache of "$uri@$size" keys that failed thumbnail loading so scrolling doesn't retry them.
    private val missing = HashSet<String>()
    private val loader = Executors.newFixedThreadPool(4) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "FT-Art").apply { isDaemon = true }
    }
    private val ahead = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST)
            r.run()
        }, "FT-ArtAhead").apply { isDaemon = true }
    }
    private val queued = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile var lastSongs: List<Track>? = null
        private set
    @Volatile var lastAlbums: List<Album>? = null
        private set
    @Volatile var lastVideos: List<Track>? = null
        private set
    private val chatFolders = listOf("whatsapp", "telegram")

    /** Returns `true` if [relativePath] belongs to a messaging app folder (WhatsApp/Telegram). */
    fun chatAudio(relativePath: String?): Boolean {
        val p = relativePath?.lowercase() ?: return false
        return chatFolders.any { p.contains(it) }
    }

    /** Queries up to 5,000 music tracks from [MediaStore], optionally filtering out [chatAudio]. */
    suspend fun songs(context: Context, hideChats: Boolean = FTApp.instance.prefs.hideChatAudio): List<Track> = withContext(Dispatchers.IO) {
        val out = ArrayList<Track>()
        val pathCol = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Audio.Media.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Audio.Media.DATA
        }
        val cols = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
            pathCol
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
                "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 5000) {
                    if (hideChats && chatAudio(c.getString(6))) continue
                    val id = c.getLong(0)
                    out += Track(
                        id = id,
                        uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                        title = c.getString(1)?.takeIf { it.isNotBlank() } ?: "Unknown",
                        artist = c.getString(2)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Unknown artist",
                        album = c.getString(3) ?: "",
                        albumId = c.getLong(4),
                        durationMs = c.getLong(5)
                    )
                }
            }
        }.onFailure { DiagLog.w("Media", "Failed to query music tracks from MediaStore | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        lastSongs = out
        out
    }

    /** Queries up to 2,000 albums from [MediaStore], optionally filtered to [keep] album IDs. */
    suspend fun albums(context: Context, keep: Set<Long>? = null): List<Album> = withContext(Dispatchers.IO) {
        val out = ArrayList<Album>()
        val cols = arrayOf(
            MediaStore.Audio.Albums._ID, MediaStore.Audio.Albums.ALBUM,
            MediaStore.Audio.Albums.ARTIST, MediaStore.Audio.Albums.NUMBER_OF_SONGS
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, cols, null, null,
                "${MediaStore.Audio.Albums.ALBUM} COLLATE NOCASE ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 2000) {
                    if (keep != null && c.getLong(0) !in keep) continue
                    out += Album(
                        id = c.getLong(0),
                        title = c.getString(1)?.takeIf { it.isNotBlank() } ?: "Unknown album",
                        artist = c.getString(2)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Unknown artist",
                        songs = c.getInt(3)
                    )
                }
            }
        }.onFailure { DiagLog.w("Media", "Failed to query music albums from MediaStore | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        if (keep != null) lastAlbums = out
        out
    }

    /** Queries up to 2,000 video tracks from [MediaStore] ordered newest-first. */
    suspend fun videos(context: Context): List<Track> = withContext(Dispatchers.IO) {
        val out = ArrayList<Track>()
        val cols = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.TITLE, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION)
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 2000) {
                    val id = c.getLong(0)
                    out += Track(
                        id = id,
                        uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                        title = c.getString(1)?.takeIf { it.isNotBlank() } ?: c.getString(2) ?: "Video",
                        artist = "",
                        album = "",
                        albumId = 0,
                        durationMs = c.getLong(3),
                        video = true
                    )
                }
            }
        }.onFailure { DiagLog.w("Media", "Failed to query videos from MediaStore | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        lastVideos = out
        out
    }

    private fun scaleIfNeeded(bitmap: Bitmap, maxSize: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (maxSize <= 0 || longest <= maxSize) return bitmap
        val ratio = maxSize.toFloat() / longest.toFloat()
        val w = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    private fun loadThumbCompat(context: Context, uri: Uri, size: Int, signal: CancellationSignal?): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            return runCatching { context.contentResolver.loadThumbnail(uri, Size(size, size), signal) }.getOrNull()
        }
        val uriText = uri.toString()
        val raw: Bitmap? = when {
            uriText.contains("/video/") -> {
                val id = runCatching { ContentUris.parseId(uri) }.getOrNull()
                @Suppress("DEPRECATION")
                val cached = if (id != null) {
                    runCatching {
                        MediaStore.Video.Thumbnails.getThumbnail(
                            context.contentResolver,
                            id,
                            MediaStore.Video.Thumbnails.MINI_KIND,
                            null
                        )
                    }.getOrNull()
                } else null
                cached ?: runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                    } finally {
                        runCatching { retriever.release() }
                    }
                }.getOrNull()
            }
            uriText.contains("/audio/albums/") -> {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
            uriText.contains("/audio/") -> {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        val bytes = retriever.embeddedPicture
                        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                    } finally {
                        runCatching { retriever.release() }
                    }
                }.getOrNull()
            }
            else -> runCatching {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
        }
        return raw?.let { runCatching { scaleIfNeeded(it, size) }.getOrDefault(it) }
    }

    /** Loads and caches a square thumbnail of [size] px for [uri], supporting coroutine cancellation. */
    suspend fun thumbnail(context: Context, uri: Uri, size: Int): Bitmap? {
        val key = "$uri@$size"
        art.get(key)?.let { return it }
        synchronized(missing) { if (key in missing) return null }
        return suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            val task = loader.submit {
                if (!cont.isActive) return@submit
                val b = art.get(key) ?: loadThumbCompat(context, uri, size, signal)
                if (b != null) art.put(key, b) else if (!signal.isCanceled) synchronized(missing) { missing += key }
                cont.resume(b)
            }
            cont.invokeOnCancellation {
                signal.cancel()
                task.cancel(false)
            }
        }
    }

    /** Queues low-priority background thumbnail preloads for [uris] that are not already cached or queued. */
    fun prefetch(context: Context, uris: List<Uri>, size: Int) {
        for (uri in uris) {
            val key = "$uri@$size"
            if (art.get(key) != null || synchronized(missing) { key in missing } || !queued.add(key)) continue
            ahead.execute {
                try {
                    if (art.get(key) == null) {
                        val b = loadThumbCompat(context, uri, size, null)
                        if (b != null) art.put(key, b) else synchronized(missing) { missing += key }
                    }
                } finally {
                    queued.remove(key)
                }
            }
        }
    }

    /** Returns the preferred [Uri] for loading artwork for [track] (video thumbnail or album art). */
    fun artUri(track: Track): Uri =
        if (track.video || track.albumId <= 0) track.uri else ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, track.albumId)

    /** Loads and JPEG-compresses artwork bytes for [track] (for head-unit metadata), or `null` if unavailable. */
    suspend fun artBytes(context: Context, track: Track, size: Int = 240): ByteArray? {
        val b = thumbnail(context, track.uri, size) ?: thumbnail(context, ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, track.albumId), size)
            ?: return null
        return withContext(Dispatchers.Default) {
            ByteArrayOutputStream().use { out ->
                b.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.toByteArray()
            }
        }
    }

    /** Clears all cached artwork bitmaps and negative-cache entries. */
    fun forget() {
        art.evictAll()
        synchronized(missing) { missing.clear() }
    }
}

/** Formats a duration in milliseconds as `m:ss` or `h:mm:ss`. */
fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
