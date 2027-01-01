package com.fallahibagaskara.museswitcher

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Models and on-disk stores, ported from the iOS app (Models.swift,
 * AccountStore.swift, GroupChatModels.swift, GroupChatStore.swift,
 * Quota.swift). JSON files in the app's private files dir, written
 * atomically (temp file + rename). The backup cookie format keeps the
 * Muse Switcher PlainCookieBackup field names (plus serviceId /
 * homeUrl), so old backups import here and backups move between apps.
 */

val accountPalette = listOf(
    "#3B82F6", "#22C55E", "#F59E0B", "#EF4444",
    "#8B5CF6", "#EC4899", "#14B8A6", "#F97316"
)

fun newId(): String = UUID.randomUUID().toString()

/** One stored cookie; JSON keys match the Mac app's CookieSpec exactly. */
data class StoredCookie(
    var name: String,
    var value: String,
    var domain: String,
    var path: String = "/",
    /** Seconds since epoch, like the Mac/iOS `expirationDate`. */
    var expirationDate: Double? = null,
    var secure: Boolean = false,
    var httpOnly: Boolean = false,
    var sameSite: String? = null,
    var hostOnly: Boolean? = null,
    var session: Boolean? = null
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("name", name); o.put("value", value); o.put("domain", domain)
        o.put("path", path)
        expirationDate?.let { o.put("expirationDate", it) }
        o.put("secure", secure); o.put("httpOnly", httpOnly)
        sameSite?.let { o.put("sameSite", it) }
        hostOnly?.let { o.put("hostOnly", it) }
        session?.let { o.put("session", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject, defaultDomain: String = ".muse.ai"): StoredCookie? {
            val name = o.optString("name")
            if (name.isEmpty()) return null
            return StoredCookie(
                name = name,
                value = o.optString("value"),
                domain = o.optString("domain").ifEmpty { defaultDomain },
                path = o.optString("path").ifEmpty { "/" },
                expirationDate = if (o.has("expirationDate") && !o.isNull("expirationDate"))
                    o.optDouble("expirationDate").takeIf { it > 0 } else null,
                secure = o.optBoolean("secure"),
                httpOnly = o.optBoolean("httpOnly"),
                sameSite = o.optString("sameSite").ifEmpty { null },
                hostOnly = if (o.has("hostOnly") && !o.isNull("hostOnly")) o.optBoolean("hostOnly") else null,
                session = if (o.has("session") && !o.isNull("session")) o.optBoolean("session") else null
            )
        }
    }
}

/**
 * One SwitchShelf account (any service; Muse by default). The login
 * itself lives in the account's AndroidX WebKit profile (named by this
 * UUID, never reused); [cookies] is only a guarded mirror kept for
 * backup export, exactly as on iOS.
 *
 * [serviceId] / [homeUrl] are the cross-platform account contract:
 * serviceId is a ServiceCatalog id (default "muse"), homeUrl the page
 * the account opens on (default "https://muse.ai/"). Accounts and
 * backups written before SwitchShelf have neither field and decode as
 * muse on muse.ai. Quota, auto-approve and group chats are Muse-only;
 * the isolated profile and per-account proxy work for every service.
 */
data class MuseAccount(
    var id: String = newId(),
    var name: String,
    var email: String? = null,
    var colorHex: String,
    var serviceId: String = ServiceCatalog.MUSE_ID,
    var homeUrl: String = ServiceCatalog.DEFAULT_HOME_URL,
    var cookies: MutableList<StoredCookie> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis(),
    var lastOpenedAt: Long? = null,
    /**
     * Per-account dedicated proxy (desktop parity). Null in accounts
     * written before this existed and in every plain cookie backup —
     * CookieLogic.exportBackup builds its JSON by hand with no proxy
     * field, deliberately: a backup must never carry proxy settings
     * or credentials. The password inside is KeyStore-encrypted
     * (ProxyPasswordCrypto), never plain text in accounts.json.
     */
    var proxy: AccountProxySettings? = null,
    /**
     * Per-account auto-approve opt-in (v1.7.6), three states: OFF
     * ([autoApprove] false, the default), Filtered ([autoApprove]
     * true, [autoApproveFull] false — danger cards stay manual),
     * Full (both true — every standard one-time Allow/Approve card
     * is clicked, payment/delete/password included; "Always allow"
     * still never). An account that was simply ON before modes
     * existed decodes as Filtered. Local to this device: the plain
     * cookie backup has neither field, so the mode never travels
     * with an export/import.
     */
    var autoApprove: Boolean = false,
    var autoApproveFull: Boolean = false
) {
    /** Badge wording for the account card. */
    val autoApproveModeLabel: String
        get() = if (!autoApprove) "OFF" else if (autoApproveFull) "Full" else "Filtered"

    /** This account's service preset (unknown ids read as Muse). */
    val preset: ServicePreset get() = ServiceCatalog.preset(serviceId)

    /** Quota / auto-approve / group chats exist only for Muse. */
    val isMuse: Boolean get() = preset.isMuse

    /** Service badge wording, e.g. "Muse" / "ChatGPT" / "Custom". */
    val serviceLabel: String get() = preset.label

    /** Home host for display, e.g. "chatgpt.com". */
    val homeHost: String get() = ServiceCatalog.hostOf(homeUrl)

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id); o.put("name", name)
        email?.let { o.put("email", it) }
        o.put("colorHex", colorHex)
        o.put("serviceId", preset.id)
        o.put("homeUrl", homeUrl)
        o.put("cookies", JSONArray().also { a -> cookies.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
        lastOpenedAt?.let { o.put("lastOpenedAt", it) }
        proxy?.let { o.put("proxy", it.toJson()) }
        // Auto-approve is Muse-only: never persist it switched on
        // for another service, whatever an older/hand-edited file said.
        o.put("autoApprove", autoApprove && isMuse)
        o.put("autoApproveFull", autoApproveFull && isMuse)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): MuseAccount? {
            val id = o.optString("id"); if (id.isEmpty()) return null
            val cookies = mutableListOf<StoredCookie>()
            o.optJSONArray("cookies")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { c ->
                    StoredCookie.fromJson(c)?.let { cookies.add(it) }
                }
            }
            val (serviceId, homeUrl) = ServiceCatalog.resolve(
                o.optString("serviceId").ifEmpty { null },
                o.optString("homeUrl").ifEmpty { null })
            val isMuse = serviceId == ServiceCatalog.MUSE_ID
            return MuseAccount(
                id = id,
                name = o.optString("name").ifEmpty { "Account" },
                email = o.optString("email").ifEmpty { null },
                colorHex = o.optString("colorHex").ifEmpty { accountPalette[0] },
                serviceId = serviceId,
                homeUrl = homeUrl,
                cookies = cookies,
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                lastOpenedAt = if (o.has("lastOpenedAt")) o.optLong("lastOpenedAt") else null,
                proxy = o.optJSONObject("proxy")?.let { AccountProxySettings.fromJson(it) },
                // Muse-only feature: a non-Muse account always
                // decodes OFF, even if the file claims otherwise.
                autoApprove = isMuse && o.optBoolean("autoApprove", false),
                // Absent in older accounts.json: ON meant Filtered.
                autoApproveFull = isMuse && o.optBoolean("autoApproveFull", false)
            )
        }
    }
}

// ---- Per-account proxy (iOS Models.swift AccountProxySettings) ----

enum class ProxyType(val raw: String, val label: String) {
    HTTP("http", "HTTP"),
    SOCKS5("socks5", "SOCKS5");

    companion object {
        fun of(s: String): ProxyType =
            values().firstOrNull { it.raw == s.lowercase(Locale.ROOT) } ?: HTTP
    }
}

/**
 * One account's dedicated proxy. [passwordCipher] is the password
 * encrypted with an AndroidKeyStore AES-GCM key (ProxyPasswordCrypto)
 * — accounts.json never holds it in plain text, and the plain cookie
 * backup never holds the proxy at all.
 *
 * Android honesty: androidx.webkit ProxyController is PROCESS-wide
 * ("used by all WebViews in the app"), there is no per-profile proxy
 * API. WebViewManager therefore applies the proxy of the account in
 * use and switches it when the account in use changes; group turns
 * whose members' proxies differ are serialised so no turn ever runs
 * under another account's proxy. iOS, by contrast, is per data store.
 */
data class AccountProxySettings(
    var enabled: Boolean,
    var type: ProxyType,
    var host: String,
    var port: Int,
    var username: String? = null,
    var passwordCipher: String? = null
) {
    /** Switched on AND well-formed. Switched on but malformed fails
     *  closed (ProxyResolution), it never means direct. */
    val isActive: Boolean get() = enabled && validationError() == null
    val hasPassword: Boolean get() = !passwordCipher.isNullOrEmpty()

    fun validationError(): String? = ProxyLogic.validate(host, port, username)

    /** Identity of the effective route, for change detection. */
    val effectiveKey: String
        get() = if (!isActive) "direct"
        else "${type.raw}://${host.lowercase(Locale.ROOT)}:$port|${username ?: ""}"

    /** Endpoint safe to show anywhere: scheme://host:port, never credentials. */
    val maskedLabel: String
        get() {
            val h = if (host.contains(':')) "[$host]" else host
            return "${type.raw}://$h:$port"
        }

    /** Card indicator with its source named; never credentials. */
    fun badgeTextFor(source: ProxySource): String =
        (if (source == ProxySource.GLOBAL) "Global proxy" else "Account proxy") +
            " \u00b7 ${type.label} $host:$port"

    /** This account's own saved proxy (detail/manage rows). */
    val badgeText: String
        get() = if (enabled) badgeTextFor(ProxySource.ACCOUNT)
        else "Account proxy off \u00b7 ${type.label} $host:$port"

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("enabled", enabled); o.put("type", type.raw)
        o.put("host", host); o.put("port", port)
        username?.let { o.put("username", it) }
        passwordCipher?.let { o.put("passwordCipher", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): AccountProxySettings? {
            val host = o.optString("host")
            val enabled = o.optBoolean("enabled")
            // A switched-on proxy that lost its host stays, as invalid:
            // dropping it here would silently make the account direct.
            if (host.isEmpty() && !enabled) return null
            return AccountProxySettings(
                enabled = enabled,
                type = ProxyType.of(o.optString("type")),
                host = host,
                port = o.optInt("port"),
                username = o.optString("username").ifEmpty { null },
                passwordCipher = o.optString("passwordCipher").ifEmpty { null }
            )
        }
    }
}

/** Proxy field validation + provider-string parsing, mirrored from iOS. */
object ProxyLogic {

    fun validate(host: String, port: Int, username: String?): String? {
        val h = host.trim()
        if (h.isEmpty()) {
            return "Enter the proxy host \u2014 the address your provider gave you, like gate.example.com or 203.0.113.10."
        }
        if (!isValidHost(h)) {
            return "\"$h\" does not look like a host. Use only the address, without http://, a port, or a path \u2014 for example gate.example.com."
        }
        if (port !in 1..65535) {
            return "The port must be a number between 1 and 65535, like 8080 or 1080."
        }
        if (username != null && username.any { it.isWhitespace() }) {
            return "The username cannot contain spaces. Copy it exactly as your provider gave it."
        }
        return null
    }

    /** Hostname labels, an IPv4 literal, or an IPv6 literal (no brackets). */
    fun isValidHost(host: String): Boolean {
        if (host.contains(':')) {
            return host.length <= 45 &&
                host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        if (host.length > 253) return false
        val labels = host.split('.')
        if (labels.isEmpty()) return false
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.startsWith("-") || label.endsWith("-")) return false
            if (!label.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return false
        }
        if (labels.size == 4 && labels.all { l -> l.all { it.isDigit() } }) {
            return labels.all { (it.toIntOrNull() ?: 256) <= 255 }
        }
        return true
    }

    /**
     * Parses what providers hand out:
     *   protocol://user:pass@host:port, protocol://host:port,
     *   host:port:user:pass, user:pass@host:port (assumed HTTP).
     * Returns settings (enabled, no password cipher yet) + the plain
     * password separately so the caller encrypts it immediately.
     * Parsed by hand, not java.net.URI: URI returns a null host for
     * underscores, which real provider hostnames contain.
     */
    fun parse(raw: String): Pair<AccountProxySettings, String?>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.contains("://")) {
            val scheme = text.substringBefore("://").lowercase(Locale.ROOT)
            val type = when (scheme) {
                "http" -> ProxyType.HTTP
                "socks5", "socks5h", "socks" -> ProxyType.SOCKS5
                else -> return null
            }
            var rest = text.substringAfter("://")
            rest = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            var username: String? = null
            var password: String? = null
            val at = rest.lastIndexOf('@')
            if (at >= 0) {
                val userinfo = rest.substring(0, at)
                rest = rest.substring(at + 1)
                val colon = userinfo.indexOf(':')
                if (colon < 0) return null
                username = percentDecode(userinfo.substring(0, colon)).ifEmpty { null }
                password = percentDecode(userinfo.substring(colon + 1)).ifEmpty { null }
                if ((username == null) != (password == null)) return null
            }
            val hostPort = splitHostPort(rest) ?: return null
            val settings = AccountProxySettings(
                true, type, hostPort.first, hostPort.second, username)
            if (settings.validationError() != null) return null
            return settings to password
        }
        if (text.contains('@')) return parse("http://$text")
        // host:port with no auth (desktop normalizeProxyInput parity).
        if (text.count { it == ':' } == 1) {
            val hostPort = splitHostPort(text) ?: return null
            val settings = AccountProxySettings(
                true, ProxyType.HTTP, hostPort.first, hostPort.second)
            if (settings.validationError() != null) return null
            return settings to null
        }
        val parts = text.split(":", limit = 4)
        if (parts.size == 4) {
            val port = parts[1].toIntOrNull() ?: return null
            if (parts[2].isEmpty() || parts[3].isEmpty()) return null
            val settings = AccountProxySettings(
                true, ProxyType.HTTP, parts[0], port, parts[2])
            if (settings.validationError() != null) return null
            return settings to parts[3]
        }
        return null
    }

    private fun splitHostPort(text: String): Pair<String, Int>? {
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            val host = text.substring(1, close)
            val rest = text.substring(close + 1)
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return host to port
        }
        val colon = text.lastIndexOf(':')
        if (colon <= 0) return null
        val port = text.substring(colon + 1).toIntOrNull() ?: return null
        return text.substring(0, colon) to port
    }

    /** %XX decoding only; '+' stays a plus (it is not a space here). */
    private fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 2 < text.length) {
                val hex = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte()); i += 3; continue
                }
            }
            text[i].toString().toByteArray(Charsets.UTF_8).forEach { bytes.add(it) }
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }
}

/**
 * Proxy passwords encrypted with a hardware-backed-when-available
 * AndroidKeyStore AES-GCM key that never leaves the keystore. Stored
 * form is base64(iv):base64(ciphertext) in accounts.json. If the key
 * is ever invalidated (lock-screen change on some devices), decrypt
 * returns null and the user re-enters the password — the safe failure.
 */
object ProxyPasswordCrypto {
    private const val ALIAS = "switchshelf-proxy-passwords"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(
            cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$iv:$body"
    } catch (e: Exception) {
        null
    }

    fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        return try {
            val parts = stored.split(":", limit = 2)
            if (parts.size != 2) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}

/** Where an account's effective proxy came from. */
enum class ProxySource { ACCOUNT, GLOBAL }

/**
 * The proxy an account actually uses: its own active proxy if set,
 * else the Settings global proxy if set, else none (direct).
 * [invalidGlobal] is a stored global proxy that no longer parses and
 * [invalidAccount] a switched-on account proxy that does not validate:
 * both must fail closed, never silently fall back to direct/real IP.
 */
data class EffectiveProxy(
    val settings: AccountProxySettings? = null,
    val source: ProxySource? = null,
    val invalidGlobal: Boolean = false,
    val invalidAccount: Boolean = false
) {
    val isActive: Boolean get() = settings?.isActive == true

    /** A proxy is wanted but unusable: load nothing, send nothing. */
    val invalid: Boolean get() = invalidGlobal || invalidAccount

    /** Route identity for change detection / route grouping. */
    val key: String
        get() = settings?.effectiveKey
            ?: when {
                invalidAccount -> "account-invalid"
                invalidGlobal -> "global-invalid"
                else -> DIRECT
            }

    val sourceLabel: String
        get() = if (source == ProxySource.GLOBAL) "Global proxy" else "Account proxy"

    /** Badge/health wording with the source named; never credentials. */
    fun badgeText(exitIp: String? = null): String {
        val current = settings
        return when {
            invalidAccount ->
                "Account proxy invalid \u2014 fix it in this account's proxy settings"
            invalidGlobal ->
                "Global proxy invalid \u2014 fix or clear it in Settings"
            current == null -> "Direct (no proxy)"
            else -> current.badgeTextFor(source ?: ProxySource.ACCOUNT) +
                (exitIp?.let { " \u00b7 Exit IP $it" } ?: "")
        }
    }

    companion object {
        /** Route key of an account without any proxy. */
        const val DIRECT = "direct"
    }
}

/** Pure effective-proxy resolution (account wins over global). */
object ProxyResolution {
    fun effective(
        accountProxy: AccountProxySettings?,
        globalProxy: AccountProxySettings?,
        globalInvalid: Boolean = false
    ): EffectiveProxy {
        accountProxy?.takeIf { it.enabled }?.let {
            return if (it.isActive) EffectiveProxy(it, ProxySource.ACCOUNT)
            else EffectiveProxy(null, ProxySource.ACCOUNT, invalidAccount = true)
        }
        if (globalInvalid) {
            return EffectiveProxy(null, ProxySource.GLOBAL, invalidGlobal = true)
        }
        globalProxy?.takeIf { it.isActive }?.let {
            return EffectiveProxy(it, ProxySource.GLOBAL)
        }
        return EffectiveProxy()
    }
}

/**
 * Settings global proxy, local to this phone only: never in the
 * plain cookie backup, the encrypted backup, or any export (both
 * backup builders write account fields by hand and never read
 * these prefs; import ignores proxy fields entirely).
 *
 * Stored in the same "app_settings" prefs as language/appearance:
 * "globalProxyUrl" holds only scheme://host:port (no credentials
 * at all), the username sits beside it, and the password is the
 * KeyStore-encrypted cipher, exactly like an account proxy.
 */
object GlobalProxyStore {
    private const val PREFS = "app_settings"
    private const val KEY_URL = "globalProxyUrl"
    private const val KEY_USERNAME = "globalProxyUsername"
    private const val KEY_PASSWORD_CIPHER = "globalProxyPasswordCipher"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Stored scheme://host:port (masked by construction), or null. */
    fun globalProxyUrl(context: Context): String? =
        prefs(context).getString(KEY_URL, null)?.trim()?.ifEmpty { null }

    fun hasStored(context: Context): Boolean = globalProxyUrl(context) != null

    /** Parsed global proxy, or null when unset or unusable. */
    fun settings(context: Context): AccountProxySettings? {
        val url = globalProxyUrl(context) ?: return null
        val parsed = ProxyLogic.parse(url)?.first ?: return null
        val username = prefs(context).getString(KEY_USERNAME, null)
            ?.trim()?.ifEmpty { null }
        val cipher = prefs(context).getString(KEY_PASSWORD_CIPHER, null)
            ?.ifEmpty { null }
        // Half an auth pair is unusable: fail closed via invalid.
        if ((username == null) != (cipher == null)) return null
        parsed.username = username
        parsed.passwordCipher = cipher
        return parsed.takeIf { it.isActive }
    }

    /** A global proxy is stored but does not parse/validate. */
    fun hasInvalidStored(context: Context): Boolean =
        hasStored(context) && settings(context) == null

    fun effective(context: Context, account: MuseAccount): EffectiveProxy =
        ProxyResolution.effective(
            account.proxy, settings(context), hasInvalidStored(context))

    /**
     * Saves [settings] + plain [password] (encrypted here, never
     * stored plain). False when the password cannot be encrypted,
     * in which case nothing is changed.
     */
    fun save(
        context: Context, settings: AccountProxySettings, password: String?
    ): Boolean {
        val cipher = if (!settings.username.isNullOrEmpty()) {
            if (password.isNullOrEmpty()) return false
            ProxyPasswordCrypto.encrypt(password) ?: return false
        } else null
        prefs(context).edit()
            .putString(KEY_URL, settings.maskedLabel)
            .apply {
                if (settings.username.isNullOrEmpty()) {
                    remove(KEY_USERNAME); remove(KEY_PASSWORD_CIPHER)
                } else {
                    putString(KEY_USERNAME, settings.username)
                    putString(KEY_PASSWORD_CIPHER, cipher)
                }
            }
            .apply()
        return true
    }

    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_URL).remove(KEY_USERNAME)
            .remove(KEY_PASSWORD_CIPHER).apply()
    }
}

/** Quota reading: base plan plus optional additional-token row (iOS QuotaSnapshot). */
data class QuotaSnapshot(
    var planLabel: String,
    var planValue: String,
    var planSubtext: String? = null,
    var planUsedPercent: Int? = null,
    var extraLabel: String? = null,
    var extraValue: String? = null,
    var extraSubtext: String? = null,
    var extraUsedPercent: Int? = null,
    var checkedAt: Long = System.currentTimeMillis(),
    // New optional fields; legacy snapshots intentionally remain unknown.
    val planBalance: QuotaTotals.Balance? = null,
    val additionalBalance: QuotaTotals.Balance? = null
) {
    val totalRemainingPercent: Int? get() = QuotaTotals.remainingPercent(planBalance, additionalBalance)
    fun isStale(now: Long = System.currentTimeMillis()): Boolean =
        checkedAt <= 0L || checkedAt > now || now - checkedAt > 30 * 60 * 1000L

    private fun balanceJson(balance: QuotaTotals.Balance): JSONObject = JSONObject().apply {
        put("remaining", balance.remaining); put("capacity", balance.capacity); put("unit", balance.unit)
    }

    val planRemainingPercent: Int? get() = planUsedPercent?.let { (100 - it).coerceIn(0, 100) }
    val extraRemainingPercent: Int? get() = extraUsedPercent?.let { (100 - it).coerceIn(0, 100) }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("planLabel", planLabel); o.put("planValue", planValue)
        planSubtext?.let { o.put("planSubtext", it) }
        planUsedPercent?.let { o.put("planUsedPercent", it) }
        extraLabel?.let { o.put("extraLabel", it) }
        extraValue?.let { o.put("extraValue", it) }
        extraSubtext?.let { o.put("extraSubtext", it) }
        extraUsedPercent?.let { o.put("extraUsedPercent", it) }
        o.put("checkedAt", checkedAt)
        planBalance?.takeIf { it.valid() }?.let { o.put("planBalance", balanceJson(it)) }
        additionalBalance?.takeIf { it.valid() }?.let { o.put("additionalBalance", balanceJson(it)) }
        return o
    }

    companion object {
        private fun balance(o: JSONObject?): QuotaTotals.Balance? {
            if (o == null) return null
            val remaining = o.opt("remaining") as? Number ?: return null
            val capacity = o.opt("capacity") as? Number ?: return null
            val unit = o.opt("unit") as? String ?: return null
            return QuotaTotals.Balance(remaining.toDouble(), capacity.toDouble(), unit)
                .takeIf { it.valid() }
        }

        fun fromJson(o: JSONObject): QuotaSnapshot = QuotaSnapshot(
            planLabel = o.optString("planLabel"),
            planValue = o.optString("planValue"),
            planSubtext = o.optString("planSubtext").ifEmpty { null },
            planUsedPercent = (o.opt("planUsedPercent") as? Number)?.toInt()?.takeIf { it in 0..100 },
            extraLabel = o.optString("extraLabel").ifEmpty { null },
            extraValue = o.optString("extraValue").ifEmpty { null },
            extraSubtext = o.optString("extraSubtext").ifEmpty { null },
            extraUsedPercent = (o.opt("extraUsedPercent") as? Number)?.toInt()?.takeIf { it in 0..100 },
            checkedAt = o.optLong("checkedAt", 0L),
            planBalance = balance(o.optJSONObject("planBalance")),
            additionalBalance = balance(o.optJSONObject("additionalBalance"))
        )
    }
}

// ---- Group chat models (iOS GroupChatModels.swift) ----

enum class GroupChatStatus(val label: String) {
    QUEUED("Queued"), PREPARING("Preparing"), SENDING("Sending"),
    WAITING("Waiting for reply"), DONE("Done"), FAILED("Failed"),
    NEEDS_LOGIN("Needs sign-in"), TIMED_OUT("Timed out"), CANCELLED("Cancelled"),
    STOPPED("Stopped");

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == NEEDS_LOGIN ||
            this == TIMED_OUT || this == CANCELLED || this == STOPPED

    companion object {
        fun of(s: String): GroupChatStatus =
            values().firstOrNull { it.name == s } ?: DONE
    }
}

enum class GroupWorkflowMode(val raw: String, val label: String) {
    PARALLEL("parallel", "Parallel"),
    REVIEW("review", "Review"),
    A2A_RELAY("a2a_relay", "A2A relay"),
    COMMANDER("commander", "Commander");

    companion object {
        fun of(s: String): GroupWorkflowMode =
            values().firstOrNull { it.raw == s } ?: PARALLEL
    }
}

data class GroupChatMember(var accountId: String, var role: String? = null) {
    fun toJson() = JSONObject().also { o ->
        o.put("accountId", accountId); role?.let { o.put("role", it) }
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupChatMember(
            o.optString("accountId"), o.optString("role").ifEmpty { null }
        )
    }
}

data class GroupSharedSkill(
    var id: String = newId(),
    var name: String = "",
    var description: String = "",
    var content: String = "",
    var enabled: Boolean = true
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name); o.put("description", description)
        o.put("content", content); o.put("enabled", enabled)
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupSharedSkill(
            o.optString("id").ifEmpty { newId() }, o.optString("name"),
            o.optString("description"), o.optString("content"),
            if (o.has("enabled")) o.optBoolean("enabled") else true
        )
    }
}

data class GroupChatAttachment(
    var id: String = newId(),
    var mimeType: String = "image/jpeg",
    var dataUrl: String = "",
    var name: String? = null
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("kind", "image"); o.put("mimeType", mimeType)
        o.put("dataUrl", dataUrl); name?.let { o.put("name", it) }
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupChatAttachment(
            o.optString("id").ifEmpty { newId() },
            o.optString("mimeType").ifEmpty { "image/jpeg" },
            o.optString("dataUrl"),
            o.optString("name").ifEmpty { null }
        )
    }
}

/** Prompt and reply text only — never cookies or tokens. */
data class GroupChatMessage(
    var id: String = newId(),
    var isUser: Boolean = false,
    var accountId: String? = null,
    var senderName: String = "",
    var colorHex: String? = null,
    var content: String = "",
    var date: Long = System.currentTimeMillis(),
    var status: GroupChatStatus = GroupChatStatus.DONE,
    var targets: MutableList<String> = mutableListOf(),
    var error: String? = null,
    var stageLabel: String? = null,
    var hopDepth: Int? = null,
    var autoRouted: Boolean = false,
    var quoteMessageId: String? = null,
    var quoteSenderName: String? = null,
    var quoteSnippet: String? = null,
    var attachments: MutableList<GroupChatAttachment> = mutableListOf()
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("isUser", isUser)
        accountId?.let { o.put("accountId", it) }
        o.put("senderName", senderName)
        colorHex?.let { o.put("colorHex", it) }
        o.put("content", content); o.put("date", date); o.put("status", status.name)
        o.put("targets", JSONArray(targets))
        error?.let { o.put("error", it) }
        stageLabel?.let { o.put("stageLabel", it) }
        hopDepth?.let { o.put("hopDepth", it) }
        o.put("autoRouted", autoRouted)
        quoteMessageId?.let { o.put("quoteMessageId", it) }
        quoteSenderName?.let { o.put("quoteSenderName", it) }
        quoteSnippet?.let { o.put("quoteSnippet", it) }
        if (attachments.isNotEmpty()) {
            o.put("attachments", JSONArray().also { a -> attachments.forEach { a.put(it.toJson()) } })
        }
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatMessage {
            val targets = mutableListOf<String>()
            o.optJSONArray("targets")?.let { a ->
                for (i in 0 until a.length()) targets.add(a.optString(i))
            }
            return GroupChatMessage(
                id = o.optString("id").ifEmpty { newId() },
                isUser = o.optBoolean("isUser"),
                accountId = o.optString("accountId").ifEmpty { null },
                senderName = o.optString("senderName"),
                colorHex = o.optString("colorHex").ifEmpty { null },
                content = o.optString("content"),
                date = o.optLong("date", 0L),
                status = GroupChatStatus.of(o.optString("status")),
                targets = targets,
                error = o.optString("error").ifEmpty { null },
                stageLabel = o.optString("stageLabel").ifEmpty { null },
                hopDepth = if (o.has("hopDepth")) o.optInt("hopDepth") else null,
                autoRouted = o.optBoolean("autoRouted"),
                quoteMessageId = o.optString("quoteMessageId").ifEmpty { null },
                quoteSenderName = o.optString("quoteSenderName").ifEmpty { null },
                quoteSnippet = o.optString("quoteSnippet").ifEmpty { null },
                attachments = mutableListOf<GroupChatAttachment>().also { list ->
                    o.optJSONArray("attachments")?.let { a ->
                        for (i in 0 until a.length()) {
                            a.optJSONObject(i)?.let { list.add(GroupChatAttachment.fromJson(it)) }
                        }
                    }
                }
            )
        }
    }
}

data class GroupChatGroup(
    var id: String = newId(),
    var name: String = "",
    var members: MutableList<GroupChatMember> = mutableListOf(),
    var sharedContext: String = "",
    var skills: MutableList<GroupSharedSkill> = mutableListOf(),
    var workflowMode: GroupWorkflowMode = GroupWorkflowMode.PARALLEL,
    var maxRelayHops: Int = 2,
    var messages: MutableList<GroupChatMessage> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis(),
    /** Desktop thread bindings ("muse:<accountId>" -> chat URL),
     *  carried by the encrypted backup so a group restored from
     *  Mac/Windows keeps pointing at the same chats. The Android
     *  engine sends into the already-open chat, so it reads these
     *  only as restore data for now. */
    var threadBindings: MutableMap<String, String> = mutableMapOf()
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name)
        o.put("members", JSONArray().also { a -> members.forEach { a.put(it.toJson()) } })
        o.put("sharedContext", sharedContext)
        o.put("skills", JSONArray().also { a -> skills.forEach { a.put(it.toJson()) } })
        o.put("workflowMode", workflowMode.raw); o.put("maxRelayHops", maxRelayHops)
        o.put("messages", JSONArray().also { a -> messages.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
        o.put("threadBindings", JSONObject().also { b ->
            for ((k, v) in threadBindings) b.put(k, v)
        })
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatGroup {
            val g = GroupChatGroup(
                id = o.optString("id").ifEmpty { newId() },
                name = o.optString("name"),
                sharedContext = o.optString("sharedContext").take(8000),
                workflowMode = GroupWorkflowMode.of(o.optString("workflowMode")),
                maxRelayHops = o.optInt("maxRelayHops", 2).coerceIn(1, 3),
                createdAt = o.optLong("createdAt", 0L)
            )
            o.optJSONArray("members")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.members.add(GroupChatMember.fromJson(it)) }
            }
            o.optJSONArray("skills")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.skills.add(GroupSharedSkill.fromJson(it)) }
            }
            o.optJSONArray("messages")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.messages.add(GroupChatMessage.fromJson(it)) }
            }
            o.optJSONObject("threadBindings")?.let { b ->
                for (k in b.keys()) b.optString(k).takeIf { it.isNotEmpty() }
                    ?.let { g.threadBindings[k] = it }
            }
            return g
        }
    }
}

/**
 * One auto-approved click, for the audit log. Time + account + the
 * button label only — never the approval card's text.
 */
data class ScheduledTaskItem(
    var title: String = "", var schedule: String = "",
    var nextRun: String = "", var status: String = "", var source: String = "network"
)

data class UsageHourBucket(
    var hourStartMs: Long = 0, var accountId: String = "",
    var quotaDeltaPercent: Double = 0.0, var readings: Int = 0
) {
    fun toJson() = JSONObject().also { o ->
        o.put("hourStartMs", hourStartMs); o.put("accountId", accountId)
        o.put("quotaDeltaPercent", quotaDeltaPercent); o.put("readings", readings)
    }
    companion object {
        fun fromJson(o: JSONObject) = UsageHourBucket(
            o.optLong("hourStartMs"), o.optString("accountId"),
            o.optDouble("quotaDeltaPercent"), o.optInt("readings"))
    }
}

data class AutoApproveLogEntry(
    var id: String = newId(),
    var accountId: String,
    var accountName: String,
    var at: Long,
    var label: String
) {
    fun toJson(): JSONObject = JSONObject().also { o ->
        o.put("id", id); o.put("accountId", accountId)
        o.put("accountName", accountName); o.put("at", at); o.put("label", label)
    }
    companion object {
        fun fromJson(o: JSONObject) = AutoApproveLogEntry(
            id = o.optString("id").ifEmpty { newId() },
            accountId = o.optString("accountId"),
            accountName = o.optString("accountName"),
            at = o.optLong("at", 0L),
            label = o.optString("label")
        )
    }
}

// ---- Store ----

class AppStore(context: Context) {
    private val dir: File = context.filesDir
    val accounts = mutableListOf<MuseAccount>()
    val groups = mutableListOf<GroupChatGroup>()
    val quota = mutableMapOf<String, QuotaSnapshot>()
    /** Audit log of auto-approved clicks (newest last, capped at 100). */
    val autoApproveLog = mutableListOf<AutoApproveLogEntry>()
    val scheduledByAccount = mutableMapOf<String, List<ScheduledTaskItem>>()
    val hourlyBuckets = mutableListOf<UsageHourBucket>()

    init {
        readJson("accounts.json")?.optJSONArray("accounts")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                MuseAccount.fromJson(o)?.let { accounts.add(it) }
            }
        }
        readJson("groups.json")?.optJSONArray("groups")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { groups.add(GroupChatGroup.fromJson(it)) }
        }
        // A round interrupted by process death must not come back "waiting"
        // forever: anything non-terminal is honestly marked failed.
        var repaired = false
        for (g in groups) for (m in g.messages) {
            if (!m.isUser && !m.status.isTerminal) {
                m.status = GroupChatStatus.FAILED
                m.error = "The app closed while this round was running. The prompt may already have been sent — open the account to check the chat."
                repaired = true
            }
        }
        if (repaired) saveGroups()
        readJson("quota-cache.json")?.let { o ->
            for (key in o.keys()) o.optJSONObject(key)?.let { quota[key] = QuotaSnapshot.fromJson(it) }
        }
        readJson("usage-hourly.json")?.optJSONArray("buckets")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                hourlyBuckets.add(UsageHourBucket.fromJson(it))
            }
        }
        readJson("auto-approve-log.json")?.optJSONArray("entries")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                autoApproveLog.add(AutoApproveLogEntry.fromJson(it))
            }
        }
    }

    fun account(id: String?): MuseAccount? = accounts.firstOrNull { it.id == id }
    fun group(id: String?): GroupChatGroup? = groups.firstOrNull { it.id == id }

    fun saveAccounts() = writeJson("accounts.json", JSONObject().also { o ->
        o.put("accounts", JSONArray().also { a -> accounts.forEach { a.put(it.toJson()) } })
    })

    fun saveGroups() = writeJson("groups.json", JSONObject().also { o ->
        o.put("groups", JSONArray().also { a -> groups.forEach { a.put(it.toJson()) } })
    })

    fun saveQuota() = writeJson("quota-cache.json", JSONObject().also { o ->
        for ((k, v) in quota) o.put(k, v.toJson())
    })

    fun saveHourly() = writeJson("usage-hourly.json", JSONObject().also { o ->
        o.put("buckets", JSONArray().also { a -> hourlyBuckets.forEach { a.put(it.toJson()) } })
    })

    /** Positive plan-quota delta between readings -> current hour bucket. */
    fun recordHourlyDelta(accountId: String, previous: QuotaSnapshot?, next: QuotaSnapshot) {
        val prev = previous?.planUsedPercent ?: return
        val cur = next.planUsedPercent ?: return
        val delta = (cur - prev).toDouble()
        if (delta <= 0 || delta > 100) return
        val hourMs = System.currentTimeMillis() / 3_600_000L * 3_600_000L
        val existing = hourlyBuckets.firstOrNull {
            it.hourStartMs == hourMs && it.accountId == accountId
        }
        if (existing != null) {
            existing.quotaDeltaPercent += delta; existing.readings++
        } else {
            hourlyBuckets.add(UsageHourBucket(hourMs, accountId, delta, 1))
        }
        hourlyBuckets.removeAll { it.hourStartMs < hourMs - 48 * 3_600_000L }
        saveHourly()
    }

    fun hourlySeries24h(): List<Pair<Long, Double>> {
        val current = System.currentTimeMillis() / 3_600_000L * 3_600_000L
        return (0 until 24).map { offset ->
            val start = current - (23 - offset) * 3_600_000L
            start to hourlyBuckets.filter { it.hourStartMs == start }
                .sumOf { it.quotaDeltaPercent }
        }
    }

    /** Appends drained page-side clicks to the audit log. */
    fun appendAutoApproveLog(entries: List<AutoApproveLogEntry>) {
        if (entries.isEmpty()) return
        autoApproveLog.addAll(entries)
        while (autoApproveLog.size > 100) autoApproveLog.removeAt(0)
        writeJson("auto-approve-log.json", JSONObject().also { o ->
            o.put("entries", JSONArray().also { a -> autoApproveLog.forEach { a.put(it.toJson()) } })
        })
    }

    /**
     * Guarded cookie mirror update (iOS AccountStore.updateCookies):
     * never empty-over-good, never lose every auth cookie at once — one
     * partial read must not destroy a good backup mirror.
     */
    fun updateCookieMirror(id: String, fresh: List<StoredCookie>) {
        val acc = account(id) ?: return
        if (fresh.isEmpty() && acc.cookies.isNotEmpty()) return
        val hadAuth = acc.cookies.any { CookieLogic.isAuthCookieName(it.name) }
        val hasAuth = fresh.any { CookieLogic.isAuthCookieName(it.name) }
        if (hadAuth && !hasAuth) return
        val sorted = fresh.sortedWith(compareBy({ it.domain }, { it.path }, { it.name }))
        if (sorted != acc.cookies) {
            acc.cookies = sorted.toMutableList()
            saveAccounts()
        }
    }

    // Pending profile deletions: ProfileStore.deleteProfile only works
    // cleanly when the profile was not touched this process, so deleted
    // UUIDs are recorded and processed at the next startup, before any
    // profile is touched.
    fun pendingProfileDeletions(): List<String> {
        val f = File(dir, "pending-profile-deletions.json")
        if (!f.exists()) return emptyList()
        return try {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
    }

    fun setPendingProfileDeletions(ids: List<String>) {
        val f = File(dir, "pending-profile-deletions.json")
        if (ids.isEmpty()) { f.delete(); return }
        writeAtomic(f, JSONArray(ids.distinct()).toString())
    }

    fun addPendingProfileDeletions(ids: List<String>) =
        setPendingProfileDeletions(pendingProfileDeletions() + ids)

    private fun readJson(name: String): JSONObject? = try {
        val f = File(dir, name)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    private fun writeJson(name: String, o: JSONObject) = writeAtomic(File(dir, name), o.toString())

    private fun writeAtomic(f: File, text: String) {
        try {
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        } catch (e: Exception) {
            // A failed save must never crash the UI; the next mutation retries.
        }
    }
}
