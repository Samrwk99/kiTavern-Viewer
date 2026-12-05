package com.shinydiscoballsdev.kifossk

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.NetworkInterface
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Saved logins for password-protected servers (SillyTavern's basicAuthMode,
 * or a proxy asking for a login), and the sites the user chose never to save.
 *
 * Kept only inside this app: everything is encrypted with a key held in the
 * phone's secure hardware (Android Keystore), in a file excluded from backups
 * (see res/xml/backup_rules.xml and data_extraction_rules.xml). The key never
 * leaves the phone, so even a copied file can't be read elsewhere.
 *
 * A site is a server: its address plus port. On this phone, localhost,
 * 127.x.x.x and the phone's own addresses (such as its Wi-Fi IP) are all the
 * same site for a given port. Hosted servers are matched by the name typed,
 * never by the IP behind it (that changes, and is shared behind Cloudflare).
 */
object SavedLogins {

    data class Login(
        val id: String,
        val siteKey: String,
        val siteUrl: String,
        val username: String,
        val password: String,
        val lastUsed: Long
    )

    data class NeverSite(val siteKey: String, val siteUrl: String)

    /** The outcome of saving a login (from the login box or by hand). */
    enum class SaveResult { SAVED, UPDATED, UNCHANGED }

    private const val TAG = "SavedLogins"
    private const val PREFS_NAME = "saved_logins" // excluded from backups by name
    private const val KEY_DATA = "data"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "kiTavern_saved_logins"
    private const val THIS_PHONE = "this-phone"

    private val lock = Any()

    // ---- Sites --------------------------------------------------------------

    /**
     * The site a URL belongs to, or null if it isn't an http(s) address.
     * isOwnAddress: whether an IP address is (or was) this phone's own; by
     * default, the phone's current addresses.
     */
    fun siteKeyForUrl(url: String, isOwnAddress: (String) -> Boolean = ::isCurrentOwnAddress): String? {
        val uri = try { Uri.parse(url.trim()) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        return siteKey(host, port, isOwnAddress)
    }

    fun siteKey(host: String, port: Int, isOwnAddress: (String) -> Boolean = ::isCurrentOwnAddress): String {
        val h = host.trim().trim('[', ']').lowercase()
        val onPhone = h == "localhost" || h.startsWith("127.") || h == "::1" || h == "0.0.0.0" ||
            (looksLikeIp(h) && isOwnAddress(h))
        return (if (onPhone) THIS_PHONE else h) + ":" + port
    }

    /**
     * The address shown for a site: scheme, host and port only, as typed
     * (e.g. "http://localhost:8000"), or null if it isn't an http(s) address.
     */
    fun siteUrlFor(url: String): String? {
        val uri = try { Uri.parse(url.trim()) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotBlank() }?.lowercase() ?: return null
        val shownHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return if (uri.port > 0) "$scheme://$shownHost:${uri.port}" else "$scheme://$shownHost"
    }

    fun isThisPhoneSite(siteKey: String): Boolean = siteKey.startsWith("$THIS_PHONE:")

    private fun looksLikeIp(h: String): Boolean =
        h.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) || (h.contains(':') && !h.contains('.'))

    private fun isCurrentOwnAddress(h: String): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.inetAddresses.toList() }
            .any { it.hostAddress?.substringBefore('%')?.lowercase() == h }
    } catch (_: Exception) {
        false
    }

    // ---- Logins -------------------------------------------------------------

    fun logins(context: Context): List<Login> = synchronized(lock) {
        read(context).logins.sortedWith(compareBy({ it.siteUrl }, { it.username.lowercase() }))
    }

    /** Logins for one site, most recently used first. */
    fun loginsFor(context: Context, siteKey: String): List<Login> = synchronized(lock) {
        read(context).logins.filter { it.siteKey == siteKey }.sortedByDescending { it.lastUsed }
    }

    fun find(context: Context, siteKey: String, username: String): Login? = synchronized(lock) {
        read(context).logins.firstOrNull { it.siteKey == siteKey && it.username == username }
    }

    /**
     * Saves a login. The same site and username already saved: its password
     * is replaced (UPDATED), or left as it was if the same (UNCHANGED).
     */
    fun save(context: Context, siteKey: String, siteUrl: String, username: String,
             password: String): SaveResult = synchronized(lock) {
        val data = read(context)
        val now = System.currentTimeMillis()
        val existing = data.logins.indexOfFirst { it.siteKey == siteKey && it.username == username }
        val result: SaveResult
        if (existing >= 0) {
            val old = data.logins[existing]
            result = if (old.password == password) SaveResult.UNCHANGED else SaveResult.UPDATED
            data.logins[existing] = old.copy(password = password, siteUrl = siteUrl, lastUsed = now)
        } else {
            data.logins.add(Login(UUID.randomUUID().toString(), siteKey, siteUrl, username, password, now))
            result = SaveResult.SAVED
        }
        // Saving a login for a site means it is no longer "never save".
        data.never.removeAll { it.siteKey == siteKey }
        write(context, data)
        result
    }

    /**
     * Changes a saved login. Returns false if another saved login already has
     * this site and username (the caller asks before replacing it, then calls
     * again with replaceDuplicate = true).
     */
    fun update(context: Context, id: String, siteKey: String, siteUrl: String, username: String,
               password: String, replaceDuplicate: Boolean = false): Boolean = synchronized(lock) {
        val data = read(context)
        val index = data.logins.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized false
        val duplicate = data.logins.indexOfFirst {
            it.id != id && it.siteKey == siteKey && it.username == username
        }
        if (duplicate >= 0 && !replaceDuplicate) return@synchronized false
        val updated = data.logins[index].copy(
            siteKey = siteKey, siteUrl = siteUrl, username = username, password = password
        )
        data.logins[index] = updated
        if (duplicate >= 0) data.logins.removeAll { it.id != id && it.siteKey == siteKey && it.username == username }
        data.never.removeAll { it.siteKey == siteKey }
        write(context, data)
        true
    }

    /** Whether a different saved login already has this site and username. */
    fun hasDuplicate(context: Context, exceptId: String?, siteKey: String, username: String): Boolean =
        synchronized(lock) {
            read(context).logins.any { it.id != exceptId && it.siteKey == siteKey && it.username == username }
        }

    fun markUsed(context: Context, id: String) = synchronized(lock) {
        val data = read(context)
        val index = data.logins.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized
        data.logins[index] = data.logins[index].copy(lastUsed = System.currentTimeMillis())
        write(context, data)
    }

    fun delete(context: Context, id: String) = synchronized(lock) {
        val data = read(context)
        if (data.logins.removeAll { it.id == id }) write(context, data)
    }

    // ---- Sites never to save ------------------------------------------------

    fun neverSites(context: Context): List<NeverSite> = synchronized(lock) {
        read(context).never.sortedBy { it.siteUrl }
    }

    fun isNever(context: Context, siteKey: String): Boolean = synchronized(lock) {
        read(context).never.any { it.siteKey == siteKey }
    }

    fun addNever(context: Context, siteKey: String, siteUrl: String) = synchronized(lock) {
        val data = read(context)
        if (data.never.none { it.siteKey == siteKey }) {
            data.never.add(NeverSite(siteKey, siteUrl))
            write(context, data)
        }
    }

    fun removeNever(context: Context, siteKey: String) = synchronized(lock) {
        val data = read(context)
        if (data.never.removeAll { it.siteKey == siteKey }) write(context, data)
    }

    /** Removes every saved login and every site chosen never to save. */
    fun clearAll(context: Context) = synchronized(lock) {
        prefs(context).edit().remove(KEY_DATA).commit()
        Unit
    }

    // ---- Storage ------------------------------------------------------------

    private class Data(val logins: MutableList<Login>, val never: MutableList<NeverSite>)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun read(context: Context): Data {
        val stored = prefs(context).getString(KEY_DATA, null) ?: return Data(mutableListOf(), mutableListOf())
        return try {
            val json = JSONObject(decrypt(stored))
            val logins = mutableListOf<Login>()
            val loginArray = json.optJSONArray("logins") ?: JSONArray()
            for (i in 0 until loginArray.length()) {
                val o = loginArray.getJSONObject(i)
                logins.add(Login(
                    o.getString("id"), o.getString("siteKey"), o.getString("siteUrl"),
                    o.getString("username"), o.getString("password"), o.optLong("lastUsed")
                ))
            }
            val never = mutableListOf<NeverSite>()
            val neverArray = json.optJSONArray("never") ?: JSONArray()
            for (i in 0 until neverArray.length()) {
                val o = neverArray.getJSONObject(i)
                never.add(NeverSite(o.getString("siteKey"), o.getString("siteUrl")))
            }
            Data(logins, never)
        } catch (e: Exception) {
            // The key is gone (e.g. app data restored onto another phone) or the
            // file is damaged: nothing can be read, so start again empty.
            Log.w(TAG, "Saved logins could not be read; starting empty", e)
            prefs(context).edit().remove(KEY_DATA).commit()
            Data(mutableListOf(), mutableListOf())
        }
    }

    private fun write(context: Context, data: Data) {
        val json = JSONObject()
        json.put("logins", JSONArray().apply {
            data.logins.forEach {
                put(JSONObject()
                    .put("id", it.id).put("siteKey", it.siteKey).put("siteUrl", it.siteUrl)
                    .put("username", it.username).put("password", it.password)
                    .put("lastUsed", it.lastUsed))
            }
        })
        json.put("never", JSONArray().apply {
            data.never.forEach { put(JSONObject().put("siteKey", it.siteKey).put("siteUrl", it.siteUrl)) }
        })
        try {
            prefs(context).edit().putString(KEY_DATA, encrypt(json.toString())).commit()
        } catch (e: Exception) {
            Log.e(TAG, "Saved logins could not be written", e)
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val (ivText, sealedText) = stored.split(':', limit = 2).let { it[0] to it[1] }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(),
            GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(sealedText, Base64.NO_WRAP)), Charsets.UTF_8)
    }
}
