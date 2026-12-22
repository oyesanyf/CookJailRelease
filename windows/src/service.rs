use crate::state::AppRuntime;
use crate::storage::LocalDataStore;
use crate::web_server::run_http_server;
use std::process::Command;
use std::sync::Arc;
use std::time::Duration;

pub const WINDOWS_SERVICE_NAME: &str = "CookJailReleaseService";
pub const DEFAULT_PORT: u16 = 47390;

/// Strict 400ms health probe so launching the desktop UI never hangs while a service restarts.
pub async fn probe_local_service(port: u16) -> bool {
    let url = format!("http://127.0.0.1:{port}/api/health");
    let Ok(client) = reqwest::Client::builder()
        .connect_timeout(Duration::from_millis(300))
        .timeout(Duration::from_millis(400))
        .build()
    else {
        return false;
    };
    matches!(client.get(url).send().await, Ok(resp) if resp.status().is_success())
}

/// Launches the local dashboard in a crisp standalone Edge/Chrome app window (no browser tab clutter),
/// falling back cleanly to the default Windows browser if neither Edge nor Chrome is present.
pub fn open_desktop_app_window(port: u16) {
    let url = format!("http://127.0.0.1:{port}/");
    let app_arg = format!("--app={url}");

    let candidates = [
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    ];

    for exe in candidates {
        if std::path::Path::new(exe).is_file() {
            if Command::new(exe)
                .arg(&app_arg)
                .arg("--window-size=1120,860")
                .spawn()
                .is_ok()
            {
                return;
            }
        }
    }

    let _ = Command::new("cmd").args(["/C", "start", "", &url]).spawn();
}

#[cfg(windows)]
pub fn run_as_windows_service(port: u16) -> Result<(), String> {
    use std::ffi::OsString;
    use std::sync::OnceLock;
    use windows_service::service::{
        ServiceControl, ServiceControlAccept, ServiceExitCode, ServiceState, ServiceStatus,
        ServiceType,
    };
    use windows_service::service_control_handler::{self, ServiceControlHandlerResult};
    use windows_service::service_dispatcher;

    static SERVICE_PORT: OnceLock<u16> = OnceLock::new();
    let _ = SERVICE_PORT.set(port);

    windows_service::define_windows_service!(ffi_service_main, windows_service_main);

    fn windows_service_main(_arguments: Vec<OsString>) {
        let port = *SERVICE_PORT.get().unwrap_or(&DEFAULT_PORT);
        let (shutdown_tx, shutdown_rx) = tokio::sync::watch::channel(false);

        let event_handler = move |control_event| -> ServiceControlHandlerResult {
            match control_event {
                ServiceControl::Interrogate => ServiceControlHandlerResult::NoError,
                ServiceControl::Stop | ServiceControl::Shutdown => {
                    let _ = shutdown_tx.send(true);
                    ServiceControlHandlerResult::NoError
                }
                _ => ServiceControlHandlerResult::NotImplemented,
            }
        };

        let Ok(status_handle) =
            service_control_handler::register(WINDOWS_SERVICE_NAME, event_handler)
        else {
            return;
        };

        let _ = status_handle.set_service_status(ServiceStatus {
            service_type: ServiceType::OWN_PROCESS,
            current_state: ServiceState::StartPending,
            controls_accepted: ServiceControlAccept::empty(),
            exit_code: ServiceExitCode::Win32(0),
            checkpoint: 0,
            wait_hint: Duration::from_secs(10),
            process_id: None,
        });

        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("tokio runtime for Windows service");

        let _ = status_handle.set_service_status(ServiceStatus {
            service_type: ServiceType::OWN_PROCESS,
            current_state: ServiceState::Running,
            controls_accepted: ServiceControlAccept::STOP | ServiceControlAccept::SHUTDOWN,
            exit_code: ServiceExitCode::Win32(0),
            checkpoint: 0,
            wait_hint: Duration::default(),
            process_id: None,
        });

        let store = LocalDataStore::new(LocalDataStore::default_dir(true));
        let app_rt = AppRuntime::new(store, true);

        rt.block_on(async move {
            let bg_handle = tokio::spawn(Arc::clone(&app_rt).run_background_loop(shutdown_rx.clone()));
            let _ = run_http_server(Arc::clone(&app_rt), port, shutdown_rx).await;
            let _ = bg_handle.await;
        });

        let _ = status_handle.set_service_status(ServiceStatus {
            service_type: ServiceType::OWN_PROCESS,
            current_state: ServiceState::Stopped,
            controls_accepted: ServiceControlAccept::empty(),
            exit_code: ServiceExitCode::Win32(0),
            checkpoint: 0,
            wait_hint: Duration::default(),
            process_id: None,
        });
    }

    service_dispatcher::start(WINDOWS_SERVICE_NAME, ffi_service_main)
        .map_err(|e| format!("Windows service dispatcher failed: {e}"))
}

#[cfg(not(windows))]
pub fn run_as_windows_service(_port: u16) -> Result<(), String> {
    Err("Windows Service mode is only supported on Windows.".to_string())
}
