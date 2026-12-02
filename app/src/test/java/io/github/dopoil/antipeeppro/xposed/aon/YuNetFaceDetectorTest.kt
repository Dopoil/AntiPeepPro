package io.github.dopoil.antipeeppro.xposed.aon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.max

class YuNetFaceDetectorTest {

    @Test
    fun halfToFloat_decodesStandardSubnormalAndSpecialValues() {
        // +0.0 and -0.0
        assertEquals(0.0f, YuNetModel.halfToFloat(0x0000), 0.0f)
        assertEquals(-0.0f, YuNetModel.halfToFloat(0x8000), 0.0f)
        assertTrue(java.lang.Float.floatToRawIntBits(YuNetModel.halfToFloat(0x8000)) == Int.MIN_VALUE)

        // +1.0 (0x3C00), -1.0 (0xBC00), +65504.0 (0x7BFF)
        assertEquals(1.0f, YuNetModel.halfToFloat(0x3C00), 0.0f)
        assertEquals(-1.0f, YuNetModel.halfToFloat(0xBC00), 0.0f)
        assertEquals(65504.0f, YuNetModel.halfToFloat(0x7BFF), 0.0f)

        // Smallest positive normal: 2^-14 (0x0400)
        assertEquals(6.1035156e-5f, YuNetModel.halfToFloat(0x0400), 1e-12f)

        // Smallest positive subnormal: 2^-24 (0x0001)
        assertEquals(5.9604645e-8f, YuNetModel.halfToFloat(0x0001), 1e-14f)

        // Largest subnormal: 1023 * 2^-24 (0x03FF)
        assertEquals(1023f * 5.9604645e-8f, YuNetModel.halfToFloat(0x03FF), 1e-13f)

        // +Inf (0x7C00), -Inf (0xFC00), NaN (0x7E00)
        assertEquals(Float.POSITIVE_INFINITY, YuNetModel.halfToFloat(0x7C00), 0.0f)
        assertEquals(Float.NEGATIVE_INFINITY, YuNetModel.halfToFloat(0xFC00), 0.0f)
        assertTrue(YuNetModel.halfToFloat(0x7E00).isNaN())
    }

    @Test
    fun loadModelFromResources_verifies47LayersAndCrcTamperDetection() {
        val model = YuNetModel.loadFromResources()
        assertEquals(47, model.layers.size)
        var totalFloats = 0
        for (i in model.layers.indices) {
            val layer = model.layers[i]
            assertEquals(YuNetModel.CANONICAL_LAYER_NAMES[i], layer.name)
            totalFloats += layer.weights.size + layer.bias.size
            for (v in layer.weights) assertFalse("NaN/Inf weight in ${layer.name}", v.isNaN() || v.isInfinite())
            for (v in layer.bias) assertFalse("NaN/Inf bias in ${layer.name}", v.isNaN() || v.isInfinite())
        }
        assertEquals(50854, totalFloats)

        // Tamper 1 byte -> CRC32 check must reject
        val stream = YuNetModel::class.java.classLoader!!.getResourceAsStream(YuNetModel.RESOURCE_PATH)!!
        val bytes = stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
        bytes[100] = (bytes[100].toInt() xor 0xFF).toByte()
        try {
            YuNetModel.loadFromBytes(bytes)
            fail("Expected IllegalArgumentException on CRC32 mismatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("CRC32"))
        }
    }

    @Test
    fun forwardRaw_1TAnd3TMatchPhaseAGoldenFixture() {
        val fixture = loadGoldenFixture("yunet_golden_96x128.bin")
        assertEquals(96, fixture.width)
        assertEquals(128, fixture.height)

        val model = YuNetModel.loadFromResources()
        YuNetFaceDetector(model, workerThreads = 1).use { det1T ->
            YuNetFaceDetector(model, workerThreads = 3).use { det3T ->
                val out1T = det1T.forwardRaw(fixture.inputBgrNchw, fixture.width, fixture.height)
                val out3T = det3T.forwardRaw(fixture.inputBgrNchw, fixture.width, fixture.height)

                val heads1T = mapOf(
                    "cls_8" to out1T.cls8,
                    "cls_16" to out1T.cls16,
                    "cls_32" to out1T.cls32,
                    "obj_8" to out1T.obj8,
                    "obj_16" to out1T.obj16,
                    "obj_32" to out1T.obj32,
                    "bbox_8" to out1T.bbox8,
                    "bbox_16" to out1T.bbox16,
                    "bbox_32" to out1T.bbox32
                )
                val heads3T = mapOf(
                    "cls_8" to out3T.cls8,
                    "cls_16" to out3T.cls16,
                    "cls_32" to out3T.cls32,
                    "obj_8" to out3T.obj8,
                    "obj_16" to out3T.obj16,
                    "obj_32" to out3T.obj32,
                    "bbox_8" to out3T.bbox8,
                    "bbox_16" to out3T.bbox16,
                    "bbox_32" to out3T.bbox32
                )

                for ((name, fp16Ref) in fixture.fp16Heads) {
                    val actual1T = heads1T[name]!!
                    val actual3T = heads3T[name]!!
                    val fp32Ref = fixture.fp32Heads[name]!!
                    assertEquals("Length mismatch on $name", fp16Ref.size, actual1T.size)
                    assertEquals("Length mismatch 3T on $name", fp16Ref.size, actual3T.size)

                    var maxDiffFp16 = 0f
                    var maxDiff1Tvs3T = 0f
                    var maxDiffFp32 = 0f
                    for (i in actual1T.indices) {
                        maxDiffFp16 = max(maxDiffFp16, abs(actual1T[i] - fp16Ref[i]))
                        maxDiff1Tvs3T = max(maxDiff1Tvs3T, abs(actual1T[i] - actual3T[i]))
                        maxDiffFp32 = max(maxDiffFp32, abs(actual1T[i] - fp32Ref[i]))
                    }
                    println("GOLDEN $name: maxDiff(vs fp16)=${"%.8f".format(maxDiffFp16)}, maxDiff(1T vs 3T)=${"%.8f".format(maxDiff1Tvs3T)}, maxDiff(vs fp32)=${"%.8f".format(maxDiffFp32)}")
                    assertTrue("FP16 parity exceeded on $name: $maxDiffFp16", maxDiffFp16 < 1e-4f)
                    assertTrue("1T vs 3T parity exceeded on $name: $maxDiff1Tvs3T", maxDiff1Tvs3T < 1e-6f)
                    assertTrue("FP32 reference diff too large on $name: $maxDiffFp32", maxDiffFp32 < 3e-3f)
                }
            }
        }
    }

    @Test
    fun decodeAndNms_decodesGridBoxesScoresAndSuppressesOverlaps() {
        val w = 128
        val h = 128
        val s8 = (w / 8) * (h / 8)
        val s16 = (w / 16) * (h / 16)
        val s32 = (w / 32) * (h / 32)

        val cls8 = FloatArray(s8)
        val obj8 = FloatArray(s8)
        val bbox8 = FloatArray(s8 * 4)

        val cls16 = FloatArray(s16)
        val obj16 = FloatArray(s16)
        val bbox16 = FloatArray(s16 * 4)

        val cls32 = FloatArray(s32)
        val obj32 = FloatArray(s32)
        val bbox32 = FloatArray(s32 * 4)

        // Candidate A on stride 8 at cell (c=4, r=4) -> center = (32, 32), size = (8 * e^1.5, 8 * e^1.5) ≈ 35.85 x 35.85
        val idxA = 4 * (w / 8) + 4
        cls8[idxA] = 0.81f
        obj8[idxA] = 1.00f // score = sqrt(0.81) = 0.90
        bbox8[idxA * 4 + 0] = 0.0f
        bbox8[idxA * 4 + 1] = 0.0f
        bbox8[idxA * 4 + 2] = 1.5f
        bbox8[idxA * 4 + 3] = 1.5f

        // Candidate B on stride 16 overlapping strongly with A at cell (c=2, r=2) -> center = (32, 32), lower score 0.70
        val idxB = 2 * (w / 16) + 2
        cls16[idxB] = 0.49f
        obj16[idxB] = 1.00f // score = 0.70
        bbox16[idxB * 4 + 0] = 0.0f
        bbox16[idxB * 4 + 1] = 0.0f
        bbox16[idxB * 4 + 2] = 0.807f // exp(0.807)*16 ≈ 35.85 -> nearly identical box!
        bbox16[idxB * 4 + 3] = 0.807f

        // Candidate C on stride 32 far away at cell (c=3, r=3) -> center = (96, 96), size = 32 x 32
        val idxC = 3 * (w / 32) + 3
        cls32[idxC] = 0.64f
        obj32[idxC] = 1.00f // score = 0.80
        bbox32[idxC * 4 + 0] = 0.0f
        bbox32[idxC * 4 + 1] = 0.0f
        bbox32[idxC * 4 + 2] = 0.0f
        bbox32[idxC * 4 + 3] = 0.0f

        val raw = YuNetRawOutputs(w, h, cls8, cls16, cls32, obj8, obj16, obj32, bbox8, bbox16, bbox32)
        val faces = YuNetFaceDetector.decodeAndNms(raw, scoreThreshold = 0.55f, nmsThreshold = 0.30f)

        assertEquals(2, faces.size)
        assertEquals(0.90f, faces[0].score, 1e-4f)
        assertEquals(0.80f, faces[1].score, 1e-4f)
        // Box C centered at (96, 96) with 32x32 -> [80, 80, 112, 112]
        assertEquals(80f, faces[1].x1, 1e-3f)
        assertEquals(80f, faces[1].y1, 1e-3f)
        assertEquals(112f, faces[1].x2, 1e-3f)
        assertEquals(112f, faces[1].y2, 1e-3f)
    }

    @Test
    fun yuv420ToUprightBgrNchw_handlesRotationsGrayscaleBgrOrderAndLowLightGamma() {
        // 1. Grayscale neutrality + rotation placement test on 8x4 sensor image
        val srcW = 8
        val srcH = 4
        val yPlane = ByteArray(srcW * srcH) { 100.toByte() }
        val uPlane = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        val vPlane = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        // Put bright marker at sensor top-right corner (sx = 7, sy = 0)
        yPlane[0 * srcW + 7] = 220.toByte()

        // 0° -> stays top-right (dx=7, dy=0)
        val rot0 = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            yPlane, uPlane, vPlane, srcW, srcH,
            srcW, 1, srcW / 2, 1,
            rotationCw = 0, dstW = 8, dstH = 4, applyLowLightGamma = false
        )
        assertEquals(220f, rot0[0 * 8 + 7], 1e-3f)
        assertEquals(220f, rot0[32 + 0 * 8 + 7], 1e-3f)
        assertEquals(220f, rot0[64 + 0 * 8 + 7], 1e-3f)

        // 90° CW -> sensor (7, 0) moves to bottom-right (dx=3, dy=7) in 4x8 upright!
        val rot90 = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            yPlane, uPlane, vPlane, srcW, srcH,
            srcW, 1, srcW / 2, 1,
            rotationCw = 90, dstW = 4, dstH = 8, applyLowLightGamma = false
        )
        assertEquals(220f, rot90[7 * 4 + 3], 1e-3f)
        assertEquals(100f, rot90[0 * 4 + 0], 1e-3f)

        // 180° CW -> sensor (7, 0) moves to bottom-left (dx=0, dy=3) in 8x4 upright!
        val rot180 = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            yPlane, uPlane, vPlane, srcW, srcH,
            srcW, 1, srcW / 2, 1,
            rotationCw = 180, dstW = 8, dstH = 4, applyLowLightGamma = false
        )
        assertEquals(220f, rot180[3 * 8 + 0], 1e-3f)

        // 270° CW -> sensor (7, 0) moves to top-left (dx=0, dy=0) in 4x8 upright!
        val rot270 = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            yPlane, uPlane, vPlane, srcW, srcH,
            srcW, 1, srcW / 2, 1,
            rotationCw = 270, dstW = 4, dstH = 8, applyLowLightGamma = false
        )
        assertEquals(220f, rot270[0 * 4 + 0], 1e-3f)

        // 2. BGR channel order check for pure Red YUV (Y=76, U=85, V=255 -> R~254, G~1, B~0)
        val redY = ByteArray(4) { 76.toByte() }
        val redU = ByteArray(1) { 85.toByte() }
        val redV = ByteArray(1) { 255.toByte() }
        val redBgr = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            redY, redU, redV, 2, 2, 2, 1, 1, 1,
            rotationCw = 0, dstW = 2, dstH = 2, applyLowLightGamma = false
        )
        assertTrue("Expected B < 10, got ${redBgr[0]}", redBgr[0] < 10f)
        assertTrue("Expected G < 10, got ${redBgr[4]}", redBgr[4] < 10f)
        assertTrue("Expected R > 240, got ${redBgr[8]}", redBgr[8] > 240f)

        // 3. Low-light gamma boost triggers when mean Y < 68
        val darkY = ByteArray(srcW * srcH) { 30.toByte() }
        val darkBoosted = YuNetFaceDetector.yuv420ToUprightBgrNchw(
            darkY, uPlane, vPlane, srcW, srcH, srcW, 1, srcW / 2, 1,
            rotationCw = 0, dstW = 8, dstH = 4, applyLowLightGamma = true
        )
        assertTrue("Expected low-light gamma lift > 45, got ${darkBoosted[0]}", darkBoosted[0] > 45f)
    }

    @Test
    fun benchmark_192x256_productionResolutionLatency() {
        val w = 192
        val h = 256
        val input = FloatArray(3 * w * h) { idx -> ((idx * 17) % 255).toFloat() }
        val model = YuNetModel.loadFromResources()

        fun measure(workers: Int): Double {
            YuNetFaceDetector(model, workerThreads = workers).use { det ->
                // Warmup JIT
                repeat(4) {
                    val faces = det.detectFromBgrNchw(input, w, h)
                    assertTrue(faces.size >= 0)
                }
                val iters = 12
                val startNs = System.nanoTime()
                repeat(iters) {
                    det.detectFromBgrNchw(input, w, h)
                }
                val elapsedNs = System.nanoTime() - startNs
                return elapsedNs / (iters * 1_000_000.0)
            }
        }

        val ms1T = measure(1)
        val ms3T = measure(3)
        println("BENCHMARK 192x256: 1T=${"%.2f".format(ms1T)} ms/frame, 3T=${"%.2f".format(ms3T)} ms/frame")
        assertTrue("Expected finite positive latency", ms1T > 0.0 && ms3T > 0.0)
    }

    private data class GoldenFixture(
        val width: Int,
        val height: Int,
        val inputBgrNchw: FloatArray,
        val fp16Heads: LinkedHashMap<String, FloatArray>,
        val fp32Heads: LinkedHashMap<String, FloatArray>
    )

    private fun loadGoldenFixture(resourceName: String): GoldenFixture {
        val stream = javaClass.classLoader!!.getResourceAsStream(resourceName)
            ?: throw IllegalStateException("Missing golden fixture: $resourceName")
        val bytes = stream.use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { buf.get(it) }
        assertEquals("YG01", String(magic, StandardCharsets.US_ASCII))

        val height = buf.int
        val width = buf.int
        val channels = buf.int
        assertEquals(3, channels)

        val input = FloatArray(channels * height * width) { buf.float }
        val headNames = listOf("cls_8", "cls_16", "cls_32", "obj_8", "obj_16", "obj_32", "bbox_8", "bbox_16", "bbox_32")
        val fp16Heads = LinkedHashMap<String, FloatArray>()
        val fp32Heads = LinkedHashMap<String, FloatArray>()
        for (name in headNames) {
            val count = buf.int
            fp16Heads[name] = FloatArray(count) { buf.float }
            fp32Heads[name] = FloatArray(count) { buf.float }
        }
        assertFalse("Unexpected trailing bytes in golden fixture", buf.hasRemaining())
        return GoldenFixture(width, height, input, fp16Heads, fp32Heads)
    }
}
