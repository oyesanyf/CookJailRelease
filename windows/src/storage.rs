use crate::models::{
    AppPreferences, ObservationRecord, QueueSample, QueueSnapshot, WatchlistEntry,
};
use serde::{de::DeserializeOwned, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub struct LocalDataStore {
    base_dir: PathBuf,
}

impl LocalDataStore {
    pub fn new(base_dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(&base_dir);
        Self { base_dir }
    }

    pub fn default_dir(service_mode: bool) -> PathBuf {
        if service_mode {
            if let Ok(program_data) = std::env::var("ProgramData") {
                return PathBuf::from(program_data).join("CookCountyReleaseMonitor");
            }
        }
        if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
            return PathBuf::from(local_app).join("CookCountyReleaseMonitor");
        }
        std::env::temp_dir().join("CookCountyReleaseMonitor")
    }

    pub fn base_dir(&self) -> &Path {
        &self.base_dir
    }

    pub fn load_observations(&self) -> HashMap<String, ObservationRecord> {
        self.read_json("observations.json").unwrap_or_default()
    }

    pub fn save_observations(&self, obs: &HashMap<String, ObservationRecord>) {
        self.write_json_atomic("observations.json", obs);
    }

    pub fn load_queue_history(&self) -> Vec<QueueSample> {
        self.read_json("queue_history.json").unwrap_or_default()
    }

    pub fn save_queue_history(&self, samples: &[QueueSample]) {
        self.write_json_atomic("queue_history.json", samples);
    }

    pub fn load_last_snapshot(&self) -> Option<QueueSnapshot> {
        self.read_json("last_snapshot.json")
    }

    pub fn save_last_snapshot(&self, snap: &QueueSnapshot) {
        self.write_json_atomic("last_snapshot.json", snap);
    }

    pub fn load_watchlist(&self) -> Vec<WatchlistEntry> {
        self.read_json("watchlist.json").unwrap_or_default()
    }

    pub fn save_watchlist(&self, list: &[WatchlistEntry]) {
        self.write_json_atomic("watchlist.json", list);
    }

    pub fn load_preferences(&self) -> AppPreferences {
        self.read_json("preferences.json").unwrap_or_default()
    }

    pub fn save_preferences(&self, prefs: &AppPreferences) {
        self.write_json_atomic("preferences.json", prefs);
    }

    fn read_json<T: DeserializeOwned>(&self, file_name: &str) -> Option<T> {
        let path = self.base_dir.join(file_name);
        let bytes = fs::read(path).ok()?;
        serde_json::from_slice(&bytes).ok()
    }

    fn write_json_atomic<T: Serialize + ?Sized>(&self, file_name: &str, value: &T) {
        let _ = fs::create_dir_all(&self.base_dir);
        let tmp = self.base_dir.join(format!("{file_name}.tmp"));
        let target = self.base_dir.join(file_name);
        if let Ok(json) = serde_json::to_vec_pretty(value) {
            if fs::write(&tmp, json).is_ok() {
                if fs::rename(&tmp, &target).is_err() {
                    let _ = fs::copy(&tmp, &target);
                    let _ = fs::remove_file(&tmp);
                }
            }
        }
    }
}
