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
