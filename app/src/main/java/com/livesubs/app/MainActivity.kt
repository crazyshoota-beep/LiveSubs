package com.livesubs.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        const val EXTRA_REVIEW = "review_transcript"
    }

    private val REQ_PERMS = 10
    private val REQ_CAPTURE = 11

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var startBtn: Button
    private lateinit var downloadBtn: Button
    private lateinit var progress: ProgressBar
    @Volatile private var downloading = false
    private var transcriptDialog: AlertDialog? = null
    private var defaultColor = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
        CaptionService.onStateChanged = { runOnUiThread { refresh(); maybeReviewTranscript() } }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        maybeReviewTranscript()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        maybeReviewTranscript()
    }

    // ---------------- transcript ----------------

    private fun maybeReviewTranscript() {
        if (CaptionService.running || !Transcript.pendingReview || isFinishing) return
        if (transcriptDialog?.isShowing == true) return
        val n = Transcript.lineCount()
        val msg = "$n line${if (n == 1) "" else "s"}, ${Transcript.durationText()}.\n\n" +
            Transcript.preview() + "\n\nSave it, or wipe it?"
        transcriptDialog = AlertDialog.Builder(this)
            .setTitle("Keep this transcript?")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Save to Downloads") { _, _ ->
                try {
                    Transcript.saveToDownloads(this)
                    toast("Saved to Downloads/LiveSubs/${Transcript.fileName()}")
                    Transcript.clear()
                } catch (e: Exception) {
                    toast("Couldn't save: ${e.message}")
                }
            }
            .setNegativeButton("Discard") { _, _ ->
                Transcript.clear()
                toast("Transcript wiped")
            }
            .setNeutralButton("Share…") { _, _ ->
                // Keeps the transcript, so you can still save or discard it afterwards.
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, Transcript.fileName().removeSuffix(".txt"))
                    .putExtra(Intent.EXTRA_TEXT, Transcript.render())
                startActivity(Intent.createChooser(send, "Share transcript"))
            }
            .show()
    }

    override fun onDestroy() {
        CaptionService.onStateChanged = null
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private fun header(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(18), 0, dp(4))
    }

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        alpha = 0.75f
    }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        col.addView(TextView(this).apply {
            text = "LiveSubs"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        })
        col.addView(note("Live translated captions for anything playing on your phone. Runs fully offline."))

        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(12), 0, 0)
        }
        col.addView(status)

        // Model
        col.addView(header("1. Speech model"))
        val modelGroup = RadioGroup(this)
        Models.all.forEachIndexed { i, m ->
            modelGroup.addView(RadioButton(this).apply {
                id = 100 + i
                text = m.label
                isChecked = m.id == prefs.modelId
            })
        }
        modelGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.modelId = Models.all[checkedId - 100].id
            refresh()
        }
        col.addView(modelGroup)
        downloadBtn = Button(this).apply { setOnClickListener { downloadModel() } }
        col.addView(downloadBtn)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        col.addView(progress)

        // Source
        col.addView(header("2. Audio source"))
        val srcGroup = RadioGroup(this)
        val internalBtn = RadioButton(this).apply { id = 200; text = "Phone audio (best quality)" }
        val micBtn = RadioButton(this).apply { id = 201; text = "Microphone (works when an app blocks capture)" }
        srcGroup.addView(internalBtn); srcGroup.addView(micBtn)
        srcGroup.check(if (prefs.source == "mic") 201 else 200)
        srcGroup.setOnCheckedChangeListener { _, id -> prefs.source = if (id == 201) "mic" else "internal" }
        col.addView(srcGroup)
        col.addView(note("For phone audio, choose \"Entire screen\" if asked. Nothing is recorded or saved; only the audio is used."))

        // Language
        col.addView(header("3. Language being spoken"))
        val langs = listOf(
            "auto" to "Auto-detect (slower to start)", "ru" to "Russian", "uk" to "Ukrainian",
            "en" to "English", "de" to "German", "fr" to "French", "es" to "Spanish",
            "pt" to "Portuguese", "it" to "Italian", "pl" to "Polish", "tr" to "Turkish",
            "ar" to "Arabic", "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese"
        )
        col.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.second })
            setSelection(langs.indexOfFirst { it.first == prefs.sourceLang }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.sourceLang = langs[pos].first }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        })
        col.addView(note("Picking the language gives faster, more accurate captions than auto-detect."))

        // Options
        col.addView(header("4. Options"))
        col.addView(CheckBox(this).apply {
            text = "Translate to English (off = show original language)"
            isChecked = prefs.translate
            setOnCheckedChangeListener { _, c -> prefs.translate = c }
        })
        col.addView(CheckBox(this).apply {
            text = "Keep a transcript (asks to save or wipe when you stop)"
            isChecked = prefs.keepTranscript
            setOnCheckedChangeListener { _, c -> prefs.keepTranscript = c }
        })
        col.addView(CheckBox(this).apply {
            text = "Fast mode (less delay, slightly rougher)"
            isChecked = prefs.fastMode
            setOnCheckedChangeListener { _, c -> prefs.fastMode = c }
        })
        val sizeLabel = TextView(this).apply {
            text = "Caption size: ${prefs.textSizeSp}sp"
            setPadding(0, dp(8), 0, 0)
        }
        col.addView(sizeLabel)
        col.addView(SeekBar(this).apply {
            max = 22
            progress = prefs.textSizeSp - 12
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    prefs.textSizeSp = p + 12
                    sizeLabel.text = "Caption size: ${prefs.textSizeSp}sp (applies next start)"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        startBtn = Button(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(0, dp(14), 0, dp(14))
            setOnClickListener { onStartStop() }
        }
        col.addView(startBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(24) })

        col.addView(note("\nTips: drag the caption box to move it. Tap ✕ on the box, or Stop in the notification, to end. The yellow italic line is the live translation and corrects itself as they talk; it turns white once the sentence is finished."))

        return ScrollView(this).apply { addView(col) }
    }

    private fun refresh() {
        val model = Models.byId(prefs.modelId)
        val have = Models.isDownloaded(this, model)
        if (!downloading) {
            downloadBtn.text = if (have) "Model downloaded ✓ (tap to re-download)" else "Download model (~${model.approxMb} MB)"
            downloadBtn.isEnabled = true
        }
        startBtn.text = if (CaptionService.running) "Stop captions" else "Start captions"
        startBtn.isEnabled = have || CaptionService.running
        status.text = when {
            CaptionService.running -> "● Captioning. Switch to your stream."
            !have -> "Download a model to get started (Wi-Fi recommended)."
            else -> "Ready."
        }
        if (defaultColor == 0) defaultColor = status.currentTextColor
        status.setTextColor(if (CaptionService.running) Color.parseColor("#43A047") else defaultColor)
    }

    // ---------------- model download ----------------

    private fun downloadModel() {
        if (downloading) return
        val model = Models.byId(prefs.modelId)
        downloading = true
        downloadBtn.isEnabled = false
        downloadBtn.text = "Downloading…"
        progress.progress = 0
        progress.visibility = View.VISIBLE
        Thread {
            try {
                Models.download(this, model) { pct ->
                    runOnUiThread { progress.progress = pct; downloadBtn.text = "Downloading… $pct%" }
                }
                runOnUiThread { toast("Model ready") }
            } catch (e: Exception) {
                runOnUiThread { toast("Download failed: ${e.message}") }
            } finally {
                downloading = false
                runOnUiThread { progress.visibility = View.GONE; refresh() }
            }
        }.start()
    }

    // ---------------- start / stop ----------------

    private fun onStartStop() {
        if (CaptionService.running) {
            startService(Intent(this, CaptionService::class.java).setAction(CaptionService.ACTION_STOP))
            return
        }
        if (Transcript.pendingReview) {
            maybeReviewTranscript()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Allow LiveSubs to display over other apps, then come back and tap Start.")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            needed += Manifest.permission.POST_NOTIFICATIONS
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMS)
            return
        }
        launch()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launch()
        } else {
            toast("Audio permission is needed to hear the stream.")
        }
    }

    private fun launch() {
        if (prefs.source == "internal") {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_CAPTURE)
        } else {
            startForegroundService(
                Intent(this, CaptionService::class.java)
                    .setAction(CaptionService.ACTION_START)
                    .putExtra(CaptionService.EXTRA_SOURCE, "mic")
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("Phone-audio capture wasn't allowed. Try again, or use Microphone.")
            return
        }
        startForegroundService(
            Intent(this, CaptionService::class.java)
                .setAction(CaptionService.ACTION_START)
                .putExtra(CaptionService.EXTRA_SOURCE, "internal")
                .putExtra(CaptionService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(CaptionService.EXTRA_DATA, data)
        )
        toast("Captions on. Open your stream.")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
