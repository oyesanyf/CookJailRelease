import SwiftUI
import WebKit

/// Full-screen in-app viewer for https://iic.ccsheriff.org/DetaineeDischarge that fixes
/// Cook County's Bootstrap `.ratio.ratio-16x9` mobile iframe CSS so the full discharge table
/// displays cleanly instead of clipping at ~210px height on phones.
struct OfficialPortalWebSheet: View {
    let urlString: String
    let title: String

    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var isLoading = true
    @State private var reloadCounter = 0

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if isLoading {
                    ProgressView()
                        .progressViewStyle(.linear)
                }
                if let url = URL(string: urlString) {
                    PortalWebViewRepresentable(
                        url: url,
                        isLoading: $isLoading,
                        reloadCounter: reloadCounter,
                        onOpenExternal: { externalUrl in
                            openURL(externalUrl)
                        }
                    )
                    .ignoresSafeArea(edges: .bottom)
                } else {
                    Text("Invalid portal URL.")
                        .foregroundColor(.secondary)
                        .padding()
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark")
                    }
                    .accessibilityLabel("Close portal viewer")
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button {
                        reloadCounter += 1
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .accessibilityLabel("Reload page")

                    Button {
                        if let target = URL(string: urlString) {
                            openURL(target)
                        }
                    } label: {
                        Image(systemName: "safari")
                    }
                    .accessibilityLabel("Open in Safari")
                }
            }
        }
    }
}

private struct PortalWebViewRepresentable: UIViewRepresentable {
    let url: URL
    @Binding var isLoading: Bool
    let reloadCounter: Int
    let onOpenExternal: (URL) -> Void

    private static let mobileIframeFixJs = """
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
    """

    func makeCoordinator() -> Coordinator {
        Coordinator(isLoading: $isLoading, onOpenExternal: onOpenExternal)
    }

    func makeUIView(context: Context) -> WKWebView {
        let controller = WKUserContentController()
        let script = WKUserScript(
            source: Self.mobileIframeFixJs,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: true
        )
        controller.addUserScript(script)

        let config = WKWebViewConfiguration()
        config.userContentController = controller
        config.allowsInlineMediaPlayback = false

        let webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = context.coordinator
        webView.allowsBackForwardNavigationGestures = true
        context.coordinator.lastReloadCounter = reloadCounter
        webView.load(URLRequest(url: url))
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        if context.coordinator.lastReloadCounter != reloadCounter {
            context.coordinator.lastReloadCounter = reloadCounter
            uiView.reload()
        }
    }

    final class Coordinator: NSObject, WKNavigationDelegate {
        @Binding var isLoading: Bool
        let onOpenExternal: (URL) -> Void
        var lastReloadCounter = 0

        init(isLoading: Binding<Bool>, onOpenExternal: @escaping (URL) -> Void) {
            self._isLoading = isLoading
            self.onOpenExternal = onOpenExternal
        }

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            DispatchQueue.main.async {
                self.isLoading = true
            }
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            webView.evaluateJavaScript(PortalWebViewRepresentable.mobileIframeFixJs, completionHandler: nil)
            DispatchQueue.main.async {
                self.isLoading = false
            }
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            DispatchQueue.main.async {
                self.isLoading = false
            }
        }

        func webView(
            _ webView: WKWebView,
            didFailProvisionalNavigation navigation: WKNavigation!,
            withError error: Error
        ) {
            DispatchQueue.main.async {
                self.isLoading = false
            }
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            guard let targetUrl = navigationAction.request.url else {
                decisionHandler(.allow)
                return
            }
            if targetUrl.absoluteString == "about:blank" {
                decisionHandler(.allow)
                return
            }
            let scheme = targetUrl.scheme?.lowercased() ?? ""
            let host = targetUrl.host?.lowercased() ?? ""
            let isAllowedCcso = scheme == "https" && (
                host == "ccsheriff.org" ||
                    host.hasSuffix(".ccsheriff.org") ||
                    host == "cookcountysheriffil.gov" ||
                    host.hasSuffix(".cookcountysheriffil.gov")
            )
            if isAllowedCcso {
                decisionHandler(.allow)
                return
            }
            if navigationAction.navigationType == .linkActivated {
                onOpenExternal(targetUrl)
            }
            decisionHandler(.cancel)
        }
    }
}
