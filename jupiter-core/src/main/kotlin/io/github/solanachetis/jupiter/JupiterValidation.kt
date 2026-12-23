package io.github.solanachetis.jupiter

import java.math.BigInteger
import java.net.URLEncoder

/**
 * Strict input validation and Base58 helpers preventing query-parameter injection and malformed payloads.
 */
object JupiterValidation {
    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE58_INDEXES = IntArray(128) { -1 }.apply {
        BASE58_ALPHABET.forEachIndexed { index, c -> this[c.code] = index }
    }

    /**
     * Validates that [value] is a canonical 32-byte Solana Base58 public key / mint address.
     */
    fun requireSolanaAddress(value: String, fieldName: String): String {
        val trimmed = value.trim()
        require(trimmed.length in 32..44) { "$fieldName must be a valid Solana Base58 address (length 32..44)" }
        val decoded = runCatching { decodeBase58(trimmed) }.getOrNull()
        require(decoded != null && decoded.size == 32) {
            "$fieldName must decode to a 32-byte Solana address, got '$trimmed'"
        }
        return trimmed
    }

    /**
     * Validates that [amount] is a strictly positive base-10 integer string representing atomic token units.
     */
    fun requirePositiveAtomicAmount(amount: String, fieldName: String = "amount"): String {
        val trimmed = amount.trim()
        require(trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }) {
            "$fieldName must be a positive base-10 integer string in atomic units, got '$amount'"
        }
        val parsed = BigInteger(trimmed)
        require(parsed > BigInteger.ZERO) { "$fieldName must be greater than 0" }
        return parsed.toString()
    }

    fun requireSlippageBps(slippageBps: Int) {
        require(slippageBps in 0..10_000) {
            "slippageBps must be between 0 and 10000 (0%..100%), got $slippageBps"
        }
    }

    fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    fun encodeBase58(input: ByteArray): String {
        if (input.isEmpty()) return ""
        var zeros = 0
        while (zeros < input.size && input[zeros].toInt() == 0) zeros++

        val copy = input.copyOf()
        val encoded = CharArray(copy.size * 2)
        var outputStart = encoded.size
        var inputStart = zeros

        while (inputStart < copy.size) {
            encoded[--outputStart] = BASE58_ALPHABET[divmod(copy, inputStart, 256, 58).toInt()]
            if (copy[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < encoded.size && encoded[outputStart] == BASE58_ALPHABET[0]) outputStart++
        repeat(zeros) { encoded[--outputStart] = BASE58_ALPHABET[0] }
        return String(encoded, outputStart, encoded.size - outputStart)
    }

    fun decodeBase58(input: String): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val input58 = ByteArray(input.length)
        for (i in input.indices) {
            val c = input[i]
            val digit = if (c.code < 128) BASE58_INDEXES[c.code] else -1
            require(digit >= 0) { "Invalid Base58 character '$c' at index $i" }
            input58[i] = digit.toByte()
        }
        var zeros = 0
        while (zeros < input58.size && input58[zeros].toInt() == 0) zeros++

        val decoded = ByteArray(input.length)
        var outputStart = decoded.size
        var inputStart = zeros

        while (inputStart < input58.size) {
            decoded[--outputStart] = divmod(input58, inputStart, 58, 256)
            if (input58[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < decoded.size && decoded[outputStart].toInt() == 0) outputStart++
        return decoded.copyOfRange(outputStart - zeros, decoded.size)
    }

    private fun divmod(number: ByteArray, firstDigit: Int, base: Int, divisor: Int): Byte {
        var remainder = 0
        for (i in firstDigit until number.size) {
            val digit = number[i].toInt() and 0xFF
            val temp = remainder * base + digit
            number[i] = (temp / divisor).toByte()
            remainder = temp % divisor
        }
        return remainder.toByte()
    }
}
