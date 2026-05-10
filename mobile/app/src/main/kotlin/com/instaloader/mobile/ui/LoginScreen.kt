package com.instaloader.mobile.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavHostController
import com.instaloader.mobile.BuildConfig
import com.instaloader.mobile.runtime.SessionManager

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val session = remember { SessionManager(ctx) }
    var captured by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var progress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val capturedState = rememberUpdatedState(captured)

    DisposableEffect(Unit) {
        onDispose {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
            if (capturedState.value) session.clearCapturedWebViewSession()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Log in to Instagram") },
                actions = {
                    IconButton(onClick = {
                        pageError = null
                        loading = true
                        webView?.reload()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reload")
                    }
                    if (captured) {
                        IconButton(onClick = {
                            nav.popBackStack()
                        }) {
                            Icon(Icons.Default.Check, contentDescription = "Done")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text(
                "Log in normally. We'll capture your session cookie when you reach the home feed.",
                Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (loading) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0, 100) / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            pageError?.let { message ->
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
                        TextButton(onClick = {
                            pageError = null
                            loading = true
                            webView?.reload()
                        }) {
                            Text("Retry")
                        }
                    }
                }
            }
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                factory = { context ->
                    WebView(context).apply {
                        webView = this
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setBackgroundColor(Color.WHITE)
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        WebView.setWebContentsDebuggingEnabled(
                            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = true
                        settings.blockNetworkImage = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.textZoom = 100
                        settings.userAgentString = MOBILE_CHROME_UA
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                                debugLog("progress=$newProgress url=${safeUrlForLog(view?.url)}")
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                loading = true
                                pageError = null
                                debugLog("page started: ${safeUrlForLog(url)}")
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                super.onPageCommitVisible(view, url)
                                loading = false
                                view?.requestLayout()
                                view?.invalidate()
                                debugLog("page visible: ${safeUrlForLog(url)}")
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                loading = false
                                view?.requestLayout()
                                view?.invalidate()
                                debugLog("page finished: ${safeUrlForLog(url)}")
                                // After login, IG redirects to / or /accounts/onetap/.
                                if (url?.contains("/accounts/login") == false &&
                                    url.contains("instagram.com")
                                ) {
                                    if (session.captureLoginFromWebView()) captured = true
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?,
                            ) {
                                super.onReceivedError(view, request, error)
                                if (request?.isForMainFrame == true) {
                                    loading = false
                                    pageError = "Instagram failed to load: ${error?.description ?: "unknown error"}"
                                }
                                debugLog(
                                    "web error main=${request?.isForMainFrame} " +
                                        "url=${safeUrlForLog(request?.url?.toString())} " +
                                        "error=${error?.description}",
                                )
                            }

                            override fun onReceivedHttpError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                errorResponse: WebResourceResponse?,
                            ) {
                                super.onReceivedHttpError(view, request, errorResponse)
                                debugLog(
                                    "http error main=${request?.isForMainFrame} " +
                                        "url=${safeUrlForLog(request?.url?.toString())} " +
                                        "status=${errorResponse?.statusCode}",
                                )
                            }

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?,
                            ) {
                                debugLog("ssl error code=${error?.primaryError}")
                                super.onReceivedSslError(view, handler, error)
                            }
                        }
                        loadUrl(LOGIN_URL)
                    }
                },
            )
            if (captured) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Check, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Session captured. Tap ✓ in the top bar to continue.")
                    }
                }
            }
        }
    }
}

private const val TAG = "InstaScrape/Login"
private const val LOGIN_URL = "https://www.instagram.com/accounts/login/?next=%2F"
private const val MOBILE_CHROME_UA =
    "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.6367.219 Mobile Safari/537.36"

private fun debugLog(message: String) {
    if (BuildConfig.DEBUG) Log.d(TAG, message)
}

private fun safeUrlForLog(url: String?): String {
    if (url.isNullOrBlank()) return "<none>"
    return runCatching {
        val parsed = Uri.parse(url)
        buildString {
            append(parsed.scheme ?: "https")
            append("://")
            append(parsed.host ?: "<unknown>")
            val path = parsed.path
            if (!path.isNullOrBlank()) append(path)
        }
    }.getOrDefault("<redacted-url>")
}
