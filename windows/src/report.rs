use crate::models::{DischargeCategory, QueueSnapshot, WatchlistEntry};
use crate::parser::OFFICIAL_PORTAL_URL;
use chrono::{TimeZone, Utc};
use chrono_tz::America::Chicago;
use std::collections::HashMap;

pub fn format_chicago_timestamp(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .with_timezone(&Chicago)
        .format("%b %-d, %-I:%M %p %Z")
        .to_string()
}

pub fn format_chicago_short_clock(epoch_ms: i64) -> String {
    Utc.timestamp_millis_opt(epoch_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .with_timezone(&Chicago)
        .format("%-I:%M %p")
        .to_string()
}

pub fn format_shift_handoff_report(snapshot: &QueueSnapshot, watchlist: &[WatchlistEntry]) -> String {
    let st = &snapshot.statistics;
    let ql = &st.queue_length_stats;
    let local_sync = format_chicago_timestamp(snapshot.fetched_at_ms);

    let mut lines = Vec::new();
    lines.push("Cook County Release Shift Report (Div 5)".to_string());
    if let Some(board_clock) = &snapshot.official_board_timestamp {
        lines.push(format!("CCSO Board Time: {board_clock}"));
    }
    lines.push(format!(
        "Synced: {local_sync} ({} pages)",
        snapshot.total_pages_fetched
    ));
    lines.push(String::new());
    lines.push(format!("QUEUE SUMMARY ({} total listed)", st.total_board_count));
    lines.push(format!("- Imminent (Being Discharged): {}", st.imminent_count));
    lines.push(format!(
        "- Actively Reviewing/Processing: {}",
        st.active_processing_count
    ));
    lines.push(format!("- Blocked / NO GO Holds: {}", st.no_go_hold_count));
    lines.push(format!("- Discharged (YES): {}", st.discharged_on_board_count));
    lines.push(format!(
        "- Queue Length: Current {} | Mean {:.1} | Range {}-{} (n={} polls)",
        ql.current_length, ql.mean_length, ql.min_length, ql.max_length, ql.sample_count
    ));
    lines.push(String::new());

    if st.total_actively_releasing_count == 0 {
        lines.push("SHIFT STATUS: Active release queue is CLEAR right now.".to_string());
    } else {
        lines.push(format!(
            "WAIT STATS (Active n={}): Mean {}m | Median {}m | IQR {}-{}m",
            st.total_actively_releasing_count,
            st.mean_estimated_wait_min as i32,
            st.median_estimated_wait_min as i32,
            st.iqr_low_min,
            st.iqr_high_min
        ));
        let eta = match st.estimated_clearance_hours {
            Some(hrs) => format!("~{hrs:.1} hrs at current pace"),
            None => "Paused (0 releases/hr observed)".to_string(),
        };
        lines.push(format!(
            "PACE: {} releases/last 60m | Clearance ETA: {eta}",
            st.releases_last_hour
        ));
        lines.push(format!(
            "COHORTS: {} same-day ({}%), {} recent (1-7d), {} long-term (>7d)",
            st.same_day_count,
            st.same_day_percent,
            st.recent_1_to_7_days_count,
            st.long_term_over_7_days_count
        ));
    }

    lines.push(format!(
        "BREAK WINDOW: {} ({})",
        st.break_advisory.headline, st.break_advisory.evidence_summary
    ));

    let imminent: Vec<_> = snapshot
        .records
        .iter()
        .filter(|r| r.category == DischargeCategory::Imminent)
        .take(8)
        .collect();
    if !imminent.is_empty() {
        lines.push(String::new());
        lines.push("IMMINENT RELEASES:".to_string());
        for rec in imminent {
            lines.push(format!(
                "  #{} - {} ({}%)",
                rec.booking_number, rec.discharge_status, rec.progress_percent
            ));
        }
    }

    if !watchlist.is_empty() {
        let by_booking: HashMap<&str, _> = snapshot
            .records
            .iter()
            .map(|r| (r.booking_number.as_str(), r))
            .collect();
        lines.push(String::new());
        lines.push("WATCHLIST:".to_string());
        for entry in watchlist {
            let status_desc = match by_booking.get(entry.booking_number.as_str()) {
                Some(rec) => format!(
                    "{} ({}%, Discharged={})",
                    rec.discharge_status, rec.progress_percent, rec.raw_discharged_flag
                ),
                None => "Not currently listed on board".to_string(),
            };
            let note_suffix = if entry.note.trim().is_empty() {
                String::new()
            } else {
                format!(" [{}]", entry.note.trim())
            };
            lines.push(format!("  #{}: {status_desc}{note_suffix}", entry.booking_number));
        }
    }

    lines.push(String::new());
    lines.push(format!(
        "Independent community support tool (not affiliated with CCSO). Official board: {OFFICIAL_PORTAL_URL}"
    ));
    lines.join("\n")
}
