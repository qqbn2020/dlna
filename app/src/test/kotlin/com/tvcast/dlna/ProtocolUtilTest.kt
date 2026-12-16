package com.tvcast.dlna

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 协议辅助逻辑回归：图片识别与 SOAP 分发的前置校验。 */
class ProtocolUtilTest {

    @Test
    fun isImageUri_ignoresQueryString() {
        assertTrue(UpnpHttpServer.isImageUri("http://192.168.1.2/a.jpg?token=abc"))
        assertTrue(UpnpHttpServer.isImageUri("HTTPS://HOST/PIC.WEBP"))
        assertTrue(UpnpHttpServer.isImageUri("http://host/p.heic"))
        assertFalse(UpnpHttpServer.isImageUri("http://host/video.mp4"))
        assertFalse(UpnpHttpServer.isImageUri("http://host/stream.m3u8?x=1"))
    }

    @Test
    fun soapHandle_missingAction_returnsInvalidActionFault() {
        val r = SoapActionHandler.handle(null, "")
        assertFalse(r.ok)
        assertTrue(r.xml.contains("<errorCode>401</errorCode>"))
    }

    @Test
    fun soapHandle_unknownAction_returnsInvalidActionFault() {
        val r = SoapActionHandler.handle(
            "\"urn:schemas-upnp-org:service:AVTransport:1#NotAnAction\"", ""
        )
        assertFalse(r.ok)
        assertTrue(r.xml.contains("<errorCode>401</errorCode>"))
    }
}
