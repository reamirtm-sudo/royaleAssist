package com.macle.royaleassist.lookup

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.viewinterop.AndroidView
import com.macle.royaleassist.L
import com.macle.royaleassist.RoyaleAssistApp
import com.macle.royaleassist.ui.RoyalTheme
import com.macle.royaleassist.ui.VERIFY_CHECKING
import com.macle.royaleassist.ui.VERIFY_CHECKING_APP_ACCESS
import com.macle.royaleassist.ui.VERIFY_DONE
import com.macle.royaleassist.ui.VERIFY_EXTERNAL_REDIRECT
import com.macle.royaleassist.ui.VERIFY_HTTP_BLOCKED
import com.macle.royaleassist.ui.VERIFY_HTTP_CHECK_FAILED
import com.macle.royaleassist.ui.VERIFY_LOAD_ERROR
import com.macle.royaleassist.ui.VERIFY_WAITING_FOR_CLEARANCE
import com.macle.royaleassist.ui.VerifyScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Shows royaleapi.com in a WebView so the user can pass Cloudflare's browser check.
 * The check is only reported as complete after the app's own HTTP client can fetch RoyaleAPI
 * with the cookie and the exact User-Agent used by this WebView.
 */
class VerifyActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val status = mutableStateOf(VERIFY_CHECKING)

    private var done = false
    private var checkingAppAccess = false
    private var appAccessCheckAttempted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        web = WebView(this)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Explicitly make the WebView UA match the value used by AndroidHttpPlatform/OkHttp.
        web.settings.userAgentString = WebSettings.getDefaultUserAgent(this)
        (application as RoyaleAssistApp).http.resetUserAgent()

        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                L.i("verify: web console ${message.messageLevel()}: ${message.message()}")
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (!done) status.value = VERIFY_CHECKING
                L.i("verify: page started $url")
            }

            override fun onPageFinished(view: WebView, url: String) {
                L.i("verify: loaded '${view.title}' $url")
                checkPassed()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme.orEmpty().lowercase()
                if (scheme == "http" || scheme == "https") return false

                // Do not let a page launch another app/browser and silently abandon this verifier.
                L.w("verify: blocked non-web redirect ${request.url}")
                status.value = VERIFY_EXTERNAL_REDIRECT
                return true
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    L.w("verify: page load failed (${error.errorCode}): ${error.description}")
                    status.value = VERIFY_LOAD_ERROR
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse,
            ) {
                if (request.isForMainFrame) {
                    L.w("verify: HTTP ${errorResponse.statusCode} at ${request.url}")
                }
            }
        }

        setContent {
            RoyalTheme {
                VerifyScreen(
                    status = status.value,
                    onClose = { finish() },
                    onReload = {
                        done = false
                        checkingAppAccess = false
                        appAccessCheckAttempted = false
                        status.value = VERIFY_CHECKING
                        web.reload()
                    },
                ) { modifier ->
                    AndroidView(factory = { web }, modifier = modifier)
                }
            }
        }

        // Cloudflare can update the challenge in-place without a new onPageFinished callback.
        web.postDelayed(poll, 1000)
        val q = intent.getStringExtra(EXTRA_QUERY) ?: "Macle"
        web.loadUrl(RoyaleApiWeb.searchUrl(q, exact = true))
    }

    private val poll = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            checkPassed()
            web.postDelayed(this, 1000)
        }
    }

    private fun checkPassed() {
        if (done || checkingAppAccess || appAccessCheckAttempted || isFinishing) return

        val title = web.title.orEmpty()
        if (!VerifyCheck.passed(title, web.url)) return

        val cookieManager = CookieManager.getInstance()
        if (!VerifyCheck.hasClearanceCookie(cookieManager.getCookie(RoyaleApiWeb.BASE))) {
            status.value = VERIFY_WAITING_FOR_CLEARANCE
            return
        }

        // A cookie in WebView alone is not enough: verify that OkHttp can use it too.
        cookieManager.flush()
        checkingAppAccess = true
        status.value = VERIFY_CHECKING_APP_ACCESS
        L.i("verify: cf_clearance detected; testing app HTTP access")

        val app = application as RoyaleAssistApp
        app.http.resetUserAgent()
        app.appScope.launch {
            val result = try {
                app.http.getHtml(RoyaleApiHealth.PROBE_URL)
                AppAccessResult.SUCCESS
            } catch (e: CloudflareBlockedException) {
                AppAccessResult.BLOCKED
            } catch (e: Exception) {
                L.w("verify: app access check failed: ${e.message}")
                AppAccessResult.FAILED
            }

            runOnUiThread {
                checkingAppAccess = false
                if (isFinishing || isDestroyed) return@runOnUiThread

                appAccessCheckAttempted = true
                when (result) {
                    AppAccessResult.SUCCESS -> {
                        done = true
                        L.i("verify: completed; app HTTP client can access RoyaleAPI")
                        _verified.value = _verified.value + 1
                        status.value = VERIFY_DONE
                    }
                    AppAccessResult.BLOCKED -> {
                        L.w("verify: WebView has cf_clearance but app HTTP client is still blocked")
                        status.value = VERIFY_HTTP_BLOCKED
                    }
                    AppAccessResult.FAILED -> {
                        status.value = VERIFY_HTTP_CHECK_FAILED
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        web.removeCallbacks(poll)
        web.destroy()
        super.onDestroy()
    }

    private enum class AppAccessResult { SUCCESS, BLOCKED, FAILED }

    companion object {
        private const val EXTRA_QUERY = "q"
        private val _verified = MutableStateFlow(0)

        /** Increments only after the app's own HTTP client has passed the same RoyaleAPI check. */
        val verified: StateFlow<Int> = _verified.asStateFlow()

        fun intent(context: Context, query: String? = null) =
            Intent(context, VerifyActivity::class.java)
                .putExtra(EXTRA_QUERY, query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
