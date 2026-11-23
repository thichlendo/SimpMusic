package com.maxrave.domain.data.player

/**
 * Background AI 2-stem separation lifecycle for a track (`instrumental` + `vocals`).
 */
sealed interface StemSeparationState {
    data object Idle : StemSeparationState

    data class Preparing(
        val mediaId: String,
        val progress: Int,
        val stage: Stage = Stage.SEPARATING,
    ) : StemSeparationState

    data class Ready(
        val mediaId: String,
        val instrumentalPath: String,
        val vocalsPath: String,
    ) : StemSeparationState

    data class Failed(
        val mediaId: String,
        val message: String,
    ) : StemSeparationState

    enum class Stage {
        DOWNLOADING_MODEL,
        DECODING,
        SEPARATING,
        ENCODING,
        REMOTE_PROCESSING,
    }
}
