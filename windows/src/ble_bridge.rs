use crate::mesh::{beacon_wire_text, MeshController, MeshUiSnapshot};
use crate::models::QueueSnapshot;
use axum::extract::State;
use axum::http::{Method, Request, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

/// Dedicated loopback-only port for the interactive User-Session BLE Companion Bridge.
/// Windows Session 0 services (LocalSystem) are blocked from WinRT BluetoothAdapter APIs,
/// so the logged-in user's desktop session hosts WinRT BLE here and the Windows Service
/// proxies /api/mesh/* calls cleanly over 127.0.0.1.
pub const DEFAULT_BLE_BRIDGE_PORT: u16 = 47391;

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct BridgeHealthResponse {
    ok: bool,
    mode: String,
    version: String,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct TogglePayload {
    enabled: bool,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct MessagePayload {
    text: String,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct BeaconPayload {
    beacon: String,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct MutePayload {
    peer_id_hex: String,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct BroadcastBoardPayload {
    snapshot: QueueSnapshot,
    force: bool,
}

#[derive(Clone)]
struct BridgeState {
    mesh: Arc<MeshController>,
    shutdown_tx: Option<tokio::sync::watch::Sender<bool>>,
}

async fn loopback_csrf_guard(req: Request<axum::body::Body>, next: Next) -> Response {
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
    next.run(req).await
}

pub fn build_bridge_router(mesh: Arc<MeshController>) -> Router {
    build_bridge_router_with_shutdown(mesh, None)
}

pub fn build_bridge_router_with_shutdown(
    mesh: Arc<MeshController>,
    shutdown_tx: Option<tokio::sync::watch::Sender<bool>>,
) -> Router {
    let state = BridgeState { mesh, shutdown_tx };
    Router::new()
        .route("/api/ble/health", get(handle_health))
        .route("/api/ble/state", get(handle_state))
        .route("/api/ble/toggle", post(handle_toggle))
        .route("/api/ble/message", post(handle_message))
        .route("/api/ble/beacon", post(handle_beacon))
        .route("/api/ble/mute", post(handle_mute))
        .route("/api/ble/clear", post(handle_clear))
        .route("/api/ble/broadcast-board", post(handle_broadcast_board))
        .route("/api/ble/shutdown", post(handle_shutdown))
        .layer(middleware::from_fn(loopback_csrf_guard))
        .with_state(state)
}

pub async fn run_ble_bridge_server(port: u16) -> Result<(), String> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .map_err(|e| format!("BLE bridge already running or port {port} unavailable: {e}"))?;

    let mesh = MeshController::new();
    let mesh_shutdown = Arc::clone(&mesh);
    let (shutdown_tx, mut shutdown_rx) = tokio::sync::watch::channel(false);
    let app = build_bridge_router_with_shutdown(mesh, Some(shutdown_tx));

    axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            tokio::select! {
                _ = tokio::signal::ctrl_c() => {}
                _ = shutdown_rx.changed() => {}
            }
            mesh_shutdown.stop_mesh();
        })
        .await
        .map_err(|e| format!("BLE bridge HTTP server error: {e}"))
}

async fn handle_health() -> Json<BridgeHealthResponse> {
    Json(BridgeHealthResponse {
        ok: true,
        mode: "user-session-ble-bridge".to_string(),
        version: env!("CARGO_PKG_VERSION").to_string(),
    })
}

async fn handle_state(State(st): State<BridgeState>) -> Json<MeshUiSnapshot> {
    Json(st.mesh.ui_snapshot())
}

async fn handle_toggle(
    State(st): State<BridgeState>,
    Json(req): Json<TogglePayload>,
) -> Json<MeshUiSnapshot> {
    if req.enabled {
        st.mesh.start_mesh();
        tokio::time::sleep(Duration::from_millis(650)).await;
    } else {
        st.mesh.stop_mesh();
    }
    Json(st.mesh.ui_snapshot())
}

async fn handle_message(
    State(st): State<BridgeState>,
    Json(req): Json<MessagePayload>,
) -> Json<MeshUiSnapshot> {
    let _ = st.mesh.send_shift_message(&req.text);
    Json(st.mesh.ui_snapshot())
}

async fn handle_beacon(
    State(st): State<BridgeState>,
    Json(req): Json<BeaconPayload>,
) -> Json<MeshUiSnapshot> {
    if let Some(wire) = beacon_wire_text(&req.beacon) {
        let _ = st.mesh.send_shift_message(wire);
    }
    Json(st.mesh.ui_snapshot())
}

async fn handle_mute(
    State(st): State<BridgeState>,
    Json(req): Json<MutePayload>,
) -> Json<MeshUiSnapshot> {
    st.mesh.toggle_mute_peer(&req.peer_id_hex);
    Json(st.mesh.ui_snapshot())
}

async fn handle_clear(State(st): State<BridgeState>) -> Json<MeshUiSnapshot> {
    st.mesh.clear_local_history();
    Json(st.mesh.ui_snapshot())
}

async fn handle_broadcast_board(
    State(st): State<BridgeState>,
    Json(req): Json<BroadcastBoardPayload>,
) -> Json<MeshUiSnapshot> {
    let _ = st.mesh.broadcast_public_board_snapshot(&req.snapshot, req.force);
    Json(st.mesh.ui_snapshot())
}

async fn handle_shutdown(State(st): State<BridgeState>) -> StatusCode {
    st.mesh.stop_mesh();
    if let Some(tx) = &st.shutdown_tx {
        let _ = tx.send(true);
    }
    StatusCode::OK
}

/// Probes the User-Session BLE Companion Bridge on loopback and returns its reported version.
pub async fn probe_ble_bridge_version(port: u16) -> Option<String> {
    let url = format!("http://127.0.0.1:{port}/api/ble/health");
    let client = reqwest::Client::builder()
        .connect_timeout(Duration::from_millis(300))
        .timeout(Duration::from_millis(400))
        .build()
        .ok()?;
    let resp = client.get(url).send().await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let body = resp.bytes().await.ok()?;
    let health = serde_json::from_slice::<BridgeHealthResponse>(&body).ok()?;
    if health.ok {
        Some(health.version)
    } else {
        None
    }
}

/// Ensures the hidden User-Session BLE Companion Bridge matching the current version is running
/// in the logged-in user's session. If an older bridge from a previous MSI install is still running,
/// gracefully shuts it down first so its GattServiceProvider is released cleanly before relaunch.
pub async fn ensure_ble_bridge_running(port: u16) {
    if let Some(running_version) = probe_ble_bridge_version(port).await {
        if running_version == env!("CARGO_PKG_VERSION") {
            return;
        }
        // Gracefully retire older bridge so it releases WinRT GattServiceProvider & port 47391
        if let Ok(client) = reqwest::Client::builder()
            .connect_timeout(Duration::from_millis(300))
            .timeout(Duration::from_millis(800))
            .build()
        {
            let _ = client
                .post(format!("http://127.0.0.1:{port}/api/ble/shutdown"))
                .send()
                .await;
            for _ in 0..10 {
                tokio::time::sleep(Duration::from_millis(200)).await;
                if probe_ble_bridge_version(port).await.is_none() {
                    break;
                }
            }
        }
    }

    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let mut cmd = std::process::Command::new(exe);
    cmd.arg("--ble-bridge").arg("--port").arg(port.to_string());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    if cmd.spawn().is_ok() {
        for _ in 0..6 {
            tokio::time::sleep(Duration::from_millis(150)).await;
            if probe_ble_bridge_version(port).await.is_some() {
                break;
            }
        }
    }
}

/// Fast loopback client used by CookJailReleaseService (Session 0) to delegate BLE mesh operations
/// to the logged-in user's Session 1 BLE bridge with strict short timeouts.
#[derive(Clone)]
pub struct BleBridgeClient {
    base_url: String,
    http: reqwest::Client,
}

impl Default for BleBridgeClient {
    fn default() -> Self {
        Self::with_base_url(format!("http://127.0.0.1:{DEFAULT_BLE_BRIDGE_PORT}"))
    }
}

impl BleBridgeClient {
    pub fn with_base_url(base_url: String) -> Self {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_millis(300))
            .timeout(Duration::from_millis(2500))
            .build()
            .expect("loopback ble bridge client");
        Self { base_url, http }
    }

    async fn parse_snapshot(resp: reqwest::Response) -> Option<MeshUiSnapshot> {
        if !resp.status().is_success() {
            return None;
        }
        let body = resp.bytes().await.ok()?;
        serde_json::from_slice::<MeshUiSnapshot>(&body).ok()
    }

    async fn post_json<T: Serialize>(&self, path: &str, payload: &T) -> Option<MeshUiSnapshot> {
        let url = format!("{}{path}", self.base_url);
        let body = serde_json::to_vec(payload).ok()?;
        let resp = self
            .http
            .post(url)
            .header("content-type", "application/json")
            .body(body)
            .send()
            .await
            .ok()?;
        Self::parse_snapshot(resp).await
    }

    pub async fn get_state(&self) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/state", self.base_url);
        let resp = self.http.get(url).send().await.ok()?;
        Self::parse_snapshot(resp).await
    }

    pub async fn toggle(&self, enabled: bool) -> Option<MeshUiSnapshot> {
        self.post_json("/api/ble/toggle", &TogglePayload { enabled })
            .await
    }

    pub async fn send_message(&self, text: &str) -> Option<MeshUiSnapshot> {
        self.post_json(
            "/api/ble/message",
            &MessagePayload {
                text: text.to_string(),
            },
        )
        .await
    }

    pub async fn send_beacon(&self, beacon: &str) -> Option<MeshUiSnapshot> {
        self.post_json(
            "/api/ble/beacon",
            &BeaconPayload {
                beacon: beacon.to_string(),
            },
        )
        .await
    }

    pub async fn toggle_mute(&self, peer_id_hex: &str) -> Option<MeshUiSnapshot> {
        self.post_json(
            "/api/ble/mute",
            &MutePayload {
                peer_id_hex: peer_id_hex.to_string(),
            },
        )
        .await
    }

    pub async fn clear(&self) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/clear", self.base_url);
        let resp = self.http.post(url).send().await.ok()?;
        Self::parse_snapshot(resp).await
    }

    pub async fn broadcast_board(
        &self,
        snapshot: &QueueSnapshot,
        force: bool,
    ) -> Option<MeshUiSnapshot> {
        self.post_json(
            "/api/ble/broadcast-board",
            &BroadcastBoardPayload {
                snapshot: snapshot.clone(),
                force,
            },
        )
        .await
    }
}
