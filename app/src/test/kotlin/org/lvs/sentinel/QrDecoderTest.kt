package org.lvs.sentinel

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrDecoderTest {
    private val text = "LVS1:0002:348GY3N9BVKDML66VJHUXWST9Z"

    /** A 1280x720 luminance plane with row padding and a short last row, like a camera Image. */
    private fun plane(withQr: Boolean, width: Int = 1280, height: Int = 720, stride: Int = 1344): ByteArray {
        val data = ByteArray(stride * (height - 1) + width) { 0x70 }
        if (withQr) {
            val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val scale = 10
            val x0 = (width - m.width * scale) / 2
            val y0 = (height - m.height * scale) / 2
            for (y in 0 until m.height * scale) for (x in 0 until m.width * scale) {
                data[(y0 + y) * stride + x0 + x] = if (m[x / scale, y / scale]) 0x10 else 0xE0.toByte()
            }
        }
        return data
    }

    @Test fun decodesPaddedPlane() = assertEquals(text, QrDecoder().decode(plane(true), 1344, 1280, 720))

    @Test fun emptyFrameGivesNull() = assertNull(QrDecoder().decode(plane(false), 1344, 1280, 720))

    @Test fun parsesCodes() {
        assertEquals("0002" to "348GY3N9BVKDML66VJHUXWST9Z", Sentinel.parseCode(text.lowercase()))
        assertNull(Sentinel.parseCode("LVS1:2:348GY3N9BVKDML66VJHUXWST9Z"))
        assertNull(Sentinel.parseCode("https://example.com"))
        assertEquals(text, Sentinel.typedCode("0002", "348g y3n9-bvkd ml66 vjhu xwst 9z"))
    }
}
