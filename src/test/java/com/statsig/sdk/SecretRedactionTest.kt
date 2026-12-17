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
}
