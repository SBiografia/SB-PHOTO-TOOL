package com.sb.phototool.media

import com.sb.phototool.model.CompressJob
import com.sb.phototool.model.ConflictPolicy
import com.sb.phototool.model.ImageFormat
import com.sb.phototool.model.ResizeMode
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class CompressionPlanTest {
    private val job = CompressJob("test", listOf("photo"), ImageFormat.JPEG, ResizeMode.PERCENT,
        70, 1000, 1_048_576, ConflictPolicy.MAX_SIZE_FIRST, true)

    @Test fun percentAlwaysUsesOriginalPixels() {
        val plan = compressionPlan(4608, 3456, job)
        assertEquals(3226, plan.width)
        assertEquals(2419, plan.height)
        assertEquals(1, plan.sample)
    }

    @Test fun decodeIsSampledToTheRequestedEdge() {
        val plan = compressionPlan(4000, 3000, job.copy(resizeMode = ResizeMode.PIXELS))
        assertEquals(1000, plan.width)
        assertEquals(750, plan.height)
        assertEquals(4, plan.sample)
        assertEquals(1.0, plan.decoderScale, 0.0)
    }

    @Test fun exactTargetIsBoundedByBothSourceAndPolicy() {
        val pixels = job.copy(resizeMode = ResizeMode.PIXELS, targetLongEdge = 9000)
        assertEquals(4096, compressionPlan(7800, 9572, pixels).height)
        assertEquals(8192, compressionPlan(7800, 9572, pixels.copy(conflictPolicy = ConflictPolicy.PRESERVE_RESOLUTION)).height)
        assertEquals(704, compressionPlan(704, 400, pixels).width)
        assertEquals(1, compressionPlan(1, 9999, pixels).width)
    }

    @Test fun qualityProbeRetainsOnlyABoundedWinnerAndCanBeReused() {
        val probe = CompressionProbe(Long.MAX_VALUE)
        val input = ByteArray(512 * 1024) { it.toByte() }
        probe.reset(85)
        repeat(3) { probe.write(input) }
        assertEquals(3L * input.size, probe.size)
        assertFalse(probe.retained)
        assertTrue(probe.bytes.size <= 1024 * 1024)
        probe.reset(91)
        probe.write(77)
        probe.write(input, 2, 4)
        assertTrue(probe.retained)
        assertEquals(91, probe.quality)
        assertEquals(5L, probe.size)
        assertArrayEquals(byteArrayOf(77, 2, 3, 4, 5), probe.bytes.copyOf(5))
    }

    @Test fun singlePassSpillsTheBufferedPrefixAndTheRestExactlyOnce() {
        val stream = ByteArrayOutputStream()
        val probe = CompressionProbe(5, stream)
        probe.write(byteArrayOf(0, 1, 2))
        probe.write(3)
        probe.write(4)
        assertTrue(probe.retained)
        assertEquals(0, stream.size())
        probe.write(byteArrayOf(42, 5, 6, 7, 42), 1, 3)
        probe.write(8)
        probe.write(byteArrayOf(9, 10, 11))
        assertFalse(probe.retained)
        assertEquals(12L, probe.size)
        assertArrayEquals(ByteArray(12) { it.toByte() }, stream.toByteArray())
    }

    @Test fun singlePassHandlesOversizedFirstWriteAndSingleByteOverflow() {
        val sample = ByteArray(1024 * 1024 + 1) { (it * 31).toByte() }
        for (firstWrite in listOf(sample.size, sample.lastIndex)) {
            val stream = ByteArrayOutputStream()
            val probe = CompressionProbe(Long.MAX_VALUE, stream)
            probe.write(sample, 0, firstWrite)
            if (firstWrite < sample.size) probe.write(sample.last().toInt())
            assertArrayEquals(sample, stream.toByteArray())
        }
    }
}
