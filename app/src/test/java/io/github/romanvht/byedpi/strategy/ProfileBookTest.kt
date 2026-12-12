package io.github.romanvht.byedpi.strategy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBookTest {
    @Test
    fun keepsNetworksSeparate() {
        val book = ProfileBook()
        book.record("wifi:home", "home", "-s1", 80, 1)
        book.record("cell:25001", "mobile", "-d1", 60, 2)
        assertEquals("-s1", book.best("wifi:home"))
        assertEquals("-d1", book.best("cell:25001"))
        assertNull(book.best("wifi:work"))
    }

    @Test
    fun latestResultReplacesOlderOne() {
        val book = ProfileBook()
        book.record("n", "n", "-s1", 80, 1)
        book.record("n", "n", "-s1", 0, 2)
        assertNull(book.best("n"))
        assertEquals(mapOf("-s1" to 0), book.scores("n"))
    }

    @Test
    fun trimsLowestScoresWhenFull() {
        val book = ProfileBook()
        repeat(ProfileBook.MAX_ENTRIES + 10) { book.record("n", "n", "-s$it", it % 100, it.toLong()) }
        assertEquals(ProfileBook.MAX_ENTRIES, book.scores("n").size)
        assertEquals(99, book.profiles.getValue("n").best()!!.value.score)
    }

    @Test
    fun quickScreenDoesNotOverwriteFullMeasurement() {
        val book = ProfileBook()
        book.record("n", "n", "-s1", 51, 1, full = true)
        book.record("n", "n", "-s1", 33, 2, full = false)
        assertEquals(mapOf("-s1" to 51), book.scores("n"))
        assertEquals(listOf("-s1"), book.fullWinners("n"))
    }

    @Test
    fun screenOnlyResultsAreNotFullWinners() {
        val book = ProfileBook()
        book.record("n", "n", "-s1", 46, 1, full = false)
        assertEquals(emptyList<String>(), book.fullWinners("n"))
    }

    @Test
    fun fullMeasurementOutranksHigherQuickScreen() {
        val book = ProfileBook()
        book.record("n", "n", "-quick", 92, 1, full = false)
        book.record("n", "n", "-full", 21, 2, full = true)
        assertEquals("-full", book.best("n"))
    }

    @Test
    fun scoresDoNotCrossTargetCorpusChanges() {
        val book = ProfileBook()
        book.record("n", "n", "-narrow", 83, 1, full = true, corpusHash = "narrow")
        book.record("n", "n", "-broad", 21, 2, full = true, corpusHash = "broad")
        assertEquals("-narrow", book.best("n", "narrow"))
        assertEquals("-broad", book.best("n", "broad"))
        assertNull(book.best("n", "other"))
    }

    @Test
    fun equalScoresPreferSimplerCommand() {
        val book = ProfileBook()
        book.record("n", "n", "-d1 -s1+s -d2+s -s3+s -a1", 83, 1)
        book.record("n", "n", "-o1 -r-5+se -a1", 83, 2)
        assertEquals("-o1 -r-5+se -a1", book.best("n"))
    }

    @Test
    fun equalScoresPreferLowerLatencyBeforeCommandLength() {
        val book = ProfileBook()
        book.record("n", "n", "-slow", 83, 1, latencyMs = 900)
        book.record("n", "n", "-fast", 83, 2, latencyMs = 300)
        assertEquals("-fast", book.best("n"))
    }

    @Test
    fun currentCorpusFullWinnerBeatsLegacyWinner() {
        val book = ProfileBook()
        book.record("n", "n", "-legacy", 83, 1, full = true)
        book.record("n", "n", "-current", 21, 2, full = true, corpusHash = "current")
        assertEquals("-current", book.best("n", "current"))
        assertEquals("-legacy", book.best("n", "different"))
    }

    @Test
    fun genericWifiMeasurementsFillSingleNamedProfile() {
        val generic = NetworkProfile("Wi-Fi")
        generic.entries["-full"] = ProfileEntry(83, 1, full = true, measurementVersion = ProfileBook.MEASUREMENT_VERSION)
        generic.entries["-upgrade"] = ProfileEntry(70, 1, full = true, measurementVersion = ProfileBook.MEASUREMENT_VERSION)
        val named = NetworkProfile("home")
        named.entries["-upgrade"] = ProfileEntry(78, 2, full = false, measurementVersion = ProfileBook.MEASUREMENT_VERSION)
        val book = ProfileBook(mutableMapOf("wifi" to generic, "wifi:home" to named))

        assertTrue(book.mergeGenericWifiIntoSingleSsid())
        assertEquals(83, book.profiles.getValue("wifi:home").entries.getValue("-full").score)
        assertTrue(book.profiles.getValue("wifi:home").entries.getValue("-upgrade").full)
    }

    @Test
    fun deadSitesExpire() {
        val book = ProfileBook()
        book.markDead("n", "n", listOf("a.com"), now = 0)
        assertEquals(setOf("a.com"), book.deadSites("n", now = 1000))
        assertEquals(emptySet<String>(), book.deadSites("n", now = ProfileBook.DEAD_TTL_MS + 1))
    }

    @Test
    fun legacyMeasurementsAreIgnoredAfterProbeSemanticsChange() {
        val book = ProfileBook()
        book.record("n", "n", "-s1", 80, 1)
        val legacy = book.profiles.getValue("n").entries.getValue("-s1")
        legacy.measurementVersion = ProfileBook.MEASUREMENT_VERSION - 1
        assertEquals(emptyMap<String, Int>(), book.scores("n"))
        assertNull(book.best("n"))
    }

    @Test
    fun fullZeroesExpireAndAreTestedAgain() {
        val book = ProfileBook()
        book.record("n", "n", "-zero", 0, 1, full = true)
        assertEquals(setOf("-zero"), book.fullZeroes("n", now = 2))
        assertEquals(emptySet<String>(), book.fullZeroes("n", now = 1 + ProfileBook.FULL_ZERO_TTL_MS + 1))
    }
}
