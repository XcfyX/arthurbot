package dev.mibot.runtime.config

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * 本地二维码：只用 `com.google.zxing:core`（纯 JVM 的编码实现，不带 android-artifact 的相机器件），
 * 生成一张 [Bitmap] 交给 Compose 的 `Image` 画出来，不依赖任何相机权限或扫描 Activity。
 */
object QrBitmap {
    /** 深色格、浅色底，边距 1 个模块；[sizePx] 是最终位图的边长。 */
    fun encode(text: String, sizePx: Int = 512): Bitmap? {
        if (text.isBlank() || sizePx !in 64..2048) return null
        return runCatching {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                for (x in 0 until sizePx) {
                    pixels[y * sizePx + x] = if (matrix.get(x, y)) 0xFF111318.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        }.getOrNull()
    }
}
