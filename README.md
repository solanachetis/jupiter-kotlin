# jupiter-kotlin

[![CI](https://github.com/solanachetis/jupiter-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/solanachetis/jupiter-kotlin/actions/workflows/ci.yml)
[![JitPack](https://jitpack.io/v/solanachetis/jupiter-kotlin.svg)](https://jitpack.io/#solanachetis/jupiter-kotlin)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)

Typed Kotlin client for **Jupiter** (Swap v2, formerly Ultra, plus Swap v1, Shield, Holdings, Price v3, and Tokens v2) on JVM and Android / **Solana Seeker**.

- **`:jupiter-core`** — lightweight, strictly validated Kotlin client (`JVM 17+` and `Android API 26+`) with pluggable `JupiterHttpTransport` (Ktor CIO by default, or bring OkHttp/Retrofit) and support for `api.jup.ag` both without a key (low rate limit) and with an `x-api-key`.
- **`:jupiter-android`** — Mobile Wallet Adapter 2.0 / Seed Vault bridge supporting both **Jupiter Swap v2** (formerly Ultra: `/order` → wallet sign → `/execute`) and **Swap v1 + MWA 2.0 `signAndSendTransactions`**, with optional **Shield pre-swap blocking**, a **pre-signature review hook** (plug in [`solana-explain`](https://github.com/solanachetis/solana-explain) or a custom dialog), defensive cancellation/timeout handling, and a Compose-ready `StateFlow`.

**Unofficial.** A community library, not made or endorsed by Jupiter or Solana Mobile.

---

## Install

In `settings.gradle.kts`, add JitPack to your repositories:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

**On a JVM backend (Ktor / Spring Boot)** — no Android dependencies:

```kotlin
dependencies {
    implementation("com.github.solanachetis.jupiter-kotlin:jupiter-core:v0.3.0")
}
```

**In an Android / Solana Seeker app** — includes `:jupiter-core` and MWA 2.0:

```kotlin
dependencies {
    implementation("com.github.solanachetis.jupiter-kotlin:jupiter-android:v0.3.0")
}
```

---

## Use (`:jupiter-core`)

```kotlin
import io.github.solanachetis.jupiter.JupiterClient
import io.github.solanachetis.jupiter.JupiterConstants
import io.github.solanachetis.jupiter.models.UltraOrderRequest

// Free, without a key (low rate limit). Use JupiterClient.pro(apiKey) on your backend in production.
val jupiter = JupiterClient.keyless()

// 1. Check token safety warnings via Jupiter Shield
val shield = jupiter.getShield(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
println("USDC warnings: ${shield.warningsFor(JupiterConstants.USDC_MINT)}")

// 2. Fetch a Swap v2 quote / order (0.1 SOL -> USDC)
val order = jupiter.getUltraOrder(
    UltraOrderRequest(
        inputMint = JupiterConstants.SOL_MINT,
        outputMint = JupiterConstants.USDC_MINT,
        amount = 100_000_000L
    )
)
println("Expected USDC (atomic): ${order.outAmount}, router=${order.router}")

// 3. Fetch live USD prices (Price v3)
val prices = jupiter.getPrices(listOf(JupiterConstants.SOL_MINT, JupiterConstants.USDC_MINT))
println("SOL price: ${prices[JupiterConstants.SOL_MINT]?.usdPrice}")
```

---

## Use in an Android / Seeker app (`:jupiter-android`)

```kotlin
import android.net.Uri
import io.github.solanachetis.jupiter.JupiterClient
import io.github.solanachetis.jupiter.JupiterConstants
import io.github.solanachetis.jupiter.android.JupiterAndroidClient
import io.github.solanachetis.jupiter.android.JupiterSwapOutcome
import io.github.solanachetis.jupiter.android.ShieldGuardPolicy
import io.github.solanachetis.jupiter.models.SwapQuoteRequest

val jupiterAndroid = JupiterAndroidClient(
    identityUri = Uri.parse("https://your-app.example"),
    iconUri = Uri.parse("favicon.ico"),
    identityName = "Your Seeker App",
    jupiter = JupiterClient.keyless()
)

// MWA 2.0 path (Swap v1 + signAndSendTransactions) with Shield check & pre-sign review:
val outcome = jupiterAndroid.swapViaMwaSend(
    sender = activityResultSender,
    quoteRequest = SwapQuoteRequest(
        inputMint = JupiterConstants.SOL_MINT,
        outputMint = JupiterConstants.USDC_MINT,
        amount = 100_000_000L,
        slippageBps = 50
    ),
    userPublicKey = connectedWalletBase58,
    shieldPolicy = ShieldGuardPolicy.BLOCK_CRITICAL,
    onReviewTransaction = { ctx ->
        // Optional: inspect ctx.unsignedTransactionBase64 (e.g. with solana-explain) and confirm with user
        confirmWithUser(ctx)
    }
)

when (outcome) {
    // Sent by the wallet, but it can still fail on-chain: confirm the signature with your RPC.
    is JupiterSwapOutcome.Submitted -> println("Sent: ${outcome.signature}")
    // Only returned by swapViaUltra, once Jupiter reports success.
    is JupiterSwapOutcome.Success -> println("Done: ${outcome.signature}")
    // It may have gone through. Never retry automatically: ask the user to check their wallet.
    is JupiterSwapOutcome.Unknown -> println("Status unknown: ${outcome.reason}")
    JupiterSwapOutcome.AlreadyInProgress -> println("A swap is already running")
    is JupiterSwapOutcome.BlockedByShield -> println("Blocked by Shield: ${outcome.warnings}")
    JupiterSwapOutcome.RejectedInReview -> println("Cancelled during review")
    is JupiterSwapOutcome.Cancelled -> println("Cancelled in wallet: ${outcome.reason}")
    is JupiterSwapOutcome.NoWalletFound -> println("No MWA wallet installed")
    is JupiterSwapOutcome.Failure -> println("Swap failed: ${outcome.reason}")
}
```

For managed Jupiter landing (Swap v2 `/order` + `/execute`, formerly Ultra), call `jupiterAndroid.swapViaUltra(sender, UltraOrderRequest(..., taker = wallet))` (requires a wallet supporting `signTransactions`).

Jupiter recommends this path. `swapViaMwaSend` still uses Swap v1, which works but is no longer the recommended API.

In Jetpack Compose, collect `jupiterAndroid.state.collectAsState()`.

---

## Security notes

- **Do not embed a secret Jupiter Pro `x-api-key` inside an Android APK**: proxy requests through your own backend, or use `JupiterClient.keyless()`.
- **Strict input validation**: all mint and wallet addresses are validated as 32-byte Base58 keys before building URLs, preventing query-parameter injection.
- **Pre-sign protection**: `ShieldGuardPolicy.BLOCK_CRITICAL` is enabled by default on Android swaps, and `onReviewTransaction` lets you inspect the exact serialized transaction before opening the Seed Vault.
- **No double payment**: `Unknown` means the swap may have gone through, so do not retry it automatically. after a lost answer, `swapViaUltra` repeats the same signed request, which has the same signature and cannot swap twice. A failure is reported only if the chain reported it, or if Jupiter refused the very first request. Only one swap runs at a time per client.
- **Strict policy**: `BLOCK_WARNINGS_AND_CRITICAL` accepts the freeze authority of USDC and USDT, which Shield reports as a warning. It stays listed in `shieldWarnings`.
- **Unchecked tokens are blocked**: if Shield returns nothing about a mint, the swap stops unless the policy is `NONE`.
- **Responses must match the request**: mints, amount and taker are compared before signing, and slippage too for Swap v1. For Swap v2, Jupiter chooses the slippage: show it in your review. The transaction bytes are not decoded; use `onReviewTransaction` to inspect them.
- **Exception hygiene**: `JupiterApiException` never includes your `x-api-key` header.

## Changes in 0.3.0

- `getUltraOrder`, `executeUltraOrder` and `swapViaUltra` now call Jupiter's Swap v2 instead of Ultra v1. Their names do not change, so your code keeps compiling. Libraries already compiled against 0.2.0 have to be recompiled.
- **A swap that may have gone through is no longer reported as `Failure`.** After a lost answer, or when Jupiter says "failed to land" or "unknown error", the outcome is `Unknown`, with the signature when there is one. It can take up to 100 seconds.
- With `jupiter-core` alone, `isFailed` does not prove that nothing was swapped: check the code with `JupiterExecuteCodes`.
- An order that holds a transaction without naming its taker is refused.
- `/execute` waits up to 60 seconds for its answer instead of 15.
- `Success` amounts are what really left and reached the wallet, fees included.
- The strict Shield policy no longer blocks every USDC and USDT swap.
- AndroidX test libraries no longer end up in your release app. If you declare `mobile-wallet-adapter-clientlib-ktx` yourself, exclude `androidx.test` and `androidx.test.ext` there too.

## Tests

```sh
# Offline unit tests (includes live-captured Jupiter JSON schema fixtures)
gradle :jupiter-core:check
gradle :jupiter-android:testDebugUnitTest

# Optional live test against https://api.jup.ag
JUPITER_LIVE=1 gradle :jupiter-core:test --tests '*LiveTest'
```

## License

Apache-2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).
