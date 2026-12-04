package de.kalass.familyappifier.library

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

open class WebViewActivity : AppCompatActivity() {

    protected lateinit var webView: WebView
    protected lateinit var progressBar: ProgressBar

    private var startUrl: String = ""
    private var whitelist: List<String> = emptyList()
    private lateinit var webViewClient: WebViewClientImpl
    private lateinit var downloads: Downloads
    private lateinit var webShare: WebShare
    private lateinit var fileSystem: FileSystem

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)

        readMetaDataConfig()
        setupWebView()
        setupBackNavigation()

        if (savedInstanceState == null) {
            if (startUrl.isNotEmpty()) {
                webView.loadUrl(startUrl)
            } else {
                Toast.makeText(this, "Configuration Error: Start URL not specified", Toast.LENGTH_LONG).show()
            }
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun readMetaDataConfig() {
        try {
            // Try reading from activity metadata first
            val activityInfo = packageManager.getActivityInfo(componentName, PackageManager.GET_META_DATA)
            var bundle = activityInfo.metaData

            // Fallback to application metadata if not found in activity
            if (bundle == null || !bundle.containsKey("de.kalass.familyappifier.START_URL")) {
                val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
                bundle = appInfo.metaData
            }

            if (bundle != null) {
                startUrl = bundle.getString("de.kalass.familyappifier.START_URL") ?: ""
                val whitelistStr = bundle.getString("de.kalass.familyappifier.DOMAIN_WHITELIST") ?: ""
                if (whitelistStr.isNotEmpty()) {
                    whitelist = whitelistStr.split(",").map { it.trim() }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setupWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        
        // Cache settings - LOAD_DEFAULT uses web cache-control headers automatically
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // Zoom support
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        // Viewport and layout
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        // Without this, links with target="_blank" are silently dropped instead of
        // reaching onCreateWindow below
        settings.setSupportMultipleWindows(true)

        // Cookie management
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        // Sharing: the WebView has no Web Share API of its own
        webShare = WebShare(this, webView)
        // Writing into a folder: the WebView's own folder picker opens nothing
        fileSystem = FileSystem(this, webView)
        // A page disables its share button as soon as it finds no navigator.share, and
        // asks as early whether it can write into a folder, so both shims have to be in
        // place before the page's own scripts look for them. They are offered to every
        // origin, because only whitelisted ones ever load here anyway.
        val shims = listOf(WebShare.PAGE_SCRIPT, FileSystem.PAGE_SCRIPT)
        val earlyScripts = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            shims.forEach { WebViewCompat.addDocumentStartJavaScript(webView, it, setOf("*")) }
            emptyList()
        } else {
            shims
        }

        // Clients
        webViewClient = WebViewClientImpl(this, whitelist, earlyScripts)
        webView.webViewClient = webViewClient
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress == 100) {
                    progressBar.visibility = View.GONE
                } else {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = newProgress
                }
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                // A new window never reaches the WebViewClient, and its target URL is
                // only revealed to the WebView that receives the navigation. So a
                // throwaway WebView takes the request and applies the same rules:
                // whitelisted pages stay in the app, everything else goes to the system.
                val probe = WebView(view.context)
                probe.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        probeView: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val url = request.url
                        when {
                            // There is no second window to show it in, and loading it here
                            // would replace the page that generated it - so save it instead
                            isPageContent(url) -> downloads.save(url.toString())
                            webViewClient.isInternal(url) -> webView.loadUrl(url.toString())
                            else -> openExternally(this@WebViewActivity, url)
                        }
                        // Destroying it from inside its own callback would crash
                        view.post { probe.destroy() }
                        return true
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = probe
                resultMsg.sendToTarget()
                return true
            }
        }

        // Downloads integration
        downloads = Downloads(this, webView)
        webView.setDownloadListener(downloads)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    // Disable callback to call default system action
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        // Ensure cookies are flushed to persistent storage
        CookieManager.getInstance().flush()
        // A share whose files are still being handed over will never be sent now. One
        // that is already on its way to the chooser is unaffected - it is what paused
        // this activity.
        webShare.discardPending()
    }

    override fun onDestroy() {
        super.onDestroy()
        // The page is gone, so nothing will finish the files it was writing. What was
        // written stays in the folder the user chose.
        fileSystem.release()
    }
}
