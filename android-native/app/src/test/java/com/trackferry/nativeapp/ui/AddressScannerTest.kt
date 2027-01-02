package com.trackferry.nativeapp.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.trackferry.nativeapp.model.DiscoveredServer
import org.junit.Assert.*
import org.junit.Test

class AddressScannerTest {
    private val server = DiscoveredServer("音乐", "127.0.0.1", 18561, "one")

    @Test fun pairingMatchesOnlyOneCurrentDiscoveryAndNeverUsesAnEmbeddedAddress() {
        val code = "trackferry://pair?server_id=one&token=demo&url=https://other.example"
        assertNull(scannedAddress(code, emptyList()))
        assertNull(scannedAddress(code, listOf(server.copy(serverId = "two"))))
        assertNull(scannedAddress("$code&server_id=two", listOf(server)))
        assertEquals(server.baseUrl, scannedAddress(code, listOf(server)))
    }

    @Test fun onlyServerAddressRemainsAfterScanning() {
        assertEquals("https://demo.example/tf", scannedAddress("https://demo.example/tf/?token=demo#x", emptyList()))
        assertEquals("127.0.0.1:18561", scannedAddress("127.0.0.1:18561", emptyList()))
        for (invalid in listOf("123456", "https://name:demo@demo.example", "file:///local", "not a link", "trackferry://other"))
            assertNull(scannedAddress(invalid, listOf(server)))
    }

    @Test fun cameraFrameDecodesOnlyInsideTheVisibleSquare() {
        val code = "https://demo.example/tf"
        val pixels = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 300, 300)
        val frame = ByteArray(500 * 300) { -1 }
        assertNull(decodeAddressQr(frame, 500, 300))
        for (y in 0 until 300) for (x in 0 until 300) if (pixels[x, y]) frame[y * 500 + x + 100] = 0
        assertEquals(code, decodeAddressQr(frame, 500, 300))
    }
}
