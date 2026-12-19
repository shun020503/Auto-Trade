package com.example.mybot.core.network

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.RemoteCloudStatus
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale

/**
 * Pure OkHttp client for Tier 3 24/7 Remote Cloud/VPS Python Quant Engine control & telemetry.
 *
 * Supports:
 * - `GET /api/remote/health`
 * - `GET /api/remote/state`
 * - `POST /api/remote/action`
 *
 * Authenticates via `X-Quant-Token` header when `apiToken` is configured; zero silent catches
 * and zero hardcoded credentials or LAN IP addresses.
 */
class RemoteCloudEngineClient(
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger
) {
    companion object {
        private const val FEATURE = "CLOUD"
        private const val LAYER = "CLIENT"
        private const val TOKEN_HEADER = "X-Quant-Token"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun normalizeServerUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }
    }

    suspend fun checkHealth(config: RemoteCloudConfig): AppResult<RemoteCloudStatus> =
        withContext(dispatchers.io) {
            val baseUrl = normalizeServerUrl(config.serverUrl)
            if (baseUrl.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "Remote Cloud serverUrl is blank",
                        userMessage = "Vui lòng nhập URL máy chủ Cloud/VPS (vd: https://bot.yourdomain.com)."
                    )
                )
            }

            val healthResult = executeJsonGet("$baseUrl/api/remote/health", config.apiToken, "health")
            if (healthResult is AppResult.Failure) {
                return@withContext healthResult
            }
            val healthJson = (healthResult as AppResult.Success).data
            val baseStatus = parseStatusJson(healthJson, baseUrl)

            // Optionally enrich with /api/remote/state so equity, PnL, and position counts are fresh
            val stateResult = executeJsonGet("$baseUrl/api/remote/state", config.apiToken, "state")
            if (stateResult is AppResult.Success) {
                return@withContext AppResult.Success(mergeStateJson(baseStatus, stateResult.data, baseUrl))
            }
            AppResult.Success(baseStatus)
        }

    suspend fun fetchState(config: RemoteCloudConfig): AppResult<RemoteCloudStatus> =
        withContext(dispatchers.io) {
            val baseUrl = normalizeServerUrl(config.serverUrl)
            if (baseUrl.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "Remote Cloud serverUrl is blank",
                        userMessage = "Chưa cấu hình URL máy chủ Cloud/VPS."
                    )
                )
            }

            when (val res = executeJsonGet("$baseUrl/api/remote/state", config.apiToken, "state")) {
                is AppResult.Success -> AppResult.Success(parseStatusJson(res.data, baseUrl))
                is AppResult.Failure -> res
            }
        }

    suspend fun sendAction(
        config: RemoteCloudConfig,
        action: String,
        payload: Map<String, Any?> = emptyMap()
    ): AppResult<RemoteCloudStatus> = withContext(dispatchers.io) {
        val baseUrl = normalizeServerUrl(config.serverUrl)
        if (baseUrl.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Remote Cloud serverUrl is blank",
                    userMessage = "Chưa cấu hình URL máy chủ Cloud/VPS."
                )
            )
        }
        val cleanAction = action.trim()
        if (cleanAction.isEmpty()) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Remote Cloud action is blank",
                    userMessage = "Lệnh điều khiển Cloud/VPS không hợp lệ."
                )
            )
        }

        val url = "$baseUrl/api/remote/action"
        val bodyObj = JSONObject().apply {
            put("action", cleanAction)
            for ((k, v) in payload) {
                if (v != null) put(k, v)
            }
        }

        try {
            val req = buildRequestBuilder(url, config.apiToken)
                .post(bodyObj.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "CLOUD_HTTP_${resp.code}",
                            technicalMessage = "Remote Cloud action rejected HTTP ${resp.code}",
                            userMessage = "Sai API Token xác thực máy chủ Cloud/VPS (HTTP ${resp.code})."
                        )
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext AppResult.Failure(
                        AppError.NetworkError(
                            errorCode = "CLOUD_HTTP_${resp.code}",
                            technicalMessage = "Remote Cloud action HTTP ${resp.code}: ${text.take(140)}",
                            userMessage = "Máy chủ Cloud/VPS từ chối lệnh '$cleanAction' (HTTP ${resp.code}).",
                            httpCode = resp.code
                        )
                    )
                }
                val json = parseJsonObjectSafe(text)
                AppResult.Success(parseStatusJson(json, baseUrl))
            }
        } catch (t: Throwable) {
            logger.w(
                FEATURE,
                LAYER,
                "Remote Cloud action request failed",
                context = mapOf("action" to cleanAction, "url" to baseUrl),
                throwable = t
            )
            AppResult.Failure(
                AppError.NetworkError(
                    errorCode = "CLOUD_UNREACHABLE",
                    technicalMessage = "Remote Cloud action error ($url): ${t.message}",
                    userMessage = "Không thể gửi lệnh tới Cloud/VPS: ${t.message ?: "Mất kết nối mạng"}",
                    cause = t
                )
            )
        }
    }

    private fun executeJsonGet(url: String, apiToken: String, tag: String): AppResult<JSONObject> {
        return try {
            val req = buildRequestBuilder(url, apiToken).get().build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (resp.code == 401 || resp.code == 403) {
                    return AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "CLOUD_HTTP_${resp.code}",
                            technicalMessage = "Remote Cloud $tag auth rejected HTTP ${resp.code}",
                            userMessage = "Sai API Token xác thực Cloud/VPS (HTTP ${resp.code})."
                        )
                    )
                }
                if (!resp.isSuccessful) {
                    return AppResult.Failure(
                        AppError.NetworkError(
                            errorCode = "CLOUD_HTTP_${resp.code}",
                            technicalMessage = "Remote Cloud $tag HTTP ${resp.code}: ${text.take(140)}",
                            userMessage = "Máy chủ Cloud/VPS phản hồi lỗi HTTP ${resp.code}.",
                            httpCode = resp.code
                        )
                    )
                }
                AppResult.Success(parseJsonObjectSafe(text))
            }
        } catch (t: Throwable) {
            logger.w(
                FEATURE,
                LAYER,
                "Remote Cloud $tag request failed",
                context = mapOf("url" to url),
                throwable = t
            )
            AppResult.Failure(
                AppError.NetworkError(
                    errorCode = "CLOUD_UNREACHABLE",
                    technicalMessage = "Cannot reach Remote Cloud ($url): ${t.message}",
                    userMessage = "Không thể kết nối máy chủ Cloud/VPS: ${t.message ?: "Timeout"}",
                    cause = t
                )
            )
        }
    }

    private fun buildRequestBuilder(url: String, apiToken: String): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        val cleanToken = apiToken.trim()
        if (cleanToken.isNotEmpty()) {
            builder.header(TOKEN_HEADER, cleanToken)
        }
        return builder
    }

    private fun parseJsonObjectSafe(text: String): JSONObject {
        if (!text.startsWith("{")) return JSONObject()
        return try {
            JSONObject(text)
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Malformed Remote Cloud JSON body", throwable = t)
            JSONObject()
        }
    }

    private fun parseStatusJson(obj: JSONObject, baseUrl: String): RemoteCloudStatus {
        val stateObj = obj.optJSONObject("state") ?: obj
        val apiVersion = obj.optString("api_version", "")
            .ifBlank { obj.optString("apiVersion", "") }
            .ifBlank { obj.optString("version", "v1") }
        val platform = stateObj.optString("platform", "")
            .ifBlank { obj.optString("platform", "BINANCE") }
            .uppercase(Locale.US)
        val autoTrading = stateObj.optBoolean(
            "auto_trading",
            stateObj.optBoolean("autoTrading", obj.optBoolean("auto_trading", false))
        )
        val positionsArr = stateObj.optJSONArray("positions")
        val openPosCount = when {
            stateObj.has("open_positions_count") -> stateObj.optInt("open_positions_count", 0)
            stateObj.has("openPositionsCount") -> stateObj.optInt("openPositionsCount", 0)
            positionsArr != null -> positionsArr.length()
            obj.has("open_positions_count") -> obj.optInt("open_positions_count", 0)
            else -> 0
        }.coerceAtLeast(0)

        val equity = optFiniteDouble(
            stateObj,
            "total_equity_usd",
            "totalEquityUsd",
            "equity",
            "balance"
        ) ?: optFiniteDouble(obj, "total_equity_usd", "totalEquityUsd", "equity", "balance") ?: 0.0

        val unrealizedPnl = optFiniteDouble(
            stateObj,
            "unrealized_pnl_usd",
            "unrealizedPnlUsd",
            "unrealized_pnl"
        ) ?: optFiniteDouble(obj, "unrealized_pnl_usd", "unrealizedPnlUsd", "unrealized_pnl") ?: 0.0

        val mt5Connected = stateObj.optBoolean(
            "mt5_exness_connected",
            stateObj.optBoolean(
                "mt5ExnessConnected",
                obj.optBoolean("mt5_exness_connected", obj.optBoolean("mt5_connected", false))
            )
        )

        val autoTag = if (autoTrading) "AutoBot BẬT" else "AutoBot TẮT"
        val defaultMsg = "✅ Đã kết nối Cloud/VPS ($baseUrl) • $platform • $openPosCount vị thế • $autoTag"
        val customMsg = obj.optString("message_vi", "").ifBlank { obj.optString("messageVi", "") }

        return RemoteCloudStatus(
            reachable = true,
            apiVersion = apiVersion,
            platform = platform,
            autoTrading = autoTrading,
            openPositionsCount = openPosCount,
            totalEquityUsd = equity,
            unrealizedPnlUsd = unrealizedPnl,
            mt5ExnessConnected = mt5Connected,
            messageVi = customMsg.ifBlank { defaultMsg }
        )
    }

    private fun mergeStateJson(
        base: RemoteCloudStatus,
        stateJson: JSONObject,
        baseUrl: String
    ): RemoteCloudStatus {
        val parsedState = parseStatusJson(stateJson, baseUrl)
        val stateNested = stateJson.optJSONObject("state") ?: stateJson
        val explicitStatePlatform = stateNested.optString("platform", "")
            .ifBlank { stateJson.optString("platform", "") }
            .trim()
            .uppercase(Locale.US)
        val effectiveVersion = base.apiVersion.ifBlank { parsedState.apiVersion }
        val effectivePlatform = explicitStatePlatform.ifBlank { base.platform.ifBlank { parsedState.platform } }
        val autoOn = parsedState.autoTrading || base.autoTrading
        val openCount = maxOf(parsedState.openPositionsCount, base.openPositionsCount)
        val equity = if (parsedState.totalEquityUsd > 0.0) parsedState.totalEquityUsd else base.totalEquityUsd
        val pnl = if (parsedState.unrealizedPnlUsd != 0.0) parsedState.unrealizedPnlUsd else base.unrealizedPnlUsd
        val mt5Ok = parsedState.mt5ExnessConnected || base.mt5ExnessConnected
        val autoTag = if (autoOn) "AutoBot BẬT" else "AutoBot TẮT"
        return RemoteCloudStatus(
            reachable = true,
            apiVersion = effectiveVersion,
            platform = effectivePlatform,
            autoTrading = autoOn,
            openPositionsCount = openCount,
            totalEquityUsd = equity,
            unrealizedPnlUsd = pnl,
            mt5ExnessConnected = mt5Ok,
            messageVi = "✅ Kết nối Cloud/VPS 24/7 thành công ($effectivePlatform • $openCount vị thế • $autoTag)"
        )
    }

    private fun optFiniteDouble(obj: JSONObject, vararg keys: String): Double? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val v = obj.optDouble(key, Double.NaN)
            if (v.isFinite()) return v
        }
        return null
    }
}
