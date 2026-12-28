package logic

import kotlinx.serialization.Serializable

@Serializable
data class SettlementReview(
    val settlementId: String,
    val action: String,
    val reason: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val promptIncludesCache: Boolean = true,
)
