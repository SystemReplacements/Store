package org.sysreplace.store

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Icons and screenshots: kept in memory while Store runs and on disk in the cache (Android clears it when space runs low). */
object Images {
    private val memory = object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val net = Semaphore(4)
    private const val MAX_DISK = 150L * 1024 * 1024

    fun cached(url: String, px: Int): ImageBitmap? = memory.get("$px|$url")

    suspend fun load(ctx: Context, url: String, px: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = "$px|$url"
        memory.get(key)?.let { return@withContext it }
        val dir = File(ctx.cacheDir, "img").apply { mkdirs() }
        val file = File(dir, Sync.hex(MessageDigest.getInstance("SHA-1").digest(url.toByteArray())))
        if (!file.exists() || file.length() == 0L) {
            val ok = net.withPermit {
                fetch(url, file) || (url.contains("/icons-640/") && fetch(url.replace("/icons-640/", "/icons/"), file))
            }
            if (!ok) return@withContext null
        } else file.setLastModified(System.currentTimeMillis())
        decode(file, px)?.also { memory.put(key, it) }
    }

    private fun fetch(url: String, file: File): Boolean = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 20_000; setRequestProperty("User-Agent", "Store") }
        try {
            if (conn.responseCode != 200) return false
            val tmp = File(file.path + ".part")
            conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            tmp.renameTo(file)
        } finally { conn.disconnect() }
    }.getOrDefault(false)

    private fun decode(file: File, px: Int): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        val side = maxOf(bounds.outWidth, bounds.outHeight)
        while (px > 0 && side / (sample * 2) >= px) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }.getOrNull()

    /** Keeps the disk cache under its limit, oldest first. */
    fun trim(ctx: Context) {
        val files = File(ctx.cacheDir, "img").listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) { if (total <= MAX_DISK) break; total -= f.length(); f.delete() }
    }
}

/** An app icon from [url], or a plain placeholder while it loads or when there is none. */
@Composable
fun AppIcon(url: String?, size: Dp, modifier: Modifier = Modifier) {
    val px = with(LocalDensity.current) { size.roundToPx() }
    val ctx = LocalContext.current
    val img by produceState(url?.let { Images.cached(it, px) }, url) { if (value == null && url != null) value = Images.load(ctx, url, px) }
    Box(modifier.size(size).clip(RoundedCornerShape(size / 5)), contentAlignment = Alignment.Center) {
        val b = img
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Android, null, Modifier.size(size * 0.6f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A picture (screenshot, feature graphic) from [url], decoded for about [px] pixels on its longer side. */
@Composable
fun NetImage(url: String, px: Int, modifier: Modifier, shape: Shape = RoundedCornerShape(12.dp), scale: ContentScale = ContentScale.Crop) {
    val ctx = LocalContext.current
    val img by produceState(Images.cached(url, px), url) { if (value == null) value = Images.load(ctx, url, px) }
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceVariant)) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = scale) }
    }
}
