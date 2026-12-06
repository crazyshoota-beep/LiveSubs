package com.livesubs.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class ModelInfo(val id: String, val label: String, val fileName: String, val approxMb: Int)

object Models {
    val all = listOf(
        ModelInfo("small", "Small: better translations (≈190 MB)", "ggml-small-q5_1.bin", 190),
        ModelInfo("base", "Base: faster, rougher (≈60 MB)", "ggml-base-q5_1.bin", 60),
    )

    fun byId(id: String): ModelInfo = all.firstOrNull { it.id == id } ?: all[0]

    private fun url(m: ModelInfo) =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/${m.fileName}"

    fun file(ctx: Context, m: ModelInfo): File {
        val dir = File(ctx.filesDir, "models")
        dir.mkdirs()
        return File(dir, m.fileName)
    }

    fun isDownloaded(ctx: Context, m: ModelInfo): Boolean {
        val f = file(ctx, m)
        return f.exists() && f.length() > 10_000_000
    }

    /** Blocking download. Call from a background thread. [onProgress] gets 0..100. */
    fun download(ctx: Context, m: ModelInfo, onProgress: (Int) -> Unit) {
        val target = file(ctx, m)
        val part = File(target.path + ".part")
        part.delete()

        var conn = URL(url(m)).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.connect()
        // Follow redirects manually too, in case a hop isn't followed automatically.
        var hops = 0
        while (conn.responseCode in 300..399 && hops < 5) {
            val loc = conn.getHeaderField("Location") ?: break
            conn.disconnect()
            conn = URL(URL(conn.url, loc).toString()).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            conn.connect()
            hops++
        }
        if (conn.responseCode != 200) {
            throw RuntimeException("Download failed (HTTP ${conn.responseCode})")
        }
        val total = conn.contentLengthLong
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    }
                }
            }
        }
        conn.disconnect()
        if (total > 0 && done != total) throw RuntimeException("Download incomplete")
        if (!part.renameTo(target)) throw RuntimeException("Couldn't save model file")
        onProgress(100)
    }
}
