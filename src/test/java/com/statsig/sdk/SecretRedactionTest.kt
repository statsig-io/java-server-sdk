package com.statsig.sdk

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLEncoder

class SecretRedactionTest {
    private val key = "secret-a+b/c ?"
    private val messages = mutableListOf<String>()
    private val logger = object : LoggerInterface {
        override fun error(message: String) { messages.add(message) }
        override fun warn(message: String) { messages.add(message) }
        override fun info(message: String) { messages.add(message) }
        override fun debug(message: String) { messages.add(message) }
        override fun setLogLevel(level: LogLevel) {}
    }
    private val options = StatsigOptions().apply { customLogger = logger }
    private val boundary = ErrorBoundary(key, options, StatsigMetadata())

    @Test
    fun cdnTimeoutRedactsHelperAndWorkerWarnings() {
        val token = "secret-test-timeout"
        val metadata = StatsigMetadata()
        val errorBoundary = ErrorBoundary(token, options, metadata)
        val worker = com.statsig.sdk.network.HTTPWorker(
            token, options, metadata, errorBoundary, SDKConfigs(),
            httpHelper = com.statsig.sdk.network.HTTPHelper(options, errorBoundary)
        )
        // Simulate a client that includes the request URL in the timeout message.
        val field = worker.javaClass.getDeclaredField("httpClient").apply { isAccessible = true }
        val client = field.get(worker) as okhttp3.OkHttpClient
        var requestedUrl = ""
        val timeoutClient = client.newBuilder().addInterceptor { chain ->
            requestedUrl = chain.request().url.toString()
            throw java.net.SocketTimeoutException("timeout at $requestedUrl")
        }.build()
        field.set(worker, timeoutClient)
        try {
            assertNull(kotlinx.coroutines.runBlocking { worker.getIDLists() })
            assertTrue(requestedUrl.endsWith("/get_id_lists/$token.json"))
            for (source in listOf("StatsigHTTPHelper", "StatsigHTTPWorker")) {
                assertTrue(messages.any { it.contains(source) && it.contains("timeout") && it.contains("[REDACTED]") })
            }
            assertFalse(messages.any { it.contains(token) })
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun startupWarningsRedactProxyAddress() {
        val token = "secret-test-proxy"
        options.endpointProxyConfigs = mapOf(
            NetworkEndpoint.ALL_ENDPOINTS to ForwardProxyConfig("invalidscheme://$token", NetworkProtocol.GRPC)
        )
        StatsigServer.create().setup(token, options)
        assertTrue(messages.any { it.contains("[REDACTED]") })
        assertFalse(messages.any { it.contains(token) })
    }

    @Test
    fun startupWarningsRedactNestedCallbackCause() {
        val token = "secret-test-callback"
        val specs = javaClass.getResource("/download_config_specs.json")!!.readText()
        options.rulesUpdatedCallback = RulesUpdatedCallback { throw IOException("callback", IOException(token)) }
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody(if (request.path!!.contains("download_config_specs")) specs else "{}")
        }
        options.api = server.url("/v1").toString()
        val driver = StatsigServer.create()
        try {
            driver.initializeAsync(token, options).get()
            assertTrue(messages.any { it.contains("[REDACTED]") })
            assertFalse(messages.any { it.contains(token) })
        } finally {
            driver.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun redactsMixedEncodingWithoutDroppingQueryTiming() {
        val endpoint = okhttp3.HttpUrl.Builder().scheme("https").host("example.test")
            .addPathSegment(key).addQueryParameter("sinceTime", "42").build()
        assertEquals(key, endpoint.pathSegments.single())
        assertEquals("https://example.test/[REDACTED]?sinceTime=42", boundary.redact(endpoint.toString()))
        assertEquals("[REDACTED]", ErrorBoundary("secret-xyz", options, StatsigMetadata()).redact("%73ecret%2Dxyz"))
    }

    @Test
    fun redactsRawEncodedRepeatedAndCredentialPaths() {
        val encoded = URLEncoder.encode(key, "UTF-8")
        val value = "status 503 $key $key $encoded /download_config_specs/unknown.json"
        val result = boundary.redact(value)
        assertFalse(result.contains(key))
        assertFalse(result.contains(encoded))
        assertFalse(result.contains("unknown"))
        assertTrue(result.contains("status 503"))
    }

    @Test
    fun exceptionReportRedactsJsonEscapedKeysAndPreservesAuthHeader() {
        val reportKey = "secret-quote\"=+"
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(202))
        val reportOptions = StatsigOptions().apply { api = "https://example.test/$reportKey" }
        val reportBoundary = ErrorBoundary(reportKey, reportOptions, StatsigMetadata())
        reportBoundary.uri = server.url("/v1/sdk_exception").toUri()
        val extra = com.google.gson.Gson().toJson(mapOf("detail" to "failure $reportKey"))
        reportBoundary.logException("test", IOException("failure $reportKey", IOException("cause $reportKey")), extraInfo = extra)
        val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull(request)
        val body = request!!.body.readUtf8()
        val encodedKey = com.google.gson.Gson().toJson(reportKey).removeSurrounding("\"")
        assertFalse(body.contains(reportKey))
        assertFalse(body.contains(encodedKey))
        assertFalse(body.contains(URLEncoder.encode(reportKey, "UTF-8")))
        assertEquals(reportKey, request.getHeader("STATSIG-API-KEY"))
        val report = com.google.gson.Gson().fromJson(body, com.google.gson.JsonObject::class.java)
        assertEquals("failure [REDACTED]", report.getAsJsonObject("extra")["detail"].asString)
        server.shutdown()
    }

    @Test
    fun exceptionReportOmitsNonObjectExtras() {
        val server = okhttp3.mockwebserver.MockWebServer()
        try {
            boundary.uri = server.url("/v1/sdk_exception").toUri()
            for (value in listOf("https://example.test/$key", "42", "[1,2]", "null", "")) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(202))
                boundary.logException("test", IOException("failure"), extraInfo = value, bypassDedupe = true)
                val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
                assertNotNull(request)
                val body = com.google.gson.Gson().fromJson(request!!.body.readUtf8(), com.google.gson.JsonObject::class.java)
                assertFalse(body.has("extra"))
                assertEquals("test", body["tag"].asString)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun shortKeyDoesNotCorruptExceptionReportSchema() {
        val shortKey = "x"
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(202))
        val reportBoundary = ErrorBoundary(shortKey, StatsigOptions(), StatsigMetadata())
        reportBoundary.uri = server.url("/v1/sdk_exception").toUri()
        reportBoundary.logException("test", IOException("error $shortKey"))
        val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull(request)
        val body = com.google.gson.Gson().fromJson(request!!.body.readUtf8(), com.google.gson.JsonObject::class.java)
        assertTrue(body.has("exception"))
        assertTrue(body.has("statsigMetadata"))
        assertTrue(body.has("statsigOptions"))
        assertFalse(java.net.URLDecoder.decode(body["info"].asString, "UTF-8").contains("error $shortKey"))
        assertEquals(shortKey, request.getHeader("STATSIG-API-KEY"))
        server.shutdown()
    }

    @Test
    fun truncatesReportInfoAtACompleteUtf8Character() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(202))
        try {
            boundary.uri = server.url("/v1/sdk_exception").toUri()
            val error = IOException("€".repeat(500))
            boundary.logException("test", error)
            val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull(request)
            val body = com.google.gson.Gson().fromJson(request!!.body.readUtf8(), com.google.gson.JsonObject::class.java)
            val info = body["info"].asString
            assertTrue(info.length in 2992..3000)
            val decoded = java.net.URLDecoder.decode(info, "UTF-8")
            assertTrue(error.toString().startsWith(decoded))
            assertTrue(decoded.endsWith("€"))
        } finally {
            server.shutdown()
        }
    }
}
