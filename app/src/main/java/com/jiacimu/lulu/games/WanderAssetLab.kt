package com.jiacimu.lulu.games

import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream

/** Only trusted packaged code runs here. User-selected resource bytes are never sent to an API. */
@Composable
internal fun WanderAssetLab(onClose: () -> Unit) {
    val close = rememberUpdatedState(onClose)
    val viewRef = remember { arrayOfNulls<WebView>(1) }
    val callback = remember { arrayOfNulls<ValueCallback<Array<Uri>>>(1) }
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val exporter = remember(context) { WanderModelExport(context) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> exporter.complete(uri) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = callback[0]
        callback[0] = null
        pending?.onReceiveValue(uri?.let { arrayOf(it) })
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    viewRef[0]?.evaluateJavascript("window.__wanderPause?.(true)", null)
                    viewRef[0]?.onPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    viewRef[0]?.onResume()
                    viewRef[0]?.evaluateJavascript("window.__wanderPause?.(false)", null)
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            exporter.close()
            callback[0]?.onReceiveValue(null)
            callback[0] = null
            viewRef[0]?.let {
                it.removeJavascriptInterface("WanderExit")
                it.stopLoading()
                it.destroy()
            }
            viewRef[0] = null
        }
    }
    Dialog(onDismissRequest = { close.value() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true)) {
        Surface(Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    val loader = WebViewAssetLoader.Builder()
                        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
                        .build()
                    WebView(context).also { view ->
                        viewRef[0] = view
                        view.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        }
                        view.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                val uri = request.url
                                if (uri.scheme == "https" && uri.host == WebViewAssetLoader.DEFAULT_DOMAIN &&
                                    uri.path in setOf("/assets/wander/lab.html", "/assets/wander/lab.js")) {
                                    loader.shouldInterceptRequest(uri)?.let { return it }
                                }
                                if (uri.scheme in setOf("blob", "data")) return null
                                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                                    emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                view.post { close.value() }
                                return true
                            }
                        }
                        view.webChromeClient = object : WebChromeClient() {
                            override fun onShowFileChooser(webView: WebView, filePathCallback: ValueCallback<Array<Uri>>,
                                fileChooserParams: FileChooserParams): Boolean {
                                callback[0]?.onReceiveValue(null)
                                callback[0] = filePathCallback
                                try {
                                    open.launch(arrayOf("*/*"))
                                } catch (_: Exception) {
                                    callback[0] = null
                                    filePathCallback.onReceiveValue(null)
                                }
                                return true
                            }
                        }
                        // Narrow, exit-only bridge; no access to user messages, credentials, or arbitrary native actions.
                        view.addJavascriptInterface(object {
                            @JavascriptInterface
                            fun close() { view.post { close.value() } }
                        }, "WanderExit")
                        exporter.bind(view, "https://"+WebViewAssetLoader.DEFAULT_DOMAIN, true) { name -> save.launch(name) }
                        view.loadUrl("https://"+WebViewAssetLoader.DEFAULT_DOMAIN+"/assets/wander/lab.html")
                    }
                }
            )
        }
    }
}
