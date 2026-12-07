package com.livesubs.app

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("livesubs", Context.MODE_PRIVATE)

    var modelId: String
        get() = sp.getString("model", "small") ?: "small"
        set(v) = sp.edit().putString("model", v).apply()

    /** "internal" (phone audio) or "mic" */
    var source: String
        get() = sp.getString("source", "internal") ?: "internal"
        set(v) = sp.edit().putString("source", v).apply()

    /** Whisper language code of the speech ("ru", "uk", ...) or "auto". */
    var sourceLang: String
        get() = sp.getString("srcLang", "auto") ?: "auto"
        set(v) = sp.edit().putString("srcLang", v).apply()

    /** true = translate to English, false = transcribe in the original language */
    var translate: Boolean
        get() = sp.getBoolean("translate", true)
        set(v) = sp.edit().putBoolean("translate", v).apply()

    /** Shorter chunks + smaller encoder window = less delay, slightly lower quality. */
    var fastMode: Boolean
        get() = sp.getBoolean("fast", true)
        set(v) = sp.edit().putBoolean("fast", v).apply()

    /** Keep finished lines so they can be saved when captions stop. */
    var keepTranscript: Boolean
        get() = sp.getBoolean("transcript", true)
        set(v) = sp.edit().putBoolean("transcript", v).apply()

    var textSizeSp: Int
        get() = sp.getInt("textSize", 18)
        set(v) = sp.edit().putInt("textSize", v).apply()

    var overlayX: Int
        get() = sp.getInt("ox", -1)
        set(v) = sp.edit().putInt("ox", v).apply()

    var overlayY: Int
        get() = sp.getInt("oy", -1)
        set(v) = sp.edit().putInt("oy", v).apply()
}
