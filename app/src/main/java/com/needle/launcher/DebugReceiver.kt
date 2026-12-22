package com.needle.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.needle.launcher.a11y.AgentService
import com.needle.launcher.a11y.Screen
import com.needle.launcher.agent.Agent
import com.needle.launcher.agent.AgentUi
import com.needle.launcher.engine.NeedleEngine
import java.io.File

/**
 * Drive the agent from a computer, for testing:
 *
 *   adb shell am broadcast -a com.needle.launcher.RUN  --es cmd "open settings and tap network"
 *   adb shell am broadcast -a com.needle.launcher.DUMP
 *   adb logcat -s Needle
 *
 * Guarded by android.permission.DUMP, which the adb shell holds and ordinary
 * apps cannot get, so nothing else on the phone can send commands through it.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            "com.needle.launcher.RUN" -> {
                val cmd = intent.getStringExtra("cmd").orEmpty()
                // Optional run id, so a test harness can tell one run's lines from the last one's.
                val id = intent.getStringExtra("id")?.let { "[$it] " }.orEmpty()
                Log.i(TAG, "${id}RUN \"$cmd\" (needle=${NeedleEngine.state})")
                val ok = Agent.run(ctx, cmd, object : AgentUi {
                    override fun status(text: String) { Log.i(TAG, "$id  $text") }
                    override fun confirm(question: String, answer: (Boolean) -> Unit) {
                        val yes = intent.getBooleanExtra("yes", false)
                        Log.i(TAG, "$id  CONFIRM \"$question\" -> ${if (yes) "yes" else "no (pass --ez yes true)"}")
                        answer(yes)
                    }
                    override fun done(ok: Boolean, text: String) { Log.i(TAG, "${id}DONE ${if (ok) "ok" else "FAIL"}: $text") }
                })
                if (!ok) Log.w(TAG, "${id}DONE busy")
            }
            // Start a one-shot listen exactly as the mic button does, and log the outcome.
            "com.needle.launcher.VOICE" -> {
                val v = com.needle.launcher.voice.Voice(ctx.applicationContext,
                    onPartial = { Log.i(TAG, "VOICE partial: $it") },
                    onFinal = { Log.i(TAG, "VOICE final: $it") },
                    onState = { Log.i(TAG, "VOICE listening=$it") },
                    onError = { Log.w(TAG, "VOICE error: $it") })
                v.preferOffline = intent.getBooleanExtra("offline", true)
                Log.i(TAG, "VOICE available=${v.available}")
                v.start(continuous = false)
            }
            // As if the microphone heard `text`: exercises the bar end to end.
            "com.needle.launcher.SAY" -> {
                val text = intent.getStringExtra("text").orEmpty()
                val o = AgentService.instance?.overlay
                Log.i(TAG, "SAY \"$text\" overlay=${o != null}")
                o?.simulateHeard(text)
            }
            // A 16 kHz mono WAV in files/ through Whistle, as if spoken:  --es wav scroll_down.wav
            // Same recording through every on-device model:  --es wavs "a.wav,b.wav"  (16 kHz mono, in files/)
            "com.needle.launcher.STT" -> {
                val pending = goAsync()
                Thread {
                    try {
                        val names = intent.getStringExtra("wavs").orEmpty().split(',').map { java.io.File(it.trim()).name }.filter { it.isNotEmpty() }
                        com.needle.launcher.voice.Sherpa.loadKroko(ctx)
                        for (n in names) {
                            val pcm = com.needle.launcher.voice.Sherpa.readWav(java.io.File(ctx.filesDir, n))
                            fun time(f: () -> String): String { val t = android.os.SystemClock.uptimeMillis(); val r = f(); return "\"$r\" ${android.os.SystemClock.uptimeMillis() - t}ms" }
                            val k = time { com.needle.launcher.voice.Sherpa.krokoClip(ctx, pcm) }
                            Log.i(TAG, "STT $n | kroko $k")
                        }
                    } finally { pending.finish() }
                }.start()
            }
            "com.needle.launcher.HEAR" -> {
                // A bare file name only: no "../" out of the app's folder.
                val f = File(ctx.filesDir, File(intent.getStringExtra("wav").orEmpty()).name)
                Log.i(TAG, "HEAR ${f.name} exists=${f.exists()}")
                if (f.exists()) AgentService.instance?.overlay?.hearWav(f)
            }
            // Route phrases without acting, to measure the routers:
            //   --esa texts "down scroll","bring up clock"  --es mode needle|rules|chain
            "com.needle.launcher.ROUTE" -> {
                val texts = intent.getStringArrayExtra("texts") ?: arrayOf(intent.getStringExtra("text").orEmpty())
                val mode = intent.getStringExtra("mode") ?: "chain"
                val pending = goAsync()
                Thread {
                    try {
                        // --ez empty true: route with no screen context (timing experiments).
                        val screen = if (intent.getBooleanExtra("empty", false)) Screen.EMPTY else AgentService.instance?.screen() ?: Screen.EMPTY
                        // --ei threads N: set the engine's CPU threads first (timing experiments).
                        intent.getIntExtra("threads", 0).takeIf { it > 0 }?.let {
                            com.needle.launcher.engine.NeedleEngine.setThreads(it); Log.i(TAG, "threads=$it")
                        }
                        val router = when (mode) {
                            "needle" -> com.needle.launcher.agent.NeedleRouter(minConfidence = 0.0)
                            "rules" -> com.needle.launcher.agent.RuleRouter()
                            else -> com.needle.launcher.agent.Agent.router
                        }
                        for (t in texts) {
                            val t0 = System.currentTimeMillis()
                            val c = router.route(t, screen)
                            val how = (router as? com.needle.launcher.agent.NeedleFirstRouter)?.lastDecision.orEmpty()
                            Log.i(TAG, "ROUTE[$mode] \"$t\" -> ${c ?: "null"} src=${c?.source} conf=${c?.confidence?.let { "%.3f".format(it) }} ${System.currentTimeMillis() - t0}ms $how")
                            if (intent.getBooleanExtra("raw", false)) {
                                val nr = (router as? com.needle.launcher.agent.NeedleRouter)
                                Log.i(TAG, "RAW ${nr?.lastRaw}")
                            }
                        }
                        if (intent.getBooleanExtra("ctx", false)) {
                            val app = com.needle.launcher.apps.AppIndex.byPackage(screen.pkg)?.label ?: screen.pkg
                            com.needle.launcher.agent.NeedleRouter().context(app, screen).lines().forEach { Log.i(TAG, "CTX $it") }
                        }
                        Log.i(TAG, "ROUTE done")
                    } finally { pending.finish() }
                }.start()
            }
            // What Mirage sees, and where a target would be tapped:  --es target "Network"
            "com.needle.launcher.VISION" -> {
                val pending = goAsync()
                Thread {
                    try {
                        val svc = AgentService.instance ?: return@Thread
                        val target = intent.getStringExtra("target")
                        intent.getStringExtra("opts")?.let { com.needle.launcher.vision.Vision.options = it }
                        if (intent.hasExtra("w")) com.needle.launcher.vision.Vision.lookWidth = intent.getIntExtra("w", 720)
                        if (target != null) Log.i(TAG, "VISION find \"$target\" -> ${com.needle.launcher.vision.Vision.find(svc, target)}")
                        else com.needle.launcher.vision.Vision.look(svc).take(40).forEach { Log.i(TAG, "VISION $it") }
                    } finally { pending.finish() }
                }.start()
            }
            // Accessibility vs Mirage on the current screen, per target:
            //   --esa targets "Display","first option","three dots"
            // Zoom pass alone, skipping the tree: --es target "three dots"
            "com.needle.launcher.ZOOM" -> {
                val pending = goAsync()
                Thread {
                    try {
                        val svc = AgentService.instance ?: return@Thread
                        val hit = com.needle.launcher.vision.Vision.zoomFind(svc, intent.getStringExtra("target").orEmpty(), svc.screen())
                        Log.i(TAG, "ZOOM ${intent.getStringExtra("target")} -> ${hit?.let { "${it.label} @${it.x.toInt()},${it.y.toInt()}" } ?: "none"}")
                        if (hit != null && intent.getBooleanExtra("tap", false)) svc.tap(hit.x, hit.y)
                    } finally { pending.finish() }
                }.start()
            }
            // What the app says each element IS: class, role, extras (link? url?). --es match <text>
            "com.needle.launcher.NODES" -> {
                val svc = AgentService.instance ?: return
                val want = intent.getStringExtra("match").orEmpty().lowercase()
                fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
                    n ?: return
                    val text = (n.text ?: n.contentDescription)?.toString().orEmpty()
                    if (want.isEmpty() || text.lowercase().contains(want)) {
                        val ex = n.extras?.let { b -> b.keySet().joinToString(",") { k -> "$k=${b.get(k)}".take(80) } }.orEmpty()
                        Log.i(TAG, "NODE d=$d cls=${n.className} click=${n.isClickable} text=\"${text.take(50)}\" extras={$ex}")
                    }
                    for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
                }
                walk(svc.rootInActiveWindow, 0)
            }
            // --es locator tree|mirage
            "com.needle.launcher.MODE" -> {
                intent.getStringExtra("locator")?.let { com.needle.launcher.ui.Prefs.setLocator(ctx, it) }
                Log.i(TAG, "MODE locator=${com.needle.launcher.ui.Prefs.locator(ctx)}")
            }
            "com.needle.launcher.COMPARE" -> {
                val pending = goAsync()
                Thread {
                    try {
                        val svc = AgentService.instance ?: return@Thread
                        val targets = intent.getStringArrayExtra("targets") ?: emptyArray()
                        val t0 = System.currentTimeMillis()
                        val screen = svc.screen()
                        val tTree = System.currentTimeMillis() - t0
                        val t1 = System.currentTimeMillis()
                        val seen = com.needle.launcher.vision.Vision.look(svc)
                        val tMirage = System.currentTimeMillis() - t1
                        Log.i(TAG, "COMPARE app=${screen.pkg} tree=${screen.elements.size} items ${tTree}ms | mirage=${seen.size} items ${tMirage}ms")
                        for (t in targets) {
                            val a = screen.find(t)?.element
                            val m = com.needle.launcher.vision.Vision.match(seen, t)
                            val inside = if (a != null && m != null) a.bounds.contains(m.x.toInt(), m.y.toInt()) else null
                            Log.i(TAG, "COMPARE \"$t\" | tree=${a?.let { "\"${it.label.take(30)}\" @${it.bounds.centerX()},${it.bounds.centerY()}" } ?: "-"}" +
                                " | mirage=${m?.let { "\"${it.label.take(30)}\" @${it.x.toInt()},${it.y.toInt()}" } ?: "-"} | same=${inside ?: "n/a"}")
                        }
                    } finally { pending.finish() }
                }.start()
            }
            "com.needle.launcher.DUMP" -> {
                val pending = goAsync()
                Thread {
                    try {
                        val svc = AgentService.instance
                        if (svc == null) { Log.w(TAG, "accessibility service is off"); return@Thread }
                        val screen = svc.screen()
                        val budget = intent.getIntExtra("tokens", 1000)
                        val xml = screen.toXml(budget)
                        File(ctx.filesDir, "screen.xml").writeText(xml)
                        Log.i(TAG, "DUMP app=${screen.pkg} elements=${screen.elements.size} " +
                            "xml=${xml.length} chars ~${Screen.estimateTokens(xml)} tok (budget $budget)")
                        xml.lines().forEach { Log.i(TAG, it) }
                    } finally { pending.finish() }
                }.start()
            }
        }
    }

    companion object { const val TAG = "Needle" }
}
