package com.fallahibagaskara.museswitcher

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class VpnProfile(val id: String, val label: String, val encryptedConfig: String)

enum class VpnPhase(val label: String) {
    DISCONNECTED("Disconnected"),
    PERMISSION("VPN permission required"),
    CONNECTING("Connecting"),
    WAITING_HANDSHAKE("Waiting for VPN handshake"),
    CONNECTED("VPN handshake verified"),
    DISCONNECTING("Disconnecting"),
    ERROR("VPN connection failed")
}

/** Experimental embedded WireGuard client. It never fetches a server list,
 *  creates provider credentials, or sends a profile to a third party.
 *
 *  The app-side guard prevents new account loads when a requested tunnel
 *  is not verified, but is NOT an Android-wide kill switch: service workers,
 *  already established requests, OS downloads and process/network races
 *  need on-device testing. Release builds cannot activate this backend.
 */
class VpnController private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("wireguard-local-v1", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var backend: GoBackend? = null
    private var activeTunnel: Tunnel? = null
    private var generation = 0L
    private val _phase = MutableStateFlow(VpnPhase.DISCONNECTED)
    val phase = _phase.asStateFlow()
    private val _profiles = MutableStateFlow(readProfiles())
    val profiles = _profiles.asStateFlow()

    val experimentalEnabled: Boolean get() = BuildConfig.DEBUG
    val selectedId: String? get() = prefs.getString("selected", null)
    val selected: VpnProfile? get() = profiles.value.firstOrNull { it.id == selectedId }
    val requested: Boolean get() = prefs.getBoolean("requested", false)
    val autoConnect: Boolean get() = prefs.getBoolean("autoConnect", false)
    val busy: Boolean get() = phase.value in setOf(VpnPhase.PERMISSION, VpnPhase.CONNECTING,
        VpnPhase.DISCONNECTING)
    val connected: Boolean get() = phase.value == VpnPhase.CONNECTED
    val networkAllowed: Boolean get() = !requested || (connected && hasVpnNetwork())

    private fun readProfiles(): List<VpnProfile> = try {
        val a = JSONArray(prefs.getString("profiles", "[]"))
        (0 until a.length()).map {
            val item = a.getJSONObject(it)
            VpnProfile(item.getString("id"), item.getString("label"), item.getString("config"))
        }
    } catch (_: Exception) { emptyList() }

    private fun saveProfiles(values: List<VpnProfile>, selectedId: String?): Boolean {
        val a = JSONArray()
        values.forEach { p -> a.put(JSONObject().apply {
            put("id", p.id); put("label", p.label); put("config", p.encryptedConfig)
        }) }
        val ok = prefs.edit().putString("profiles", a.toString()).putString("selected", selectedId).commit()
        if (ok) _profiles.value = values.toList()
        return ok
    }

    fun select(id: String): Boolean =
        if (requested || busy || profiles.value.none { it.id == id }) false
        else prefs.edit().putString("selected", id).commit()

    fun remove(id: String): Boolean {
        if (requested || busy) return false
        val next = profiles.value.filter { it.id != id }
        val saved = saveProfiles(next, selectedId?.takeIf { keep -> next.any { it.id == keep } }
            ?: next.firstOrNull()?.id)
        if (saved && next.isEmpty()) setAutoConnect(false)
        return saved
    }

    fun setAutoConnect(enabled: Boolean) = prefs.edit().putBoolean("autoConnect", enabled).commit()

    fun markPermission() { _phase.value = VpnPhase.PERMISSION }
    fun permissionDenied() { _phase.value = if (requested) VpnPhase.ERROR else VpnPhase.DISCONNECTED }

    /** Validate one peer, a numeric endpoint, DNS, address and a full IPv4
     * route. Source configurations must not select/exclude any packages.
     * The app injects its own package only, and rejects split routes.
     * No keys, endpoints or parser errors are logged. */
    fun validate(raw: String): Config {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES)
        val initial = Config.parse(raw.byteInputStream(Charsets.UTF_8))
        val iface = initial.getInterface()
        require(iface.getIncludedApplications().isEmpty() && iface.getExcludedApplications().isEmpty())
        require(iface.getAddresses().isNotEmpty() && iface.getDnsServers().isNotEmpty())
        val peer = initial.getPeers().single()
        val endpoint = peer.getEndpoint().orElseThrow { IllegalArgumentException() }
        val host = endpoint.getHost().trim('[', ']')
        require(endpoint.getPort() in 1..65535)
        // Prevent an implicit pre-tunnel DNS lookup of arbitrary hostnames.
        require(host.split('.').let { parts ->
            parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) &&
                (it.toIntOrNull()?.let { n -> n in 0..255 } == true) }
        } || (host.contains(':') && host.matches(Regex("[0-9a-fA-F:]+")) &&
            java.net.InetAddress.getByName(host) is java.net.Inet6Address))
        val ips = peer.getAllowedIps()
        require(ips.any { it.getMask() == 0 && it.getAddress() is java.net.Inet4Address })
        require(ips.all { it.getMask() == 0 })
        return initial
    }

    fun importProfile(label: String, raw: String): Boolean {
        if (busy || requested || label.isBlank() || label.length > 80 || profiles.value.size >= 20) return false
        return try {
            // Reject corruption instead of replacing an existing encrypted file.
            if (prefs.contains("profiles") && profiles.value.isEmpty() && prefs.getString("profiles", "[]") != "[]") return false
            val config = validate(raw).toWgQuickString()
            val profile = VpnProfile(UUID.randomUUID().toString(), label.trim(), VpnSecret.encrypt(config))
            saveProfiles(profiles.value + profile, profile.id)
        } catch (_: Exception) { false }
    }

    private fun appOnly(raw: String): Config {
        val canonical = validate(raw).toWgQuickString()
        val scoped = canonical.replaceFirst("[Interface]\n",
            "[Interface]\nIncludedApplications = ${context.packageName}\n")
        // Keepalive triggers/refreshes peer authentication even while the
        // new account-load guard has all web pages closed.
        val withKeepalive = if (Regex("(?im)^PersistentKeepalive\\s*=").containsMatchIn(scoped))
            scoped.replace(Regex("(?im)^PersistentKeepalive\\s*=.*$"), "PersistentKeepalive = 25")
        else scoped.trimEnd() + "\nPersistentKeepalive = 25\n"
        val result = Config.parse(withKeepalive.byteInputStream(Charsets.UTF_8))
        require(result.getInterface().getIncludedApplications() == setOf(context.packageName))
        require(result.getInterface().getExcludedApplications().isEmpty())
        return result
    }

    private fun vpnNetwork(): Network? = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: Exception) { null }

    private fun hasVpnNetwork(): Boolean = vpnNetwork() != null

    /** The VPN's own network while the tunnel is verified, to bind a
     *  request to it; null = do not send. */
    fun verifiedNetwork(): Network? = if (requested && connected) vpnNetwork() else null

    /** Persist requested protection before creating the tunnel. If the
     * process restarts unexpectedly, new account opens remain blocked until
     * the user reconnects or explicitly allows normal network again. */
    fun requireTunnel(): Boolean = prefs.edit().putBoolean("requested", true).commit()

    fun startConnection() {
        if (busy && phase.value != VpnPhase.PERMISSION) return
        _phase.value = VpnPhase.CONNECTING
        appScope.launch { connect() }
    }

    private suspend fun connect() = lock.withLock {
        if (!experimentalEnabled || selected == null || VpnService.prepare(context) != null || !requested) {
            _phase.value = VpnPhase.ERROR
            return@withLock
        }
        val current = selected ?: return@withLock
        val myGeneration = ++generation
        _phase.value = VpnPhase.CONNECTING
        try {
            withContext(Dispatchers.IO) {
                val configuration = appOnly(VpnSecret.decrypt(current.encryptedConfig))
                val go = backend ?: GoBackend(context).also { backend = it }
                activeTunnel?.let { go.setState(it, Tunnel.State.DOWN, null) }
                val tunnel = object : Tunnel {
                    override fun getName() = "SwitchShelf"
                    override fun onStateChange(newState: Tunnel.State) {
                        if (newState == Tunnel.State.DOWN) appScope.launch {
                            if (generation == myGeneration && requested &&
                                phase.value != VpnPhase.DISCONNECTING) _phase.value = VpnPhase.ERROR
                        }
                    }
                }
                activeTunnel = tunnel
                check(go.setState(tunnel, Tunnel.State.UP, configuration) == Tunnel.State.UP)
            }
            // Keep CONNECTING during the bounded initial attempt.
            // No external IP-check service. Only report a verified handshake
            // when the backend sees authenticated peer traffic and Android
            // reports a VPN network for our app.
            var verified = false
            repeat(20) {
                if (!verified) {
                    delay(1000)
                    verified = hasVpnNetwork() && freshHandshake()
                }
            }
            _phase.value = if (verified) VpnPhase.CONNECTED else VpnPhase.WAITING_HANDSHAKE
            appScope.launch { monitor(myGeneration) }
        } catch (_: Exception) {
            _phase.value = VpnPhase.ERROR
            downQuietly()
        } catch (_: LinkageError) {
            _phase.value = VpnPhase.ERROR
            downQuietly()
        }
    }

    private suspend fun freshHandshake(): Boolean = withContext(Dispatchers.IO) {
        try {
            val go = backend ?: return@withContext false
            val tunnel = activeTunnel ?: return@withContext false
            if (go.getState(tunnel) != Tunnel.State.UP) return@withContext false
            val stats = go.getStatistics(tunnel)
            val now = System.currentTimeMillis()
            stats.peers().any { key -> stats.peer(key)?.latestHandshakeEpochMillis()?.let {
                it > 0L && (now - it) in 0..180_000L
            } == true }
        } catch (_: Exception) { false }
    }

    private suspend fun monitor(myGeneration: Long) {
        while (generation == myGeneration && requested) {
            delay(2000)
            lock.withLock {
                if (generation != myGeneration || !requested) return@withLock
                val up = withContext(Dispatchers.IO) {
                    try {
                        val tunnel = activeTunnel
                        tunnel != null && backend?.getState(tunnel) == Tunnel.State.UP
                    } catch (_: Exception) { false }
                }
                val newPhase = if (!up) VpnPhase.ERROR
                    else if (hasVpnNetwork() && freshHandshake()) VpnPhase.CONNECTED
                    else VpnPhase.WAITING_HANDSHAKE
                _phase.value = newPhase
            }
            if (phase.value == VpnPhase.ERROR) break
        }
    }

    /** User explicitly permits normal networking again; do not clear the
     * requested flag until the backend is confirmed down. */
    fun stopConnection() {
        if (busy) return
        _phase.value = VpnPhase.DISCONNECTING
        appScope.launch { disconnect() }
    }

    private suspend fun disconnect() = lock.withLock {
        ++generation
        _phase.value = VpnPhase.DISCONNECTING
        if (downQuietly() && prefs.edit().putBoolean("requested", false).commit()) {
            _phase.value = VpnPhase.DISCONNECTED
        } else _phase.value = VpnPhase.ERROR
    }

    private suspend fun downQuietly(): Boolean = withContext(Dispatchers.IO) {
        try {
            val tunnel = activeTunnel
            if (tunnel != null) {
                val go = backend ?: return@withContext false
                check(go.setState(tunnel, Tunnel.State.DOWN, null) == Tunnel.State.DOWN)
            }
            activeTunnel = null
            true
        } catch (_: Exception) { false }
        catch (_: LinkageError) { false }
    }

    companion object {
        const val MAX_CONFIG_BYTES = 32 * 1024
        @Volatile private var instance: VpnController? = null
        fun get(context: Context): VpnController = instance ?: synchronized(this) {
            instance ?: VpnController(context.applicationContext).also { instance = it }
        }
        fun protectionRequested(context: Context): Boolean =
            context.getSharedPreferences("wireguard-local-v1", Context.MODE_PRIVATE).getBoolean("requested", false)
    }
}

/** Separate Android Keystore key; encrypted profiles are not in account
 * backups, logs or any server request. */
private object VpnSecret {
    private const val ALIAS = "switchshelf-wireguard-config-v1"
    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }
    fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    fun decrypt(text: String): String {
        val parts = text.split(':', limit = 2)
        require(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false),
            GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }
}
