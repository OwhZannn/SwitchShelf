package com.fallahibagaskara.museswitcher

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSwitchTest {
    /** Live pages as account -> route, like a WebView owner. */
    private class Pages(vararg pages: Pair<String, String>) : RoutePages {
        val open = mutableMapOf(*pages)
        override fun wantedRoutes() = open.values.toSet()
        override fun closeOffRoute(key: String?) { open.values.removeAll { it != key } }
        override fun closeAccounts(accountIds: Set<String>) { open.keys.removeAll(accountIds) }
    }

    private val applied = mutableListOf<String>()

    private fun target(key: String, ok: Boolean = true) =
        RouteSwitch.Target(key) { applied.add(key); ok }

    @Test fun closesOtherRoutesOfEveryOwnerBeforeTheRouteChanges() = runBlocking {
        val switch = RouteSwitch()
        val app = Pages("a" to "x", "b" to "y")
        val service = Pages("c" to "direct")
        switch.register(app); switch.register(service)
        assertTrue(switch.switchTo {
            RouteSwitch.Target("y") {
                assertEquals(mapOf("b" to "y"), app.open.toMap())
                assertTrue(service.open.isEmpty())
                assertNull(switch.appliedKey)
                true
            }
        })
        assertEquals("y", switch.appliedKey)
    }

    @Test fun sameRouteIsNotAppliedAgainAndKeepsPages() = runBlocking {
        val switch = RouteSwitch()
        switch.switchTo { target("x") }
        val app = Pages("a" to "x").also { switch.register(it) }
        assertTrue(switch.switchTo { target("x") })
        assertEquals(listOf("x"), applied)
        assertEquals(1, app.open.size)
    }

    @Test fun failureLeavesRouteUnknownAndClosesAllPages() = runBlocking {
        val switch = RouteSwitch()
        switch.switchTo { target("x") }
        val app = Pages("a" to "x", "b" to "y").also { switch.register(it) }
        assertFalse(switch.switchTo { target("y", ok = false) })
        assertNull(switch.appliedKey)
        assertTrue(app.open.isEmpty())
        // Going back to x must apply it again, not trust the old key.
        assertTrue(switch.switchTo { target("x") })
        assertEquals(listOf("x", "y", "x"), applied)
    }

    @Test fun timeoutIsAFailure() = runBlocking {
        val switch = RouteSwitch(timeoutMs = 20)
        assertFalse(switch.switchTo { RouteSwitch.Target("x") { awaitCancellation() } })
        assertNull(switch.appliedKey)
    }

    @Test fun supersededRequestNeverSwitches() = runBlocking {
        val switch = RouteSwitch()
        val gate = CompletableDeferred<Unit>()
        var wantsB = true
        val a = launch { switch.switchTo { RouteSwitch.Target("a") { gate.await(); true } } }
        yield()
        var result: Boolean? = null
        val b = launch { result = switch.switchTo { if (wantsB) target("b") else null } }
        yield()
        wantsB = false // the user already left B while A was being applied
        gate.complete(Unit)
        a.join(); b.join()
        assertEquals(false, result)
        assertEquals("a", switch.appliedKey)
        assertTrue(applied.isEmpty())
    }

    @Test fun settingsChangedWhileApplyingAppliesTheNewOnes() = runBlocking {
        val switch = RouteSwitch()
        val gate = CompletableDeferred<Unit>()
        var password = "old"
        val used = mutableListOf<String>()
        val job = launch {
            switch.switchTo {
                val now = password
                RouteSwitch.Target("x") { used.add(now); gate.await(); true }
            }
        }
        yield()
        password = "new"; switch.forget()
        gate.complete(Unit); job.join()
        assertEquals(listOf("old", "new"), used)
        assertEquals("x", switch.appliedKey)
    }

    @Test fun backgroundServiceYieldsToAProxiedPage() {
        val switch = RouteSwitch()
        val app = Pages("a" to "x"); val service = Pages("c" to "direct")
        switch.register(app); switch.register(service)
        assertFalse(switch.othersOnlyWant(service, "direct"))
        switch.closeAccounts(setOf("a"))
        assertTrue(switch.othersOnlyWant(service, "direct"))
    }
}
