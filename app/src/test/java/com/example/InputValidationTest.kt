package com.example

import com.example.security.AndroidKeystoreVault
import com.example.security.ApiKeyPolicy
import com.example.security.BaseUrlPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputValidationTest {

    private fun valid(url: String) = BaseUrlPolicy.validate(url) as? BaseUrlPolicy.Result.Valid
    private fun invalid(url: String) = BaseUrlPolicy.validate(url) is BaseUrlPolicy.Result.Invalid

    @Test fun `https URLs are accepted and normalised`() {
        assertEquals("https://api.openai.com/v1", valid("https://api.openai.com/v1/")?.normalized)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", valid("  https://generativelanguage.googleapis.com/v1beta  ")?.normalized)
        assertEquals("https://my.host:8443/v1", valid("HTTPS://my.host:8443/v1")?.normalized?.replace("HTTPS", "https"))
    }

    @Test fun `cleartext http is allowed only for the local machine`() {
        assertEquals("http://localhost:11434/v1", valid("http://localhost:11434/v1")?.normalized)
        assertTrue(valid("http://127.0.0.1:8080/v1") != null)
        assertTrue(valid("http://10.0.2.2:11434/v1") != null)
        assertTrue(valid("http://LOCALHOST:1/v1") != null)
        for (bad in listOf("http://192.168.1.20:11434/v1", "http://10.0.0.5/v1", "http://example.com/v1", "http://[::1]:11434/v1", "http://127.0.0.2/v1")) {
            assertTrue("$bad must be rejected", invalid(bad))
        }
    }

    @Test fun `malformed URLs that used to crash OkHttp are rejected with a message`() {
        for (bad in listOf("", "   ", "localhost:11434/v1", "api.openai.com/v1", "not a url", "ftp://host/v1", "https://", "http://:8080", "https://user:pw@host/v1", "https://host/v1?key=abc", "https://host/v1#frag", "https:// host/v1")) {
            val r = BaseUrlPolicy.validate(bad)
            assertTrue("'$bad' must be invalid but was $r", r is BaseUrlPolicy.Result.Invalid)
            assertTrue((r as BaseUrlPolicy.Result.Invalid).message.isNotBlank())
        }
    }

    @Test fun `api keys with whitespace, control or non-ASCII characters are rejected`() {
        assertNull(ApiKeyPolicy.validate(""))
        assertNull(ApiKeyPolicy.validate("   "))
        assertNull(ApiKeyPolicy.validate("  sk-abc123_DEF-456  "))
        assertTrue(ApiKeyPolicy.validate("sk-abc\ndef") != null)
        assertTrue(ApiKeyPolicy.validate("sk-abc def") != null)
        assertTrue(ApiKeyPolicy.validate("sk-ключ") != null)
        assertTrue(ApiKeyPolicy.validate("a".repeat(ApiKeyPolicy.MAX_LENGTH + 1)) != null)
    }

    @Test fun `masking never reveals most of a short key`() {
        val masked = AndroidKeystoreVault.maskApiKey("123456789")
        assertFalse(masked.contains("1234") || masked.contains("6789"))
        assertEquals("••••••••", AndroidKeystoreVault.maskApiKey("short"))
        assertEquals("••••••••", AndroidKeystoreVault.maskApiKey("a".repeat(19)))
        assertEquals("gsk_••••cdef", AndroidKeystoreVault.maskApiKey("gsk_1234567890abcdef"))
        assertEquals("AIza••••WXYZ", AndroidKeystoreVault.maskApiKey("AIzaSyA-1234567890-abcdefghijkWXYZ"))
    }
}
