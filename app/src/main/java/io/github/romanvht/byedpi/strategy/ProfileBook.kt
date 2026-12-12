package io.github.romanvht.byedpi.strategy

private val commandQuality = compareByDescending<Map.Entry<String, ProfileEntry>> { it.value.score }
    .thenBy { if (it.value.latencyMs > 0) it.value.latencyMs else Long.MAX_VALUE }
    .thenBy { it.key.length }
    .thenBy { it.key }

/**
 * What was measured for one command on one network. Score is the success percentage of the latest
 * run; `full` says it was measured on the whole site list rather than a quick-screen sample.
 */
data class ProfileEntry(
    var score: Int = 0,
    var testedAt: Long = 0,
    var full: Boolean = false,
    var measurementVersion: Int = 0,
    var corpusHash: String = "",
    var latencyMs: Long = 0,
)

data class NetworkProfile(
    var label: String = "",
    val entries: MutableMap<String, ProfileEntry> = mutableMapOf(),
    /** Sites no strategy got through, with the time they were last seen dead. */
    val deadSites: MutableMap<String, Long> = mutableMapOf(),
    var deadSitesVersion: Int = 0,
) {
    fun best(corpusHash: String? = null): Map.Entry<String, ProfileEntry>? {
        val current = entries.filterValues {
            it.measurementVersion == ProfileBook.MEASUREMENT_VERSION && it.score > 0
        }
        fun pick(candidates: Map<String, ProfileEntry>): Map.Entry<String, ProfileEntry>? =
            candidates.entries.minWithOrNull(commandQuality)
        fun pickFull(candidates: Map<String, ProfileEntry>): Map.Entry<String, ProfileEntry>? =
            candidates.filterValues { it.full }.entries.minWithOrNull(commandQuality)
        if (corpusHash == null) return pickFull(current) ?: pick(current)

        val exact = current.filterValues { it.corpusHash == corpusHash }
        val legacy = current.filterValues { it.corpusHash.isEmpty() }
        return pickFull(exact) ?: pickFull(legacy) ?: pick(exact) ?: pick(legacy)
    }
}

/** Per-network test history: which commands worked where. Pure data, persistence lives elsewhere. */
class ProfileBook(val profiles: MutableMap<String, NetworkProfile> = mutableMapOf()) {

    fun record(networkKey: String, label: String, command: String, score: Int, now: Long, full: Boolean = true, corpusHash: String = "", latencyMs: Long = 0) {
        val profile = profiles.getOrPut(networkKey) { NetworkProfile(label) }
        profile.label = label
        // A quick screen is a rough guess and must not bury an earlier full measurement.
        if (!full && profile.entries[command]?.let {
            it.full && it.measurementVersion == MEASUREMENT_VERSION && it.corpusHash == corpusHash
        } == true) return
        profile.entries[command] = ProfileEntry(score, now, full, MEASUREMENT_VERSION, corpusHash, latencyMs)
        if (profile.entries.size > MAX_ENTRIES) {
            profile.entries.entries.sortedWith(compareBy({ it.value.score }, { it.value.testedAt }))
                .take(profile.entries.size - MAX_ENTRIES)
                .forEach { profile.entries.remove(it.key) }
        }
    }

    fun scores(networkKey: String, corpusHash: String? = null): Map<String, Int> =
        profiles[networkKey]?.entries?.filterValues {
            it.measurementVersion == MEASUREMENT_VERSION &&
                (corpusHash == null || it.corpusHash == corpusHash || it.corpusHash.isEmpty())
        }?.mapValues { it.value.score } ?: emptyMap()

    fun best(networkKey: String, corpusHash: String? = null): String? = profiles[networkKey]?.best(corpusHash)?.key

    /** Commands recently fully measured here and produced nothing. */
    fun fullZeroes(networkKey: String, corpusHash: String? = null, now: Long = System.currentTimeMillis()): Set<String> =
        profiles[networkKey]?.entries
            ?.filter {
                it.value.measurementVersion == MEASUREMENT_VERSION &&
                    it.value.full &&
                    it.value.score == 0 &&
                    now - it.value.testedAt < FULL_ZERO_TTL_MS &&
                    (corpusHash == null || it.value.corpusHash == corpusHash)
            }?.keys ?: emptySet()

    /** Commands that worked in a full measurement here, best first. */
    fun fullWinners(networkKey: String, corpusHash: String? = null): List<String> {
        val entries = profiles[networkKey]?.entries.orEmpty().filter {
            it.value.measurementVersion == MEASUREMENT_VERSION && it.value.full && it.value.score > 0
        }
        fun winners(candidates: Map<String, ProfileEntry>) =
            candidates.entries.sortedWith(commandQuality).map { it.key }
        if (corpusHash == null) return winners(entries)

        val exact = entries.filterValues { it.corpusHash == corpusHash }
        if (exact.isNotEmpty()) return winners(exact)
        return winners(entries.filterValues { it.corpusHash.isEmpty() })
    }

    fun markDead(networkKey: String, label: String, sites: Collection<String>, now: Long) {
        val profile = profiles.getOrPut(networkKey) { NetworkProfile(label) }
        if (profile.deadSitesVersion != MEASUREMENT_VERSION) profile.deadSites.clear()
        profile.deadSitesVersion = MEASUREMENT_VERSION
        sites.forEach { profile.deadSites[it] = now }
    }

    /**
     * Before Wi-Fi names were available all Wi-Fi measurements were stored under `wifi`.
     * If there is only one named Wi-Fi profile, carry forward entries it does not already have.
     */
    fun mergeGenericWifiIntoSingleSsid(): Boolean {
        val generic = profiles["wifi"] ?: return false
        val namedKeys = profiles.keys.filter { it.startsWith("wifi:") }
        if (namedKeys.size != 1) return false

        val named = profiles.getValue(namedKeys.single())
        var changed = false
        generic.entries.forEach { (command, entry) ->
            val existing = named.entries[command]
            if (entry.measurementVersion == MEASUREMENT_VERSION &&
                (existing == null || (!existing.full && entry.full))
            ) {
                named.entries[command] = entry.copy()
                changed = true
            }
        }
        if (generic.deadSitesVersion == MEASUREMENT_VERSION) {
            if (named.deadSitesVersion != MEASUREMENT_VERSION) {
                named.deadSites.clear()
                named.deadSitesVersion = MEASUREMENT_VERSION
                changed = true
            }
            generic.deadSites.forEach { (site, time) ->
                if (!named.deadSites.containsKey(site)) {
                    named.deadSites[site] = time
                    changed = true
                }
            }
        }
        return changed
    }

    /** Dead sites seen recently enough to trust; older entries may be a passing outage. */
    fun deadSites(networkKey: String, now: Long): Set<String> =
        profiles[networkKey]?.takeIf { it.deadSitesVersion == MEASUREMENT_VERSION }
            ?.deadSites?.filter { now - it.value < DEAD_TTL_MS }?.keys ?: emptySet()

    companion object {
        const val MAX_ENTRIES = 200
        const val DEAD_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val FULL_ZERO_TTL_MS = 6L * 60 * 60 * 1000
        const val MEASUREMENT_VERSION = 3
    }
}
