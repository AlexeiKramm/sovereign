package io.github.alexeikramm.sovereign.cleanup

import io.github.alexeikramm.sovereign.cleanup.LiteRtLmCleanupEngine.EffectiveBackend
import io.github.alexeikramm.sovereign.data.LiteRtProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtLmNpuBackendTest {

    @Test
    fun `NPU model is hidden from default catalog and exposed only when includeNpu is true`() {
        assertFalse(LiteRtLmModels.GEMMA_4_E2B_NPU_SM8850 in LiteRtLmModels.ALL)
        assertEquals(
            listOf(LiteRtLmModels.GEMMA_4_E2B, LiteRtLmModels.GEMMA_4_E4B),
            LiteRtLmModels.catalog(includeNpu = false),
        )
        assertEquals(
            listOf(
                LiteRtLmModels.GEMMA_4_E2B,
                LiteRtLmModels.GEMMA_4_E4B,
                LiteRtLmModels.GEMMA_4_E2B_NPU_SM8850,
            ),
            LiteRtLmModels.catalog(includeNpu = true),
        )
    }

    @Test
    fun `NPU model resolves by id and declares NPU-only sideload metadata`() {
        val npu = LiteRtLmModels.byId("gemma-4-e2b-npu-sm8850")
        assertEquals(LiteRtLmModels.GEMMA_4_E2B_NPU_SM8850, npu)
        assertTrue(npu.npuOnly)
        assertTrue(npu.sideloadOnly)
        assertFalse(npu.supportsGpu)
        assertFalse(npu.supportsSpeculativeDecoding)
        assertEquals(64, npu.sha256.length)
        assertTrue(npu.sha256.all { it in "0123456789abcdef" })
        assertTrue(npu.fileName.endsWith(".litertlm"))
        assertTrue(npu.approximateBytes > 0L)
    }

    @Test
    fun `resolveBackend always picks NPU for NPU-only models regardless of Settings processor`() {
        assertEquals(
            EffectiveBackend.NPU,
            LiteRtLmCleanupEngine.resolveBackend(LiteRtLmModels.GEMMA_4_E2B_NPU_SM8850, LiteRtProcessor.GPU),
        )
        assertEquals(
            EffectiveBackend.NPU,
            LiteRtLmCleanupEngine.resolveBackend(LiteRtLmModels.GEMMA_4_E2B_NPU_SM8850, LiteRtProcessor.CPU),
        )
    }

    @Test
    fun `resolveBackend respects Settings processor for regular models and CPU fallback for CPU-only models`() {
        assertEquals(
            EffectiveBackend.GPU,
            LiteRtLmCleanupEngine.resolveBackend(LiteRtLmModels.GEMMA_4_E2B, LiteRtProcessor.GPU),
        )
        assertEquals(
            EffectiveBackend.CPU,
            LiteRtLmCleanupEngine.resolveBackend(LiteRtLmModels.GEMMA_4_E2B, LiteRtProcessor.CPU),
        )
        assertEquals(
            EffectiveBackend.CPU,
            LiteRtLmCleanupEngine.resolveBackend(LiteRtLmModels.GEMMA_3_1B_QAT, LiteRtProcessor.GPU),
        )
    }
}
