package com.needle.launcher.ui

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val CONFIRM = "confirm_irreversible"
    private const val REQUIRE_WAKE = "require_wake"
    private const val WAKE = "wake_word"
    private const val PAUSED = "paused"

    fun of(ctx: Context): SharedPreferences = ctx.getSharedPreferences("needle", Context.MODE_PRIVATE)

    /** Ask before tapping Send, Call, Pay, Delete… On by default. */
    fun confirmIrreversible(ctx: Context) = of(ctx).getBoolean(CONFIRM, true)
    fun setConfirmIrreversible(ctx: Context, v: Boolean) = of(ctx).edit().putBoolean(CONFIRM, v).apply()

    /** Off by default: everything said is a command. On: only what follows "needle …". */
    fun requireWake(ctx: Context) = of(ctx).getBoolean(REQUIRE_WAKE, false)
    fun setRequireWake(ctx: Context, v: Boolean) = of(ctx).edit().putBoolean(REQUIRE_WAKE, v).apply()

    fun wakeWord(ctx: Context): String = of(ctx).getString(WAKE, "needle") ?: "needle"

    /** Listening paused from the bar (tap). */
    fun barX(ctx: Context) = of(ctx).getInt("bar_x", 0)
    fun barY(ctx: Context, default: Int) = of(ctx).getInt("bar_y", default)
    fun setBarPosition(ctx: Context, x: Int, y: Int) = of(ctx).edit().putInt("bar_x", x).putInt("bar_y", y).apply()

    /** "tree" (accessibility first, Mirage fallback) or "mirage" (Mirage first, tree fallback). */
    fun locator(ctx: Context): String = of(ctx).getString("locator", "tree") ?: "tree"
    fun setLocator(ctx: Context, v: String) = of(ctx).edit().putString("locator", v).apply()

    /** The actions/debug panel: each part optional, its own position (-1 = follow the voice bar). */
    fun showActions(ctx: Context) = of(ctx).getBoolean("show_actions", true)
    fun setShowActions(ctx: Context, v: Boolean) = of(ctx).edit().putBoolean("show_actions", v).apply()
    fun showDebug(ctx: Context) = of(ctx).getBoolean("show_debug", true)
    fun setShowDebug(ctx: Context, v: Boolean) = of(ctx).edit().putBoolean("show_debug", v).apply()
    fun panelX(ctx: Context) = of(ctx).getInt("panel_x", Int.MIN_VALUE)
    fun panelY(ctx: Context) = of(ctx).getInt("panel_y", -1)
    fun setPanelPosition(ctx: Context, x: Int, y: Int) = of(ctx).edit().putInt("panel_x", x).putInt("panel_y", y).apply()

    fun paused(ctx: Context) = of(ctx).getBoolean(PAUSED, false)
    fun setPaused(ctx: Context, v: Boolean) = of(ctx).edit().putBoolean(PAUSED, v).apply()
}
