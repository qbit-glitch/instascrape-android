package com.instaloader.mobile.runtime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.instaloader.mobile.data.JobStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/**
 * Owns Instagram session durability.
 *
 * The scraper still consumes Playwright's storage_state.json schema, but the durable copy
 * is encrypted with an Android Keystore key. Plaintext state.json is materialized only
 * immediately before a scrape and deleted when the scrape flow exits.
 */
class SessionManager(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val bridge = StateJsonBridge(appCtx)
    private val store = JobStore(appCtx)
    private val json = Json { ignoreUnknownKeys = true }

    fun captureLoginFromWebView(): Boolean {
        val stateJson = bridge.captureStateJsonFromWebView() ?: return false
        if (!hasRequiredCookies(stateJson)) return false
        writeEncrypted(stateJson)
        deletePlaintextState()
        store.loggedIn = true
        return true
    }

    fun clearCapturedWebViewSession() {
        clearWebViewSession()
    }

    fun hasValidSession(): Boolean {
        val stateJson = readEncryptedOrNull() ?: return false
        val valid = hasRequiredCookies(stateJson)
        store.loggedIn = valid
        if (!valid) deletePlaintextState()
        return valid
    }

    fun materializeStateJsonForScraper(target: File): Boolean {
        val stateJson = readEncryptedOrNull()
        if (stateJson == null || !hasRequiredCookies(stateJson)) {
            clearSession()
            return false
        }
        deletePlaintextState()
        val parent = target.parentFile ?: error("Session target has no parent directory")
        parent.mkdirs()
        setOwnerOnlyDir(parent)
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(stateJson)
        setOwnerOnly(tmp)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Unable to materialize scraper session" }
        }
        setOwnerOnly(target)
        store.loggedIn = true
        return true
    }

    fun clearSession() {
        deleteSessionFiles()
        clearWebViewSession()
        store.loggedIn = false
    }

    suspend fun clearSessionAndWait() {
        deleteSessionFiles()
        clearWebViewSessionAndWait()
        store.loggedIn = false
    }

    private fun deleteSessionFiles() {
        val encryptedSession = Paths.encryptedSession(appCtx)
        encryptedSession.delete()
        File(encryptedSession.parentFile, "${encryptedSession.name}.tmp").delete()
        deletePlaintextState()
    }

    fun markExpired() {
        clearSession()
    }

    fun deletePlaintextState() {
        val state = Paths.stateJson(appCtx)
        state.delete()
        File(state.parentFile, "${state.name}.tmp").delete()
        Paths.scraperTmpBaseDir(appCtx)
            .walkTopDown()
            .filter {
                it.isFile &&
                    (it.name == "state.json" || it.name == "state.json.tmp" ||
                        (it.name.startsWith("state-") && it.name.endsWith(".json")))
            }
            .forEach { it.delete() }
    }

    private fun clearWebViewSession() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.removeSessionCookies(null)
        cookieManager.removeAllCookies(null)
        cookieManager.flush()
        WebStorage.getInstance().deleteAllData()
        deleteWebViewDataDirs()
    }

    private suspend fun clearWebViewSessionAndWait() {
        withContext(Dispatchers.Main.immediate) {
            val cookieManager = CookieManager.getInstance()
            withTimeoutOrNull(COOKIE_CLEAR_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    cookieManager.removeSessionCookies {
                        cookieManager.removeAllCookies {
                            cookieManager.flush()
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
        }
        deleteWebViewDataDirs()
    }

    private fun deleteWebViewDataDirs() {
        val dataDir = File(appCtx.applicationInfo.dataDir)
        listOf(
            File(dataDir, "app_webview"),
            File(appCtx.cacheDir, "WebView"),
        ).forEach { it.deleteRecursively() }
    }

    private fun readEncryptedOrNull(): String? {
        val file = Paths.encryptedSession(appCtx)
        if (!file.exists() || file.length() < 3) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes[0] != FORMAT_VERSION) error("Unsupported session format")
            val ivLength = bytes[1].toInt() and 0xff
            if (ivLength <= 0 || bytes.size <= 2 + ivLength) error("Corrupt session")
            val iv = bytes.copyOfRange(2, 2 + ivLength)
            val ciphertext = bytes.copyOfRange(2 + ivLength, bytes.size)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
        }.getOrElse {
            clearSession()
            null
        }
    }

    private fun writeEncrypted(stateJson: String) {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(stateJson.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val payload = ByteArray(2 + iv.size + ciphertext.size)
        payload[0] = FORMAT_VERSION
        payload[1] = iv.size.toByte()
        System.arraycopy(iv, 0, payload, 2, iv.size)
        System.arraycopy(ciphertext, 0, payload, 2 + iv.size, ciphertext.size)

        val target = Paths.encryptedSession(appCtx)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(payload)
        setOwnerOnly(tmp)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Unable to write encrypted session" }
        }
        setOwnerOnly(target)
    }

    private fun hasRequiredCookies(stateJson: String): Boolean {
        return runCatching {
            val root = json.parseToJsonElement(stateJson).jsonObject
            val names = root["cookies"]
                ?.jsonArray
                ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }
                ?.toSet()
                .orEmpty()
            names.containsAll(REQUIRED_COOKIES)
        }.getOrDefault(false)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun setOwnerOnly(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    private fun setOwnerOnlyDir(dir: File) {
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "instascrape_ig_session_v1"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
        private const val COOKIE_CLEAR_TIMEOUT_MS = 2_000L
        private val REQUIRED_COOKIES = setOf("sessionid", "csrftoken", "ds_user_id")
    }
}
