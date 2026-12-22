package com.needle.launcher.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.apps.AppIndex
import com.needle.launcher.engine.NeedleEngine

/**
 * Setup only. After the two grants there is nothing to do here: the bar at the
 * top of the screen is the whole product.
 */
@SuppressLint("SetTextI18n", "UseSwitchCompatOrMaterialCode")
class LauncherActivity : Activity() {

    private lateinit var steps: LinearLayout
    private lateinit var engineLine: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppIndex.refresh(this)
        NeedleEngine.start(applicationContext)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(48))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = GradientDrawable().apply { setColor(0xE6121218.toInt()); cornerRadius = dp(20).toFloat() }
        }
        card.addView(label("Needle").apply { textSize = 22f })
        steps = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(steps)
        engineLine = label("").apply { alpha = 0.7f; setPadding(0, dp(12), 0, 0) }
        card.addView(engineLine)
        card.addView(switch("Ask before tapping Send, Call, Pay, Delete", Prefs.confirmIrreversible(this)) {
            Prefs.setConfirmIrreversible(this, it)
        })
        card.addView(switch("Only obey commands that start with \"${Prefs.wakeWord(this)}\"", Prefs.requireWake(this)) {
            Prefs.setRequireWake(this, it)
        })
        card.addView(switch("Show actions bar (done, running, queued)", Prefs.showActions(this)) {
            Prefs.setShowActions(this, it); com.needle.launcher.a11y.AgentService.instance?.overlay?.refreshPanel()
        })
        card.addView(switch("Show debug bar (what it heard and why)", Prefs.showDebug(this)) {
            Prefs.setShowDebug(this, it); com.needle.launcher.a11y.AgentService.instance?.overlay?.refreshPanel()
        })
        root.addView(card)
        setContentView(root)

        NeedleEngine.onStateChange { s ->
            engineLine.text = when (s) {
                NeedleEngine.State.READY -> "Needle 3 ready, on-device"
                NeedleEngine.State.LOADING -> "Needle 3 loading…"
                NeedleEngine.State.ABSENT -> "Needle 3 not bundled; rules only"
                NeedleEngine.State.FAILED -> "Needle 3 failed (${NeedleEngine.error}); rules only"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
        AgentService.instance?.overlay?.refresh()
    }

    private fun render() {
        steps.removeAllViews()
        val a11y = AgentService.instance != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        steps.addView(step(a11y, "Accessibility: lets Needle tap and type for you", "Turn on") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        steps.addView(step(mic, "Microphone: so it can hear you", "Allow") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        })
        // Many phones kill a swiped-away app, accessibility service included, unless it's exempt.
        val kept = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        steps.addView(step(kept, "Keep running: so closing this screen doesn't stop Needle", "Allow") {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        })
        steps.addView(label(
            if (a11y && mic) "Ready. Just say it: \"open WhatsApp\", \"scroll down\", \"go back\".\nTap the bar to pause, long-press it to type."
            else "Two steps, then the bar at the top of the screen listens for you."
        ).apply { setPadding(0, dp(12), 0, 0); alpha = 0.9f })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
        AgentService.instance?.overlay?.refresh()
    }

    private fun step(done: Boolean, text: String, action: String, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(label((if (done) "✓  " else "•  ") + text), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (!done) addView(Button(this@LauncherActivity).apply { this.text = action; isAllCaps = false; setOnClickListener { onClick() } })
            else visibility = View.VISIBLE
        }

    private fun switch(text: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        this.text = text; setTextColor(Color.WHITE); isChecked = checked
        setPadding(0, dp(10), 0, 0)
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    private fun label(text: String) = TextView(this).apply { this.text = text; setTextColor(Color.WHITE); textSize = 14f }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
