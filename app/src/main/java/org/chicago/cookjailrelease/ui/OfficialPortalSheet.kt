package org.chicago.cookjailrelease.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Full-screen in-app viewer for https://iic.ccsheriff.org/DetaineeDischarge that fixes
 * Cook County's Bootstrap `ratio-16x9` mobile iframe CSS so the full discharge table
 * displays cleanly instead of clipping at ~210px height on phones.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfficialPortalDialog(
    url: String,
    title: String,
    onDismiss: () -> Unit,
    onOpenInExternalBrowser: (String) -> Unit
) {
    var isPageLoading by remember { mutableStateOf(true) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = url.removePrefix("https://"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Filled.Close, contentDescription = "Close portal viewer")
                        }
                    },
                    actions = {
                        IconButton(onClick = { webViewRef?.reload() }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Reload page")
                        }
                        IconButton(onClick = { onOpenInExternalBrowser(url) }) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open in browser")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isPageLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        createPortalWebView(
                            context = ctx,
                            initialUrl = url,
                            onLoadingChanged = { loading -> isPageLoading = loading },
                            onOpenExternal = onOpenInExternalBrowser
                        ).also { webViewRef = it }
                    }
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createPortalWebView(
    context: android.content.Context,
    initialUrl: String,
    onLoadingChanged: (Boolean) -> Unit,
    onOpenExternal: (String) -> Unit
): WebView {
    // Inject responsive CSS so Cook County's `.ratio.ratio-16x9` container does not crop the discharge table on mobile
    val mobileIframeFixJs = """
        (function() {
            var id = 'ccrm-mobile-iframe-fix';
            if (document.getElementById(id)) return;
            var style = document.createElement('style');
            style.id = id;
            style.textContent =
                '#detainee-discharge-iframe.ratio::before, .ratio.ratio-16x9::before { padding-top: 0 !important; display: none !important; } ' +
                '#detainee-discharge-iframe { aspect-ratio: auto !important; width: 100% !important; height: 88vh !important; min-height: 700px !important; } ' +
                '#detainee-discharge-iframe iframe { position: relative !important; width: 100% !important; height: 88vh !important; min-height: 700px !important; border: 0 !important; } ' +
                'footer.fixed-bottom, .custom-footer { position: static !important; }';
            (document.head || document.documentElement).appendChild(style);
        })();
    """.trimIndent()

    return WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUri = request?.url ?: return false
                val host = targetUri.host?.lowercase().orEmpty()
                val isHttps = targetUri.scheme.equals("https", ignoreCase = true)
                val isAllowedCcso = isHttps && (
                    host == "ccsheriff.org" ||
                        host.endsWith(".ccsheriff.org") ||
                        host == "cookcountysheriffil.gov" ||
                        host.endsWith(".cookcountysheriffil.gov")
                    )
                if (isAllowedCcso) return false
                onOpenExternal(targetUri.toString())
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                onLoadingChanged(false)
                view?.evaluateJavascript(mobileIframeFixJs, null)
            }
        }
        loadUrl(initialUrl)
    }
}
