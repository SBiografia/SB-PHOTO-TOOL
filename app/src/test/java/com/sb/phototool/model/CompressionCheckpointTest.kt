package com.sb.phototool.model

import org.junit.Assert.assertEquals
import org.junit.Test

class CompressionCheckpointTest {
    @Test fun roundTripKeepsBatchProgress() {
        val checkpoint = CompressionCheckpoint(
            nextIndex = 37,
            succeeded = 34,
            failed = 3,
            details = listOf("family.jpg: 목표 용량을 넘겼어요"),
            inputBytes = 12_345_678L,
            outputBytes = 2_345_678L,
            measuredFiles = 34,
            compressedOriginalUris = listOf("content://media/external_primary/images/media/1"),
        )
        assertEquals(checkpoint, CompressionCheckpoint.decode(checkpoint.encode()))
    }

    @Test fun missingFieldsFallBackToTheStartOfTheJob() {
        val restored = CompressionCheckpoint.decode("{\"nextIndex\":5}")
        assertEquals(5, restored.nextIndex)
        assertEquals(0, restored.succeeded)
        assertEquals(0L, restored.inputBytes)
        assertEquals(emptyList<String>(), restored.compressedOriginalUris)
    }

    @Test fun freshCheckpointProcessesEveryPhoto() {
        assertEquals(0, CompressionCheckpoint().nextIndex)
    }

    /** A checkpoint written by the previous version carried the output URIs; they are ignored now. */
    @Test fun legacyCheckpointWithOutputsStillLoads() {
        val legacy = "{\"nextIndex\":12,\"succeeded\":12,\"outputs\":[{\"uri\":\"content://media/external_primary/images/media/9\",\"mimeType\":\"image/jpeg\"}]}"
        val restored = CompressionCheckpoint.decode(legacy)
        assertEquals(12, restored.nextIndex)
        assertEquals(12, restored.succeeded)
    }
}
