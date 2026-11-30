package com.tv.smartassist

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import android.content.Context
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.Executors

/**
 * Small poster loader for the picker list: decoded with inSampleSize to ~160 px wide,
 * RGB_565, in a ~3 MB LruCache.
 */
object PosterCache {
    private const val TARGET_WIDTH = 160
    private const val CACHE_BYTES = 3 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private const val DISK_CACHE_BYTES = 16L * 1024 * 1024

    /** Poster client with a small disk cache, so Home doesn't re-download every poster after a memory trim. */
    @Volatile
    private var client: OkHttpClient = XtreamClient.posterClient

    fun init(context: Context) {
        val dir = File(context.cacheDir, "posters")
        client = XtreamClient.posterClient.newBuilder()
            .cache(Cache(dir, DISK_CACHE_BYTES))
            // IPTV poster hosts often send no-cache headers; posters rarely change, so keep them a week.
            .addNetworkInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                if (resp.isSuccessful) {
                    resp.newBuilder().removeHeader("Pragma").header("Cache-Control", "public, max-age=604800").build()
                } else resp
            }
            .build()
    }

    fun clear() {
        cache.evictAll()
    }

    /**
     * Loads [packedUrl] into [view], decoded to about [targetWidth] px (RGB_565). A request whose view was recycled to
     * another card before its turn comes is dropped without a download (posters load for visible cards only).
     */
    fun load(packedUrl: String, view: ImageView, targetWidth: Int = TARGET_WIDTH) {
        val url = Posters.unpack(packedUrl)
        val key = if (targetWidth == TARGET_WIDTH) url else "$url@$targetWidth"
        view.tag = key
        view.setImageDrawable(null)
        if (url.isEmpty()) return
        cache.get(key)?.let {
            view.setImageBitmap(it)
            return
        }
        executor.execute {
            if (view.tag != key) return@execute
            val bmp = try {
                fetch(url, targetWidth)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                cache.put(key, bmp)
                main.post { if (view.tag == key) view.setImageBitmap(bmp) }
            }
        }
    }

    private fun fetch(url: String, targetWidth: Int): Bitmap? {
        val req = Request.Builder().url(url).get().build()
        val bytes = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            if (body.contentLength() > 4_000_000L) return null
            body.bytes()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}
