package io.github.romanvht.byedpi.strategy

import io.github.romanvht.byedpi.utility.GoogleVideoUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleVideoUtilsTest {
    @Test
    fun translatesReportMappingCluster() {
        assertEquals("rr1---sn-h0jelne7.googlevideo.com", GoogleVideoUtils.clusterToHost("muc12s10"))
    }

    @Test
    fun parsesRedirectorResponse() {
        assertEquals("rr1---sn-h0jelne7.googlevideo.com", GoogleVideoUtils.parseReportMapping("1.2.3.4 => muc12s10\n"))
    }

    @Test
    fun rejectsMalformedCluster() {
        assertNull(GoogleVideoUtils.clusterToHost("not valid!"))
        assertNull(GoogleVideoUtils.parseReportMapping("no mapping here"))
    }
}
