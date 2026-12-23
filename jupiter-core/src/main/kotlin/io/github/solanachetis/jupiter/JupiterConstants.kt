package io.github.solanachetis.jupiter

/**
 * Official Jupiter API hosts and well-known Solana Mainnet token mints.
 */
object JupiterConstants {
    /** Jupiter API host. Works without an API key at a low rate limit, or with an `x-api-key`. */
    const val API_BASE_URL = "https://api.jup.ag"

    /** Former free tier host, being retired by Jupiter. */
    @Deprecated("Jupiter is retiring this host", ReplaceWith("JupiterConstants.API_BASE_URL"))
    const val LITE_BASE_URL = "https://lite-api.jup.ag"

    /** Same host as [API_BASE_URL]; the `x-api-key` is what raises the rate limit. */
    const val PRO_BASE_URL = API_BASE_URL

    /** Wrapped SOL (native SOL mint in Jupiter APIs). */
    const val SOL_MINT = "So11111111111111111111111111111111111111112"

    /** Circle USDC (6 decimals). */
    const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"

    /** Tether USDT (6 decimals). */
    const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"

    /** Jupiter JUP (6 decimals). */
    const val JUP_MINT = "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN"
}
