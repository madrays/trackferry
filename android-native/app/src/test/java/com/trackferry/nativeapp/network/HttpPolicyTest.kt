package com.trackferry.nativeapp.network

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class HttpPolicyTest {
    @Test fun arbitraryNasDomainsUseTheCleartextBasePolicy() {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val app = xml.parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("application").item(0) as Element
        val name = app.getAttribute("android:networkSecurityConfig").removePrefix("@xml/")
        val policy = xml.parse(File("src/main/res/xml/$name.xml"))
        val base = policy.getElementsByTagName("base-config").item(0) as Element
        assertEquals("true", base.getAttribute("cleartextTrafficPermitted"))
        assertEquals(0, policy.getElementsByTagName("domain-config").length)
        val anchors = policy.getElementsByTagName("certificates")
        assertEquals(1, anchors.length)
        assertEquals("system", (anchors.item(0) as Element).getAttribute("src"))
    }
}
