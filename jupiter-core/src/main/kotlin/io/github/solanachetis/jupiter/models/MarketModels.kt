package io.github.solanachetis.jupiter.models

import kotlinx.serialization.Serializable

/**
 * Token USD price entry returned by `GET /price/v3`.
 */
@Serializable
data class TokenPrice(
    val usdPrice: Double,
    val decimals: Int? = null,
    val blockId: Long? = null,
    val priceChange24h: Double? = null,
    val liquidity: Double? = null,
    val createdAt: String? = null
)

@Serializable
data class TokenAudit(
    val mintAuthorityDisabled: Boolean? = null,
    val freezeAuthorityDisabled: Boolean? = null,
    val topHoldersPercentage: Double? = null,
    val devBalancePercentage: Double? = null,
    val devMints: Int? = null
)

/**
 * Token metadata returned by `GET /tokens/v2/search`.
 */
@Serializable
data class JupiterToken(
    val id: String,
    val name: String = "",
    val symbol: String = "",
    val icon: String? = null,
    val decimals: Int = 0,
    val tokenProgram: String? = null,
    val isVerified: Boolean = false,
    val organicScore: Double? = null,
    val organicScoreLabel: String? = null,
    val usdPrice: Double? = null,
    val liquidity: Double? = null,
    val mcap: Double? = null,
    val fdv: Double? = null,
    val holderCount: Long? = null,
    val tags: List<String> = emptyList(),
    val audit: TokenAudit? = null
)
