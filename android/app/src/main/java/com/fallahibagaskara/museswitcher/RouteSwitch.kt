package com.fallahibagaskara.museswitcher

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Something that owns live account pages (the app, the background service). */
interface RoutePages {
    /** Routes this owner's open pages belong to, loaded or about to load. */
    fun wantedRoutes(): Set<String>

    /** Closes every LOADED page whose route is not [key]; null = all of them. */
    fun closeOffRoute(key: String?)

    /** Closes the pages of [accountIds], whatever their route. */
    fun closeAccounts(accountIds: Set<String>)
}

/**
 * Decides when the process-wide route may change. Android-free, so the
 * ordering is unit tested (RouteSwitchTest). One switch at a time:
 * pages of every owner that are on another route are closed BEFORE the
 * route changes, and [appliedKey] is null (unknown) from that moment
 * until the new route is confirmed. Nothing may load while it is not
 * the page's own route. Main thread only.
 */
class RouteSwitch(private val timeoutMs: Long = 5_000) {

    class Target(val key: String, val apply: suspend () -> Boolean)

    /** The confirmed route; null = unknown, so nothing may load. */
    var appliedKey: String? = null
        private set

    private val mutex = Mutex()
    private val owners = linkedSetOf<RoutePages>()
    private var epoch = 0

    fun register(owner: RoutePages) { owners.add(owner) }
    fun unregister(owner: RoutePages) { owners.remove(owner) }

    /** The saved settings behind the route changed: it must be re-applied. */
    fun forget() {
        epoch++
        appliedKey = null
    }

    fun closeAccounts(accountIds: Set<String>) =
        owners.toList().forEach { it.closeAccounts(accountIds) }

    /** True when no owner but [owner] has a page on a route other than [key]. */
    fun othersOnlyWant(owner: RoutePages, key: String): Boolean =
        owners.all { it === owner || it.wantedRoutes().all { route -> route == key } }

    /**
     * Switches to [target], which is resolved only once it is this
     * caller's turn (null = no longer wanted). True when that route is
     * confirmed. On failure or timeout the route stays unknown and every
     * loaded page is closed: there is no fallback to the old or direct one.
     */
    suspend fun switchTo(target: () -> Target?): Boolean = mutex.withLock {
        while (true) {
            val wanted = target() ?: return@withLock false
            if (appliedKey == wanted.key) return@withLock true
            val startedAt = epoch
            appliedKey = null
            owners.toList().forEach { it.closeOffRoute(wanted.key) }
            val applied = withTimeoutOrNull(timeoutMs) { wanted.apply() } ?: false
            // Settings changed meanwhile: resolve and apply again.
            if (epoch != startedAt) continue
            if (applied) appliedKey = wanted.key
            else owners.toList().forEach { it.closeOffRoute(null) }
            return@withLock applied
        }
        @Suppress("UNREACHABLE_CODE") false
    }
}
