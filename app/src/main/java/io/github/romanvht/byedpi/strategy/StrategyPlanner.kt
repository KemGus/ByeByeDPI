package io.github.romanvht.byedpi.strategy

object StrategyPlanner {
    /** Sites to look at before a strategy with zero successes is abandoned. */
    const val PROBE_SITES = 6
    const val QUICK_SCREEN_SITES = 14

    /**
     * Known winners first (best score first), then commands never tried on this network in their
     * original order, then commands that already scored zero here.
     */
    fun order(commands: List<String>, scores: Map<String, Int>): List<String> {
        val (tested, untested) = commands.distinct().partition { it in scores }
        val (working, dead) = tested.partition { scores.getValue(it) > 0 }
        return working.sortedByDescending { scores.getValue(it) } + untested + dead
    }

    /** Commands worth retesting now: known zeroes are noise unless the user explicitly asks for a full rerun. */
    fun retestable(commands: List<String>, scores: Map<String, Int>): List<String> =
        order(commands, scores).filter { (scores[it] ?: -1) != 0 }

    /** A strategy that got nothing through `PROBE_SITES` sites is not going to recover on the rest. */
    fun isHopeless(checked: Int, succeeded: Int): Boolean = checked >= PROBE_SITES && succeeded == 0

    /** Best commands to mutate next: highest scoring first, ignoring anything that scored zero. */
    fun seeds(results: Map<String, Int>, limit: Int): List<String> =
        results.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(limit).map { it.key }

    /** Evenly spread sample so every part of an ordered site list is represented. */
    fun sample(sites: List<String>, limit: Int): List<String> =
        if (sites.size <= limit) sites else List(limit) { sites[it * sites.size / limit] }

    /** How many strategies get the full site list after a quick screen. */
    fun promoteCount(total: Int): Int = maxOf(4, total / 8).coerceIn(4, 8).coerceAtMost(total)

    /** Two measurements of the same strategy, rounded half up. */
    fun average(first: Int, second: Int): Int = (first + second + 1) / 2

    /** Open sites kept as a sanity check that a strategy does not break normal traffic. */
    const val CANARY_SITES = 5
    private const val MIN_SITES = 10

    /**
     * Sites worth measuring: skip ones reachable without any bypass and ones known to be dead here,
     * but keep a few open ones so a strategy that breaks normal traffic still shows up.
     */
    fun informativeSites(all: List<String>, open: Set<String>, dead: Set<String>): List<String> {
        val blocked = all.filter { it !in open && it !in dead }
        val canaries = sample(all.filter { it in open && it !in dead }, CANARY_SITES).toSet()
        val picked = all.filter { it in blocked || it in canaries }
        return if (picked.size >= MIN_SITES) picked else all.filter { it !in dead }.ifEmpty { all }
    }

    /** User-visible services first; infrastructure and long-tail domains are still measured in full validation. */
    fun priority(site: String): Int {
        val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
        return when {
            "googlevideo" in host || "youtube" in host || "youtu.be" == host || "ytimg" in host || "ggpht" in host -> 5
            "instagram" in host || "discord" in host -> 4
            "facebook" in host || "fbcdn" in host || "x.com" == host || "twitter" in host || "telegram" in host -> 3
            "rutracker" in host || "rutor" in host || "linkedin" in host -> 2
            else -> 1
        }
    }

    private fun serviceBucket(site: String): Int {
        val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
        return when {
            "googlevideo" in host -> 0
            "youtube" in host || "youtu.be" == host || "ytimg" in host || "ggpht" in host ||
                "googleapis" in host || "googleusercontent" in host -> 1
            "discord" in host -> 2
            "instagram" in host || "cdninstagram" in host -> 3
            "telegram" in host || "telesco.pe" in host || "telegra.ph" in host -> 4
            "x.com" == host || "twitter" in host || "twimg" in host -> 5
            else -> 6
        }
    }

    private fun coreHostRank(site: String): Int {
        val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
        return when {
            "googlevideo" in host && site.contains("generate_204") -> 0
            host == "www.youtube.com" || host == "youtube.com" || host == "youtu.be" -> 0
            host == "discord.com" || host == "discordapp.com" -> 0
            host == "instagram.com" || host == "www.instagram.com" -> 0
            host == "web.telegram.org" || host == "core.telegram.org" -> 0
            host == "x.com" || host == "twitter.com" -> 0
            else -> 1
        }
    }

    /** Small representative screen: fixed service quotas first, then the best remaining sites. */
    fun quickSites(all: List<String>, open: Set<String>, dead: Set<String>, limit: Int = QUICK_SCREEN_SITES): List<String> {
        val usable = informativeSites(all, open, dead)
        val canaries = usable.filter { it in open }.take(3)
        val positions = usable.withIndex().associate { it.value to it.index }
        val blocked = usable.filter { it !in open }
            .sortedWith(compareBy<String> { coreHostRank(it) }.thenBy { positions.getValue(it) })
        val quotas = listOf(0 to 3, 1 to 2, 2 to 2, 3 to 2, 5 to 1, 4 to 1, 6 to 1)
        val picked = mutableListOf<String>()
        for ((bucket, quota) in quotas) {
            picked += blocked.filter { serviceBucket(it) == bucket && it !in picked }.take(quota)
        }
        picked += blocked.filter { it !in picked }
            .sortedWith(compareByDescending<String> { priority(it) }.thenBy { positions.getValue(it) })
            .take((limit - canaries.size - picked.size).coerceAtLeast(0))
        val result = (picked.take((limit - canaries.size).coerceAtLeast(1)) + canaries).distinct()
        return if (result.isNotEmpty()) result else usable.take(limit)
    }

    /** Sites that not a single one of enough measured strategies got through. */
    fun deadSites(results: List<Map<String, Int>>, minStrategies: Int = 5): Set<String> {
        if (results.size < minStrategies) return emptySet()
        return results.flatMap { it.keys }.filter { site ->
            results.all { it.containsKey(site) && (it[site] ?: 0) == 0 }
        }.toSet()
    }
}
