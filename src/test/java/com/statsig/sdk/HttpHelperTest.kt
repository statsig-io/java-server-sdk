package com.statsig.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpHelperTest {

    @Test
    fun testMaskUrl() {
        val url = "https://api.statsig.com/v1/download_config_specs/secret-123456789.json?sinceTime=5678"
        val expected = "https://api.statsig.com/v1/download_config_specs/[REDACTED].json?sinceTime=5678"
        assertEquals(expected, getUrlForLogging(url))
    }

    @Test
    fun testSecretLessCharacter() {
        val url = "https://api.statsig.com/v1/download_config_specs/secret.json?sinceTime=5678"
        val expected = "https://api.statsig.com/v1/download_config_specs/[REDACTED].json?sinceTime=5678"
        assertEquals(expected, getUrlForLogging(url))
    }

    @Test
    fun testMaskIDLists() {
        val url = "https://api.statsig.com/get_id_lists"
        val expected = "https://api.statsig.com/get_id_lists"
        assertEquals(expected, getUrlForLogging(url))
    }

    private fun getUrlForLogging(url: String): String {
        return ErrorBoundary("unused", StatsigOptions(), StatsigMetadata()).redact(url)
    }
}
