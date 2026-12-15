package dev.sillyplayer.sync

import com.google.zxing.*
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer

// fast multi-scale QR decoder for CameraX Y-plane frames
// uses 2x box downsampling to eliminate monitor moire and adaptive contrast stretch for screen glare
class PairingQrDecoder {
    private var pixels = ByteArray(0)
    private var halfRoi = ByteArray(0)
    private var stretchedRoi = ByteArray(0)
    private var halfFull = ByteArray(0)
    private var frameCount = 0
    private val reader = QRCodeReader()
    private val fastHints: Map<DecodeHintType, Any> =
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )
    private val hardHints: Map<DecodeHintType, Any> =
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.ALSO_INVERTED to true,
        )

    private fun tryDecode(bitmap: BinaryBitmap, hints: Map<DecodeHintType, Any>): String? =
        try {
            reader.decode(bitmap, hints).text
        } catch (_: ReaderException) {
            null
        } finally {
            reader.reset()
        }

    // 2x2 box average shrinks decode cost 4x and smooths out LCD/OLED subpixel moire on monitors
    private fun boxDownsample2x(
        src: ByteArray,
        srcWidth: Int,
        roiLeft: Int,
        roiTop: Int,
        roiWidth: Int,
        roiHeight: Int,
        dst: ByteArray,
    ): Pair<Int, Int> {
        val outW = roiWidth / 2
        val outH = roiHeight / 2
        var di = 0
        for (y in 0 until outH) {
            val r0 = (roiTop + y * 2) * srcWidth + roiLeft
            val r1 = r0 + srcWidth
            for (x in 0 until outW) {
                val c = x * 2
                val sum =
                    (src[r0 + c].toInt() and 0xFF) +
                        (src[r0 + c + 1].toInt() and 0xFF) +
                        (src[r1 + c].toInt() and 0xFF) +
                        (src[r1 + c + 1].toInt() and 0xFF)
                dst[di++] = (sum ushr 2).toByte()
            }
        }
        return outW to outH
    }

    // linear luminance stretch recovers low-contrast or glare-washed QRs from bright desktop screens
    private fun contrastStretch(src: ByteArray, count: Int, dst: ByteArray): Boolean {
        var lo = 255
        var hi = 0
        var i = 0
        while (i < count) {
            val v = src[i].toInt() and 0xFF
            if (v < lo) lo = v
            if (v > hi) hi = v
            i += 4
        }
        val span = hi - lo
        // skip stretch when contrast is already wide or image is completely flat
        if (span < 12 || span > 220) return false
        val scale = (255 shl 10) / span
        for (idx in 0 until count) {
            val v = (src[idx].toInt() and 0xFF) - lo
            val mapped = ((v * scale) ushr 10).coerceIn(0, 255)
            dst[idx] = mapped.toByte()
        }
        return true
    }

    fun decode(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        left: Int = 0,
        top: Int = 0,
    ): String? {
        require(width in 1..4096 && height in 1..4096 && left >= 0 && top >= 0)
        require(rowStride > 0 && pixelStride > 0)
        val end =
            buffer.position().toLong() +
                (top.toLong() + height - 1) * rowStride +
                (left.toLong() + width - 1) * pixelStride
        require(end < buffer.limit()) { "Incomplete camera luminance plane" }
        val total = width * height
        if (pixels.size != total) pixels = ByteArray(total)
        val base = buffer.position()
        val source = buffer.duplicate()
        if (pixelStride == 1 && rowStride == width && left == 0 && top == 0) {
            source.position(base)
            source.get(pixels, 0, total)
        } else if (pixelStride == 1) {
            for (y in 0 until height) {
                source.position(base + (top + y) * rowStride + left)
                source.get(pixels, y * width, width)
            }
        } else {
            for (y in 0 until height) {
                val offset = base + (top + y) * rowStride + left * pixelStride
                for (x in 0 until width) pixels[y * width + x] =
                    source.get(offset + x * pixelStride)
            }
        }

        val frame = frameCount++
        val minDim = minOf(width, height)
        val roiSize = (minDim * 80 / 100).coerceIn(1, minDim)
        val roiLeft = (width - roiSize) / 2
        val roiTop = (height - roiSize) / 2
        val hasDistinctRoi = roiSize < width || roiSize < height

        // pass 1: 2x box-downsampled centered ROI eliminates monitor moire and decodes 3-4x faster
        var halfRoiSource: PlanarYUVLuminanceSource? = null
        if (roiSize >= 240) {
            val outW = roiSize / 2
            val outH = roiSize / 2
            val outCount = outW * outH
            if (halfRoi.size != outCount) halfRoi = ByteArray(outCount)
            boxDownsample2x(pixels, width, roiLeft, roiTop, roiSize, roiSize, halfRoi)
            halfRoiSource = PlanarYUVLuminanceSource(halfRoi, outW, outH, 0, 0, outW, outH, false)
            tryDecode(BinaryBitmap(HybridBinarizer(halfRoiSource)), fastHints)?.let { return it }
            tryDecode(BinaryBitmap(GlobalHistogramBinarizer(halfRoiSource)), fastHints)?.let { return it }

            // pass 2: contrast-stretched 2x ROI for bright screen glare or washed-out cameras
            if (stretchedRoi.size != outCount) stretchedRoi = ByteArray(outCount)
            if (contrastStretch(halfRoi, outCount, stretchedRoi)) {
                val stretchSrc =
                    PlanarYUVLuminanceSource(stretchedRoi, outW, outH, 0, 0, outW, outH, false)
                tryDecode(BinaryBitmap(HybridBinarizer(stretchSrc)), fastHints)?.let { return it }
            }
        }

        // pass 3: full-resolution centered ROI for small or distant QR codes
        val roiSource =
            if (hasDistinctRoi)
                PlanarYUVLuminanceSource(pixels, width, height, roiLeft, roiTop, roiSize, roiSize, false)
            else PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
        tryDecode(BinaryBitmap(GlobalHistogramBinarizer(roiSource)), fastHints)?.let { return it }
        tryDecode(BinaryBitmap(HybridBinarizer(roiSource)), fastHints)?.let { return it }

        // pass 4: alternate heavier fallbacks across frames so live preview stays smooth
        when (frame % 3) {
            0 -> {
                // off-center QR across the full frame (downsampled first for speed + anti-moire)
                if (hasDistinctRoi && width >= 320 && height >= 240) {
                    val fw = width / 2
                    val fh = height / 2
                    val fc = fw * fh
                    if (halfFull.size != fc) halfFull = ByteArray(fc)
                    boxDownsample2x(pixels, width, 0, 0, width, height, halfFull)
                    val fullHalfSrc = PlanarYUVLuminanceSource(halfFull, fw, fh, 0, 0, fw, fh, false)
                    tryDecode(BinaryBitmap(HybridBinarizer(fullHalfSrc)), fastHints)?.let { return it }
                    tryDecode(BinaryBitmap(HybridBinarizer(fullHalfSrc)), hardHints)?.let { return it }
                } else if (hasDistinctRoi) {
                    val full = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
                    tryDecode(BinaryBitmap(HybridBinarizer(full)), fastHints)?.let { return it }
                }
            }
            1 -> {
                // deep search on centered ROI plus inverted luminance for light-on-dark screens
                val target = halfRoiSource ?: roiSource
                tryDecode(BinaryBitmap(HybridBinarizer(target)), hardHints)?.let { return it }
                tryDecode(BinaryBitmap(GlobalHistogramBinarizer(target.invert())), fastHints)?.let { return it }
                tryDecode(BinaryBitmap(HybridBinarizer(target.invert())), fastHints)?.let { return it }
            }
            else -> {
                // full-res hard search catches tight high-density QRs at awkward angles
                tryDecode(BinaryBitmap(HybridBinarizer(roiSource)), hardHints)?.let { return it }
                if (hasDistinctRoi) {
                    val full = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
                    tryDecode(BinaryBitmap(GlobalHistogramBinarizer(full)), hardHints)?.let { return it }
                }
            }
        }
        return null
    }
}

// accept only a complete desktop pairing payload, without performing a network operation
fun validPairingQr(text: String): String? =
    runCatching {
            val link = text.trim()
            require(link.length <= 4096)
            val uri = URI(link)
            require(uri.scheme == "sillyplayer" && uri.host == "pair" && uri.fragment == null)
            val fields =
                uri.rawQuery.orEmpty().split('&').map {
                    val parts = it.split('=', limit = 2)
                    require(parts.size == 2)
                    URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts[1], "UTF-8")
                }
            require(fields.map { it.first }.distinct().size == fields.size)
            val query = fields.toMap()
            require(query["v"] == "1")
            val host = query.getValue("host").split(':')
            require(host.size == 2 && host[1].toInt() in 1..65535)
            val ip = host[0].split('.')
            require(
                ip.size == 4 &&
                    ip.all { it.isNotBlank() && it.all(Char::isDigit) && it.toInt() in 0..255 }
            )
            require(query.getValue("fp").matches(Regex("[a-f0-9]{64}")))
            require(query.getValue("token").matches(Regex("[A-Za-z0-9_-]{16,512}")))
            link
        }
        .getOrNull()
