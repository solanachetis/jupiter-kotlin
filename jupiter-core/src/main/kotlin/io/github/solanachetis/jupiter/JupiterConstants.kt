package io.github.solanachetis.jupiter

/**
 * Official Jupiter API hosts and well-known Solana Mainnet token mints.
 */
object JupiterConstants {
    /** Free / Lite tier host (no API key required, rate-limited). */
    const val LITE_BASE_URL = "https://lite-api.jup.ag"

    /** Production / Pro tier host (requires `x-api-key` from Jupiter Developer Portal). */
    const val PRO_BASE_URL = "https://api.jup.ag"

    /** Wrapped SOL (native SOL mint in Jupiter APIs). */
    const val SOL_MINT = "So11111111111111111111111111111111111111112"

    /** Circle USDC (6 decimals). */
    const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"

    /** Tether USDT (6 decimals). */
    const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"

    /** Jupiter JUP (6 decimals). */
    const val JUP_MINT = "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN"
}
