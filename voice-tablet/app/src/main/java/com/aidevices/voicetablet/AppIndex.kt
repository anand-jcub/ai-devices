package com.aidevices.voicetablet

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

data class AppEntry(
    val label: String,
    val normalizedLabel: String,
    val packageName: String
)

/**
 * Indexes launchable apps on the device and resolves spoken app names fuzzily.
 */
class AppIndex(private val context: Context) {
    private var cache: List<AppEntry> = emptyList()
    private var lastLoadedMs: Long = 0L

    fun getApps(forceRefresh: Boolean = false): List<AppEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cache.isNotEmpty() && now - lastLoadedMs < CACHE_TTL_MS) {
            return cache
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val entries = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            AppEntry(label = label, normalizedLabel = normalize(label), packageName = pkg)
        }.distinctBy { it.packageName }.sortedBy { it.normalizedLabel }

        cache = entries
        lastLoadedMs = now
        Log.i("VoiceTablet", "AppIndex loaded ${entries.size} apps; youtube=${entries.any { it.packageName == "com.google.android.youtube" }}")
        return entries
    }

    fun findBestMatch(query: String): AppEntry? {
        val q = normalize(query)
        if (q.isEmpty()) return null
        val apps = getApps()

        // 1. Exact label match
        apps.firstOrNull { it.normalizedLabel == q }?.let { return it }

        // 2. Common spoken aliases (exact package or alias label)
        val alias = ALIASES[q]
        if (alias != null) {
            apps.firstOrNull { it.packageName == alias || it.normalizedLabel == alias || it.packageName.contains(alias) }?.let { return it }
        }

        // 3. Starts with
        apps.firstOrNull { it.normalizedLabel.startsWith(q) }?.let { return it }

        // 4. Contains query or query contains label
        apps.firstOrNull { it.normalizedLabel.contains(q) }?.let { return it }
        apps.filter { it.normalizedLabel.length >= 3 && q.contains(it.normalizedLabel) }
            .maxByOrNull { it.normalizedLabel.length }?.let { return it }

        // 5. Token overlap
        val qTokens = q.split(' ').filter { it.length >= 2 }.toSet()
        if (qTokens.isEmpty()) return null
        return apps
            .map { entry ->
                val eTokens = entry.normalizedLabel.split(' ').filter { it.length >= 2 }.toSet()
                entry to qTokens.intersect(eTokens).size
            }
            .filter { it.second > 0 }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun normalize(s: String): String =
        s.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    companion object {
        private const val CACHE_TTL_MS = 60_000L
        private val ALIASES = mapOf(
            "youtube" to "com.google.android.youtube",
            "youtube music" to "com.google.android.apps.youtube.music",
            "youtube kids" to "com.google.android.apps.youtube.kids",
            "chrome" to "brave",
            "browser" to "brave",
            "files" to "files",
            "notes" to "onenote",
            "docs" to "docs",
            "sheets" to "sheets",
            "slides" to "slides",
            "store" to "play store",
            "playstore" to "play store",
            "whatsapp" to "whatsapp",
            "telegram" to "telegram",
            "hotstar" to "hotstar",
            "netflix" to "netflix",
            "prime" to "prime video",
            "amazon" to "amazon",
            "vlc" to "vlc",
            "settings" to "settings",
            "reddit" to "reddit",
            "linkedin" to "linkedin",
            "canva" to "canva"
        )
    }
}
