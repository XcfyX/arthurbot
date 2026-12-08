package dev.mibot.runtime.personality

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.media.FaceDetector
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.sqrt

/**
 * 舍友/主人本地视觉参考照仓库 + 人脸裁剪 + 轻量本地特征预筛：
 * - 使用 Android 原生 [FaceDetector] 自动定位并裁剪人脸区域（检测不到时平滑回退全图）；
 * - 压缩为最长边 <= 256px、JPEG Q72 轻量缩略图（~12-18KB/张），仅存米 9 本机；
 * - 提取 24 维轻量颜色/亮度网格签名用于实时预筛：联网时仅把最像的 Top-2 参考照送 VLM 复核（省一半以上视觉 Token），断网时亦可做基础本地匹配。
 */
class RoommatePhotoStore(context: Context) {
    private val dir = File(File(context.filesDir, "personality"), "people_photos").apply { mkdirs() }
    private val sigFile = File(dir, "signatures.json")
    private val lock = Any()
    private val signatures = LinkedHashMap<String, FloatArray>()

    init {
        loadSignatures()
    }

    fun saveFromBase64(name: String, rawJpegBase64: String): Boolean {
        val cleanName = sanitizeName(name)
        if (cleanName.isBlank() || rawJpegBase64.isBlank()) return false
        val bytes = runCatching { Base64.decode(rawJpegBase64, Base64.DEFAULT) }.getOrNull() ?: return false
        val processed = cropFaceAndDownscale(bytes)
        val compressed = processed?.first ?: bytes
        val sig = processed?.second
        synchronized(lock) {
            dir.mkdirs()
            val files = dir.listFiles { f -> f.isFile && f.extension.equals("jpg", ignoreCase = true) }
                ?.sortedBy { it.lastModified() }
                .orEmpty()
            if (files.size >= MAX_PHOTOS && files.none { it.nameWithoutExtension == cleanName }) {
                val oldest = files.first()
                signatures.remove(oldest.nameWithoutExtension)
                runCatching { oldest.delete() }
            }
            val target = File(dir, "$cleanName.jpg")
            val ok = runCatching {
                target.writeBytes(compressed)
                true
            }.getOrDefault(false)
            if (ok && sig != null) {
                signatures[cleanName] = sig
                saveSignaturesLocked()
            }
            return ok
        }
    }

    fun remove(name: String): Boolean = synchronized(lock) {
        val cleanName = sanitizeName(name)
        if (cleanName.isBlank()) return@synchronized false
        signatures.remove(cleanName)
        saveSignaturesLocked()
        File(dir, "$cleanName.jpg").delete()
    }

    fun enrolledNames(): List<String> = synchronized(lock) {
        dir.listFiles { f -> f.isFile && f.extension.equals("jpg", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { it.nameWithoutExtension }
            .orEmpty()
    }

    /**
     * 读取最多 [limit] 张参考照（name -> Base64 JPEG）。
     * 若提供了实时镜头画面 [liveJpegBase64]，先在端侧用轻量特征向量预筛出最像的 Top-K 人选，节省 VLM 视觉 Token。
     */
    fun loadTopMatchesBase64(liveJpegBase64: String? = null, limit: Int = 2): Map<String, String> = synchronized(lock) {
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("jpg", ignoreCase = true) }.orEmpty()
        if (files.isEmpty()) return@synchronized emptyMap()

        val orderedNames: List<String> = if (!liveJpegBase64.isNullOrBlank() && signatures.isNotEmpty()) {
            val liveSig = runCatching {
                val raw = Base64.decode(liveJpegBase64, Base64.DEFAULT)
                cropFaceAndDownscale(raw)?.second
            }.getOrNull()
            if (liveSig != null) {
                files.map { f ->
                    val n = f.nameWithoutExtension
                    val score = signatures[n]?.let { cosine(it, liveSig) } ?: 0f
                    n to score
                }.sortedByDescending { it.second }.map { it.first }
            } else {
                files.sortedByDescending { it.lastModified() }.map { it.nameWithoutExtension }
            }
        } else {
            files.sortedByDescending { it.lastModified() }.map { it.nameWithoutExtension }
        }

        val out = LinkedHashMap<String, String>()
        for (name in orderedNames.take(limit.coerceIn(1, MAX_PHOTOS))) {
            val f = File(dir, "$name.jpg")
            if (!f.isFile) continue
            val b64 = runCatching { Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) }.getOrNull()
            if (!b64.isNullOrBlank()) out[name] = b64
        }
        out
    }

    fun loadAllBase64(limit: Int = 4): Map<String, String> = loadTopMatchesBase64(null, limit)

    /** 断网兜底：本地快速比对实时画面与参考照签名，高置信度（>= 0.90）时直接返回最匹配舍友名。 */
    fun bestLocalMatch(liveJpegBase64: String): String? = synchronized(lock) {
        if (signatures.isEmpty() || liveJpegBase64.isBlank()) return@synchronized null
        val liveSig = runCatching {
            val raw = Base64.decode(liveJpegBase64, Base64.DEFAULT)
            cropFaceAndDownscale(raw)?.second
        }.getOrNull() ?: return@synchronized null
        var bestName: String? = null
        var bestSim = 0f
        for ((name, sig) in signatures) {
            val sim = cosine(sig, liveSig)
            if (sim > bestSim) {
                bestSim = sim
                bestName = name
            }
        }
        if (bestSim >= LOCAL_MATCH_THRESHOLD) bestName else null
    }

    private fun cropFaceAndDownscale(raw: ByteArray): Pair<ByteArray, FloatArray>? = runCatching {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val orig = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
        val cropped = tryCropPrimaryFace(orig)
        val maxSide = maxOf(cropped.width, cropped.height)
        val scaled = if (maxSide > MAX_EDGE_PX) {
            val ratio = MAX_EDGE_PX.toFloat() / maxSide.toFloat()
            val w = (cropped.width * ratio).toInt().coerceAtLeast(32)
            val h = (cropped.height * ratio).toInt().coerceAtLeast(32)
            Bitmap.createScaledBitmap(cropped, w, h, true).also {
                if (it !== cropped) cropped.recycle()
            }
        } else {
            cropped
        }
        if (cropped !== orig && !orig.isRecycled) orig.recycle()
        val sig = extractSignature(scaled)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
        scaled.recycle()
        baos.toByteArray() to sig
    }.getOrNull()

    private fun tryCropPrimaryFace(bmp: Bitmap): Bitmap {
        // FaceDetector 要求宽度为偶数且为 RGB_565
        val evenW = bmp.width and 1.inv()
        if (evenW < 64 || bmp.height < 64) return bmp
        val work = if (evenW != bmp.width || bmp.config != Bitmap.Config.RGB_565) {
            Bitmap.createBitmap(bmp, 0, 0, evenW, bmp.height).copy(Bitmap.Config.RGB_565, false)
        } else bmp
        return try {
            val faces = arrayOfNulls<FaceDetector.Face>(1)
            val found = FaceDetector(work.width, work.height, 1).findFaces(work, faces)
            val face = if (found > 0) faces[0] else null
            if (face != null && face.confidence() >= 0.35f) {
                val mid = PointF()
                face.getMidPoint(mid)
                val halfBox = (face.eyesDistance() * 2.1f).coerceAtLeast(48f)
                val left = (mid.x - halfBox).toInt().coerceIn(0, work.width - 32)
                val top = (mid.y - halfBox * 1.1f).toInt().coerceIn(0, work.height - 32)
                val right = (mid.x + halfBox).toInt().coerceIn(left + 32, work.width)
                val bottom = (mid.y + halfBox * 1.3f).toInt().coerceIn(top + 32, work.height)
                Bitmap.createBitmap(work, left, top, right - left, bottom - top)
            } else {
                bmp
            }
        } catch (_: Throwable) {
            bmp
        } finally {
            if (work !== bmp) work.recycle()
        }
    }

    /** 提取 2×4 网格平均 RGB（共 24 维）归一化特征向量，零依赖、耗时 < 1ms。 */
    private fun extractSignature(bmp: Bitmap): FloatArray {
        val out = FloatArray(24)
        val cols = 2
        val rows = 4
        val cellW = (bmp.width / cols).coerceAtLeast(1)
        val cellH = (bmp.height / rows).coerceAtLeast(1)
        var idx = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                var cnt = 0
                val y0 = r * cellH
                val x0 = c * cellW
                val stepY = (cellH / 8).coerceAtLeast(1)
                val stepX = (cellW / 8).coerceAtLeast(1)
                var y = y0
                while (y < (y0 + cellH).coerceAtMost(bmp.height)) {
                    var x = x0
                    while (x < (x0 + cellW).coerceAtMost(bmp.width)) {
                        val px = bmp.getPixel(x, y)
                        sumR += (px shr 16) and 0xFF
                        sumG += (px shr 8) and 0xFF
                        sumB += px and 0xFF
                        cnt++
                        x += stepX
                    }
                    y += stepY
                }
                val div = (cnt * 255.0).coerceAtLeast(1.0)
                out[idx++] = (sumR / div).toFloat()
                out[idx++] = (sumG / div).toFloat()
                out[idx++] = (sumB / div).toFloat()
            }
        }
        var norm = 0.0
        for (v in out) norm += v * v
        val d = sqrt(norm).toFloat()
        if (d > 1e-6f) {
            for (i in out.indices) out[i] /= d
        }
        return out
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    private fun saveSignaturesLocked() {
        runCatching {
            val root = JSONObject()
            for ((name, sig) in signatures) {
                val arr = JSONArray()
                for (v in sig) arr.put(v.toDouble())
                root.put(name, arr)
            }
            sigFile.writeText(root.toString())
        }
    }

    private fun loadSignatures() {
        runCatching {
            if (!sigFile.isFile) return
            val root = JSONObject(sigFile.readText())
            for (name in root.keys()) {
                val arr = root.optJSONArray(name) ?: continue
                val vec = FloatArray(arr.length()) { i -> arr.optDouble(i, 0.0).toFloat() }
                if (vec.size == 24) signatures[name] = vec
            }
        }
    }

    private fun sanitizeName(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(20)

    companion object {
        private const val MAX_PHOTOS = 6
        private const val MAX_EDGE_PX = 256
        private const val LOCAL_MATCH_THRESHOLD = 0.92f
    }
}
