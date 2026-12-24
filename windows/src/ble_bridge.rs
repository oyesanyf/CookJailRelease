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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct BridgeHealthResponse {
    ok: bool,
    mode: &'static str,
    version: &'static str,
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
    Router::new()
        .route("/api/ble/health", get(handle_health))
        .route("/api/ble/state", get(handle_state))
        .route("/api/ble/toggle", post(handle_toggle))
        .route("/api/ble/message", post(handle_message))
        .route("/api/ble/beacon", post(handle_beacon))
        .route("/api/ble/mute", post(handle_mute))
        .route("/api/ble/clear", post(handle_clear))
        .route("/api/ble/broadcast-board", post(handle_broadcast_board))
        .layer(middleware::from_fn(loopback_csrf_guard))
        .with_state(mesh)
}

pub async fn run_ble_bridge_server(port: u16) -> Result<(), String> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .map_err(|e| format!("BLE bridge already running or port {port} unavailable: {e}"))?;

    let mesh = MeshController::new();
    let mesh_shutdown = Arc::clone(&mesh);
    let app = build_bridge_router(mesh);

    axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            let _ = tokio::signal::ctrl_c().await;
            mesh_shutdown.stop_mesh();
        })
        .await
        .map_err(|e| format!("BLE bridge HTTP server error: {e}"))
}

async fn handle_health() -> Json<BridgeHealthResponse> {
    Json(BridgeHealthResponse {
        ok: true,
        mode: "user-session-ble-bridge",
        version: env!("CARGO_PKG_VERSION"),
    })
}

async fn handle_state(State(mesh): State<Arc<MeshController>>) -> Json<MeshUiSnapshot> {
    Json(mesh.ui_snapshot())
}

async fn handle_toggle(
    State(mesh): State<Arc<MeshController>>,
    Json(req): Json<TogglePayload>,
) -> Json<MeshUiSnapshot> {
    if req.enabled {
        mesh.start_mesh();
        tokio::time::sleep(Duration::from_millis(300)).await;
    } else {
        mesh.stop_mesh();
    }
    Json(mesh.ui_snapshot())
}

async fn handle_message(
    State(mesh): State<Arc<MeshController>>,
    Json(req): Json<MessagePayload>,
) -> Json<MeshUiSnapshot> {
    let _ = mesh.send_shift_message(&req.text);
    Json(mesh.ui_snapshot())
}

async fn handle_beacon(
    State(mesh): State<Arc<MeshController>>,
    Json(req): Json<BeaconPayload>,
) -> Json<MeshUiSnapshot> {
    if let Some(wire) = beacon_wire_text(&req.beacon) {
        let _ = mesh.send_shift_message(wire);
    }
    Json(mesh.ui_snapshot())
}

async fn handle_mute(
    State(mesh): State<Arc<MeshController>>,
    Json(req): Json<MutePayload>,
) -> Json<MeshUiSnapshot> {
    mesh.toggle_mute_peer(&req.peer_id_hex);
    Json(mesh.ui_snapshot())
}

async fn handle_clear(State(mesh): State<Arc<MeshController>>) -> Json<MeshUiSnapshot> {
    mesh.clear_local_history();
    Json(mesh.ui_snapshot())
}

async fn handle_broadcast_board(
    State(mesh): State<Arc<MeshController>>,
    Json(req): Json<BroadcastBoardPayload>,
) -> Json<MeshUiSnapshot> {
    let _ = mesh.broadcast_public_board_snapshot(&req.snapshot, req.force);
    Json(mesh.ui_snapshot())
}

/// Probes whether the User-Session BLE Companion Bridge is already listening on loopback.
pub async fn probe_ble_bridge(port: u16) -> bool {
    let url = format!("http://127.0.0.1:{port}/api/ble/health");
    let Ok(client) = reqwest::Client::builder()
        .connect_timeout(Duration::from_millis(300))
        .timeout(Duration::from_millis(400))
        .build()
    else {
        return false;
    };
    matches!(client.get(url).send().await, Ok(r) if r.status().is_success())
}

/// Ensures the hidden User-Session BLE Companion Bridge is running in the logged-in user's session
/// so CookJailReleaseService (Session 0) can drive native WinRT Bluetooth cleanly.
pub async fn ensure_ble_bridge_running(port: u16) {
    if probe_ble_bridge(port).await {
        return;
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
        for _ in 0..4 {
            tokio::time::sleep(Duration::from_millis(150)).await;
            if probe_ble_bridge(port).await {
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
            .timeout(Duration::from_millis(900))
            .build()
            .expect("loopback ble bridge client");
        Self { base_url, http }
    }

    pub async fn get_state(&self) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/state", self.base_url);
        let resp = self.http.get(url).send().await.ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn toggle(&self, enabled: bool) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/toggle", self.base_url);
        let resp = self
            .http
            .post(url)
            .json(&TogglePayload { enabled })
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn send_message(&self, text: &str) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/message", self.base_url);
        let resp = self
            .http
            .post(url)
            .json(&MessagePayload {
                text: text.to_string(),
            })
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn send_beacon(&self, beacon: &str) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/beacon", self.base_url);
        let resp = self
            .http
            .post(url)
            .json(&BeaconPayload {
                beacon: beacon.to_string(),
            })
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn toggle_mute(&self, peer_id_hex: &str) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/mute", self.base_url);
        let resp = self
            .http
            .post(url)
            .json(&MutePayload {
                peer_id_hex: peer_id_hex.to_string(),
            })
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn clear(&self) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/clear", self.base_url);
        let resp = self.http.post(url).send().await.ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }

    pub async fn broadcast_board(&self, snapshot: &QueueSnapshot, force: bool) -> Option<MeshUiSnapshot> {
        let url = format!("{}/api/ble/broadcast-board", self.base_url);
        let resp = self
            .http
            .post(url)
            .json(&BroadcastBoardPayload {
                snapshot: snapshot.clone(),
                force,
            })
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        resp.json::<MeshUiSnapshot>().await.ok()
    }
}
