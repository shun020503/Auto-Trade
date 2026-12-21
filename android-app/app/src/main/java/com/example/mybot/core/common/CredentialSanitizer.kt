package com.example.mybot.core.common

import com.example.mybot.core.contracts.PlatformCredentials

/**
 * Pure-Kotlin Single Source of Truth (SSOT) sanitizer, secret masker, and structural validator
 * for exchange API credentials pasted from mobile clipboards.
 *
 * Strips accidental whitespace, line breaks, surrounding quotes, and invisible
 * zero-width / non-breaking Unicode characters that otherwise trigger Binance `-2015`/`-2014`,
 * preserves PEM Ed25519 private keys & Bearer tokens cleanly for Exness Direct API,
 * and masks sensitive tokens/headers (`exn-api-key`, `exn-sign`, `exn-data`, `private_key`, `Bearer ...`).
 */
object CredentialSanitizer {

    const val REDACTED_MASK = "****REDACTED****"

    private val INVISIBLE_ONLY_REGEX = Regex("""[\u200B\u200C\u200D\uFEFF]+""")
    private val INVISIBLE_AND_SPACE_REGEX = Regex("""[\s\u200B\u200C\u200D\uFEFF\u00A0]+""")
    private val SURROUNDING_QUOTES_REGEX = Regex("""^["'`]+|["'`]+$""")
    private val PEM_BLOCK_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
        RegexOption.IGNORE_CASE
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)\b(mt5[_-]?api[_-]?token|auth[_-]?token|api[_-]?key|api[_-]?secret|exn[_-]?api[_-]?key|exn[_-]?sign|exn[_-]?data|private[_-]?key|secret|passphrase|password|mt5password|signature|token|x-mbx-apikey|authorization)\b(["']?\s*[=:]\s*["']?)((?:Bearer\s+)?[^"'\s,&}\]]+)"""
    )
    private val BEARER_TOKEN_REGEX = Regex(
        """(?i)\bBearer\s+(?!\*{4}REDACTED\*{4})[A-Za-z0-9._\-+/=]{6,}"""
    )

    /**
     * Cleans an API key / secret token pasted from clipboard while preserving exact
     * case-sensitive key characters, intact PEM private key blocks, and `Bearer <token>` prefixes.
     */
    fun sanitizeToken(raw: String): String {
        if (raw.isEmpty()) return ""
        val noInvisible = INVISIBLE_ONLY_REGEX.replace(raw, "")
        val trimmed = SURROUNDING_QUOTES_REGEX.replace(noInvisible.trim(), "").trim()
        // Keep PEM blocks intact so Ed25519 signing (Exness) and Binance key diagnostics work cleanly
        if (isPemPrivateKey(trimmed)) return trimmed
        if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
            val body = trimmed.substring(7)
            val strippedBody = INVISIBLE_AND_SPACE_REGEX.replace(body, "")
            val unquotedBody = SURROUNDING_QUOTES_REGEX.replace(strippedBody, "")
            val cleanBody = INVISIBLE_AND_SPACE_REGEX.replace(unquotedBody, "")
            return if (cleanBody.isEmpty()) "" else "Bearer $cleanBody"
        }
        val stripped = INVISIBLE_AND_SPACE_REGEX.replace(trimmed, "")
        val unquoted = SURROUNDING_QUOTES_REGEX.replace(stripped, "")
        return INVISIBLE_AND_SPACE_REGEX.replace(unquoted, "")
    }

    /**
     * Detects PEM-encoded RSA or Ed25519 private keys.
     */
    fun isPemPrivateKey(raw: String): Boolean {
        val upper = raw.uppercase()
        return upper.contains("-----BEGIN") || upper.contains("PRIVATE KEY-----")
    }

    /**
     * Sanitizes a [PlatformCredentials] bundle before verification or encryption.
     * Preserves intentional spaces in MT5 passwords/server names and intact PEM keys for Exness.
     */
    fun sanitize(creds: PlatformCredentials): PlatformCredentials = creds.copy(
        apiKey = sanitizeToken(creds.apiKey),
        apiSecret = sanitizeToken(creds.apiSecret),
        passphrase = creds.passphrase.trim(),
        mt5Login = creds.mt5Login.trim(),
        mt5Password = creds.mt5Password.trim(),
        mt5Server = creds.mt5Server.trim(),
        mt5BridgeUrl = creds.mt5BridgeUrl.trim(),
        exnessSymbolSuffix = creds.exnessSymbolSuffix.trim().take(8),
        exnessAccountId = creds.exnessAccountId.trim(),
        exnessBaseUrl = creds.exnessBaseUrl.trim().ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL },
        exnessWsBaseUrl = creds.exnessWsBaseUrl.trim()
    )

    /**
     * Masks sensitive token/header occurrences (`exn-api-key`, `exn-sign`, `exn-data`,
     * `private_key`, `privatekey`, `auth-token`, `Bearer ...`, PEM blocks, etc.)
     * in free-form diagnostic strings or exception messages.
     */
    fun maskSensitiveText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = PEM_BLOCK_REGEX.replace(raw, REDACTED_MASK)
        out = BEARER_TOKEN_REGEX.replace(out, "Bearer $REDACTED_MASK")
        out = SENSITIVE_KV_REGEX.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED_MASK"
        }
        return out
    }
}
