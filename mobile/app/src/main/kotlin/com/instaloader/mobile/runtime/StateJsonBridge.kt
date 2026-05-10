package com.instaloader.mobile.runtime

import android.content.Context
import android.webkit.CookieManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Captures cookies from the system WebView's CookieManager and writes them to disk in
 * Playwright's `storage_state.json` schema. SessionManager encrypts that JSON for
 * durable storage and materializes plaintext only when the scraper is about to run.
 *
 * IG cookies that actually matter: sessionid, csrftoken, ds_user_id, ig_did, mid.
 * The rest is noise but we capture it all anyway for forward-compat.
 */
class StateJsonBridge(private val ctx: Context) {

    @Serializable
    private data class StateCookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        val expires: Double = -1.0,    // session cookies; -1 = never
        val httpOnly: Boolean = false,
        val secure: Boolean = true,
        val sameSite: String = "Lax",
    )

    @Serializable
    private data class State(
        val cookies: List<StateCookie>,
        val origins: List<String> = emptyList(),
    )

    /** Serializes WebView cookies for instagram.com into Playwright-compatible JSON. */
    fun captureStateJsonFromWebView(): String? {
        val mgr = CookieManager.getInstance()
        // CookieManager.getCookie() returns a flat "k=v; k2=v2" string. We construct full entries.
        val raw = mgr.getCookie("https://www.instagram.com/") ?: return null
        val cookies = parseCookieString(raw, ".instagram.com")
        if (cookies.none { it.name == "sessionid" }) return null  // login wasn't completed
        val state = State(cookies = cookies)
        return Json.encodeToString(state)
    }

    private fun parseCookieString(s: String, domain: String): List<StateCookie> {
        return s.split(";")
            .mapNotNull { part ->
                val kv = part.trim().split("=", limit = 2)
                if (kv.size != 2 || kv[0].isBlank()) null
                else StateCookie(
                    name = kv[0].trim(),
                    value = kv[1].trim(),
                    domain = domain,
                    path = "/",
                    httpOnly = kv[0].trim() == "sessionid",   // best-effort
                )
            }
    }
}
