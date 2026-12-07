package com.livesubs.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** 48 kHz 16-bit PCM -> 16 kHz float, with a low-pass filter so it doesn't alias. */
class Downsampler3 {
    private val nt = 48
    private val taps = FloatArray(nt)
    private var hist = FloatArray(nt - 1)
    private var phase = 0

    init {
        val fc = 7000.0 / 48000.0
        var sum = 0.0
        val tmp = DoubleArray(nt)
        for (i in 0 until nt) {
            val m = i - (nt - 1) / 2.0
            val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
            val w = 0.54 - 0.46 * cos(2 * PI * i / (nt - 1))
            tmp[i] = sinc * w
            sum += tmp[i]
        }
        for (i in 0 until nt) taps[i] = (tmp[i] / sum).toFloat()
    }

    fun process(input: ShortArray, n: Int): FloatArray {
        if (n <= 0) return FloatArray(0)
        val h = hist.size
        val work = FloatArray(h + n)
        System.arraycopy(hist, 0, work, 0, h)
        for (i in 0 until n) work[h + i] = input[i] / 32768f

        val count = if (phase >= n) 0 else (n - 1 - phase) / 3 + 1
        val out = FloatArray(count)
        var p = phase
        for (o in 0 until count) {
            val base = h + p
            var acc = 0f
            for (k in 0 until nt) acc += taps[k] * work[base - k]
            out[o] = acc
            p += 3
        }
        phase = p - n
        System.arraycopy(work, work.size - h, hist, 0, h)
        return out
    }
}

/** A piece of speech. [final] = the sentence is finished; otherwise it's a live snapshot. */
class Chunk(val id: Long, val samples: FloatArray, val final: Boolean)

/**
 * Energy-based speech segmenter working at 16 kHz.
 * While someone is talking it hands out a live snapshot of the sentence-so-far every
 * [partialEveryMs]; when they pause (or the sentence hits maxSeconds) it hands out the final chunk.
 */
class Segmenter(
    maxSeconds: Float,
    partialEveryMs: Int,
    private val emit: (Chunk) -> Unit
) {
    private val frame = 480                          // 30 ms
    private val maxSamples = (maxSeconds * 16000).toInt()
    private val pauseFrames = 12                     // ~360 ms of quiet ends a sentence
    private val minSpeechFrames = 8                  // ~240 ms of speech needed to bother
    private val prerollFrames = 8                    // keep ~240 ms before speech starts
    private val partialFrames = max(10, partialEveryMs / 30)
    private val minPartialSamples = 16000 * 8 / 10   // don't bother before 0.8 s

    private var noiseFloor = 0.003f
    private val pending = FloatArray(frame)
    private var pendingLen = 0

    private val preroll = ArrayDeque<FloatArray>()
    private var seg = FloatArray(maxSamples + frame * (prerollFrames + 1))
    private var segLen = 0
    private var inSpeech = false
    private var silence = 0
    private var speech = 0
    private var sincePartial = 0
    private var segId = 0L

    fun push(samples: FloatArray) {
        var i = 0
        while (i < samples.size) {
            val take = minOf(frame - pendingLen, samples.size - i)
            System.arraycopy(samples, i, pending, pendingLen, take)
            pendingLen += take
            i += take
            if (pendingLen == frame) {
                onFrame(pending.copyOf())
                pendingLen = 0
            }
        }
    }

    private fun onFrame(f: FloatArray) {
        var e = 0f
        for (v in f) e += v * v
        val rms = sqrt(e / f.size)
        val isSpeech = rms > max(0.006f, noiseFloor * 2.5f)
        noiseFloor = if (rms < noiseFloor) noiseFloor * 0.9f + rms * 0.1f
                     else noiseFloor * 0.998f + rms * 0.002f

        if (!inSpeech) {
            preroll.addLast(f)
            if (preroll.size > prerollFrames) preroll.removeFirst()
            if (isSpeech) {
                inSpeech = true
                startSegment()
                for (p in preroll) append(p)
                preroll.clear()
                speech = 1
            }
            return
        }

        append(f)
        if (isSpeech) { silence = 0; speech++ } else silence++
        sincePartial++

        if (silence >= pauseFrames) {
            if (speech >= minSpeechFrames) flush()
            inSpeech = false
            segLen = 0
        } else if (segLen >= maxSamples) {
            // Long run without a pause (music, fast talker): cut here and carry on.
            if (speech >= minSpeechFrames) flush()
            startSegment()
        } else if (sincePartial >= partialFrames && segLen >= minPartialSamples && speech >= minSpeechFrames) {
            sincePartial = 0
            emit(Chunk(segId, seg.copyOf(segLen), final = false))
        }
    }

    private fun startSegment() {
        segId++
        segLen = 0
        silence = 0
        speech = 0
        sincePartial = 0
    }

    private fun append(f: FloatArray) {
        if (segLen + f.size > seg.size) return
        System.arraycopy(f, 0, seg, segLen, f.size)
        segLen += f.size
    }

    private fun flush() {
        emit(Chunk(segId, seg.copyOf(segLen), final = true))
    }
}

/** Filters out Whisper's well-known "hallucinations" on music/silence. */
object TextCleanup {
    private val junk = listOf(
        "thank you for watching", "thanks for watching", "subscribe", "subtitles by",
        "amara.org", "please like", "see you in the next", "transcribed by",
        "editor subtitles", "subtitle editor", "corrector", "dimatorzok", "продолжение следует"
    )
    private val tags = Regex("""[\[(][^\])]{0,40}[\])]""")   // [Music], (applause)

    fun clean(raw: String): String {
        var t = raw.replace(tags, " ").replace("♪", " ").replace(Regex("\\s+"), " ").trim()
        t = t.trimStart('-', ' ').trim()
        if (t.isEmpty()) return ""
        val low = t.lowercase()
        if (junk.any { low.contains(it) }) return ""
        if (low == "you" || low == "you." || low == "thank you." || low == "." || low == "...") return ""
        if (t.count { it.isLetterOrDigit() } < 2) return ""
        return collapseRepeats(t)
    }

    private fun norm(w: String) = w.lowercase().trim { !it.isLetterOrDigit() }

    /** "pour the flour and pour the flour and pour the flour" -> "pour the flour" */
    fun collapseRepeats(text: String): String {
        val words = text.split(' ').filter { it.isNotEmpty() }.toMutableList()
        // "optimize, optimize, optimize, optimize" -> "optimize" (a single word 3+ times in a row)
        var j = 0
        while (j < words.size) {
            var run = 1
            while (j + run < words.size && norm(words[j + run]) == norm(words[j]) && norm(words[j]).isNotEmpty()) run++
            if (run >= 3) repeat(run - 1) { words.removeAt(j + 1) }
            j++
        }
        var changed = true
        while (changed) {
            changed = false
            loop@ for (n in minOf(10, words.size / 2) downTo 2) {
                var i = 0
                while (i + 2 * n <= words.size) {
                    var gap = 0
                    if (norm(words[i + n]) == "and" && i + 2 * n + 1 <= words.size) gap = 1
                    var same = true
                    for (k in 0 until n) {
                        if (norm(words[i + k]) != norm(words[i + n + gap + k])) { same = false; break }
                    }
                    if (!same && gap == 1) {
                        gap = 0; same = true
                        for (k in 0 until n) {
                            if (norm(words[i + k]) != norm(words[i + n + k])) { same = false; break }
                        }
                    }
                    if (same) {
                        repeat(n + gap) { words.removeAt(i + n) }
                        changed = true
                        break@loop
                    }
                    i++
                }
            }
        }
        return words.joinToString(" ")
    }

    /** True if [b] is basically the same line as [a] (Whisper re-hearing the same words). */
    fun nearDuplicate(a: String, b: String): Boolean {
        val wa = a.split(' ').map { norm(it) }.filter { it.isNotEmpty() }.toSet()
        val wb = b.split(' ').map { norm(it) }.filter { it.isNotEmpty() }.toSet()
        if (wa.isEmpty() || wb.isEmpty()) return false
        val inter = wa.intersect(wb).size.toFloat()
        return inter / minOf(wa.size, wb.size) >= 0.8f && inter / maxOf(wa.size, wb.size) >= 0.6f
    }
}
