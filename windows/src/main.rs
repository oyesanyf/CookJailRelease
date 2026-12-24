mod analytics;
mod ble_bridge;
mod ble_windows;
mod mesh;
mod models;
mod parser;
mod report;
mod scraper_client;
mod service;
mod state;
mod storage;
mod web_server;

use crate::ble_bridge::{
    ensure_ble_bridge_running, run_ble_bridge_server, DEFAULT_BLE_BRIDGE_PORT,
};
use crate::scraper_client::DischargeRepository;
use crate::service::{
    open_desktop_app_window, probe_local_service, run_as_windows_service, DEFAULT_PORT,
};
use crate::state::AppRuntime;
use crate::storage::LocalDataStore;
use crate::web_server::run_http_server;
use std::sync::Arc;
use tracing_subscriber::EnvFilter;

fn parse_port_with_default(args: &[String], default_port: u16) -> u16 {
    for idx in 0..args.len() {
        if args[idx] == "--port" {
            if let Some(val) = args.get(idx + 1) {
                if let Ok(p) = val.parse::<u16>() {
                    if p >= 1024 {
                        return p;
                    }
                }
            }
        }
    }
    default_port
}

fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .with_target(false)
        .init();

    let args: Vec<String> = std::env::args().collect();
    let is_ble_bridge = args.iter().any(|a| a == "--ble-bridge");
    let port = parse_port_with_default(
        &args,
        if is_ble_bridge {
            DEFAULT_BLE_BRIDGE_PORT
        } else {
            DEFAULT_PORT
        },
    );

    if args.iter().any(|a| a == "--version" || a == "-V") {
        println!("Cook County Release Monitor {}", env!("CARGO_PKG_VERSION"));
        return;
    }

    if args.iter().any(|a| a == "--help" || a == "-h") {
        println!(
            "Cook County Release Monitor {} (Windows Service & Desktop App)\n\
             Usage:\n\
               cook-jail-release-windows.exe              Open desktop dashboard (connects to service or runs local server)\n\
               cook-jail-release-windows.exe --service    Run as Windows Service (CookJailReleaseService)\n\
               cook-jail-release-windows.exe --ble-bridge Run User-Session WinRT BLE Companion Bridge (127.0.0.1:47391)\n\
               cook-jail-release-windows.exe --server     Run foreground local server on http://127.0.0.1:<port>\n\
               cook-jail-release-windows.exe --check-once Fetch live Cook County discharge board once and print summary\n\
               cook-jail-release-windows.exe --port <N>   Override loopback HTTP port (default: {DEFAULT_PORT})",
            env!("CARGO_PKG_VERSION")
        );
        return;
    }

    if args.iter().any(|a| a == "--service") {
        if let Err(err) = run_as_windows_service(port) {
            eprintln!("Service error: {err}");
            std::process::exit(1);
        }
        return;
    }

    if is_ble_bridge {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("tokio runtime for BLE bridge");
        rt.block_on(async move {
            let _ = run_ble_bridge_server(port).await;
        });
        return;
    }

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime");

    if args.iter().any(|a| a == "--check-once") {
        let code = rt.block_on(async {
            let store = LocalDataStore::new(LocalDataStore::default_dir(false));
            let repo = DischargeRepository::new(store);
            match repo.fetch_full_queue_snapshot().await {
                Ok(snap) => {
                    let st = &snap.statistics;
                    println!(
                        "LIVE CCSO OK: pages={}, total={}, imminent={}, reviewing={}, noGo={}, discharged={}, syncMs={}, boardClock={}",
                        snap.total_pages_fetched,
                        st.total_board_count,
                        st.imminent_count,
                        st.active_processing_count,
                        st.no_go_hold_count,
                        st.discharged_on_board_count,
                        snap.sync_duration_ms,
                        snap.official_board_timestamp.as_deref().unwrap_or("n/a")
                    );
                    0
                }
                Err(e) => {
                    eprintln!("LIVE CCSO FAILED: {e}");
                    1
                }
            }
        });
        std::process::exit(code);
    }

    let foreground_server_only = args.iter().any(|a| a == "--server");

    rt.block_on(async move {
        if !foreground_server_only && probe_local_service(port).await {
            // Windows Service (Session 0) is running -> ensure User-Session BLE Companion Bridge
            // is running in Session 1 for full WinRT Bluetooth access, then open dashboard window!
            ensure_ble_bridge_running(DEFAULT_BLE_BRIDGE_PORT).await;
            open_desktop_app_window(port);
            return;
        }

        let (shutdown_tx, shutdown_rx) = tokio::sync::watch::channel(false);
        let store = LocalDataStore::new(LocalDataStore::default_dir(false));
        let app_rt = AppRuntime::new(store, false);

        let bg_handle = tokio::spawn(Arc::clone(&app_rt).run_background_loop(shutdown_rx.clone()));
        let server_rt = Arc::clone(&app_rt);
        let server_rx = shutdown_rx.clone();
        let server_handle = tokio::spawn(async move {
            if let Err(e) = run_http_server(server_rt, port, server_rx).await {
                eprintln!("{e}");
            }
        });

        // Wait briefly for loopback listener then launch desktop app window if interactive
        if !foreground_server_only {
            for _ in 0..10 {
                if probe_local_service(port).await {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(80)).await;
            }
            open_desktop_app_window(port);
        } else {
            println!("Cook County Release Monitor listening on http://127.0.0.1:{port}/");
        }

        let _ = tokio::signal::ctrl_c().await;
        let _ = shutdown_tx.send(true);
        let _ = server_handle.await;
        let _ = bg_handle.await;
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::analytics::QueueAnalyticsEngine;
    use crate::models::{BreakWindowStatus, DischargeCategory, QueueSnapshot};
    use crate::parser::{
        build_records, extract_embedded_discharge_iframe_url, is_allowed_iframe_target,
        parse_board_page, parse_intake_cohort, OFFICIAL_PORTAL_URL,
    };
    use axum::extract::Query;
    use axum::response::Html;
    use axum::routing::get;
    use axum::Router;
    use chrono::NaiveDate;
    use std::collections::HashMap;
    use std::path::PathBuf;

    fn sample_four_column_html(page: usize, total_pages: usize) -> String {
        let mut pager = String::new();
        for p in 1..=total_pages {
            pager.push_str(&format!("<button data-page=\"{p}\">{p}</button>"));
        }
        // Matches live Cook County MvcGrid 4-column layout:
        // [0] Booking Number, [1] Progress (inline width %), [2] Discharge Status, [3] Discharged
        format!(
            r#"<!doctype html>
            <html><body>
            <div class="card-header"><h5>Tuesday, December 22, 2026 4:10 PM</h5></div>
            <table>
              <thead>
                <tr>
                  <th>Booking Number</th>
                  <th>Progress</th>
                  <th>Discharge Status</th>
                  <th>Discharged</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td>2026122200{page}</td>
                  <td><div class="progress-bar" aria-valuenow="75" style="width: 100%"></div></td>
                  <td>Being Discharged</td>
                  <td>NO</td>
                </tr>
                <tr>
                  <td>2026121501{page}</td>
                  <td><div class="progress-bar" aria-valuenow="75" style="width: 0%"></div></td>
                  <td>Reviewing for Discharge</td>
                  <td>NO</td>
                </tr>
                <tr>
                  <td>2025060402{page}</td>
                  <td><div class="progress-bar" aria-valuenow="75" style="width: 0%"></div></td>
                  <td>NO GO - Other Case</td>
                  <td>NO</td>
                </tr>
              </tbody>
            </table>
            <div class="mvc-grid-pager">{pager}</div>
            </body></html>"#
        )
    }

    #[test]
    fn parser_extracts_inline_progress_width_and_ignores_hardcoded_aria_valuenow() {
        let html = sample_four_column_html(1, 3);
        let parsed = parse_board_page(&html, 1);
        assert!(parsed.has_table);
        assert_eq!(parsed.max_visible_page, 3);
        assert_eq!(
            parsed.official_timestamp.as_deref(),
            Some("Tuesday, December 22, 2026 4:10 PM")
        );
        assert_eq!(parsed.rows.len(), 3);
        assert_eq!(parsed.rows[0].progress_percent, 100);
        assert_eq!(parsed.rows[1].progress_percent, 0);

        let now_ms = 1_797_977_400_000i64;
        let records = build_records(parsed.rows, now_ms);
        assert_eq!(records[0].category, DischargeCategory::Imminent);
        assert_eq!(records[0].priority_rank, Some(1));
        assert_eq!(records[1].category, DischargeCategory::ActiveProcessing);
        assert_eq!(records[1].priority_rank, Some(2));
        assert_eq!(records[2].category, DischargeCategory::NoGoHold);
        assert_eq!(records[2].priority_rank, None);
    }

    #[test]
    fn parser_validates_iframe_host_fail_closed() {
        assert!(is_allowed_iframe_target(
            "https://detaineedischargeex.ccsheriff.org/",
            OFFICIAL_PORTAL_URL
        ));
        assert!(!is_allowed_iframe_target(
            "http://detaineedischargeex.ccsheriff.org/",
            OFFICIAL_PORTAL_URL
        ));
        assert!(!is_allowed_iframe_target(
            "https://evil.example.com/DetaineeDischarge",
            OFFICIAL_PORTAL_URL
        ));

        let portal = r#"<div id="detainee-discharge-iframe"><iframe src="https://detaineedischargeex.ccsheriff.org/"></iframe></div>"#;
        assert_eq!(
            extract_embedded_discharge_iframe_url(portal, OFFICIAL_PORTAL_URL).as_deref(),
            Some("https://detaineedischargeex.ccsheriff.org/")
        );
    }

    #[test]
    fn intake_cohort_handles_valid_and_invalid_prefixes() {
        let today = NaiveDate::from_ymd_opt(2026, 12, 22).unwrap();
        assert_eq!(
            parse_intake_cohort("20261222001", today),
            (Some("2026-12-22".to_string()), Some(0))
        );
        assert_eq!(
            parse_intake_cohort("20261219001", today),
            (Some("2026-12-19".to_string()), Some(3))
        );
        assert_eq!(parse_intake_cohort("99999999001", today), (None, None));
    }

    #[test]
    fn analytics_break_advisor_and_cold_start_pace() {
        let engine = QueueAnalyticsEngine::default();
        let t0 = 1_797_977_400_000i64;
        // Pre-existing Discharged row on cold start must NOT inflate releases_last_hour
        let html = r#"<table><tbody>
            <tr><td><div class="progress-bar" style="width: 100%"></div></td><td>20261222099</td><td>Discharged</td><td>YES</td></tr>
            <tr><td><div class="progress-bar" style="width: 0%"></div></td><td>20261222001</td><td>NO GO - Other Case</td><td>NO</td></tr>
        </tbody></table>"#;
        let records = build_records(parse_board_page(html, 1).rows, t0);
        let res = engine.record_and_compute(&records, &HashMap::new(), t0, &[]);
        assert_eq!(res.statistics.releases_last_hour, 0);
        assert_eq!(res.statistics.total_actively_releasing_count, 0);
        assert_eq!(
            res.statistics.break_advisory.status,
            BreakWindowStatus::ExtendedBreakQueueClear
        );
        assert!(res.statistics.break_advisory.is_pause_detected);
    }

    #[tokio::test]
    async fn end_to_end_portal_iframe_discovery_xhr_paging_and_api_security_headers() {
        // Spin up local HTTP server simulating CCSO portal + embedded 2-page board iframe
        let mock_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mock_port = mock_listener.local_addr().unwrap().port();
        let mock_base = format!("http://127.0.0.1:{mock_port}");

        let mock_app = Router::new()
            .route(
                "/DetaineeDischarge",
                get(move || async move {
                    Html(format!(
                        r#"<html><body><div id="detainee-discharge-iframe"><iframe src="http://127.0.0.1:{mock_port}/board"></iframe></div></body></html>"#
                    ))
                }),
            )
            .route(
                "/board",
                get(|Query(params): Query<HashMap<String, String>>| async move {
                    let page: usize = params
                        .get("page")
                        .and_then(|v| v.parse().ok())
                        .unwrap_or(1);
                    Html(sample_four_column_html(page, 2))
                }),
            );

        tokio::spawn(async move {
            let _ = axum::serve(mock_listener, mock_app).await;
        });

        let tmp_dir: PathBuf = std::env::temp_dir().join(format!(
            "ccrm_win_test_{}",
            chrono::Utc::now().timestamp_nanos_opt().unwrap_or(0)
        ));
        let store = LocalDataStore::new(tmp_dir.clone());
        let repo = DischargeRepository::with_portal_url(
            store.clone(),
            format!("{mock_base}/DetaineeDischarge"),
        );

        let runtime = AppRuntime::with_repo(store, repo, false);
        let snap = runtime.refresh_queue().await.expect("live mock sync");
        assert_eq!(snap.total_pages_fetched, 2);
        assert_eq!(snap.statistics.total_board_count, 6);
        assert_eq!(snap.statistics.imminent_count, 2);
        assert_eq!(snap.statistics.active_processing_count, 2);
        assert_eq!(snap.statistics.no_go_hold_count, 2);

        // Spin up our own web server and verify API + Modern Web Guidance security headers
        let api_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let api_port = api_listener.local_addr().unwrap().port();
        let router = web_server::build_router(Arc::clone(&runtime));
        tokio::spawn(async move {
            let _ = axum::serve(api_listener, router).await;
        });

        let client = reqwest::Client::new();
        let resp = client
            .get(format!("http://127.0.0.1:{api_port}/"))
            .send()
            .await
            .unwrap();
        assert!(resp.status().is_success());
        assert_eq!(
            resp.headers().get("x-frame-options").unwrap(),
            "DENY"
        );
        assert_eq!(
            resp.headers().get("x-content-type-options").unwrap(),
            "nosniff"
        );
        assert!(resp
            .headers()
            .get("content-security-policy")
            .unwrap()
            .to_str()
            .unwrap()
            .contains("frame-ancestors 'none'"));

        // Verify embedded CSS and JS assets serve cleanly with zero-innerHTML UI
        let css_resp = client
            .get(format!("http://127.0.0.1:{api_port}/app.css"))
            .send()
            .await
            .unwrap();
        assert!(css_resp.status().is_success());
        let js_resp = client
            .get(format!("http://127.0.0.1:{api_port}/app.js"))
            .send()
            .await
            .unwrap();
        assert!(js_resp.status().is_success());
        let js_body = js_resp.text().await.unwrap();
        assert!(!js_body.contains(".innerHTML"));

        // Verify health, state, watchlist, break timer, and shift report endpoints
        let health_txt = client
            .get(format!("http://127.0.0.1:{api_port}/api/health"))
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let health: serde_json::Value = serde_json::from_str(&health_txt).unwrap();
        assert_eq!(health["ok"], true);
        assert_eq!(health["version"], env!("CARGO_PKG_VERSION"));

        let watch_txt = client
            .post(format!("http://127.0.0.1:{api_port}/api/watchlist"))
            .header("content-type", "application/json")
            .body(r#"{"bookingNumber":"20261222001","note":"Div 5 family"}"#)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let watch_state: serde_json::Value = serde_json::from_str(&watch_txt).unwrap();
        assert_eq!(watch_state["watchlist"].as_array().unwrap().len(), 1);

        let report_txt = client
            .get(format!("http://127.0.0.1:{api_port}/api/report"))
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        assert!(report_txt.contains("Cook County Release Shift Report"));
        assert!(report_txt.contains("#20261222001"));

        let brk_txt = client
            .post(format!("http://127.0.0.1:{api_port}/api/break/start"))
            .header("content-type", "application/json")
            .body(r#"{"minutes":20}"#)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let brk_state: serde_json::Value = serde_json::from_str(&brk_txt).unwrap();
        assert_eq!(brk_state["activeBreak"]["totalMinutes"], 20);

        let after_end_txt = client
            .post(format!("http://127.0.0.1:{api_port}/api/break/end"))
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let after_end: serde_json::Value = serde_json::from_str(&after_end_txt).unwrap();
        assert!(after_end["activeBreak"].is_null());

        let after_del_txt = client
            .delete(format!("http://127.0.0.1:{api_port}/api/watchlist/20261222001"))
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let after_del: serde_json::Value = serde_json::from_str(&after_del_txt).unwrap();
        assert_eq!(after_del["watchlist"].as_array().unwrap().len(), 0);

        // Verify app icons and web manifest serve cleanly (fixes Edge/Chrome --app titlebar icon)
        let ico_resp = client
            .get(format!("http://127.0.0.1:{api_port}/favicon.ico"))
            .send()
            .await
            .unwrap();
        assert!(ico_resp.status().is_success());
        assert_eq!(ico_resp.headers().get("content-type").unwrap(), "image/x-icon");

        let png_resp = client
            .get(format!("http://127.0.0.1:{api_port}/icon-192.png"))
            .send()
            .await
            .unwrap();
        assert!(png_resp.status().is_success());
        assert_eq!(png_resp.headers().get("content-type").unwrap(), "image/png");

        let manifest_resp = client
            .get(format!("http://127.0.0.1:{api_port}/manifest.webmanifest"))
            .send()
            .await
            .unwrap();
        assert!(manifest_resp.status().is_success());
        let manifest_txt = manifest_resp.text().await.unwrap();
        assert!(manifest_txt.contains("/icon-192.png"));

        // Verify cross-site POST mutation is rejected with 403
        let cross_site = client
            .post(format!("http://127.0.0.1:{api_port}/api/refresh"))
            .header("sec-fetch-site", "cross-site")
            .send()
            .await
            .unwrap();
        assert_eq!(cross_site.status().as_u16(), 403);

        let _ = std::fs::remove_dir_all(tmp_dir);
    }

    #[test]
    fn bitchat_packet_codec_round_trip_compression_dedup_and_fragmentation() {
        use crate::mesh::{
            decode_packet, encode_packet, split_into_frames, BitchatPacket,
            MeshFragmentReassembler, MeshPacketDeduplicator, DEFAULT_TTL, PROTOCOL_VERSION,
            TYPE_MESSAGE,
        };

        let sender = [0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88];
        let payload = "Cook County Division 5 shift relay message repeated ".repeat(12);
        let pkt = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_MESSAGE,
            ttl: DEFAULT_TTL,
            timestamp_ms: 1_798_084_000_000,
            sender_id: sender,
            recipient_id: None,
            payload: payload.as_bytes().to_vec(),
            signature: None,
            is_compressed: false,
        };

        // Compress + round-trip
        let wire = encode_packet(&pkt, true).unwrap();
        let decoded = decode_packet(&wire).unwrap();
        assert!(decoded.is_compressed);
        assert_eq!(decoded.payload, pkt.payload);
        assert_eq!(decoded.sender_id, sender);

        // Dedup key is invariant across TTL decrements
        let relayed = pkt.with_decremented_ttl().unwrap();
        assert_eq!(pkt.dedup_key(), relayed.dedup_key());
        let mut dedup = MeshPacketDeduplicator::new(16);
        assert!(dedup.mark_if_new(&pkt.dedup_key()));
        assert!(!dedup.mark_if_new(&relayed.dedup_key()));

        // MTU fragmentation + reassembly using high-entropy incompressible payload (> 240 bytes)
        let incompressible: Vec<u8> = (0..240u16)
            .map(|i| ((i.wrapping_mul(131) ^ (i >> 3).wrapping_mul(17)) & 0xFF) as u8)
            .collect();
        let big_pkt = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_MESSAGE,
            ttl: DEFAULT_TTL,
            timestamp_ms: 1_798_084_000_500,
            sender_id: sender,
            recipient_id: None,
            payload: incompressible.clone(),
            signature: None,
            is_compressed: false,
        };
        let frames = split_into_frames(&big_pkt, 90);
        assert!(frames.len() >= 3);
        let mut reassembler = MeshFragmentReassembler::new(8, 30_000);
        let mut assembled = None;
        for f in frames {
            let fp = decode_packet(&f).unwrap();
            assembled = reassembler.ingest(fp, 1_798_084_000_500);
        }
        let final_pkt = assembled.expect("reassembled packet");
        assert_eq!(final_pkt.payload, incompressible);
    }

    #[test]
    fn bitchat_break_announcements_and_snapshot_privacy_isolation() {
        use crate::mesh::{
            break_announcement, split_into_frames, BitchatPacket, MeshQueueSummary,
            DEFAULT_MAX_FRAME_BYTES, DEFAULT_TTL, PROTOCOL_VERSION, TYPE_MESSAGE,
        };

        let started = break_announcement::started(20, Some("11:45 PM"));
        let returned = break_announcement::returned();
        let completed = break_announcement::completed(20);
        let interrupted = break_announcement::interrupted(2);
        assert!(started.contains("20-min break") && started.contains("11:45 PM"));
        assert!(interrupted.contains("2 imminent releases"));

        for text in [&started, &returned, &completed, &interrupted] {
            let pkt = BitchatPacket {
                version: PROTOCOL_VERSION,
                msg_type: TYPE_MESSAGE,
                ttl: DEFAULT_TTL,
                timestamp_ms: 1_798_084_100_000,
                sender_id: [1, 2, 3, 4, 5, 6, 7, 8],
                recipient_id: None,
                payload: text.as_bytes().to_vec(),
                signature: None,
                is_compressed: false,
            };
            assert_eq!(split_into_frames(&pkt, DEFAULT_MAX_FRAME_BYTES).len(), 1);
        }

        // Public snapshot relay must never include watchlist fields
        let html = sample_four_column_html(1, 1);
        let records = build_records(parse_board_page(&html, 1).rows, 1_798_084_100_000);
        let res = QueueAnalyticsEngine::default().record_and_compute(
            &records,
            &HashMap::new(),
            1_798_084_100_000,
            &[],
        );
        let snap = QueueSnapshot {
            records,
            statistics: res.statistics,
            official_board_timestamp: Some("Tuesday, December 22, 2026 4:10 PM".to_string()),
            fetched_at_ms: 1_798_084_100_000,
            total_pages_fetched: 1,
            sync_duration_ms: 100,
            is_from_offline_cache: false,
            transitions: Vec::new(),
        };
        let wire = MeshQueueSummary::from_public_snapshot(&snap).to_wire_message();
        assert!(wire.starts_with("[CCRM-SNAP-v1]"));
        assert!(!wire.to_lowercase().contains("watchlist"));
        let decoded = MeshQueueSummary::decode_wire_message(&wire, "Div5-AB12", 1).unwrap();
        assert_eq!(decoded.imminent_count, 1);
        assert_eq!(decoded.active_processing_count, 1);
        assert_eq!(decoded.no_go_hold_count, 1);
    }

    #[test]
    fn bitchat_two_way_mesh_controller_chat_delivery_mute_and_clear() {
        use crate::mesh::{
            split_into_frames, MeshController, MeshTransportState, DEFAULT_MAX_FRAME_BYTES,
        };

        let laptop = MeshController::new();
        let phone = MeshController::new();
        let (laptop_tx, mut laptop_rx) = tokio::sync::mpsc::channel(32);
        let (phone_tx, mut phone_rx) = tokio::sync::mpsc::channel(32);

        laptop.set_transport_status(MeshTransportState::Active, true, Some("Test".to_string()));
        phone.set_transport_status(MeshTransportState::Active, true, Some("Test".to_string()));
        // Attach deterministic in-memory loopback pipes to verify two-way packet flow
        laptop.attach_test_outbound_channel(laptop_tx);
        phone.attach_test_outbound_channel(phone_tx);

        // 1. Laptop -> Phone ANNOUNCE and Chat Message
        laptop.enqueue_announce();
        assert!(laptop.send_shift_message("Hello from Windows laptop at Div 5!"));
        let mut laptop_sent = 0usize;
        while let Ok(out) = laptop_rx.try_recv() {
            laptop_sent += 1;
            for frame in split_into_frames(&out.packet, 90) {
                phone.handle_incoming_frame(&frame, -55);
            }
        }
        assert_eq!(laptop_sent, 2);

        let phone_ui = phone.ui_snapshot();
        assert_eq!(phone_ui.peers.len(), 1);
        assert_eq!(phone_ui.peers[0].handle, laptop.local_handle());
        assert_eq!(phone_ui.messages.len(), 1);
        assert_eq!(phone_ui.messages[0].text, "Hello from Windows laptop at Div 5!");
        assert!(!phone_ui.messages[0].is_from_self);

        // 2. Phone -> Laptop reply
        assert!(phone.send_shift_message("Got it on Android phone — covering door!"));
        while let Ok(out) = phone_rx.try_recv() {
            for frame in split_into_frames(&out.packet, DEFAULT_MAX_FRAME_BYTES) {
                laptop.handle_incoming_frame(&frame, -58);
            }
        }

        let laptop_ui = laptop.ui_snapshot();
        assert_eq!(laptop_ui.messages.len(), 2);
        assert!(laptop_ui.messages[0].is_from_self);
        assert_eq!(
            laptop_ui.messages[1].text,
            "Got it on Android phone — covering door!"
        );
        assert!(!laptop_ui.messages[1].is_from_self);

        // 3. Mute removes remote sender messages; clear empties local feed
        let phone_id = laptop_ui.messages[1].sender_id_hex.clone();
        laptop.toggle_mute_peer(&phone_id);
        assert_eq!(laptop.ui_snapshot().messages.len(), 1);
        laptop.clear_local_history();
        assert_eq!(laptop.ui_snapshot().messages.len(), 0);
    }

    #[tokio::test]
    async fn service_mode_proxies_mesh_chat_through_user_session_ble_bridge() {
        use crate::ble_bridge::{build_bridge_router, BleBridgeClient};
        use crate::mesh::{
            split_into_frames, MeshController, MeshTransportState, DEFAULT_MAX_FRAME_BYTES,
        };

        // 1. Start User-Session BLE Companion Bridge on an ephemeral loopback port
        let bridge_mesh = MeshController::new();
        let (bridge_tx, mut bridge_rx) = tokio::sync::mpsc::channel(16);
        bridge_mesh.set_transport_status(
            MeshTransportState::Active,
            true,
            Some("User-session bridge active".to_string()),
        );
        bridge_mesh.attach_test_outbound_channel(bridge_tx);

        let bridge_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let bridge_port = bridge_listener.local_addr().unwrap().port();
        let bridge_router = build_bridge_router(Arc::clone(&bridge_mesh));
        tokio::spawn(async move {
            let _ = axum::serve(bridge_listener, bridge_router).await;
        });

        // 2. Wire Session-0 Windows Service AppRuntime to the loopback BLE bridge
        let tmp_dir: PathBuf = std::env::temp_dir().join(format!(
            "ccrm_bridge_test_{}",
            chrono::Utc::now().timestamp_nanos_opt().unwrap_or(0)
        ));
        let store = LocalDataStore::new(tmp_dir.clone());
        let repo = DischargeRepository::new(store.clone());
        let runtime = AppRuntime::with_repo_and_bridge(
            store,
            repo,
            true,
            Some(BleBridgeClient::with_base_url(format!(
                "http://127.0.0.1:{bridge_port}"
            ))),
        );

        // 3. Send message from Windows Service -> BLE Bridge -> Remote Phone
        assert!(runtime
            .send_mesh_message("Hello from CookJailReleaseService via User-Session BLE Bridge!")
            .await);
        let outbound_pkt = bridge_rx.try_recv().expect("bridge emitted BLE packet").packet;
        let remote_phone = MeshController::new();
        for frame in split_into_frames(&outbound_pkt, DEFAULT_MAX_FRAME_BYTES) {
            remote_phone.handle_incoming_frame(&frame, -52);
        }
        assert_eq!(remote_phone.ui_snapshot().messages.len(), 1);
        assert_eq!(
            remote_phone.ui_snapshot().messages[0].text,
            "Hello from CookJailReleaseService via User-Session BLE Bridge!"
        );

        // 4. Remote Phone -> BLE Bridge -> Windows Service /api/state
        let (phone_tx, mut phone_rx) = tokio::sync::mpsc::channel(16);
        remote_phone.set_transport_status(MeshTransportState::Active, true, None);
        remote_phone.attach_test_outbound_channel(phone_tx);
        remote_phone.enqueue_announce();
        assert!(remote_phone.send_shift_message("Received on Android — Div 5 clear!"));
        while let Ok(out) = phone_rx.try_recv() {
            for frame in split_into_frames(&out.packet, DEFAULT_MAX_FRAME_BYTES) {
                bridge_mesh.handle_incoming_frame(&frame, -56);
            }
        }

        let svc_state = runtime.get_state_response().await;
        assert!(svc_state.service_mode);
        assert_eq!(svc_state.mesh.transport_state, MeshTransportState::Active);
        assert_eq!(svc_state.mesh.peers.len(), 1);
        assert_eq!(svc_state.mesh.messages.len(), 2);
        assert_eq!(
            svc_state.mesh.messages[1].text,
            "Received on Android — Div 5 clear!"
        );

        // 5. Mute and Clear propagate cleanly across the bridge
        let phone_id = svc_state.mesh.messages[1].sender_id_hex.clone();
        runtime.toggle_mute_peer(&phone_id).await;
        assert_eq!(runtime.get_state_response().await.mesh.messages.len(), 1);
        runtime.clear_mesh_history().await;
        assert_eq!(runtime.get_state_response().await.mesh.messages.len(), 0);

        let _ = std::fs::remove_dir_all(tmp_dir);
    }

    #[test]
    fn ble_connect_backoff_and_service_data_peer_id_extraction() {
        use crate::mesh::{
            extract_service_data_peer_id, BleConnectBackoff, BITCHAT_SERVICE_UUID_U128,
        };
        use std::time::{Duration, Instant};

        // 1. Verify 128-bit ServiceData (AD Type 0x21) little-endian UUID + 8-byte peerID parsing
        let mut ad_bytes = Vec::new();
        ad_bytes.extend_from_slice(&BITCHAT_SERVICE_UUID_U128.to_le_bytes());
        ad_bytes.extend_from_slice(&[0xde, 0xad, 0xbe, 0xef, 0x01, 0x23, 0x45, 0x67]);
        assert_eq!(
            extract_service_data_peer_id(&ad_bytes).as_deref(),
            Some("deadbeef01234567")
        );
        // Wrong UUID or truncated section must be rejected fail-closed
        assert!(extract_service_data_peer_id(&[0u8; 24]).is_none());
        assert!(extract_service_data_peer_id(&ad_bytes[..20]).is_none());

        // 2. Verify exponential backoff prevents Unreachable reconnect storms (5s -> 10s -> 20s -> 30s)
        let mut backoff = BleConnectBackoff::default();
        let addr = 0xAABBCCDDEEFFu64;
        let t0 = Instant::now();
        assert!(backoff.is_allowed(addr, t0));

        backoff.record_failure(addr, t0);
        assert!(!backoff.is_allowed(addr, t0 + Duration::from_secs(4)));
        assert!(backoff.is_allowed(addr, t0 + Duration::from_secs(5)));

        let t1 = t0 + Duration::from_secs(5);
        backoff.record_failure(addr, t1);
        assert!(!backoff.is_allowed(addr, t1 + Duration::from_secs(9)));
        assert!(backoff.is_allowed(addr, t1 + Duration::from_secs(10)));

        let t2 = t1 + Duration::from_secs(10);
        backoff.record_failure(addr, t2);
        assert!(!backoff.is_allowed(addr, t2 + Duration::from_secs(19)));
        assert!(backoff.is_allowed(addr, t2 + Duration::from_secs(20)));

        let t3 = t2 + Duration::from_secs(20);
        backoff.record_failure(addr, t3);
        assert!(!backoff.is_allowed(addr, t3 + Duration::from_secs(29)));
        assert!(backoff.is_allowed(addr, t3 + Duration::from_secs(30)));

        // Clearing address on clean disconnect or success resets backoff immediately
        backoff.clear_addr(addr);
        assert!(backoff.is_allowed(addr, t3 + Duration::from_secs(1)));
    }

    #[tokio::test]
    async fn ble_bridge_shutdown_endpoint_and_version_health_probe() {
        use crate::ble_bridge::{build_bridge_router_with_shutdown, probe_ble_bridge_version};
        use crate::mesh::MeshController;

        let mesh = MeshController::new();
        let (tx, mut rx) = tokio::sync::watch::channel(false);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let router = build_bridge_router_with_shutdown(mesh, Some(tx));
        tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        assert_eq!(
            probe_ble_bridge_version(port).await.as_deref(),
            Some(env!("CARGO_PKG_VERSION"))
        );

        let client = reqwest::Client::new();
        let resp = client
            .post(format!("http://127.0.0.1:{port}/api/ble/shutdown"))
            .send()
            .await
            .unwrap();
        assert!(resp.status().is_success());
        rx.changed().await.unwrap();
        assert!(*rx.borrow());
    }

    #[tokio::test]
    async fn find_loopback_listener_pid_detects_bound_loopback_socket() {
        use crate::ble_bridge::find_loopback_listener_pid;

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        #[cfg(windows)]
        {
            assert_eq!(find_loopback_listener_pid(port), Some(std::process::id()));
        }
        drop(listener);
    }

    #[test]
    fn small_mtu_42_byte_fragmentation_and_ingress_relay_exclusion() {
        use crate::mesh::{
            split_into_frames, BitchatPacket, MeshController, MeshTransportState, DEFAULT_TTL,
            PROTOCOL_VERSION, TYPE_MESSAGE,
        };

        let relay_node = MeshController::new();
        let (tx, mut rx) = tokio::sync::mpsc::channel(16);
        relay_node.set_transport_status(MeshTransportState::Active, true, Some("Test".to_string()));
        relay_node.attach_test_outbound_channel(tx);
        assert_eq!(
            relay_node.ui_snapshot().bridge_version.as_deref(),
            Some(env!("CARGO_PKG_VERSION"))
        );

        let sender = [0xAA, 0xBB, 0xCC, 0xDD, 0x01, 0x02, 0x03, 0x04];
        let pkt = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_MESSAGE,
            ttl: DEFAULT_TTL,
            timestamp_ms: 1_798_124_000_000,
            sender_id: sender,
            recipient_id: None,
            payload: b"Small MTU 45 message relayed cleanly without echo".to_vec(),
            signature: None,
            is_compressed: false,
        };
        let frames = split_into_frames(&pkt, 42);
        assert!(frames.len() >= 4);
        assert!(frames.iter().all(|f| f.len() <= 42));

        let ingress_addr = 0x112233445566u64;
        let mut observed = None;
        for f in frames {
            observed = relay_node.handle_incoming_frame_from(&f, -59, Some(ingress_addr));
        }
        assert_eq!(observed.as_deref(), Some("aabbccdd01020304"));
        assert_eq!(relay_node.ui_snapshot().messages.len(), 1);

        let relayed = rx.try_recv().expect("relayed packet enqueued");
        assert_eq!(relayed.exclude_addr, Some(ingress_addr));
        assert_eq!(relayed.packet.ttl, DEFAULT_TTL - 1);
    }
}
