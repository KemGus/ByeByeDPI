package io.github.romanvht.byedpi.data

import io.github.romanvht.byedpi.utility.ProbeOutcome

data class StrategyResult(
    val command: String,
    var successCount: Int = 0,
    var totalRequests: Int = 0,
    var currentProgress: Int = 0,
    var isCompleted: Boolean = false,
    val siteResults: MutableList<SiteResult> = mutableListOf(),
    var isExpanded: Boolean = false,
    var note: String? = null,
    var stage: String = "queued"
) {
    val successPercentage: Int
        get() = if (totalRequests > 0) (successCount * 100) / totalRequests else 0

    val measuredPercentage: Int
        get() = run {
            if (siteResults.isEmpty()) return@run successPercentage
            val blocked = siteResults.filter { !it.canary }
            if (blocked.sumOf { it.totalCount } == 0) return@run successPercentage
            val groups = blocked.groupBy { targetCategory(it.site) }
            val presentWeight = groups.keys.sumOf { categoryWeights.getValue(it) }
            if (presentWeight <= 0.0) return@run successPercentage
            val blockedScore = groups.entries.sumOf { (category, results) ->
                val trials = results.sumOf { it.totalCount }
                if (trials == 0) 0.0 else {
                    val categoryScore = results.sumOf { it.effectiveSuccesses() } / trials
                    categoryScore * categoryWeights.getValue(category) / presentWeight
                }
            } * 100.0
            val canaries = siteResults.filter { it.canary }
            val canaryTotal = canaries.sumOf { it.totalCount }
            if (canaryTotal == 0) return@run blockedScore.toInt()
            val canaryFailures = canaryTotal - canaries.sumOf { it.successCount }
            when {
                canaryFailures >= 2 -> 0
                canaryFailures == 1 -> (blockedScore * 0.5).toInt()
                else -> blockedScore.toInt()
            }
        }
}


private const val CATEGORY_MEDIA = 0
private const val CATEGORY_YOUTUBE_CORE = 1
private const val CATEGORY_DISCORD_INSTAGRAM = 2
private const val CATEGORY_SECONDARY = 3
private const val CATEGORY_OTHER = 4

private val categoryWeights = mapOf(
    CATEGORY_MEDIA to 30.0,
    CATEGORY_YOUTUBE_CORE to 15.0,
    CATEGORY_DISCORD_INSTAGRAM to 25.0,
    CATEGORY_SECONDARY to 20.0,
    CATEGORY_OTHER to 10.0,
)

private fun targetCategory(site: String): Int {
    val withoutScheme = site.removePrefix("https://").removePrefix("http://")
    val host = withoutScheme.substringBefore('/').lowercase()
    val controlled = "#connect=" in site
    return when {
        "googlevideo" in host || "videoplayback" in site || (controlled && "youtube" in host) -> CATEGORY_MEDIA
        "youtube" in host || host == "youtu.be" || "ytimg" in host || "ggpht" in host ||
            "googleapis" in host || "googleusercontent" in host -> CATEGORY_YOUTUBE_CORE
        "discord" in host || "instagram" in host || "cdninstagram" in host -> CATEGORY_DISCORD_INSTAGRAM
        "telegram" in host || "telesco.pe" in host || "telegra.ph" in host || host == "x.com" ||
            "twitter" in host || "twimg" in host || "facebook" in host || "fbcdn" in host ||
            "messenger" in host -> CATEGORY_SECONDARY
        else -> CATEGORY_OTHER
    }
}

private fun SiteResult.effectiveSuccesses(): Double =
    if (outcome == ProbeOutcome.HTTP_REACHABLE.name) successCount * 0.5 else successCount.toDouble()

data class SiteResult(
    val site: String,
    val successCount: Int,
    val totalCount: Int,
    val outcome: String? = null,
    val latencyMs: Long = 0,
    val bytesRead: Long = 0,
    val canary: Boolean = false,
)
