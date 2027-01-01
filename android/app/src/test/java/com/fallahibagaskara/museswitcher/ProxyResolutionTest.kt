package com.fallahibagaskara.museswitcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyResolutionTest {
    private val global = AccountProxySettings(true, ProxyType.HTTP, "global.example.com", 8080)
    private fun own(enabled: Boolean, host: String = "own.example.com", port: Int = 1080) =
        AccountProxySettings(enabled, ProxyType.SOCKS5, host, port)

    @Test fun invalidAccountProxyFailsClosed() {
        for (broken in listOf(own(true, host = ""), own(true, port = 0))) {
            for (other in listOf(null, global)) {
                val eff = ProxyResolution.effective(broken, other)
                assertTrue(eff.invalid)
                assertNull(eff.settings)
                assertEquals("account-invalid", eff.key)
            }
        }
    }

    @Test fun switchedOffAccountProxyUsesGlobalOrDirect() {
        assertEquals(global, ProxyResolution.effective(own(false, host = ""), global).settings)
        val direct = ProxyResolution.effective(own(false), null)
        assertEquals("direct", direct.key)
        assertFalse(direct.invalid)
    }

    @Test fun ownProxyWinsEvenOverAnInvalidGlobal() {
        val eff = ProxyResolution.effective(own(true), null, globalInvalid = true)
        assertEquals(ProxySource.ACCOUNT, eff.source)
        assertFalse(eff.invalid)
        assertTrue(ProxyResolution.effective(null, null, globalInvalid = true).invalid)
    }
}
