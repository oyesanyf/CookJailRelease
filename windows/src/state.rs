use crate::ble_bridge::BleBridgeClient;
use crate::mesh::{
    beacon_wire_text, break_announcement, MeshController, MeshTransportState, MeshUiSnapshot,
};
use crate::models::{
    ActiveBreakState, AlertEvent, AppPreferences, DischargeCategory, QueueSnapshot, WatchlistEntry,
};
use crate::report::{format_chicago_short_clock, format_shift_handoff_report};
use crate::scraper_client::DischargeRepository;
use crate::storage::LocalDataStore;
use chrono::Utc;
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use tokio::sync::RwLock;

pub const AUTO_REFRESH_INTERVAL_SECS: i32 = 180;
const MAX_ALERT_EVENTS: usize = 30;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppStateResponse {
    pub app_version: &'static str,
    pub service_mode: bool,
    pub data_dir: String,
    pub is_loading: bool,
    pub snapshot: Option<QueueSnapshot>,
    pub watchlist: Vec<WatchlistEntry>,
    pub preferences: AppPreferences,
    pub error_message: Option<String>,
    pub next_auto_refresh_in_sec: Option<i32>,
    pub tracked_observations_count: usize,
    pub active_break: Option<ActiveBreakState>,
    pub alerts: Vec<AlertEvent>,
    pub mesh: MeshUiSnapshot,
    pub is_via_mesh: bool,
}

struct InnerState {
    is_loading: bool,
    snapshot: Option<QueueSnapshot>,
    watchlist: Vec<WatchlistEntry>,
    preferences: AppPreferences,
    error_message: Option<String>,
    next_auto_refresh_in_sec: Option<i32>,
    tracked_observations_count: usize,
    active_break: Option<ActiveBreakState>,
    alerts: VecDeque<AlertEvent>,
    alert_seq: u64,
}

pub struct AppRuntime {
    pub service_mode: bool,
    store: LocalDataStore,
    repo: DischargeRepository,
    mesh: Arc<MeshController>,
    ble_bridge: Option<BleBridgeClient>,
    inner: RwLock<InnerState>,
}

impl AppRuntime {
    pub fn new(store: LocalDataStore, service_mode: bool) -> Arc<Self> {
        Self::with_repo(
            store.clone(),
            DischargeRepository::new(store),
            service_mode,
        )
    }

    pub fn with_repo(
        store: LocalDataStore,
        repo: DischargeRepository,
        service_mode: bool,
    ) -> Arc<Self> {
        let bridge = if service_mode {
            Some(BleBridgeClient::default())
        } else {
            None
        };
        Self::with_repo_and_bridge(store, repo, service_mode, bridge)
    }

    pub fn with_repo_and_bridge(
        store: LocalDataStore,
        repo: DischargeRepository,
        service_mode: bool,
        ble_bridge: Option<BleBridgeClient>,
    ) -> Arc<Self> {
        let cached = repo.get_last_cached_snapshot();
        let watchlist = store.load_watchlist();
        let preferences = store.load_preferences();
        let obs_count = store.load_observations().len();
        let next_sec = if preferences.auto_refresh_enabled {
            Some(AUTO_REFRESH_INTERVAL_SECS)
        } else {
            None
        };

        Arc::new(Self {
            service_mode,
            store,
            repo,
            mesh: MeshController::new(),
            ble_bridge,
            inner: RwLock::new(InnerState {
                is_loading: false,
                snapshot: cached,
                watchlist,
                preferences,
                error_message: None,
                next_auto_refresh_in_sec: next_sec,
                tracked_observations_count: obs_count,
                active_break: None,
                alerts: VecDeque::with_capacity(MAX_ALERT_EVENTS),
                alert_seq: 0,
            }),
        })
    }

    async fn fetch_mesh_ui(&self) -> MeshUiSnapshot {
        if let Some(bridge) = &self.ble_bridge {
            if let Some(mut ui) = bridge.get_state().await {
                if ui.bridge_version.as_deref() != Some(env!("CARGO_PKG_VERSION")) {
                    let prev = ui.status_note.unwrap_or_default();
                    ui.status_note = Some(format!(
                        "Older Bluetooth helper detected — click the Cook County Release Monitor Desktop/Start Menu shortcut once to activate v{} Bluetooth. {}",
                        env!("CARGO_PKG_VERSION"),
                        prev
                    ).trim().to_string());
                }
                return ui;
            }
        }
        self.mesh.ui_snapshot()
    }

    async fn mesh_is_active(&self) -> bool {
        if let Some(bridge) = &self.ble_bridge {
            if let Some(ui) = bridge.get_state().await {
                return ui.transport_state == MeshTransportState::Active;
            }
            return false;
        }
        self.mesh.is_active()
    }

    pub async fn get_state_response(&self) -> AppStateResponse {
        let mesh_ui = self.fetch_mesh_ui().await;
        let guard = self.inner.read().await;
        let mut effective_snap = guard.snapshot.clone();
        let mut is_via_mesh = false;
        if let Some(relayed) = &mesh_ui.latest_relayed_summary {
            let should_use_mesh = match &effective_snap {
                None => true,
                Some(cur) => cur.is_from_offline_cache && relayed.fetched_at_ms > cur.fetched_at_ms,
            };
            if should_use_mesh {
                effective_snap = Some(relayed.to_relayed_queue_snapshot());
                is_via_mesh = true;
            }
        }
        AppStateResponse {
            app_version: env!("CARGO_PKG_VERSION"),
            service_mode: self.service_mode,
            data_dir: self.store.base_dir().display().to_string(),
            is_loading: guard.is_loading,
            snapshot: effective_snap,
            watchlist: guard.watchlist.clone(),
            preferences: guard.preferences.clone(),
            error_message: guard.error_message.clone(),
            next_auto_refresh_in_sec: guard.next_auto_refresh_in_sec,
            tracked_observations_count: guard.tracked_observations_count,
            active_break: guard.active_break.clone(),
            alerts: guard.alerts.iter().cloned().collect(),
            mesh: mesh_ui,
            is_via_mesh,
        }
    }

    pub async fn refresh_queue(&self) -> Result<QueueSnapshot, String> {
        let prev_snapshot = {
            let mut guard = self.inner.write().await;
            if guard.is_loading {
                return guard
                    .snapshot
                    .clone()
                    .ok_or_else(|| "Refresh already in progress".to_string());
            }
            guard.is_loading = true;
            guard.error_message = None;
            guard.snapshot.clone()
        };

        match self.repo.fetch_full_queue_snapshot().await {
            Ok(fresh) => {
                let obs_count = self.store.load_observations().len();
                let mut guard = self.inner.write().await;
                guard.is_loading = false;
                guard.error_message = None;
                guard.tracked_observations_count = obs_count;

                // Interrupt guarded break immediately if imminent releases appear
                let mut interrupted_now = false;
                if let Some(brk) = guard.active_break.as_mut() {
                    if !brk.interrupted_by_imminent && brk.remaining_sec > 0 && fresh.statistics.imminent_count > 0 {
                        brk.remaining_sec = 0;
                        brk.interrupted_by_imminent = true;
                        interrupted_now = true;
                    }
                }

                let prefs = guard.preferences.clone();
                let watchlist = guard.watchlist.clone();
                let now_ms = Utc::now().timestamp_millis();

                let mut post_interrupt_msg: Option<String> = None;
                if interrupted_now {
                    push_alert(
                        &mut guard,
                        now_ms,
                        "urgent",
                        "Return to Division 5 — Imminent Release Posted",
                        format!(
                            "{} detainee(s) just entered Being Discharged during your break.",
                            fresh.statistics.imminent_count
                        ),
                    );
                    post_interrupt_msg = Some(break_announcement::interrupted(
                        fresh.statistics.imminent_count,
                    ));
                }

                dispatch_alerts(
                    &mut guard,
                    prev_snapshot.as_ref(),
                    &fresh,
                    &watchlist,
                    &prefs,
                    now_ms,
                );

                guard.snapshot = Some(fresh.clone());
                if guard.preferences.auto_refresh_enabled {
                    guard.next_auto_refresh_in_sec = Some(AUTO_REFRESH_INTERVAL_SECS);
                }
                drop(guard);

                if let Some(msg) = post_interrupt_msg {
                    let _ = self.send_mesh_message(&msg).await;
                }
                if self.mesh_is_active().await {
                    let _ = self.broadcast_mesh_snapshot(&fresh, false).await;
                }
                Ok(fresh)
            }
            Err(err) => {
                let mut guard = self.inner.write().await;
                guard.is_loading = false;
                if let Some(snap) = guard.snapshot.as_mut() {
                    snap.is_from_offline_cache = true;
                }
                guard.error_message = Some(format!(
                    "Could not reach Cook County discharge board ({err}). Showing last saved data if available."
                ));
                Err(err)
            }
        }
    }

    pub async fn add_or_update_watchlist(&self, booking: String, note: String) -> Vec<WatchlistEntry> {
        let clean: String = booking.chars().filter(|c| c.is_ascii_digit()).collect();
        let mut guard = self.inner.write().await;
        if clean.len() < 4 {
            return guard.watchlist.clone();
        }
        guard.watchlist.retain(|e| e.booking_number != clean);
        guard.watchlist.insert(
            0,
            WatchlistEntry {
                booking_number: clean,
                note: note.trim().chars().take(120).collect(),
                added_at_ms: Utc::now().timestamp_millis(),
            },
        );
        self.store.save_watchlist(&guard.watchlist);
        guard.watchlist.clone()
    }

    pub async fn remove_watchlist(&self, booking: &str) -> Vec<WatchlistEntry> {
        let clean = booking.trim();
        let mut guard = self.inner.write().await;
        guard.watchlist.retain(|e| e.booking_number != clean);
        self.store.save_watchlist(&guard.watchlist);
        guard.watchlist.clone()
    }

    pub async fn update_preferences(&self, prefs: AppPreferences) -> AppPreferences {
        let mut guard = self.inner.write().await;
        guard.preferences = prefs.clone();
        guard.next_auto_refresh_in_sec = if prefs.auto_refresh_enabled {
            Some(
                guard
                    .next_auto_refresh_in_sec
                    .unwrap_or(AUTO_REFRESH_INTERVAL_SECS),
            )
        } else {
            None
        };
        self.store.save_preferences(&prefs);
        prefs
    }

    pub async fn start_break(&self, minutes: i32) -> ActiveBreakState {
        let safe_mins = minutes.clamp(5, 60);
        let now_ms = Utc::now().timestamp_millis();
        let ends_at_ms = now_ms + (safe_mins as i64) * 60_000;
        let return_label = format_chicago_short_clock(ends_at_ms);

        let mut guard = self.inner.write().await;
        if !guard.preferences.auto_refresh_enabled {
            guard.preferences.auto_refresh_enabled = true;
            guard.next_auto_refresh_in_sec = Some(AUTO_REFRESH_INTERVAL_SECS);
        }
        if !guard.preferences.notify_imminent_releases {
            guard.preferences.notify_imminent_releases = true;
        }
        self.store.save_preferences(&guard.preferences);

        let brk = ActiveBreakState {
            total_minutes: safe_mins,
            started_at_ms: now_ms,
            ends_at_ms,
            remaining_sec: safe_mins * 60,
            interrupted_by_imminent: false,
            return_time_label: return_label.clone(),
        };
        guard.active_break = Some(brk.clone());
        push_alert(
            &mut guard,
            now_ms,
            "info",
            "Guarded Break Started",
            format!("{safe_mins}-min break started (back ~{return_label}). Shift Mode & Imminent alerts are active."),
        );
        drop(guard);
        if self.mesh_is_active().await {
            let msg = break_announcement::started(safe_mins, Some(&return_label));
            let _ = self.send_mesh_message(&msg).await;
        }
        brk
    }

    pub async fn end_break(&self) {
        let had_active = {
            let mut guard = self.inner.write().await;
            let active = guard
                .active_break
                .as_ref()
                .is_some_and(|b| !b.interrupted_by_imminent && b.remaining_sec > 0);
            guard.active_break = None;
            active
        };
        if had_active && self.mesh_is_active().await {
            let msg = break_announcement::returned();
            let _ = self.send_mesh_message(&msg).await;
        }
    }

    pub async fn toggle_mesh(&self, enabled: bool) {
        if let Some(bridge) = &self.ble_bridge {
            match bridge.toggle(enabled).await {
                Some(ui) => {
                    if enabled && ui.transport_state == MeshTransportState::Active {
                        let active_brk = self.inner.read().await.active_break.clone();
                        if let Some(brk) = active_brk {
                            if !brk.interrupted_by_imminent && brk.remaining_sec > 0 {
                                let mins_left = ((brk.remaining_sec + 59) / 60).max(5);
                                let msg = break_announcement::started(
                                    mins_left,
                                    Some(&brk.return_time_label),
                                );
                                let _ = bridge.send_message(&msg).await;
                            }
                        }
                    }
                    return;
                }
                None => {
                    if enabled {
                        self.mesh.set_transport_status(
                            MeshTransportState::Off,
                            false,
                            Some("Windows Bluetooth helper is not running yet. Open Cook County Release Monitor from your Desktop or Start Menu shortcut once to enable Bluetooth in your Windows user session.".to_string()),
                        );
                    } else {
                        self.mesh.stop_mesh();
                    }
                    return;
                }
            }
        }

        if enabled {
            self.mesh.start_mesh();
            // Wait briefly for WinRT BLE startup to report initial adapter status
            tokio::time::sleep(std::time::Duration::from_millis(300)).await;
            if self.mesh.is_active() {
                let active_brk = self.inner.read().await.active_break.clone();
                if let Some(brk) = active_brk {
                    if !brk.interrupted_by_imminent && brk.remaining_sec > 0 {
                        let mins_left = ((brk.remaining_sec + 59) / 60).max(5);
                        let msg = break_announcement::started(mins_left, Some(&brk.return_time_label));
                        self.mesh.send_shift_message(&msg);
                    }
                }
            }
        } else {
            self.mesh.stop_mesh();
        }
    }

    pub async fn send_mesh_message(&self, text: &str) -> bool {
        if let Some(bridge) = &self.ble_bridge {
            return bridge.send_message(text).await.is_some();
        }
        self.mesh.send_shift_message(text)
    }

    pub async fn send_mesh_beacon(&self, code: &str) -> bool {
        if let Some(bridge) = &self.ble_bridge {
            return bridge.send_beacon(code).await.is_some();
        }
        if let Some(wire) = beacon_wire_text(code) {
            self.mesh.send_shift_message(wire)
        } else {
            false
        }
    }

    pub async fn toggle_mute_peer(&self, peer_id_hex: &str) {
        if let Some(bridge) = &self.ble_bridge {
            let _ = bridge.toggle_mute(peer_id_hex).await;
            return;
        }
        self.mesh.toggle_mute_peer(peer_id_hex);
    }

    pub async fn clear_mesh_history(&self) {
        if let Some(bridge) = &self.ble_bridge {
            let _ = bridge.clear().await;
            return;
        }
        self.mesh.clear_local_history();
    }

    pub fn shutdown_mesh(&self) {
        self.mesh.stop_mesh();
    }

    async fn broadcast_mesh_snapshot(&self, snap: &QueueSnapshot, force: bool) -> bool {
        if let Some(bridge) = &self.ble_bridge {
            return bridge.broadcast_board(snap, force).await.is_some();
        }
        self.mesh.broadcast_public_board_snapshot(snap, force)
    }

    pub async fn broadcast_mesh_board(&self) -> bool {
        let snap = self.inner.read().await.snapshot.clone();
        if let Some(s) = snap {
            self.broadcast_mesh_snapshot(&s, true).await
        } else {
            false
        }
    }

    pub async fn clear_alerts(&self) {
        let mut guard = self.inner.write().await;
        guard.alerts.clear();
    }

    pub async fn build_shift_report(&self) -> String {
        let guard = self.inner.read().await;
        match &guard.snapshot {
            Some(snap) => format_shift_handoff_report(snap, &guard.watchlist),
            None => "Cook County Release Monitor — no live snapshot synced yet.".to_string(),
        }
    }

    /// Background 1-second ticker driving auto-refresh countdowns and guarded break timers.
    pub async fn run_background_loop(self: Arc<Self>, mut shutdown: tokio::sync::watch::Receiver<bool>) {
        // Perform immediate initial sync on startup
        let _ = self.refresh_queue().await;

        let mut interval = tokio::time::interval(std::time::Duration::from_secs(1));
        loop {
            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() {
                        self.mesh.stop_mesh();
                        break;
                    }
                }
                _ = interval.tick() => {
                    let mut should_refresh = false;
                    let mut completed_break_msg: Option<String> = None;
                    {
                        let mut guard = self.inner.write().await;

                        // Tick guarded volunteer break countdown
                        let mut break_done_mins: Option<i32> = None;
                        if let Some(brk) = guard.active_break.as_mut() {
                            if !brk.interrupted_by_imminent && brk.remaining_sec > 0 {
                                brk.remaining_sec -= 1;
                                if brk.remaining_sec == 0 {
                                    break_done_mins = Some(brk.total_minutes);
                                }
                            }
                        }
                        if let Some(mins) = break_done_mins {
                            guard.active_break = None;
                            let now_ms = Utc::now().timestamp_millis();
                            push_alert(
                                &mut guard,
                                now_ms,
                                "info",
                                "Break Timer Complete",
                                format!("Your {mins}-min volunteer break ended — syncing live Division 5 board."),
                            );
                            completed_break_msg = Some(break_announcement::completed(mins));
                            should_refresh = true;
                        }

                        // Tick 3-minute Shift Mode auto-refresh countdown
                        if guard.preferences.auto_refresh_enabled && !guard.is_loading {
                            let next = guard.next_auto_refresh_in_sec.unwrap_or(AUTO_REFRESH_INTERVAL_SECS);
                            if next <= 1 {
                                guard.next_auto_refresh_in_sec = Some(0);
                                should_refresh = true;
                            } else {
                                guard.next_auto_refresh_in_sec = Some(next - 1);
                            }
                        }
                    }

                    if let Some(msg) = completed_break_msg {
                        if self.mesh_is_active().await {
                            let _ = self.send_mesh_message(&msg).await;
                        }
                    }
                    if should_refresh {
                        let _ = self.refresh_queue().await;
                    }
                }
            }
        }
    }
}

fn push_alert(
    state: &mut InnerState,
    now_ms: i64,
    severity: &str,
    title: impl Into<String>,
    message: impl Into<String>,
) {
    state.alert_seq += 1;
    let ev = AlertEvent {
        id: format!("evt-{}", state.alert_seq),
        timestamp_ms: now_ms,
        severity: severity.to_string(),
        title: title.into(),
        message: message.into(),
    };
    state.alerts.push_front(ev);
    while state.alerts.len() > MAX_ALERT_EVENTS {
        state.alerts.pop_back();
    }
}

fn dispatch_alerts(
    state: &mut InnerState,
    previous: Option<&QueueSnapshot>,
    current: &QueueSnapshot,
    watchlist: &[WatchlistEntry],
    prefs: &AppPreferences,
    now_ms: i64,
) {
    let Some(prev) = previous else {
        return;
    };

    if prefs.notify_watchlist_changes && !watchlist.is_empty() {
        let prev_map: HashMap<&str, _> = prev
            .records
            .iter()
            .map(|r| (r.booking_number.as_str(), r))
            .collect();
        let cur_map: HashMap<&str, _> = current
            .records
            .iter()
            .map(|r| (r.booking_number.as_str(), r))
            .collect();

        for entry in watchlist {
            let b = entry.booking_number.as_str();
            match (prev_map.get(b), cur_map.get(b)) {
                (None, Some(now_rec)) => {
                    push_alert(
                        state,
                        now_ms,
                        "watchlist",
                        format!("Watched Booking #{b} Appeared"),
                        format!(
                            "{} ({}%) on Pg {}",
                            now_rec.discharge_status, now_rec.progress_percent, now_rec.board_page
                        ),
                    );
                }
                (Some(old_rec), Some(now_rec))
                    if old_rec.category != now_rec.category
                        || old_rec.discharge_status != now_rec.discharge_status =>
                {
                    let sev = if now_rec.category == DischargeCategory::Imminent
                        || now_rec.category == DischargeCategory::Discharged
                    {
                        "urgent"
                    } else {
                        "watchlist"
                    };
                    push_alert(
                        state,
                        now_ms,
                        sev,
                        format!("Watched Booking #{b} Updated"),
                        format!(
                            "{} -> {} ({}%)",
                            old_rec.discharge_status,
                            now_rec.discharge_status,
                            now_rec.progress_percent
                        ),
                    );
                }
                _ => {}
            }
        }
    }

    if prefs.notify_imminent_releases
        && current.statistics.imminent_count > prev.statistics.imminent_count
    {
        push_alert(
            state,
            now_ms,
            "urgent",
            "Imminent Release Wave Active",
            format!(
                "{} detainee(s) marked Being Discharged (est. 5–30 min exit at Div 5).",
                current.statistics.imminent_count
            ),
        );
    }

    if prefs.notify_queue_cleared
        && prev.statistics.total_actively_releasing_count > 0
        && current.statistics.total_actively_releasing_count == 0
    {
        push_alert(
            state,
            now_ms,
            "info",
            "Active Release Queue Clear",
            "0 active releases pending on the Cook County board right now.".to_string(),
        );
    }
}
