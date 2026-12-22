use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum DischargeCategory {
    Imminent,
    ActiveProcessing,
    NoGoHold,
    Discharged,
}

impl DischargeCategory {
    pub fn is_actively_releasing(self) -> bool {
        matches!(self, Self::Imminent | Self::ActiveProcessing)
    }

    pub fn sort_weight(self) -> u8 {
        match self {
            Self::Imminent => 0,
            Self::ActiveProcessing => 1,
            Self::NoGoHold => 2,
            Self::Discharged => 3,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WaitWindow {
    pub min_minutes: i32,
    pub max_minutes: i32,
}

impl WaitWindow {
    pub fn midpoint(self) -> f64 {
        (self.min_minutes as f64 + self.max_minutes as f64) / 2.0
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DetaineeRecord {
    pub booking_number: String,
    pub progress_percent: i32,
    pub discharge_status: String,
    pub raw_discharged_flag: String,
    pub category: DischargeCategory,
    pub board_page: usize,
    pub board_row_on_page: usize,
    pub priority_rank: Option<usize>,
    pub estimated_minutes_remaining: WaitWindow,
    pub intake_date_iso: Option<String>,
    pub intake_age_days: Option<i32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObservationRecord {
    pub booking_number: String,
    pub first_seen_ms: i64,
    pub first_imminent_ms: Option<i64>,
    pub discharged_at_ms: Option<i64>,
    pub last_seen_ms: i64,
    pub last_status: String,
    pub last_category: DischargeCategory,
    pub last_progress_percent: i32,
    #[serde(default)]
    pub last_transition_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum BreakWindowStatus {
    ExtendedBreakQueueClear,
    PauseRecommendedBreak,
    ShortRotationOnly,
    StayPostedActiveExits,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VolunteerBreakAdvisory {
    pub status: BreakWindowStatus,
    pub is_pause_detected: bool,
    pub is_verified_by_shift_history: bool,
    pub recommended_break_min_minutes: i32,
    pub recommended_break_max_minutes: i32,
    pub monitoring_span_minutes: i32,
    pub minutes_since_last_discharge: Option<i32>,
    pub minutes_since_last_board_activity: Option<i32>,
    pub nearest_expected_exit_minutes: Option<i32>,
    pub highest_active_progress_percent: i32,
    pub longest_active_wait_observed_minutes: i32,
    pub headline: String,
    pub guidance: String,
    pub evidence_summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BookingTransition {
    pub booking_number: String,
    pub previous_category: Option<DischargeCategory>,
    pub new_category: DischargeCategory,
    pub previous_status: Option<String>,
    pub new_status: String,
    pub progress_percent: i32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueSample {
    pub timestamp_ms: i64,
    pub active_queue_length: usize,
    pub imminent_count: usize,
    pub no_go_hold_count: usize,
    pub discharged_count: usize,
    pub mean_estimated_wait_min: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueLengthStats {
    pub sample_count: usize,
    pub current_length: usize,
    pub mean_length: f64,
    pub median_length: f64,
    pub min_length: usize,
    pub max_length: usize,
    pub std_dev_length: f64,
    pub delta_from_previous: Option<i32>,
    pub trend_per_hour: Option<f64>,
    pub recent_samples: Vec<QueueSample>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StageCount {
    pub stage: String,
    pub count: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueStatistics {
    pub total_board_count: usize,
    pub imminent_count: usize,
    pub active_processing_count: usize,
    pub total_actively_releasing_count: usize,
    pub no_go_hold_count: usize,
    pub discharged_on_board_count: usize,
    pub queue_length_stats: QueueLengthStats,
    pub mean_estimated_wait_min: f64,
    pub median_estimated_wait_min: f64,
    pub iqr_low_min: i32,
    pub iqr_high_min: i32,
    pub std_dev_estimated_wait_min: f64,
    pub observed_completed_count: usize,
    pub observed_mean_duration_min: Option<f64>,
    pub observed_median_duration_min: Option<f64>,
    pub observed_min_duration_min: Option<i32>,
    pub observed_max_duration_min: Option<i32>,
    pub observed_ci95_half_width_min: Option<f64>,
    pub observed_imminent_to_exit_count: usize,
    pub observed_imminent_to_exit_mean_min: Option<f64>,
    pub releases_last_hour: usize,
    pub releases_last_3_hours: usize,
    pub estimated_clearance_hours: Option<f64>,
    pub no_go_hold_rate_percent: i32,
    pub same_day_count: usize,
    pub same_day_percent: i32,
    pub recent_1_to_7_days_count: usize,
    pub long_term_over_7_days_count: usize,
    pub unknown_intake_date_count: usize,
    pub active_stage_breakdown: Vec<StageCount>,
    pub all_stage_breakdown: Vec<StageCount>,
    pub break_advisory: VolunteerBreakAdvisory,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueSnapshot {
    pub records: Vec<DetaineeRecord>,
    pub statistics: QueueStatistics,
    pub official_board_timestamp: Option<String>,
    pub fetched_at_ms: i64,
    pub total_pages_fetched: usize,
    pub sync_duration_ms: i64,
    pub is_from_offline_cache: bool,
    #[serde(default)]
    pub transitions: Vec<BookingTransition>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatchlistEntry {
    pub booking_number: String,
    pub note: String,
    pub added_at_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ThemePreference {
    System,
    NightShift,
    Daylight,
}

impl Default for ThemePreference {
    fn default() -> Self {
        Self::System
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppPreferences {
    #[serde(default = "default_true")]
    pub auto_refresh_enabled: bool,
    #[serde(default)]
    pub theme_preference: ThemePreference,
    #[serde(default = "default_true")]
    pub notify_watchlist_changes: bool,
    #[serde(default = "default_true")]
    pub notify_imminent_releases: bool,
    #[serde(default = "default_true")]
    pub notify_queue_cleared: bool,
}

fn default_true() -> bool {
    true
}

impl Default for AppPreferences {
    fn default() -> Self {
        Self {
            auto_refresh_enabled: true,
            theme_preference: ThemePreference::System,
            notify_watchlist_changes: true,
            notify_imminent_releases: true,
            notify_queue_cleared: true,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveBreakState {
    pub total_minutes: i32,
    pub started_at_ms: i64,
    pub ends_at_ms: i64,
    pub remaining_sec: i32,
    pub interrupted_by_imminent: bool,
    pub return_time_label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertEvent {
    pub id: String,
    pub timestamp_ms: i64,
    pub severity: String,
    pub title: String,
    pub message: String,
}
