package com.tv.smartassist

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import okhttp3.Request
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

    fun clear() {
        cache.evictAll()
    }

    fun load(packedUrl: String, view: ImageView) {
        val url = Posters.unpack(packedUrl)
        view.tag = url
        view.setImageDrawable(null)
        if (url.isEmpty()) return
        cache.get(url)?.let {
            view.setImageBitmap(it)
            return
        }
        executor.execute {
            val bmp = try {
                fetch(url)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                cache.put(url, bmp)
                main.post { if (view.tag == url) view.setImageBitmap(bmp) }
            }
        }
    }

    private fun fetch(url: String): Bitmap? {
        val req = Request.Builder().url(url).get().build()
        val bytes = XtreamClient.posterClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            if (body.contentLength() > 4_000_000L) return null
            body.bytes()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= TARGET_WIDTH) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}
