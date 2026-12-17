package com.statsig.sdk

import com.google.gson.Gson
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal class ErrorBoundary(private val apiKey: String, private val options: StatsigOptions, private val statsigMetadata: StatsigMetadata) {
    internal var uri = URI("https://statsigapi.net/v1/sdk_exception")
    private val seen = HashSet<String>()
    private val maxInfoLength = 3000
    private val client: OkHttpClient by lazy {
        OkHttpClient()
    }
    internal var diagnostics: Diagnostics? = null
    private val coroutineScope = CoroutineScope(this.getNoopExceptionHandler() + Dispatchers.IO)

    private companion object {
        val MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    fun <T> swallowSync(tag: String, task: () -> T) {
        try {
            task()
        } catch (ex: Throwable) {
            onException(tag, ex)
        }
    }

    suspend fun swallow(tag: String, task: suspend () -> Unit) {
        capture(tag, task, {
            // no op
        })
    }

    fun getUrl(): String {
        return uri.toString()
    }

    // A URL path segment can mix literal characters and percent escapes.
    private val encodedComponent by lazy {
        val pattern = apiKey.codePoints().toArray().joinToString("") { code ->
            val literal = String(Character.toChars(code))
            val escaped = literal.toByteArray(StandardCharsets.UTF_8).joinToString("") { "%%%02X".format(it) }
            val space = if (literal == " ") "|[+]" else ""
            "(?:${Regex.escape(literal)}|$escaped$space)"
        }
        Regex(pattern, RegexOption.IGNORE_CASE)
    }

    internal fun redact(value: String): String {
        if (apiKey.isEmpty()) return redactCredentialPaths(value)
        val encoded = URLEncoder.encode(apiKey, StandardCharsets.UTF_8.toString())
        val jsonEncoded = Gson().toJson(apiKey).removeSurrounding("\"")
        var result = value.replace(apiKey, "[REDACTED]")
        result = result.replace(jsonEncoded, "[REDACTED]")
        for (variant in listOf(encoded, encoded.replace("+", "%20"))) {
            result = result.replace(Regex(Regex.escape(variant), RegexOption.IGNORE_CASE), "[REDACTED]")
        }
        if ('%' in result) {
            result = encodedComponent.replace(result, "[REDACTED]")
        }
        return redactCredentialPaths(result)
    }

    internal fun diagnosticJson(value: Any): String {
        val gson = Utils.getGson()
        return gson.toJson(redactJson(gson.toJsonTree(value)))
    }

    private fun redactJson(value: com.google.gson.JsonElement): com.google.gson.JsonElement = when {
        value.isJsonObject -> com.google.gson.JsonObject().also { result ->
            value.asJsonObject.entrySet().forEach { (key, child) -> result.add(redact(key), redactJson(child)) }
        }
        value.isJsonArray -> com.google.gson.JsonArray().also { result ->
            value.asJsonArray.forEach { result.add(redactJson(it)) }
        }
        value.isJsonPrimitive && value.asJsonPrimitive.isString -> com.google.gson.JsonPrimitive(redact(value.asString))
        else -> value.deepCopy()
    }

    private fun redactCredentialPaths(value: String): String = value.replace(
        Regex("(/download_config_specs/)[^/?\\s\"']+", RegexOption.IGNORE_CASE),
    ) { match ->
        val suffix = if (match.value.endsWith(".json")) ".json" else ""
        "${match.groupValues[1]}[REDACTED]$suffix"
    }

    private fun encodeReportInfo(info: String): String {
        val encoded = URLEncoder.encode(info, StandardCharsets.UTF_8.toString())
        if (encoded.length <= maxInfoLength) return encoded

        // Keep complete %HH escapes and back up if the first excluded byte
        // is a UTF-8 continuation byte (0x80 through 0xBF).
        val escape = encoded.lastIndexOf('%', maxInfoLength - 1)
        var end = if (escape > maxInfoLength - 3) escape else maxInfoLength
        while (end >= 3 && encoded[end] == '%' && encoded[end + 1] in "89AB") {
            end -= 3
        }
        return encoded.substring(0, end)
    }

    private fun getNoopExceptionHandler(): CoroutineExceptionHandler {
        return CoroutineExceptionHandler { _, _ ->
            // No-op
        }
    }

    suspend fun <T> capture(tag: String, task: suspend () -> T, recover: suspend () -> T, configName: String? = null): T {
        var markerID: String? = null
        var keyType: KeyType? = null
        return try {
            keyType = KeyType.convertFromString(tag)
            markerID = markStart(keyType, configName)
            val result = task()
            markEnd(keyType, true, configName, markerID)
            return result
        } catch (ex: Throwable) {
            onException(tag, ex, configName)
            markEnd(keyType, false, configName, markerID)
            recover()
        }
    }

    fun <T> captureSync(tag: String, task: () -> T, recover: () -> T, configName: String? = null): T {
        return try {
            task()
        } catch (ex: Throwable) {
            onException(tag, ex, configName)
            recover()
        }
    }

    internal fun logException(tag: String, ex: Throwable, configName: String? = null, extraInfo: String? = null, bypassDedupe: Boolean = false) {
        try {
            coroutineScope.launch {
                if (options.localMode || options.disableAllLogging) {
                    return@launch
                }
                if (!bypassDedupe && seen.contains(ex.javaClass.name)) {
                    return@launch
                }
                seen.add(ex.javaClass.name)

                val info = redact(ex.stackTraceToString())
                options.customLogger.debug(redact("Statsig Caught Exception: $tag: ${ex.javaClass.name}\n $info "))

                val safeInfo = encodeReportInfo(info)
                val gson = Gson()
                val bodyFields = com.google.gson.JsonObject().apply {
                    addProperty("tag", redact(tag))
                    addProperty("exception", redact(ex.javaClass.name))
                    addProperty("info", safeInfo)
                    add("statsigMetadata", redactJson(gson.fromJson(statsigMetadata.asJson(), com.google.gson.JsonElement::class.java)))
                    addProperty("configName", redact(configName.toString()))
                    add("statsigOptions", redactJson(gson.toJsonTree(options.getLoggingCopy())))
                    // The exception endpoint rejects the entire report if extra is not an object.
                    val extra = try {
                        gson.fromJson(extraInfo, com.google.gson.JsonElement::class.java)
                    } catch (_: com.google.gson.JsonParseException) {
                        null
                    }
                    if (extra?.isJsonObject == true) {
                        add("extra", redactJson(extra))
                    }
                }
                val body = gson.toJson(bodyFields)
                val req =
                    Request.Builder()
                        .url(getUrl())
                        .header("STATSIG-API-KEY", apiKey)
                        .post(body.toRequestBody(MEDIA_TYPE))
                        .build()

                client.newCall(req).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        // No-op
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // No-op
                        response.close() // Ensure response is closed to free resources
                    }
                })
            }
        } catch (_: Throwable) {
            // no-op
        }
    }

    private fun onException(tag: String, ex: Throwable, configName: String? = null) {
        if (ex is StatsigIllegalStateException ||
            ex is StatsigUninitializedException
        ) {
            throw ex
        }

        logException(tag, ex, configName)
    }

    private fun markStart(keyType: KeyType?, configName: String?): String? {
        if (diagnostics == null || keyType == null) {
            return null
        }
        return diagnostics?.markStart(keyType, context = ContextType.API_CALL, additionalMarker = Marker(configName = configName))
    }

    private fun markEnd(keyType: KeyType?, success: Boolean, configName: String?, markerID: String?) {
        if (diagnostics == null || keyType == null) {
            return
        }
        diagnostics?.markEnd(
            keyType,
            success,
            context = ContextType.API_CALL,
            additionalMarker = Marker(markerID = markerID, configName = configName),
        )
    }
}
