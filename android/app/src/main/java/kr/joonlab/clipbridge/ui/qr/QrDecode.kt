package kr.joonlab.clipbridge.ui.qr

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * 카메라 프레임의 Y(밝기) 평면에서 QR 을 읽는다. ZXing 만 쓰고 네트워크를 쓰지 않는다.
 * 그대로 한 번, 반전해서 한 번(어두운 바탕에 밝은 코드 — 다크 모드 터미널) 시도한다.
 * 구조는 Unison(MIT) 의 QrDecode 를 참고했다. NOTICE 참고.
 */
object QrDecode {
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    fun decode(luma: ByteArray, width: Int, height: Int, rowStride: Int): String? {
        val source = PlanarYUVLuminanceSource(luma, rowStride, height, 0, 0, width, height, false)
        return read(source) ?: read(source.invert())
    }

    private fun read(source: LuminanceSource): String? = try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    } catch (_: ReaderException) {
        null
    }
}
