package dev.mibot.runtime.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tailscale 字段校验与脱敏的纯 JVM 复核：只保存、不自动登录。 */
class TailscaleConfigTest {

    @Test fun `empty host is refused while a device name is accepted`() {
        assertTrue(TailscaleValidation.validateHost("") is FieldResult.Invalid)
        assertEquals("mibot9", (TailscaleValidation.validateHost(" MiBot9 ") as FieldResult.Ok).value)
    }

    @Test fun `a tailscale ipv4 and an optional port are accepted`() {
        assertEquals("100.87.136.10", (TailscaleValidation.validateHost("100.87.136.10") as FieldResult.Ok).value)
        assertEquals("100.87.136.10:8080",
            (TailscaleValidation.validateHost("100.87.136.10:8080") as FieldResult.Ok).value)
        assertTrue(TailscaleValidation.validateHost("100.87.136.10:0") is FieldResult.Invalid)
        assertTrue(TailscaleValidation.validateHost("100.87.136.10:70000") is FieldResult.Invalid)
    }

    @Test fun `an octet above 255 is refused`() {
        assertTrue(TailscaleValidation.validateHost("100.300.1.2") is FieldResult.Invalid)
    }

    @Test fun `illegal characters and overlong input are refused`() {
        assertTrue(TailscaleValidation.validateHost("bad host!") is FieldResult.Invalid)
        assertTrue(TailscaleValidation.validateHost("a".repeat(300)) is FieldResult.Invalid)
    }

    @Test fun `the tailnet may be blank and is lowercased when given`() {
        assertEquals("", (TailscaleValidation.validateTailnet("  ") as FieldResult.Ok).value)
        assertEquals("example.com", (TailscaleValidation.validateTailnet("Example.COM") as FieldResult.Ok).value)
        assertTrue(TailscaleValidation.validateTailnet("bad net/all") is FieldResult.Invalid)
    }

    @Test fun `an auth key may be blank and is length and charset checked`() {
        assertEquals("", (TailscaleValidation.validateAuthKey("") as FieldResult.Ok).value)
        assertEquals("tskey-auth-" + "x".repeat(20),
            (TailscaleValidation.validateAuthKey("tskey-auth-" + "x".repeat(20)) as FieldResult.Ok).value)
        assertTrue(TailscaleValidation.validateAuthKey("short") is FieldResult.Invalid)
        assertTrue(TailscaleValidation.validateAuthKey("bad key with space") is FieldResult.Invalid)
    }

    @Test fun `the fingerprint reveals only the last four characters`() {
        assertNull(TailscaleValidation.mask(null))
        assertNull(TailscaleValidation.mask("  "))
        assertEquals("tskey-***abcd", TailscaleValidation.mask("tskey-auth-supersecret-abcd"))
    }

    @Test fun `configured means a non blank host regardless of the rest`() {
        assertFalse(TailscaleConfig().configured)
        assertTrue(TailscaleConfig(host = "mibot9").configured)
    }
}
