use crate::models::{
    BookingTransition, BreakWindowStatus, DetaineeRecord, DischargeCategory, ObservationRecord,
    QueueLengthStats, QueueSample, QueueStatistics, StageCount, VolunteerBreakAdvisory,
};
use std::collections::HashMap;

pub struct AnalyticsResult {
    pub statistics: QueueStatistics,
    pub updated_observations: HashMap<String, ObservationRecord>,
    pub updated_queue_history: Vec<QueueSample>,
    pub transitions: Vec<BookingTransition>,
}

pub struct QueueAnalyticsEngine {
    pub retention_hours: i64,
}

impl Default for QueueAnalyticsEngine {
    fn default() -> Self {
        Self {
            retention_hours: 72,
        }
    }
}

impl QueueAnalyticsEngine {
    pub fn record_and_compute(
        &self,
        current_records: &[DetaineeRecord],
        existing_observations: &HashMap<String, ObservationRecord>,
        now_ms: i64,
        existing_queue_history: &[QueueSample],
    ) -> AnalyticsResult {
        let retention_ms = self.retention_hours * 3_600_000;
        let cutoff_ms = now_ms - retention_ms;
        let is_cold_start = existing_observations.is_empty();

        let mut updated_obs: HashMap<String, ObservationRecord> = existing_observations
            .iter()
            .filter(|(_, o)| o.last_seen_ms >= cutoff_ms)
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();

        let mut transitions = Vec::new();

        for rec in current_records {
            if let Some(prev) = updated_obs.get(&rec.booking_number).cloned() {
                let status_changed = prev.last_category != rec.category
                    || prev.last_status != rec.discharge_status
                    || prev.last_progress_percent != rec.progress_percent;
                if prev.last_category != rec.category || prev.last_status != rec.discharge_status {
                    transitions.push(BookingTransition {
                        booking_number: rec.booking_number.clone(),
                        previous_category: Some(prev.last_category),
                        new_category: rec.category,
                        previous_status: Some(prev.last_status.clone()),
                        new_status: rec.discharge_status.clone(),
                        progress_percent: rec.progress_percent,
                    });
                }
                let first_imminent = prev.first_imminent_ms.or_else(|| {
                    if rec.category == DischargeCategory::Imminent {
                        Some(now_ms)
                    } else {
                        None
                    }
                });
                let discharged_at = prev.discharged_at_ms.or_else(|| {
                    if rec.category == DischargeCategory::Discharged {
                        Some(now_ms)
                    } else {
                        None
                    }
                });
                let last_transition = if status_changed {
                    now_ms
                } else {
                    prev.last_transition_ms
                };
                updated_obs.insert(
                    rec.booking_number.clone(),
                    ObservationRecord {
                        booking_number: rec.booking_number.clone(),
                        first_seen_ms: prev.first_seen_ms,
                        first_imminent_ms: first_imminent,
                        discharged_at_ms: discharged_at,
                        last_seen_ms: now_ms,
                        last_status: rec.discharge_status.clone(),
                        last_category: rec.category,
                        last_progress_percent: rec.progress_percent,
                        last_transition_ms: last_transition,
                    },
                );
            } else {
                // Cold-start fix: pre-existing Discharged rows on poll 1 do NOT get stamped with now_ms
                let discharged_at = if rec.category == DischargeCategory::Discharged && !is_cold_start
                {
                    Some(now_ms)
                } else {
                    None
                };
                let first_imminent = if rec.category == DischargeCategory::Imminent {
                    Some(now_ms)
                } else {
                    None
                };
                if !is_cold_start {
                    transitions.push(BookingTransition {
                        booking_number: rec.booking_number.clone(),
                        previous_category: None,
                        new_category: rec.category,
                        previous_status: None,
                        new_status: rec.discharge_status.clone(),
                        progress_percent: rec.progress_percent,
                    });
                }
                updated_obs.insert(
                    rec.booking_number.clone(),
                    ObservationRecord {
                        booking_number: rec.booking_number.clone(),
                        first_seen_ms: now_ms,
                        first_imminent_ms: first_imminent,
                        discharged_at_ms: discharged_at,
                        last_seen_ms: now_ms,
                        last_status: rec.discharge_status.clone(),
                        last_category: rec.category,
                        last_progress_percent: rec.progress_percent,
                        last_transition_ms: now_ms,
                    },
                );
            }
        }

        let imminent_count = current_records
            .iter()
            .filter(|r| r.category == DischargeCategory::Imminent)
            .count();
        let active_processing_count = current_records
            .iter()
            .filter(|r| r.category == DischargeCategory::ActiveProcessing)
            .count();
        let total_active = imminent_count + active_processing_count;
        let no_go_count = current_records
            .iter()
            .filter(|r| r.category == DischargeCategory::NoGoHold)
            .count();
        let discharged_count = current_records
            .iter()
            .filter(|r| r.category == DischargeCategory::Discharged)
            .count();

        // Cross-sectional wait moments across actively releasing detainees ONLY
        let mut active_waits: Vec<f64> = current_records
            .iter()
            .filter(|r| r.category.is_actively_releasing())
            .map(|r| r.estimated_minutes_remaining.midpoint())
            .collect();
        active_waits.sort_by(|a, b| a.total_cmp(b));

        let (mean_wait, median_wait, iqr_low, iqr_high, std_wait) = if active_waits.is_empty() {
            (0.0, 0.0, 0, 0, 0.0)
        } else {
            let n = active_waits.len() as f64;
            let mean = active_waits.iter().sum::<f64>() / n;
            let median = percentile(&active_waits, 50.0);
            let p25 = percentile(&active_waits, 25.0).round() as i32;
            let p75 = percentile(&active_waits, 75.0).round() as i32;
            let variance = active_waits
                .iter()
                .map(|x| {
                    let d = x - mean;
                    d * d
                })
                .sum::<f64>()
                / n;
            (mean, median, p25, p75, variance.sqrt())
        };

        // Queue history time-series (deduplicate rapid polls < 60s)
        let mut updated_history: Vec<QueueSample> = existing_queue_history
            .iter()
            .filter(|s| s.timestamp_ms >= cutoff_ms)
            .cloned()
            .collect();
        let new_sample = QueueSample {
            timestamp_ms: now_ms,
            active_queue_length: total_active,
            imminent_count,
            no_go_hold_count: no_go_count,
            discharged_count,
            mean_estimated_wait_min: mean_wait,
        };
        if let Some(last) = updated_history.last_mut() {
            if (now_ms - last.timestamp_ms).abs() < 60_000 {
                *last = new_sample;
            } else {
                updated_history.push(new_sample);
            }
        } else {
            updated_history.push(new_sample);
        }
        if updated_history.len() > 288 {
            let excess = updated_history.len() - 288;
            updated_history.drain(0..excess);
        }

        let ql_stats = compute_queue_length_stats(&updated_history, total_active);

        // Empirical longitudinal durations
        let mut completed_mins: Vec<f64> = updated_obs
            .values()
            .filter_map(|o| {
                let d = o.discharged_at_ms?;
                if d > o.first_seen_ms {
                    Some((d - o.first_seen_ms) as f64 / 60_000.0)
                } else {
                    None
                }
            })
            .collect();
        completed_mins.sort_by(|a, b| a.total_cmp(b));

        let observed_completed_count = completed_mins.len();
        let (obs_mean, obs_median, obs_min, obs_max, obs_ci95) = if completed_mins.is_empty() {
            (None, None, None, None, None)
        } else {
            let n = completed_mins.len() as f64;
            let mean = completed_mins.iter().sum::<f64>() / n;
            let median = percentile(&completed_mins, 50.0);
            let min_v = completed_mins.first().unwrap().round() as i32;
            let max_v = completed_mins.last().unwrap().round() as i32;
            let ci95 = if completed_mins.len() >= 2 {
                let sample_var = completed_mins
                    .iter()
                    .map(|x| {
                        let d = x - mean;
                        d * d
                    })
                    .sum::<f64>()
                    / (n - 1.0);
                let se = (sample_var / n).sqrt();
                Some(student_t_95(completed_mins.len() - 1) * se)
            } else {
                None
            };
            (Some(mean), Some(median), Some(min_v), Some(max_v), ci95)
        };

        let imminent_exits: Vec<f64> = updated_obs
            .values()
            .filter_map(|o| {
                let imm = o.first_imminent_ms?;
                let d = o.discharged_at_ms?;
                if d >= imm {
                    Some((d - imm) as f64 / 60_000.0)
                } else {
                    None
                }
            })
            .collect();
        let observed_imminent_to_exit_count = imminent_exits.len();
        let observed_imminent_to_exit_mean_min = if imminent_exits.is_empty() {
            None
        } else {
            Some(imminent_exits.iter().sum::<f64>() / imminent_exits.len() as f64)
        };

        let one_hour_ago = now_ms - 3_600_000;
        let three_hours_ago = now_ms - 3 * 3_600_000;
        let releases_last_hour = updated_obs
            .values()
            .filter(|o| o.discharged_at_ms.is_some_and(|d| d >= one_hour_ago))
            .count();
        let releases_last_3_hours = updated_obs
            .values()
            .filter(|o| o.discharged_at_ms.is_some_and(|d| d >= three_hours_ago))
            .count();

        let estimated_clearance_hours = if total_active == 0 {
            Some(0.0)
        } else if releases_last_hour > 0 {
            Some(total_active as f64 / releases_last_hour as f64)
        } else if releases_last_3_hours > 0 {
            Some(total_active as f64 / (releases_last_3_hours as f64 / 3.0))
        } else {
            None
        };

        let non_discharged = total_active + no_go_count;
        let no_go_hold_rate_percent = if non_discharged == 0 {
            0
        } else {
            ((no_go_count as f64 / non_discharged as f64) * 100.0).round() as i32
        };

        // Intake cohort breakdown across actively releasing detainees
        let mut same_day = 0usize;
        let mut recent_1_7 = 0usize;
        let mut long_term = 0usize;
        let mut unknown_age = 0usize;
        for rec in current_records.iter().filter(|r| r.category.is_actively_releasing()) {
            match rec.intake_age_days {
                Some(0) => same_day += 1,
                Some(1..=7) => recent_1_7 += 1,
                Some(_) => long_term += 1,
                None => unknown_age += 1,
            }
        }
        let same_day_percent = if total_active == 0 {
            0
        } else {
            ((same_day as f64 / total_active as f64) * 100.0).round() as i32
        };

        let active_stage_breakdown = build_stage_breakdown(
            current_records
                .iter()
                .filter(|r| r.category.is_actively_releasing()),
        );
        let all_stage_breakdown = build_stage_breakdown(current_records.iter());

        let break_advisory = compute_volunteer_break_advisory(
            current_records,
            &updated_obs,
            &updated_history,
            imminent_count,
            total_active,
            no_go_count,
            releases_last_hour,
            now_ms,
        );

        AnalyticsResult {
            statistics: QueueStatistics {
                total_board_count: current_records.len(),
                imminent_count,
                active_processing_count,
                total_actively_releasing_count: total_active,
                no_go_hold_count: no_go_count,
                discharged_on_board_count: discharged_count,
                queue_length_stats: ql_stats,
                mean_estimated_wait_min: mean_wait,
                median_estimated_wait_min: median_wait,
                iqr_low_min: iqr_low,
                iqr_high_min: iqr_high,
                std_dev_estimated_wait_min: std_wait,
                observed_completed_count,
                observed_mean_duration_min: obs_mean,
                observed_median_duration_min: obs_median,
                observed_min_duration_min: obs_min,
                observed_max_duration_min: obs_max,
                observed_ci95_half_width_min: obs_ci95,
                observed_imminent_to_exit_count,
                observed_imminent_to_exit_mean_min,
                releases_last_hour,
                releases_last_3_hours,
                estimated_clearance_hours,
                no_go_hold_rate_percent,
                same_day_count: same_day,
                same_day_percent,
                recent_1_to_7_days_count: recent_1_7,
                long_term_over_7_days_count: long_term,
                unknown_intake_date_count: unknown_age,
                active_stage_breakdown,
                all_stage_breakdown,
                break_advisory,
            },
            updated_observations: updated_obs,
            updated_queue_history: updated_history,
            transitions,
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn compute_volunteer_break_advisory(
    records: &[DetaineeRecord],
    observations: &HashMap<String, ObservationRecord>,
    queue_history: &[QueueSample],
    imminent_count: usize,
    active_count: usize,
    no_go_count: usize,
    releases_last_hour: usize,
    now_ms: i64,
) -> VolunteerBreakAdvisory {
    // Contiguous shift monitoring span (ignore gaps > 45 min)
    let mut session_start_ms = now_ms;
    let mut prev_ts = now_ms;
    for sample in queue_history.iter().rev() {
        if prev_ts - sample.timestamp_ms <= 45 * 60_000 {
            session_start_ms = sample.timestamp_ms;
            prev_ts = sample.timestamp_ms;
        } else {
            break;
        }
    }
    let monitoring_span_min = ((now_ms - session_start_ms).max(0) / 60_000) as i32;

    let last_discharge_ms = observations
        .values()
        .filter_map(|o| o.discharged_at_ms)
        .max();
    let minutes_since_last_discharge =
        last_discharge_ms.map(|ts| ((now_ms - ts).max(0) / 60_000) as i32);

    let last_activity_ms = observations
        .values()
        .map(|o| o.last_transition_ms)
        .max();
    let minutes_since_last_activity = if monitoring_span_min >= 3 {
        last_activity_ms.map(|ts| ((now_ms - ts).max(0) / 60_000) as i32)
    } else {
        None
    };

    let active_records: Vec<&DetaineeRecord> = records
        .iter()
        .filter(|r| r.category.is_actively_releasing())
        .collect();
    let highest_progress = active_records
        .iter()
        .map(|r| r.progress_percent)
        .max()
        .unwrap_or(0);

    let mut longest_observed_wait = 0i32;
    let mut nearest_expected_exit: Option<i32> = None;

    for rec in &active_records {
        let elapsed_min = observations
            .get(&rec.booking_number)
            .map(|o| ((now_ms - o.first_seen_ms).max(0) / 60_000) as i32)
            .unwrap_or(0);
        if elapsed_min > longest_observed_wait {
            longest_observed_wait = elapsed_min;
        }
        // Elapsed-time-adjusted minimum exit estimate
        let adjusted_min = (rec.estimated_minutes_remaining.min_minutes - elapsed_min).max(10);
        nearest_expected_exit = Some(match nearest_expected_exit {
            Some(cur) => cur.min(adjusted_min),
            None => adjusted_min,
        });
    }

    let evidence = format!(
        "{} imminent • {} active • {}/hr pace • {}m tracked",
        imminent_count, active_count, releases_last_hour, monitoring_span_min
    );

    if active_count == 0 {
        let hold_note = if no_go_count > 0 {
            format!(" ({} NO GO hold(s) excluded)", no_go_count)
        } else {
            String::new()
        };
        return VolunteerBreakAdvisory {
            status: BreakWindowStatus::ExtendedBreakQueueClear,
            is_pause_detected: true,
            is_verified_by_shift_history: true,
            recommended_break_min_minutes: 30,
            recommended_break_max_minutes: 60,
            monitoring_span_minutes: monitoring_span_min,
            minutes_since_last_discharge,
            minutes_since_last_board_activity: minutes_since_last_activity,
            nearest_expected_exit_minutes: None,
            highest_active_progress_percent: 0,
            longest_active_wait_observed_minutes: 0,
            headline: "Queue Clear — Good Time for a Break".to_string(),
            guidance: format!(
                "0 active releases pending{}. Safe for a 30–60 min break; Shift Mode stays on to alert if new discharge paperwork starts.",
                hold_note
            ),
            evidence_summary: evidence,
        };
    }

    if imminent_count > 0 {
        return VolunteerBreakAdvisory {
            status: BreakWindowStatus::StayPostedActiveExits,
            is_pause_detected: false,
            is_verified_by_shift_history: true,
            recommended_break_min_minutes: 0,
            recommended_break_max_minutes: 0,
            monitoring_span_minutes: monitoring_span_min,
            minutes_since_last_discharge,
            minutes_since_last_board_activity: minutes_since_last_activity,
            nearest_expected_exit_minutes: Some(5),
            highest_active_progress_percent: highest_progress,
            longest_active_wait_observed_minutes: longest_observed_wait,
            headline: "Stay Posted — Active Exits Soon".to_string(),
            guidance: format!(
                "{} detainee(s) marked Being Discharged / final stage (est. 5–30 min exit). Hold off on breaks until this wave exits.",
                imminent_count
            ),
            evidence_summary: evidence,
        };
    }

    let nearest = nearest_expected_exit.unwrap_or(60);
    let is_lull = releases_last_hour == 0 && highest_progress < 75 && nearest >= 45;
    let verified_pause = monitoring_span_min >= 15
        && minutes_since_last_activity.unwrap_or(0) >= 12
        && minutes_since_last_discharge.map_or(true, |m| m >= 20);

    if is_lull && verified_pause {
        let max_break = (nearest / 2).clamp(20, 40);
        let min_break = (max_break - 10).max(15);
        return VolunteerBreakAdvisory {
            status: BreakWindowStatus::PauseRecommendedBreak,
            is_pause_detected: true,
            is_verified_by_shift_history: true,
            recommended_break_min_minutes: min_break,
            recommended_break_max_minutes: max_break,
            monitoring_span_minutes: monitoring_span_min,
            minutes_since_last_discharge,
            minutes_since_last_board_activity: minutes_since_last_activity,
            nearest_expected_exit_minutes: Some(nearest),
            highest_active_progress_percent: highest_progress,
            longest_active_wait_observed_minutes: longest_observed_wait,
            headline: format!("Discharge Pause Detected ({min_break}–{max_break} Min Break)"),
            guidance: format!(
                "0 imminent exits, 0 discharges in the last hour, and board quiet for {}+ min (earliest active est. >= {}m). Good window to rest or warm up.",
                minutes_since_last_activity.unwrap_or(15),
                nearest
            ),
            evidence_summary: evidence,
        };
    }

    if is_lull && monitoring_span_min < 15 {
        return VolunteerBreakAdvisory {
            status: BreakWindowStatus::PauseRecommendedBreak,
            is_pause_detected: true,
            is_verified_by_shift_history: false,
            recommended_break_min_minutes: 15,
            recommended_break_max_minutes: 25,
            monitoring_span_minutes: monitoring_span_min,
            minutes_since_last_discharge,
            minutes_since_last_board_activity: minutes_since_last_activity,
            nearest_expected_exit_minutes: Some(nearest),
            highest_active_progress_percent: highest_progress,
            longest_active_wait_observed_minutes: longest_observed_wait,
            headline: "Possible Pause — Short Break Window (15–25 Min)".to_string(),
            guidance: format!(
                "0 imminent exits posted right now (max {}% progress, earliest active est. >= {}m). Keep guarded break timer on while shift history verifies the lull.",
                highest_progress, nearest
            ),
            evidence_summary: evidence,
        };
    }

    VolunteerBreakAdvisory {
        status: BreakWindowStatus::ShortRotationOnly,
        is_pause_detected: false,
        is_verified_by_shift_history: monitoring_span_min >= 15,
        recommended_break_min_minutes: 10,
        recommended_break_max_minutes: 15,
        monitoring_span_minutes: monitoring_span_min,
        minutes_since_last_discharge,
        minutes_since_last_board_activity: minutes_since_last_activity,
        nearest_expected_exit_minutes: Some(nearest),
        highest_active_progress_percent: highest_progress,
        longest_active_wait_observed_minutes: longest_observed_wait,
        headline: "Short Tag-Team Rotation Only (10–15 Min)".to_string(),
        guidance: format!(
            "{} active detainee(s) progressing (max {}% progress, {}/hr recent pace). Coordinate tag-team coverage before stepping away.",
            active_count, highest_progress, releases_last_hour
        ),
        evidence_summary: evidence,
    }
}

fn compute_queue_length_stats(history: &[QueueSample], current_len: usize) -> QueueLengthStats {
    if history.is_empty() {
        return QueueLengthStats {
            sample_count: 1,
            current_length: current_len,
            mean_length: current_len as f64,
            median_length: current_len as f64,
            min_length: current_len,
            max_length: current_len,
            std_dev_length: 0.0,
            delta_from_previous: None,
            trend_per_hour: None,
            recent_samples: Vec::new(),
        };
    }

    let mut lengths: Vec<f64> = history.iter().map(|s| s.active_queue_length as f64).collect();
    let n = lengths.len() as f64;
    let mean = lengths.iter().sum::<f64>() / n;
    lengths.sort_by(|a, b| a.total_cmp(b));
    let median = percentile(&lengths, 50.0);
    let min_l = lengths.first().copied().unwrap_or(0.0) as usize;
    let max_l = lengths.last().copied().unwrap_or(0.0) as usize;
    let var = lengths
        .iter()
        .map(|x| {
            let d = x - mean;
            d * d
        })
        .sum::<f64>()
        / n;

    let delta = if history.len() >= 2 {
        let prev = history[history.len() - 2].active_queue_length as i32;
        Some(current_len as i32 - prev)
    } else {
        None
    };

    let trend_per_hour = if history.len() >= 2 {
        let first = &history[0];
        let last = &history[history.len() - 1];
        let elapsed_hours = (last.timestamp_ms - first.timestamp_ms) as f64 / 3_600_000.0;
        if elapsed_hours >= (2.0 / 60.0) {
            Some((last.active_queue_length as f64 - first.active_queue_length as f64) / elapsed_hours)
        } else {
            None
        }
    } else {
        None
    };

    let recent_start = history.len().saturating_sub(48);
    QueueLengthStats {
        sample_count: history.len(),
        current_length: current_len,
        mean_length: mean,
        median_length: median,
        min_length: min_l,
        max_length: max_l,
        std_dev_length: var.sqrt(),
        delta_from_previous: delta,
        trend_per_hour,
        recent_samples: history[recent_start..].to_vec(),
    }
}

fn build_stage_breakdown<'a>(records: impl Iterator<Item = &'a DetaineeRecord>) -> Vec<StageCount> {
    let mut counts: HashMap<String, usize> = HashMap::new();
    for rec in records {
        *counts.entry(rec.discharge_status.clone()).or_insert(0) += 1;
    }
    let mut vec: Vec<StageCount> = counts
        .into_iter()
        .map(|(stage, count)| StageCount { stage, count })
        .collect();
    vec.sort_by(|a, b| b.count.cmp(&a.count).then_with(|| a.stage.cmp(&b.stage)));
    vec
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    if sorted.len() == 1 {
        return sorted[0];
    }
    let rank = (p / 100.0) * (sorted.len() - 1) as f64;
    let low = rank.floor() as usize;
    let high = rank.ceil() as usize;
    let frac = rank - low as f64;
    sorted[low] + (sorted[high] - sorted[low]) * frac
}

fn student_t_95(df: usize) -> f64 {
    match df {
        1 => 12.706,
        2 => 4.303,
        3 => 3.182,
        4 => 2.776,
        5 => 2.571,
        6 => 2.447,
        7 => 2.365,
        8 => 2.306,
        9 => 2.262,
        10 => 2.228,
        11..=15 => 2.160,
        16..=20 => 2.093,
        21..=30 => 2.042,
        _ => 1.960,
    }
}
