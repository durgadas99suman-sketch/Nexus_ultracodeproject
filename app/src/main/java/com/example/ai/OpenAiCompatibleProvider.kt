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
 * Supports OpenAI, Groq, and any OpenAI-compatible REST + SSE endpoint.
 *
 * Audit fixes: base URL / key validated up-front (no IllegalArgumentException crash path), every network path is
 * cancellable (collector cancel / Emergency Stop actually close the socket), all non-cancellation exceptions are
 * converted to error results instead of escaping into the caller's scope, and empty model replies are reported.
 */
class OpenAiCompatibleProvider(
    override val providerType: AiProviderType,
    private val client: OkHttpClient
) : AiProvider {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val requiresKey: Boolean get() = providerType != AiProviderType.OPENAI_COMPATIBLE

    private fun Request.Builder.withAuth(apiKey: String): Request.Builder = apply {
        if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer ${apiKey.trim()}")
    }

    override suspend fun testConnection(config: ProviderConfig, apiKey: String): ConnectionTestResult {
        if (apiKey.isBlank() && requiresKey) {
            return ConnectionTestResult(
                success = false,
                latencyMs = 0,
                message = "API key is empty. Enter a valid ${providerType.displayName} API key."
            )
        }
        val base = when (val pre = ProviderSupport.preflight(providerType.displayName, requiresKey, apiKey, config.baseUrl)) {
            is Preflight.Fail -> return ConnectionTestResult(false, 0, pre.message)
            is Preflight.Ok -> pre.baseUrl
        }
        val start = System.currentTimeMillis()
        val call = try {
            client.newCall(Request.Builder().url("$base/models").get().withAuth(apiKey).build())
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
                            message = "${providerType.displayName} connected (${elapsed}ms). Model target: ${config.model}.",
                            httpCode = response.code
                        )
                    } else {
                        ConnectionTestResult(
                            success = false,
                            latencyMs = elapsed,
                            message = AiErrorFormatter.formatHttpError(
                                providerType.displayName,
                                response.code,
                                extractApiError(body)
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
                message = "Network error reaching ${providerType.displayName}: ${e.message ?: "Connection failed"}"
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
        val base = when (val pre = ProviderSupport.preflight(providerType.displayName, requiresKey, apiKey, config.baseUrl)) {
            is Preflight.Fail -> {
                send(AiStreamEvent.Error(pre.message))
                return@channelFlow
            }
            is Preflight.Ok -> pre.baseUrl
        }

        val payload = JsonUtil.toJson(
            buildChatPayload(config, messages, stream = config.streamingEnabled, jsonMode = false)
        )
        val call = try {
            client.newCall(
                Request.Builder()
                    .url("$base/chat/completions")
                    .post(payload.toRequestBody(jsonMediaType))
                    .addHeader("Accept", "text/event-stream")
                    .withAuth(apiKey)
                    .build()
            )
        } catch (e: IllegalArgumentException) {
            send(AiStreamEvent.Error("Invalid request configuration: ${e.message ?: "bad URL or header"}"))
            return@channelFlow
        }
        EmergencyStopController.registerCall(call)

        // Cancelling the collector cancels this producer; this watcher turns that into an HTTP cancel so the
        // blocking read below is interrupted immediately instead of draining the whole stream.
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
                                extractApiError(errBody)
                            ),
                            response.code
                        )
                    )
                    return@channelFlow
                }

                if (!config.streamingEnabled) {
                    val raw = response.body?.string().orEmpty()
                    val text = extractNonStreamContent(raw)
                    if (text.isBlank()) {
                        send(AiStreamEvent.Error("${providerType.displayName} returned an empty response."))
                    } else {
                        send(AiStreamEvent.Delta(text))
                        send(AiStreamEvent.Completed(text))
                    }
                    return@channelFlow
                }

                val source = response.body?.source()
                if (source == null) {
                    send(AiStreamEvent.Error("Empty response stream from ${providerType.displayName}."))
                    return@channelFlow
                }

                val accumulated = StringBuilder()
                while (!source.exhausted() && !EmergencyStopController.isStopped) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val delta = extractStreamDelta(data)
                    if (delta.isNotEmpty()) {
                        accumulated.append(delta)
                        send(AiStreamEvent.Delta(delta))
                    }
                }
                if (EmergencyStopController.isStopped) {
                    send(AiStreamEvent.Error("Stream aborted by Emergency Stop."))
                } else {
                    send(AiStreamEvent.Completed(accumulated.toString()))
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // collector gone / job cancelled: propagate, do not try to emit
            val msg = if (EmergencyStopController.isStopped) {
                "Request cancelled by Emergency Stop."
            } else {
                "Stream failed for ${providerType.displayName}: ${e.message ?: "Network error"}"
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
        val base = when (val pre = ProviderSupport.preflight(providerType.displayName, requiresKey, apiKey, config.baseUrl)) {
            is Preflight.Fail -> throw AiProviderException(pre.message)
            is Preflight.Ok -> pre.baseUrl
        }

        val payload = JsonUtil.toJson(buildChatPayload(config, messages, stream = false, jsonMode = jsonMode))
        val call = try {
            client.newCall(
                Request.Builder()
                    .url("$base/chat/completions")
                    .post(payload.toRequestBody(jsonMediaType))
                    .withAuth(apiKey)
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
                                extractApiError(body)
                            ),
                            response.code
                        )
                    }
                    extractNonStreamContent(body).ifBlank {
                        throw AiProviderException("${providerType.displayName} returned an empty response.")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiProviderException) {
            throw e
        } catch (e: Exception) {
            throw AiProviderException(
                "Network error calling ${providerType.displayName}: ${e.message ?: "Connection error"}",
                cause = e
            )
        } finally {
            EmergencyStopController.unregisterCall(call)
        }
    }

    internal fun buildChatPayload(
        config: ProviderConfig,
        messages: List<AiChatMessage>,
        stream: Boolean,
        jsonMode: Boolean
    ): Map<String, Any?> {
        val messageList = messages.map { msg ->
            val content: Any = if (msg.screenshotBase64Jpeg != null && config.provider.supportsVision) {
                listOf(
                    mapOf("type" to "text", "text" to msg.content),
                    mapOf(
                        "type" to "image_url",
                        "image_url" to mapOf("url" to "data:image/jpeg;base64,${msg.screenshotBase64Jpeg}")
                    )
                )
            } else {
                msg.content
            }
            mapOf(
                "role" to msg.role.name.lowercase(),
                "content" to content
            )
        }
        return buildMap {
            put("model", config.model)
            put("messages", messageList)
            put("stream", stream)
            put("temperature", 0.2)
            if (jsonMode && providerType != AiProviderType.OPENAI_COMPATIBLE) {
                put("response_format", mapOf("type" to "json_object"))
            }
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        internal fun extractStreamDelta(jsonLine: String): String = runCatching {
            val root = JsonUtil.parseObject(jsonLine)
            val choices = root.optList("choices") ?: return ""
            val first = choices.firstOrNull() as? Map<String, Any?> ?: return ""
            val delta = first.optMap("delta") ?: return ""
            delta.optString("content", "")
        }.getOrDefault("")

        @Suppress("UNCHECKED_CAST")
        internal fun extractNonStreamContent(jsonBody: String): String = runCatching {
            val root = JsonUtil.parseObject(jsonBody)
            val choices = root.optList("choices") ?: return ""
            val first = choices.firstOrNull() as? Map<String, Any?> ?: return ""
            val msg = first.optMap("message") ?: return ""
            msg.optString("content", "")
        }.getOrDefault("")

        internal fun extractApiError(jsonBody: String): String? = runCatching {
            val root = JsonUtil.parseObject(jsonBody)
            root.optMap("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: root.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
