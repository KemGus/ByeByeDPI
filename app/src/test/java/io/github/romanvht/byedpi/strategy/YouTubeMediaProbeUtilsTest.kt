package io.github.romanvht.byedpi.strategy

import io.github.romanvht.byedpi.utility.YouTubeMediaProbeUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeMediaProbeUtilsTest {
    @Test
    fun extractsEscapedProbeUrl() {
        val html = "{\"streamingData\":{\"probeUrl\":\"https:\\/\\/rr1---sn-test.googlevideo.com\\/videoplayback?expire=1\\u0026id=abc\"}}"
        assertEquals(
            "https://rr1---sn-test.googlevideo.com/videoplayback?expire=1&id=abc",
            YouTubeMediaProbeUtils.extractStreamingUrl(html),
        )
    }

    @Test
    fun ignoresUnrelatedUrls() {
        assertNull(YouTubeMediaProbeUtils.extractStreamingUrl("{\"probeUrl\":\"https:\\/\\/example.com\\/videoplayback?x=1\"}"))
        assertNull(YouTubeMediaProbeUtils.extractStreamingUrl("no streaming data"))
    }
}
