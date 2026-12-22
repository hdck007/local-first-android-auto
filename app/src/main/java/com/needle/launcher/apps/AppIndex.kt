package com.needle.launcher.apps

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable

data class AppEntry(
    val label: String,
    val pkg: String,
    val activity: String,
) {
    fun icon(ctx: Context): Drawable? =
        runCatching { ctx.packageManager.getActivityIcon(android.content.ComponentName(pkg, activity)) }.getOrNull()
}

data class AppMatch(val app: AppEntry, val score: Double)

/**
 * Every launchable app on the device: the spotlight's search space.
 *
 * "open whatsapp" is a spotlight search plus a click on the first result,
 * which is exactly [search] followed by [launch] on the top match.
 */
object AppIndex {
    /** Below this the top result is shown but never auto-launched. */
    const val AUTO_LAUNCH = 0.8

    @Volatile
    private var apps: List<AppEntry> = emptyList()

    fun refresh(ctx: Context) {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        apps = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != ctx.packageName }
            .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name) }
            .distinctBy { it.pkg + "/" + it.activity }
            .sortedBy { it.label.lowercase() }
    }

    fun all(): List<AppEntry> = apps

    fun search(query: String, limit: Int = 8): List<AppMatch> {
        if (Fuzzy.normalize(query).isEmpty()) return apps.take(limit).map { AppMatch(it, 0.0) }
        return apps.asSequence()
            .map { AppMatch(it, maxOf(Fuzzy.score(query, it.label), Fuzzy.score(query, it.pkg.substringAfterLast('.')) * 0.9)) }
            .filter { it.score >= 0.45 }
            .sortedByDescending { it.score }
            .take(limit)
            .toList()
    }

    fun best(query: String): AppMatch? = search(query, 1).firstOrNull()

    fun byPackage(pkg: String): AppEntry? = apps.firstOrNull { it.pkg == pkg }

    fun launch(ctx: Context, app: AppEntry) {
        val i = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(app.pkg, app.activity)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        ctx.startActivity(i)
    }
}
