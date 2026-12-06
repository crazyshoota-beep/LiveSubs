package com.livesubs.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Finished caption lines from the current/last session. Kept in memory only:
 * nothing touches storage unless the user taps Save.
 */
object Transcript {
    private data class Line(val atMs: Long, val lang: String, val text: String)

    private val lines = mutableListOf<Line>()
    private var startedAt = 0L
    private var startElapsed = 0L
    private var sourceLabel = ""
    private var targetLabel = ""
    private var recording = false

    /** True after a session ends with lines that the user hasn't saved or discarded yet. */
    @Volatile var pendingReview = false
        private set

    @Synchronized fun start(enabled: Boolean, internal: Boolean, translate: Boolean) {
        lines.clear()
        recording = enabled
        pendingReview = false
        startedAt = System.currentTimeMillis()
        startElapsed = SystemClock.elapsedRealtime()
        sourceLabel = if (internal) "phone audio" else "microphone"
        targetLabel = if (translate) "translated to English" else "original language"
    }

    @Synchronized fun add(lang: String, text: String) {
        if (!recording || text.isBlank()) return
        lines += Line(SystemClock.elapsedRealtime() - startElapsed, lang, text)
    }

    @Synchronized fun finish() {
        recording = false
        pendingReview = lines.isNotEmpty()
    }

    @Synchronized fun clear() {
        lines.clear()
        pendingReview = false
    }

    @Synchronized fun lineCount() = lines.size

    @Synchronized fun durationText(): String {
        val ms = lines.lastOrNull()?.atMs ?: 0L
        val m = ms / 60000
        return if (m < 1) "under a minute" else "$m min"
    }

    @Synchronized fun preview(maxLines: Int = 4): String =
        lines.takeLast(maxLines).joinToString("\n") { "• " + it.text }

    private fun stamp(ms: Long): String {
        val s = ms / 1000
        return "%02d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
    }

    @Synchronized fun render(): String {
        val sb = StringBuilder()
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val langs = lines.map { it.lang }.filter { it.isNotEmpty() }.distinct()
        sb.append("LiveSubs transcript\n")
        sb.append("Started: ").append(df.format(Date(startedAt))).append('\n')
        sb.append("Source: ").append(sourceLabel).append(", ").append(targetLabel).append('\n')
        if (langs.isNotEmpty()) sb.append("Detected language: ").append(langs.joinToString(", ")).append('\n')
        sb.append('\n')
        for (l in lines) sb.append('[').append(stamp(l.atMs)).append("] ").append(l.text).append('\n')
        return sb.toString()
    }

    @Synchronized fun fileName(): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.getDefault())
        return "LiveSubs " + df.format(Date(startedAt)) + ".txt"
    }

    /** Saves to Downloads/LiveSubs. No storage permission needed on Android 10+. */
    fun saveToDownloads(ctx: Context): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName())
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LiveSubs")
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw RuntimeException("Couldn't create the file")
        resolver.openOutputStream(uri)?.use { it.write(render().toByteArray()) }
            ?: throw RuntimeException("Couldn't write the file")
        return uri
    }
}
