package com.skyagent.local

/**
 * Explicit lifecycle states for the on-device LiteRT-LM model.
 */
enum class LocalModelState {
    MODEL_NOT_INSTALLED,
    MODEL_DOWNLOADING,
    MODEL_INSTALLED,
    MODEL_INITIALIZING,
    MODEL_READY,
    MODEL_ERROR
}

/**
 * Immutable metadata describing a pinned, verified `.litertlm` model artifact.
 */
data class LocalModelArtifact(
    val id: String,
    val displayName: String,
    val repository: String,
    val revision: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val expectedSha256: String,
    val license: String,
    val maxNumTokens: Int = DEFAULT_MAX_NUM_TOKENS,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS
) {
    init {
        require(id.isNotBlank()) { "id must not be blank." }
        require(fileName.isNotBlank() && !fileName.contains('/') && !fileName.contains('\\')) {
            "fileName must be a simple file name."
        }
        require(expectedBytes > 0L) { "expectedBytes must be positive." }
        require(expectedSha256.length == 64) { "expectedSha256 must be a 64-char hex digest." }
        require(maxNumTokens > 0) { "maxNumTokens must be positive." }
        require(maxOutputTokens in 1..maxNumTokens) { "maxOutputTokens must be in 1..maxNumTokens." }
    }

    val approxSizeMb: Long get() = expectedBytes / (1024L * 1024L)

    companion object {
        const val DEFAULT_MAX_NUM_TOKENS = 2048
        const val DEFAULT_MAX_OUTPUT_TOKENS = 256

        /**
         * Approved Chunk 5 Stage 4 CPU baseline artifact (verified on SM-E556B in Stage 3).
         * Ungated Apache 2.0; requires no Hugging Face token.
         */
        val QWEN3_0_6B_E6BB3E4A = LocalModelArtifact(
            id = "qwen3-0.6b-wi4b32-e6bb3e4a",
            displayName = "Qwen3 0.6B (INT4, e6bb3e4a)",
            repository = "litert-community/Qwen3-0.6B",
            revision = "e6bb3e4a1eb3f663153f0c1c12b735d64be657a7",
            fileName = "qwen3-0.6b-wi4b32-e6bb3e4a.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/e6bb3e4a1eb3f663153f0c1c12b735d64be657a7/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            expectedBytes = 344_671_744L,
            expectedSha256 = "03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856",
            license = "Apache 2.0",
            maxNumTokens = DEFAULT_MAX_NUM_TOKENS,
            maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS
        )
    }
}

/**
 * Immutable UI-observable snapshot of [LocalModelManager].
 */
data class LocalModelStatus(
    val state: LocalModelState = LocalModelState.MODEL_NOT_INSTALLED,
    val artifact: LocalModelArtifact = LocalModelArtifact.QWEN3_0_6B_E6BB3E4A,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = artifact.expectedBytes,
    val resumedFromBytes: Long = 0L,
    val attemptCount: Int = 0,
    val installedPath: String? = null,
    val lastInitMs: Long? = null,
    val isGenerating: Boolean = false,
    val lastErrorCode: String? = null,
    val message: String = "Model not installed."
)
