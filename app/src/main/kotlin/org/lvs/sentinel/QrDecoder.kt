package org.lvs.sentinel

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** QR decoding of a camera luminance (Y) plane. Pure JVM code: unit-tested without a device. */
class QrDecoder {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))

    /**
     * [plane] holds rows of [rowStride] bytes; the last row may be shorter than the stride,
     * as in android.media.Image planes.
     */
    fun decode(plane: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        val needed = rowStride * height
        val data = if (plane.size < needed) plane.copyOf(needed) else plane
        val source = PlanarYUVLuminanceSource(data, rowStride, height, 0, 0, width, height, false)
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (e: ReaderException) {
            null
        } finally {
            reader.reset()
        }
    }
}
