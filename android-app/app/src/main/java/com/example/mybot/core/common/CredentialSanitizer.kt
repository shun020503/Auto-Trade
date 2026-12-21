package com.example.mybot.core.common

import com.example.mybot.core.contracts.PlatformCredentials
import java.util.Locale

/**
 * Pure-Kotlin Single Source of Truth (SSOT) sanitizer, secret masker, and structural validator
 * for exchange API credentials pasted from mobile clipboards.
 *
 * Strips accidental whitespace, line breaks, surrounding quotes, and invisible
 * zero-width / non-breaking Unicode characters that otherwise trigger Binance `-2015`/`-2014`,
 * and masks sensitive tokens (`mt5ApiToken`, `auth-token`, `Bearer ...`) cleanly.
 */
object CredentialSanitizer {

    const val REDACTED_MASK = "****REDACTED****"

    private val INVISIBLE_AND_SPACE_REGEX = Regex("""[\s\u200B\u200C\u200D\uFEFF\u00A0]+""")
    private val SURROUNDING_QUOTES_REGEX = Regex("""^["'`]+|["'`]+$""")
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)\b(mt5[_-]?api[_-]?token|auth[_-]?token|api[_-]?key|api[_-]?secret|secret|passphrase|password|mt5password|signature|token|x-mbx-apikey|authorization)\b(["']?\s*[=:]\s*["']?)((?:Bearer\s+)?[^"'\s,&}\]]+)"""
    )
    private val BEARER_TOKEN_REGEX = Regex(
        """(?i)\bBearer\s+(?!\*{4}REDACTED\*{4})[A-Za-z0-9._\-+/=]{6,}"""
    )

    /**
     * Cleans an API key / secret token pasted from clipboard while preserving exact
     * case-sensitive key characters.
     */
    fun sanitizeToken(raw: String): String {
        if (raw.isEmpty()) return ""
        val trimmed = raw.trim()
        // Keep PEM blocks intact so callers can explicitly diagnose RSA/Ed25519 keys
        if (isPemPrivateKey(trimmed)) return trimmed
        val stripped = INVISIBLE_AND_SPACE_REGEX.replace(trimmed, "")
        val unquoted = SURROUNDING_QUOTES_REGEX.replace(stripped, "")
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
        mt5BridgeUrl = creds.mt5BridgeUrl.trim(),
        mt5ApiToken = sanitizeToken(creds.mt5ApiToken),
        mt5AccountId = creds.mt5AccountId.trim(),
        mt5Region = creds.mt5Region.trim().lowercase(Locale.US).ifBlank { "london" }
    )

    /**
     * Masks sensitive token/header occurrences (`mt5ApiToken`, `auth-token`, `Bearer ...`, etc.)
     * in free-form diagnostic strings or exception messages.
     */
    fun maskSensitiveText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = BEARER_TOKEN_REGEX.replace(raw, "Bearer $REDACTED_MASK")
        out = SENSITIVE_KV_REGEX.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED_MASK"
        }
        return out
    }
}
