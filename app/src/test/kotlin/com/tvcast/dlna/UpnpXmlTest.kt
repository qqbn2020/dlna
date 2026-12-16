package com.tvcast.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** UPnP XML 工具的纯逻辑回归测试（不依赖 Android 运行时）。 */
class UpnpXmlTest {

    @Test
    fun formatTime_producesHMMSS() {
        assertEquals("0:00:00", UpnpXml.formatTime(0))
        assertEquals("0:01:05", UpnpXml.formatTime(65_000))
        assertEquals("1:02:03", UpnpXml.formatTime(3_723_000))
        assertEquals("0:00:00", UpnpXml.formatTime(-1))
    }

    @Test
    fun parseTime_acceptsColonAndSecondsFormats() {
        assertEquals(65_000L, UpnpXml.parseTime("0:01:05"))
        assertEquals(3_723_000L, UpnpXml.parseTime("1:02:03"))
        assertEquals(1_500L, UpnpXml.parseTime("1.5"))
        assertEquals(-1L, UpnpXml.parseTime("NOT_IMPLEMENTED"))
        assertEquals(-1L, UpnpXml.parseTime("garbage"))
    }

    @Test
    fun escapeAndUnescape_roundTrip() {
        val raw = "<title> A & B \"quoted\" 'single' </title>"
        val escaped = UpnpXml.escape(raw)
        assertTrue(escaped.contains("&lt;"))
        assertEquals(raw, UpnpXml.unescape(escaped))
        assertEquals("", UpnpXml.escape(null))
    }

    @Test
    fun extractTitle_handlesEscapedDidl() {
        val didl = "&lt;didl&gt;&lt;dc:title&gt;测试影片&lt;/dc:title&gt;&lt;/didl&gt;"
        assertEquals("测试影片", UpnpXml.extractTitle(didl))
        assertEquals("", UpnpXml.extractTitle(null))
    }

    @Test
    fun soapFault_containsErrorCode() {
        val xml = UpnpXml.soapFault(701, "Transition not available")
        assertTrue(xml.contains("<errorCode>701</errorCode>"))
        assertTrue(xml.contains("Transition not available"))
    }
}
