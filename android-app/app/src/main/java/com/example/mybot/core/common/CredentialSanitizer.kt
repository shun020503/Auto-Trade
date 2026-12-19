package com.example.mybot.core.common

import com.example.mybot.core.contracts.PlatformCredentials

/**
 * Pure-Kotlin Single Source of Truth (SSOT) sanitizer and structural validator
 * for exchange API credentials pasted from mobile clipboards.
 *
 * Strips accidental whitespace, line breaks, surrounding quotes, and invisible
 * zero-width / non-breaking Unicode characters that otherwise trigger Binance `-2015`/`-2014`.
 */
object CredentialSanitizer {

    private val INVISIBLE_AND_SPACE_REGEX = Regex("""[\s\u200B\u200C\u200D\uFEFF\u00A0]+""")
    private val SURROUNDING_QUOTES_REGEX = Regex("""^["'`]+|["'`]+$""")

    /**
     * Cleans an API key / secret token pasted from clipboard while preserving exact
     * case-sensitive key characters.
     */
    fun sanitizeToken(raw: String): String {
        if (raw.isEmpty()) return ""
        val trimmed = raw.trim()
        // Keep PEM blocks intact so callers can explicitly diagnose RSA/Ed25519 keys
        if (isPemPrivateKey(trimmed)) return trimmed
        val unquoted = SURROUNDING_QUOTES_REGEX.replace(trimmed, "")
        return INVISIBLE_AND_SPACE_REGEX.replace(unquoted, "")
    }

    /**
     * Detects PEM-encoded RSA or Ed25519 private keys that are incompatible with
     * Binance HMAC-SHA256 signing.
     */
    fun isPemPrivateKey(raw: String): Boolean {
        val upper = raw.uppercase()
        return upper.contains("-----BEGIN") || upper.contains("PRIVATE KEY-----")
    }

    /**
     * Sanitizes a [PlatformCredentials] bundle before verification or encryption.
     * Preserves intentional spaces in MT5 passwords/server names while cleaning crypto tokens.
     */
    fun sanitize(creds: PlatformCredentials): PlatformCredentials = creds.copy(
        apiKey = sanitizeToken(creds.apiKey),
        apiSecret = sanitizeToken(creds.apiSecret),
        passphrase = creds.passphrase.trim(),
        mt5Login = creds.mt5Login.trim(),
        mt5Password = creds.mt5Password.trim(),
        mt5Server = creds.mt5Server.trim(),
        mt5BridgeUrl = creds.mt5BridgeUrl.trim()
    )
}
