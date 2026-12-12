package io.github.romanvht.byedpi.strategy

import io.github.romanvht.byedpi.data.SiteResult
import io.github.romanvht.byedpi.data.StrategyResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TestResultTest {
    @Test
    fun canaryFailuresDiscountBlockedSiteScore() {
        val result = StrategyResult(command = "cmd", successCount = 10, totalRequests = 12)
        result.siteResults.addAll(
            List(10) { SiteResult("blocked$it", 1, 1) } +
                SiteResult("open1", 1, 1, canary = true) +
                SiteResult("open2", 0, 1, canary = true)
        )
        assertEquals(50, result.measuredPercentage)
    }

    @Test
    fun healthyCanariesDoNotChangeBlockedSiteScore() {
        val result = StrategyResult(command = "cmd", successCount = 7, totalRequests = 9)
        result.siteResults.addAll(
            List(7) { SiteResult("blocked$it", 1, 1) } +
                List(2) { SiteResult("blocked-extra$it", 0, 1) } +
                List(2) { SiteResult("open$it", 1, 1, canary = true) }
        )
        assertEquals(77, result.measuredPercentage)
    }

    @Test
    fun twoCanaryFailuresDisqualifyStrategy() {
        val result = StrategyResult(command = "cmd", successCount = 10, totalRequests = 12)
        result.siteResults.addAll(
            List(10) { SiteResult("blocked$it", 1, 1) } +
                List(2) { SiteResult("open$it", 0, 1, canary = true) }
        )
        assertEquals(0, result.measuredPercentage)
    }

    @Test
    fun mediaAndCoreServicesOutweighLongTailSites() {
        fun result(mediaOk: Boolean, otherOk: Boolean): Int {
            val value = StrategyResult(command = "cmd")
            value.siteResults.add(SiteResult("rr1---sn-test.googlevideo.com/generate_204", if (mediaOk) 1 else 0, 1))
            value.siteResults.add(SiteResult("discord.com", 1, 1))
            value.siteResults.add(SiteResult("instagram.com", 1, 1))
            value.siteResults.add(SiteResult("example-long-tail.test", if (otherOk) 1 else 0, 1))
            return value.measuredPercentage
        }
        val mediaOnly = result(mediaOk = true, otherOk = false)
        val longTailOnly = result(mediaOk = false, otherOk = true)
        assertTrue(mediaOnly > longTailOnly)
    }
}
