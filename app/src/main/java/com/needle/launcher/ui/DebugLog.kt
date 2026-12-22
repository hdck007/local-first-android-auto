package com.needle.launcher.ui

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What Needle is doing right now, in plain lines, for the debug strip under
 * the voice bar: heard / ignored / decided / found via / result. Also goes
 * to logcat under "NeedleTrace".
 */
object DebugLog {
    private const val KEEP = 5
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile var listener: ((List<String>) -> Unit)? = null

    fun add(line: String) {
        Log.i("NeedleTrace", line)
        val stamped = "${time.format(Date())} $line"
        main.post {
            lines.addLast(stamped)
            while (lines.size > KEEP) lines.removeFirst()
            listener?.invoke(lines.toList())
        }
    }
}
