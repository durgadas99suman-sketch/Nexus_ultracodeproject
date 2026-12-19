package com.example.ai

import com.example.security.EmergencyStopController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Direct BYOK Google Gemini REST & SSE streaming client.
 *
 * Audit fixes: the API key is sent in the `x-goog-api-key` header, never in the URL query string (URLs end up in
 * exception messages, proxies and crash reports); model ids are validated before being placed in the path; every
 * network path is cancellable; blocked/empty answers produce a descriptive error instead of "".
 */
class GeminiProvider(
    private val client: OkHttpClient
) : AiProvider {

    override val providerType: AiProviderType = AiProviderType.GEMINI
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun Request.Builder.withKey(apiKey: String): Request.Builder = addHeader(API_KEY_HEADER, apiKey.trim())

    override suspend fun testConnection(config: ProviderConfig, apiKey: String): ConnectionTestResult {
        if (apiKey.isBlank()) {
            return ConnectionTestResult(success = false, latencyMs = 0, message = "Missing Gemini API key.")
        }
        val base = when (val pre = ProviderSupport.preflight("Gemini", true, apiKey, config.baseUrl)) {
            is Preflight.Fail -> return ConnectionTestResult(false, 0, pre.message)
            is Preflight.Ok -> pre.baseUrl
        }
        val model = ProviderSupport.sanitizeGeminiModel(config.model)
            ?: return ConnectionTestResult(false, 0, "Invalid Gemini model id '${config.model.take(40)}'.")

        val start = System.currentTimeMillis()
        val call = try {
            client.newCall(Request.Builder().url("$base/models/$model").get().withKey(apiKey).build())
        } catch (e: IllegalArgumentException) {
            return ConnectionTestResult(false, 0, "Invalid request configuration: ${e.message ?: "bad URL or header"}")
        }
        EmergencyStopController.registerCall(call)
        return try {
            call.runCancellable { c ->
                c.execute().use { response ->
                    val elapsed = System.currentTimeMillis() - start
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        ConnectionTestResult(
                            success = true,
                            latencyMs = elapsed,
                            message = "Google Gemini connected (${elapsed}ms). Verified model: $model.",
                            httpCode = response.code
                        )
                    } else {
                        ConnectionTestResult(
                            success = false,
                            latencyMs = elapsed,
                            message = AiErrorFormatter.formatHttpError(
                                providerType.displayName,
                                response.code,
                                OpenAiCompatibleProvider.extractApiError(body)
                            ),
                            httpCode = response.code
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ConnectionTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - start,
                message = "Network error reaching Gemini API: ${e.message ?: "Connection failed"}"
            )
        } finally {
            EmergencyStopController.unregisterCall(call)
        }
    }

    override fun streamChat(
        config: ProviderConfig,
        apiKey: String,
        messages: List<AiChatMessage>
    ): Flow<AiStreamEvent> = channelFlow {
        val base = when (val pre = ProviderSupport.preflight("Google Gemini", true, apiKey, config.baseUrl)) {
            is Preflight.Fail -> {
                send(AiStreamEvent.Error(pre.message))
                return@channelFlow
            }
            is Preflight.Ok -> pre.baseUrl
        }
        val model = ProviderSupport.sanitizeGeminiModel(config.model)
        if (model == null) {
            send(AiStreamEvent.Error("Invalid Gemini model id '${config.model.take(40)}'."))
            return@channelFlow
        }

        val action = if (config.streamingEnabled) "streamGenerateContent?alt=sse" else "generateContent"
        val payload = JsonUtil.toJson(buildGeminiPayload(messages, jsonMode = false))
        val call = try {
            client.newCall(
                Request.Builder()
                    .url("$base/models/$model:$action")
                    .post(payload.toRequestBody(jsonMediaType))
                    .withKey(apiKey)
                    .build()
            )
        } catch (e: IllegalArgumentException) {
            send(AiStreamEvent.Error("Invalid request configuration: ${e.message ?: "bad URL or header"}"))
            return@channelFlow
        }
        EmergencyStopController.registerCall(call)

        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty()
                    send(
                        AiStreamEvent.Error(
                            AiErrorFormatter.formatHttpError(
                                providerType.displayName,
                                response.code,
                                OpenAiCompatibleProvider.extractApiError(errBody)
                            ),
                            response.code
                        )
                    )
                    return@channelFlow
                }

                if (!config.streamingEnabled) {
                    val body = response.body?.string().orEmpty()
                    val text = extractGeminiText(body)
                    if (text.isBlank()) {
                        send(AiStreamEvent.Error(describeEmptyReply(body)))
                    } else {
                        send(AiStreamEvent.Delta(text))
                        send(AiStreamEvent.Completed(text))
                    }
                    return@channelFlow
                }

                val source = response.body?.source()
                if (source == null) {
                    send(AiStreamEvent.Error("Empty stream returned from Gemini."))
                    return@channelFlow
                }

                val accumulated = StringBuilder()
                var lastData: String? = null
                while (!source.exhausted() && !EmergencyStopController.isStopped) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    lastData = data
                    val chunk = extractGeminiText(data)
                    if (chunk.isNotEmpty()) {
                        accumulated.append(chunk)
                        send(AiStreamEvent.Delta(chunk))
                    }
                }
                when {
                    EmergencyStopController.isStopped ->
                        send(AiStreamEvent.Error("Gemini stream cancelled by Emergency Stop."))
                    accumulated.isEmpty() && lastData != null ->
                        send(AiStreamEvent.Error(describeEmptyReply(lastData)))
                    else -> send(AiStreamEvent.Completed(accumulated.toString()))
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val msg = if (EmergencyStopController.isStopped) {
                "Request cancelled by Emergency Stop."
            } else {
                "Gemini request failed: ${e.message ?: "Network error"}"
            }
            send(AiStreamEvent.Error(msg))
        } finally {
            watcher.cancel()
            EmergencyStopController.unregisterCall(call)
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun complete(
        config: ProviderConfig,
        apiKey: String,
        messages: List<AiChatMessage>,
        jsonMode: Boolean
    ): String {
        val base = when (val pre = ProviderSupport.preflight("Google Gemini", true, apiKey, config.baseUrl)) {
            is Preflight.Fail -> throw AiProviderException(pre.message)
            is Preflight.Ok -> pre.baseUrl
        }
        val model = ProviderSupport.sanitizeGeminiModel(config.model)
            ?: throw AiProviderException("Invalid Gemini model id '${config.model.take(40)}'.")

        val payload = JsonUtil.toJson(buildGeminiPayload(messages, jsonMode = jsonMode))
        val call = try {
            client.newCall(
                Request.Builder()
                    .url("$base/models/$model:generateContent")
                    .post(payload.toRequestBody(jsonMediaType))
                    .withKey(apiKey)
                    .build()
            )
        } catch (e: IllegalArgumentException) {
            throw AiProviderException("Invalid request configuration: ${e.message ?: "bad URL or header"}", cause = e)
        }
        EmergencyStopController.registerCall(call)
        try {
            return call.runCancellable { c ->
                c.execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw AiProviderException(
                            AiErrorFormatter.formatHttpError(
                                providerType.displayName,
                                response.code,
                                OpenAiCompatibleProvider.extractApiError(body)
                            ),
                            response.code
                        )
                    }
                    extractGeminiText(body).ifBlank { throw AiProviderException(describeEmptyReply(body)) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiProviderException) {
            throw e
        } catch (e: Exception) {
            throw AiProviderException("Gemini network error: ${e.message ?: "Connection failed"}", cause = e)
        } finally {
            EmergencyStopController.unregisterCall(call)
        }
    }

    internal fun buildGeminiPayload(messages: List<AiChatMessage>, jsonMode: Boolean): Map<String, Any?> {
        val systemTexts = messages.filter { it.role == AiChatMessage.Role.SYSTEM }
            .joinToString("\n\n") { it.content }

        val contents = messages.filter { it.role != AiChatMessage.Role.SYSTEM }.map { msg ->
            val parts = buildList {
                add(mapOf("text" to msg.content))
                if (msg.screenshotBase64Jpeg != null) {
                    add(
                        mapOf(
                            "inlineData" to mapOf(
                                "mimeType" to "image/jpeg",
                                "data" to msg.screenshotBase64Jpeg
                            )
                        )
                    )
                }
            }
            mapOf(
                "role" to if (msg.role == AiChatMessage.Role.ASSISTANT) "model" else "user",
                "parts" to parts
            )
        }

        val genConfig = buildMap<String, Any?> {
            put("temperature", 0.2)
            if (jsonMode) {
                put("responseMimeType", "application/json")
            }
        }

        return buildMap {
            if (systemTexts.isNotBlank()) {
                put("systemInstruction", mapOf("parts" to listOf(mapOf("text" to systemTexts))))
            }
            put("contents", contents)
            put("generationConfig", genConfig)
        }
    }

    companion object {
        internal const val API_KEY_HEADER = "x-goog-api-key"

        @Suppress("UNCHECKED_CAST")
        internal fun extractGeminiText(jsonBody: String): String = runCatching {
            val root = JsonUtil.parseObject(jsonBody)
            val candidates = root.optList("candidates") ?: return ""
            val first = candidates.firstOrNull() as? Map<String, Any?> ?: return ""
            val content = first.optMap("content") ?: return ""
            val parts = content.optList("parts") ?: return ""
            buildString {
                parts.forEach { p ->
                    val partMap = p as? Map<String, Any?> ?: return@forEach
                    append(partMap.optString("text", ""))
                }
            }
        }.getOrDefault("")

        /** Explains WHY Gemini produced no text (safety block, token limit...) instead of failing with a bare "". */
        @Suppress("UNCHECKED_CAST")
        internal fun describeEmptyReply(jsonBody: String): String = runCatching {
            val root = JsonUtil.parseObject(jsonBody)
            val block = root.optMap("promptFeedback")?.optString("blockReason", "").orEmpty()
            val finish = (root.optList("candidates")?.firstOrNull() as? Map<String, Any?>)
                ?.optString("finishReason", "").orEmpty()
            when {
                block.isNotBlank() -> "Gemini blocked the request (reason: $block)."
                finish.isNotBlank() && finish != "STOP" -> "Gemini returned no text (finish reason: $finish)."
                else -> "Gemini returned an empty response."
            }
        }.getOrDefault("Gemini returned an empty response.")
    }
}
