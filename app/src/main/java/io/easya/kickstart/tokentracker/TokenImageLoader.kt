package io.easya.kickstart.tokentracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.BitmapShader
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.min

object TokenImageLoader {
  private const val GOLD_MINT = "4kWysUHVqtFmxrvwPUxA66exm2iJBMkvD4EBRrNmcieL"
  private const val DISK_CACHE_DIR = "token-icons"

  // Cap total bitmap memory at ~6MB. Each cached icon is small (~16-64KB after
  // BitmapFactory decode, larger if the source is uncompressed PNG), so this
  // budget admits dozens of icons while preventing widget refresh storms from
  // blowing past the heap.
  private const val MAX_CACHE_BYTES = 6 * 1024 * 1024
  private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
  }

  // Bounded thread pool — previously each loadInto() spawned a raw Thread,
  // so a leaderboard refresh could trigger 100+ concurrent network sockets +
  // bitmap decodes. Cap at 4 so widget refreshes degrade gracefully under load.
  private val executor = Executors.newFixedThreadPool(4)

  fun loadInto(
    imageView: ImageView,
    iconUrl: String?,
    fallbackRes: Int = R.drawable.kickstart_icon,
    onLoaded: (() -> Unit)? = null,
  ) {
    val url = normalizeUrl(iconUrl)
    if (url == null) {
      imageView.setImageResource(fallbackRes)
      onLoaded?.invoke()
      return
    }
    cache.get(url)?.let {
      imageView.setImageBitmap(it)
      onLoaded?.invoke()
      return
    }
    val context = imageView.context.applicationContext
    decodeFromDisk(context, url)?.let { bitmap ->
      cache.put(url, bitmap)
      imageView.setImageBitmap(bitmap)
      onLoaded?.invoke()
      return
    }
    imageView.setImageResource(fallbackRes)
    executor.execute {
      val bitmap = loadBitmap(context, url)
      if (bitmap != null) {
        cache.put(url, bitmap)
      }
      imageView.post {
        if (bitmap != null) {
          imageView.setImageBitmap(bitmap)
        }
        // Fire even on network failure so any waiter (e.g. CCT pre-warm gate)
        // doesn't stall when an icon URL is dead.
        onLoaded?.invoke()
      }
    }
  }

  fun widgetCoinBitmap(context: Context, token: KickstartToken?, allowNetwork: Boolean): Bitmap? {
    if (token == null) return null
    if (token.tokenMint == GOLD_MINT) {
      return circleCrop(BitmapFactory.decodeResource(context.resources, R.drawable.gold_widget_logo))
    }
    val url = normalizeUrl(token.iconUrl)
    val source = when {
      url == null -> BitmapFactory.decodeResource(context.resources, R.drawable.kickstart_icon)
      cache.get(url) != null -> cache.get(url)
      else -> {
        val disk = decodeFromDisk(context, url)
        if (disk != null) {
          cache.put(url, disk)
          disk
        } else if (allowNetwork) {
          loadBitmap(context, url)?.also { cache.put(url, it) }
            ?: BitmapFactory.decodeResource(context.resources, R.drawable.kickstart_icon)
        } else {
          BitmapFactory.decodeResource(context.resources, R.drawable.kickstart_icon)
        }
      }
    }
    return source?.let { circleCrop(it) }
  }

  fun shouldFetchWidgetImage(context: Context, token: KickstartToken?): Boolean {
    val selected = token ?: return false
    val url = normalizeUrl(selected.iconUrl) ?: return false
    if (selected.tokenMint == GOLD_MINT) return false
    if (cache.get(url) != null) return false
    return !cacheFile(context, url).exists()
  }

  private fun loadBitmap(context: Context, url: String): Bitmap? {
    val bitmap = runCatching {
      val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 7_000
        readTimeout = 7_000
        instanceFollowRedirects = true
      }
      connection.inputStream.use { BitmapFactory.decodeStream(it) }
    }.getOrNull() ?: return null
    runCatching {
      val target = cacheFile(context, url)
      target.parentFile?.mkdirs()
      FileOutputStream(target).use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
      }
    }
    return bitmap
  }

  private fun decodeFromDisk(context: Context, url: String): Bitmap? {
    val file = cacheFile(context, url)
    if (!file.exists() || file.length() == 0L) return null
    return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
  }

  private fun cacheFile(context: Context, url: String): File {
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(url.toByteArray(Charsets.UTF_8))
    val name = digest.joinToString("") { "%02x".format(it) }
    return File(File(context.applicationContext.cacheDir, DISK_CACHE_DIR), "$name.png")
  }

  private fun normalizeUrl(iconUrl: String?): String? {
    val trimmed = iconUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
    return if (trimmed.startsWith("ipfs://")) {
      "https://ipfs.io/ipfs/${trimmed.removePrefix("ipfs://").trimStart('/')}"
    } else {
      trimmed
    }
  }

  private fun circleCrop(source: Bitmap): Bitmap {
    val size = min(source.width, source.height)
    val left = (source.width - size) / 2
    val top = (source.height - size) / 2
    val square = Bitmap.createBitmap(source, left, top, size, size)
    val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }
    canvas.drawOval(RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
    return output
  }
}
