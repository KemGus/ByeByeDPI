package io.github.romanvht.byedpi.strategy

import io.github.romanvht.byedpi.utility.ControlledProbeUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlledProbeUtilsTest {
    @Test
    fun controlledProbesArePrependedForPresentServices() {
        val sites = listOf("youtube.com", "discord.com", "x.com", "web.telegram.org", "instagram.com")
        val augmented = ControlledProbeUtils.augmentSites(sites)
        assertEquals(sites.size + 8, augmented.size)
        assertTrue(augmented.first().startsWith("https://www.youtube.com/"))
        assertTrue(augmented.take(8).all { it.contains("#connect=") && it.contains("min=65536") })
    }

    @Test
    fun controlledProbesAreSkippedWhenServiceCorpusIsAbsent() {
        val sites = listOf("example.com", "cloudflare.net")
        assertEquals(sites, ControlledProbeUtils.augmentSites(sites))
    }

    @Test
    fun controlledProbesAreRemovedWhenTheirEndpointCannotBeValidated() {
        val sites = listOf("youtube.com")
        val augmented = ControlledProbeUtils.augmentSites(sites)
        val probeUrl = augmented[0]
        val validationUrl = augmented[1]
        assertEquals(listOf(probeUrl, validationUrl) + sites,
            ControlledProbeUtils.removeInvalid(augmented, setOf(validationUrl)))
        assertEquals(sites, ControlledProbeUtils.removeInvalid(augmented, emptySet()))
    }
}
