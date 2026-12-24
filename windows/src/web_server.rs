use crate::models::AppPreferences;
use crate::state::AppRuntime;
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, HeaderValue, Method, Request, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use std::net::SocketAddr;
use std::sync::Arc;

const INDEX_HTML: &str = include_str!("../ui/index.html");
const APP_CSS: &str = include_str!("../ui/app.css");
const APP_JS: &str = include_str!("../ui/app.js");
const FAVICON_ICO: &[u8] = include_bytes!("../assets/app_icon.ico");
const ICON_32_PNG: &[u8] = include_bytes!("../assets/icon_32.png");
const ICON_192_PNG: &[u8] = include_bytes!("../assets/icon_192.png");

const WEB_MANIFEST_JSON: &str = r##"{
  "name": "Cook County Release Monitor — Division 5",
  "short_name": "Cook Release",
  "description": "Independent Cook County Jail (Division 5) release queue monitor & Nearby Bluetooth volunteer mesh.",
  "start_url": "/",
  "display": "standalone",
  "background_color": "#0b1118",
  "theme_color": "#0369a1",
  "icons": [
    { "src": "/icon-32.png", "sizes": "32x32", "type": "image/png" },
    { "src": "/icon-192.png", "sizes": "192x192", "type": "image/png" },
    { "src": "/favicon.ico", "sizes": "16x16 32x32 48x48 64x64 256x256", "type": "image/x-icon" }
  ]
}"##;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HealthResponse {
    ok: bool,
    app: &'static str,
    version: &'static str,
    service_mode: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WatchlistRequest {
    booking_number: String,
    #[serde(default)]
    note: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct StartBreakRequest {
    minutes: i32,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MeshToggleRequest {
    enabled: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MeshMessageRequest {
    text: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MeshBeaconRequest {
    beacon: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MeshMuteRequest {
    peer_id_hex: String,
}

pub fn build_router(runtime: Arc<AppRuntime>) -> Router {
    Router::new()
        .route("/", get(serve_index))
        .route("/app.css", get(serve_css))
        .route("/app.js", get(serve_js))
        .route("/favicon.ico", get(serve_favicon))
        .route("/icon-32.png", get(serve_icon_32))
        .route("/icon-192.png", get(serve_icon_192))
        .route("/manifest.webmanifest", get(serve_manifest))
        .route("/api/health", get(api_health))
        .route("/api/state", get(api_state))
        .route("/api/refresh", post(api_refresh))
        .route("/api/watchlist", post(api_add_watchlist))
        .route("/api/watchlist/{booking}", delete(api_delete_watchlist))
        .route("/api/preferences", post(api_update_preferences))
        .route("/api/break/start", post(api_start_break))
        .route("/api/break/end", post(api_end_break))
        .route("/api/alerts/clear", post(api_clear_alerts))
        .route("/api/report", get(api_report))
        .route("/api/mesh/toggle", post(api_mesh_toggle))
        .route("/api/mesh/message", post(api_mesh_message))
        .route("/api/mesh/beacon", post(api_mesh_beacon))
        .route("/api/mesh/mute", post(api_mesh_mute))
        .route("/api/mesh/clear", post(api_mesh_clear))
        .route("/api/mesh/broadcast-board", post(api_mesh_broadcast_board))
        .layer(middleware::from_fn(security_headers_and_fetch_metadata))
        .with_state(runtime)
}

pub async fn run_http_server(
    runtime: Arc<AppRuntime>,
    port: u16,
    mut shutdown: tokio::sync::watch::Receiver<bool>,
) -> Result<(), String> {
    // Strictly loopback 127.0.0.1 — never exposed to external network interfaces
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .map_err(|e| format!("Failed to bind http://127.0.0.1:{port}: {e}"))?;

    let app = build_router(runtime);
    axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            let _ = shutdown.changed().await;
        })
        .await
        .map_err(|e| format!("HTTP server error: {e}"))
}

async fn security_headers_and_fetch_metadata(
    req: Request<axum::body::Body>,
    next: Next,
) -> Response {
    // Reject cross-site state-changing requests via Fetch Metadata (Modern Web Guidance)
    if !matches!(*req.method(), Method::GET | Method::HEAD) {
        if let Some(site) = req
            .headers()
            .get("sec-fetch-site")
            .and_then(|v| v.to_str().ok())
        {
            if !matches!(site, "same-origin" | "none") {
                return (StatusCode::FORBIDDEN, "Cross-site mutation blocked").into_response();
            }
        }
    }

    let mut resp = next.run(req).await;
    let headers = resp.headers_mut();
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; manifest-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
        ),
    );
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        header::X_FRAME_OPTIONS,
        HeaderValue::from_static("DENY"),
    );
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    headers.insert(
        header::HeaderName::from_static("cross-origin-resource-policy"),
        HeaderValue::from_static("same-origin"),
    );
    headers.insert(
        header::HeaderName::from_static("permissions-policy"),
        HeaderValue::from_static("camera=(), geolocation=(), microphone=()"),
    );
    headers.insert(
        header::VARY,
        HeaderValue::from_static("Sec-Fetch-Dest, Sec-Fetch-Mode, Sec-Fetch-Site"),
    );
    resp
}

async fn serve_index() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/html; charset=utf-8"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store"),
    );
    (headers, INDEX_HTML)
}

async fn serve_css() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/css; charset=utf-8"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store"),
    );
    (headers, APP_CSS)
}

async fn serve_js() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/javascript; charset=utf-8"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store"),
    );
    (headers, APP_JS)
}

async fn serve_favicon() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("image/x-icon"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("public, max-age=86400"),
    );
    (headers, FAVICON_ICO)
}

async fn serve_icon_32() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("image/png"));
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("public, max-age=86400"),
    );
    (headers, ICON_32_PNG)
}

async fn serve_icon_192() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("image/png"));
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("public, max-age=86400"),
    );
    (headers, ICON_192_PNG)
}

async fn serve_manifest() -> impl IntoResponse {
    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/manifest+json; charset=utf-8"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store"),
    );
    (headers, WEB_MANIFEST_JSON)
}

async fn api_health(State(rt): State<Arc<AppRuntime>>) -> Json<HealthResponse> {
    Json(HealthResponse {
        ok: true,
        app: "Cook County Release Monitor",
        version: env!("CARGO_PKG_VERSION"),
        service_mode: rt.service_mode,
    })
}

async fn api_state(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    let state = rt.get_state_response().await;
    (
        [(header::CACHE_CONTROL, HeaderValue::from_static("no-store"))],
        Json(state),
    )
}

async fn api_refresh(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    let _ = rt.refresh_queue().await;
    Json(rt.get_state_response().await)
}

async fn api_add_watchlist(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<WatchlistRequest>,
) -> impl IntoResponse {
    let _ = rt.add_or_update_watchlist(req.booking_number, req.note).await;
    Json(rt.get_state_response().await)
}

async fn api_delete_watchlist(
    State(rt): State<Arc<AppRuntime>>,
    Path(booking): Path<String>,
) -> impl IntoResponse {
    let _ = rt.remove_watchlist(&booking).await;
    Json(rt.get_state_response().await)
}

async fn api_update_preferences(
    State(rt): State<Arc<AppRuntime>>,
    Json(prefs): Json<AppPreferences>,
) -> impl IntoResponse {
    let _ = rt.update_preferences(prefs).await;
    Json(rt.get_state_response().await)
}

async fn api_start_break(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<StartBreakRequest>,
) -> impl IntoResponse {
    let _ = rt.start_break(req.minutes).await;
    Json(rt.get_state_response().await)
}

async fn api_end_break(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    rt.end_break().await;
    Json(rt.get_state_response().await)
}

async fn api_clear_alerts(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    rt.clear_alerts().await;
    Json(rt.get_state_response().await)
}

async fn api_report(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    let report = rt.build_shift_report().await;
    (
        [(
            header::CONTENT_TYPE,
            HeaderValue::from_static("text/plain; charset=utf-8"),
        )],
        report,
    )
}

async fn api_mesh_toggle(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<MeshToggleRequest>,
) -> impl IntoResponse {
    rt.toggle_mesh(req.enabled).await;
    Json(rt.get_state_response().await)
}

async fn api_mesh_message(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<MeshMessageRequest>,
) -> impl IntoResponse {
    let _ = rt.send_mesh_message(&req.text).await;
    Json(rt.get_state_response().await)
}

async fn api_mesh_beacon(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<MeshBeaconRequest>,
) -> impl IntoResponse {
    let _ = rt.send_mesh_beacon(&req.beacon).await;
    Json(rt.get_state_response().await)
}

async fn api_mesh_mute(
    State(rt): State<Arc<AppRuntime>>,
    Json(req): Json<MeshMuteRequest>,
) -> impl IntoResponse {
    rt.toggle_mute_peer(&req.peer_id_hex).await;
    Json(rt.get_state_response().await)
}

async fn api_mesh_clear(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    rt.clear_mesh_history().await;
    Json(rt.get_state_response().await)
}

async fn api_mesh_broadcast_board(State(rt): State<Arc<AppRuntime>>) -> impl IntoResponse {
    let _ = rt.broadcast_mesh_board().await;
    Json(rt.get_state_response().await)
}
