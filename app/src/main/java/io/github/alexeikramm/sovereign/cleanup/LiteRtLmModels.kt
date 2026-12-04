package io.github.alexeikramm.sovereign.cleanup

import io.github.alexeikramm.sovereign.download.RemoteFile

/**
 * The sampler a model runs under. A property of the model, like [LiteRtLmModelSpec.supportsGpu]:
 * all four parameters live here so there is exactly one place to tune them and the engine holds
 * no numbers of its own.
 *
 * Constraints enforced by the runtime's own `SamplerConfig`: `topK` must be positive, `topP` in
 * 0..1, `temperature` non-negative. [seed] is fixed so a benchmark can compare like with like.
 */
data class SamplingParams(
    val temperature: Double,
    val topK: Int,
    val topP: Double,
    val seed: Int,
) {
    companion object {
        /** Today's numbers, used by any spec that does not tune its own sampler. */
        val DEFAULT = SamplingParams(temperature = 0.1, topK = 40, topP = 0.95, seed = 0)
    }
}

/**
 * Model specifications for Google LiteRT-LM runtime (.litertlm models).
 *
 * Direct LFS URLs are pinned and sha256-verified for reproducible offline on-device inference.
 */
data class LiteRtLmModelSpec(
    val id: String,
    val label: String,
    val repository: String,
    val fileName: String,
    val sha256: String,
    val approximateBytes: Long,
    val note: String,
    val targetHardware: String = "GPU / CPU (Universal)",
    val supportsSpeculativeDecoding: Boolean = true,
    val supportsGpu: Boolean = true,
    val npuOnly: Boolean = false,
    val sideloadOnly: Boolean = false,
    val sampling: SamplingParams = SamplingParams.DEFAULT,
    val downloadUrlOverride: String? = null,
) {
    fun downloadUrl(): String = downloadUrlOverride ?: "https://huggingface.co/$repository/resolve/main/$fileName"

    fun isInstalled(context: android.content.Context): Boolean =
        LiteRtLmModelStore.isInstalled(context, this)

    /** This model as the shared downloader wants it: one pinned, digest-verified file. */
    fun remoteFiles(): List<RemoteFile> = listOf(
        RemoteFile(
            name = fileName,
            bytes = approximateBytes,
            sha256 = sha256,
            url = downloadUrl(),
        ),
    )
}

object LiteRtLmModels {

    val GEMMA_4_E2B = LiteRtLmModelSpec(
        id = "gemma-4-e2b",
        label = "Gemma4 E2B",
        repository = "litert-community/gemma-4-E2B-it-litert-lm",
        fileName = "gemma-4-E2B-it.litertlm",
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        approximateBytes = 2_588_147_712L,
        note = "Recommended default • Fast on-device cleanup with GPU MTP acceleration (~2.4 GB).",
        targetHardware = "GPU / CPU",
        sampling = SamplingParams(temperature = 0.2, topK = 64, topP = 0.95, seed = 0),
    )

    /**
     * Higher-capacity on-device cleanup model (~3.4 GB). Opt-in upgrade over [GEMMA_4_E2B] with
     * substantially stronger prose rewriting, self-correction handling, and Finnish cleanup.
     */
    val GEMMA_4_E4B = LiteRtLmModelSpec(
        id = "gemma-4-e4b",
        label = "Gemma4 E4B",
        repository = "litert-community/gemma-4-E4B-it-litert-lm",
        fileName = "gemma-4-E4B-it.litertlm",
        sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
        approximateBytes = 3_659_530_240L,
        note = "Higher quality rewriting (~3.4 GB) • Best prose flow, self-corrections, and Finnish cleanup.",
        targetHardware = "GPU / CPU",
        sampling = SamplingParams(temperature = 0.2, topK = 64, topP = 0.95, seed = 0),
    )

    /** Inactive: Pruned in favor of Gemma4 E2B default. Kept for backwards compatibility. */
    val GEMMA_3_1B_QAT = LiteRtLmModelSpec(
        id = "gemma-3-1b-it-qat",
        label = "Gemma 3 1B [Inactive]",
        repository = "litert-community/Gemma3-1B-IT",
        fileName = "gemma3-1b-it-int4.litertlm",
        sha256 = "1325ae366d31950f137c9c357b9fa89448b176d76998180c08ceaca78bba98be",
        approximateBytes = 584_417_280L,
        note = "Experimental compact • CPU-only low memory (~584 MB).",
        targetHardware = "CPU (Low memory)",
        supportsSpeculativeDecoding = false,
        supportsGpu = false,
        sampling = SamplingParams(temperature = 0.4, topK = 64, topP = 0.95, seed = 0),
        downloadUrlOverride = "https://huggingface.co/MiCkSoftware/Gemma3-1B-IT-LiteRT/resolve/main/gemma3-1b-it-int4.litertlm",
    )

    /**
     * Local-only Qualcomm Hexagon NPU build (Snapdragon 8 Elite Gen 5 / SM8850, 4K context).
     * Hidden from [ALL] by default; exposed only when the user unlocks NPU mode in Settings.
     * Sideloaded via wireless ADB rather than downloaded from the internet.
     */
    val GEMMA_4_E2B_NPU_SM8850 = LiteRtLmModelSpec(
        id = "gemma-4-e2b-npu-sm8850",
        label = "Gemma4 E2B (NPU · SM8850)",
        repository = "local/gemma-4-e2b-npu-sm8850",
        fileName = "gemma-4-E2B-it_qualcomm_sm8850_4k.litertlm",
        sha256 = "dac22df20e8cf4c078154ab5d18072a6f9f6f961d280c17e0479449def15cead",
        approximateBytes = 2_620_391_424L,
        note = "Qualcomm Hexagon NPU build for Snapdragon 8 Elite Gen 5 (4K context · ADB sideloaded).",
        targetHardware = "Qualcomm NPU (SM8850)",
        supportsSpeculativeDecoding = false,
        supportsGpu = false,
        npuOnly = true,
        sideloadOnly = true,
        sampling = SamplingParams(temperature = 0.2, topK = 64, topP = 0.95, seed = 0),
    )

    /**
     * Active LiteRT-LM catalog (default visible models). [GEMMA_4_E2B] stays first as [DEFAULT].
     */
    val ALL: List<LiteRtLmModelSpec> = listOf(
        GEMMA_4_E2B,
        GEMMA_4_E4B,
    )

    /** Catalog offered in the Models tab; includes the hidden SM8850 NPU model only when unlocked. */
    fun catalog(includeNpu: Boolean): List<LiteRtLmModelSpec> =
        if (includeNpu) ALL + GEMMA_4_E2B_NPU_SM8850 else ALL

    val DEFAULT: LiteRtLmModelSpec get() = ALL.first()

    fun byId(id: String?): LiteRtLmModelSpec =
        ALL.firstOrNull { it.id == id }
            ?: when (id) {
                GEMMA_4_E2B_NPU_SM8850.id -> GEMMA_4_E2B_NPU_SM8850
                GEMMA_3_1B_QAT.id -> GEMMA_3_1B_QAT
                GEMMA_4_E4B.id -> GEMMA_4_E4B
                else -> DEFAULT
            }
}
