use crate::models::{DetaineeRecord, DischargeCategory, WaitWindow};
use chrono::{NaiveDate, TimeZone, Utc};
use chrono_tz::America::Chicago;
use scraper::{Html, Selector};
use std::collections::HashSet;
use url::Url;

pub const OFFICIAL_PORTAL_URL: &str = "https://iic.ccsheriff.org/DetaineeDischarge";
pub const FALLBACK_BOARD_URL: &str = "https://detaineedischargeex.ccsheriff.org/";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RawBoardRow {
    pub booking_number: String,
    pub progress_percent: i32,
    pub discharge_status: String,
    pub raw_discharged_flag: String,
    pub board_page: usize,
    pub board_row_on_page: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedBoardPage {
    pub rows: Vec<RawBoardRow>,
    pub max_visible_page: usize,
    pub official_timestamp: Option<String>,
    pub has_table: bool,
}

struct ColumnLayout {
    booking_col: usize,
    progress_col: Option<usize>,
    status_col: usize,
    discharged_col: usize,
}

fn resolve_columns(headers: &[String]) -> Option<ColumnLayout> {
    if headers.len() >= 4 {
        let booking_idx = headers
            .iter()
            .position(|h| h.contains("booking"))
            .unwrap_or(0);
        let progress_idx = headers
            .iter()
            .position(|h| h.contains("progress"))
            .unwrap_or(1);
        let status_idx = headers
            .iter()
            .position(|h| h.contains("status"))
            .unwrap_or(2);
        let discharged_idx = headers
            .iter()
            .rposition(|h| h.contains("discharged") && !h.contains("status"))
            .unwrap_or(3);
        return Some(ColumnLayout {
            booking_col: booking_idx,
            progress_col: Some(progress_idx),
            status_col: status_idx,
            discharged_col: discharged_idx,
        });
    }
    if headers.len() == 3 {
        return Some(ColumnLayout {
            booking_col: 0,
            progress_col: None,
            status_col: 1,
            discharged_col: 2,
        });
    }
    None
}

fn extract_progress_percent(
    cell: &scraper::ElementRef<'_>,
    progress_sel: &Selector,
) -> Option<i32> {
    if let Some(bar) = cell.select(progress_sel).next() {
        // CCSO hardcodes aria-valuenow="75" in its Razor template while setting real progress
        // via inline style="width: 0%" or style="width: 100%". Never fall back to aria-valuenow.
        if let Some(pct) = bar.value().attr("style").and_then(extract_width_percent) {
            return Some(pct.clamp(0, 100));
        }
    }
    let text = collect_clean_text(cell);
    if let Some(pct_pos) = text.find('%') {
        let digits: String = text[..pct_pos]
            .chars()
            .rev()
            .take_while(|c| c.is_ascii_digit() || c.is_whitespace())
            .collect::<String>()
            .chars()
            .rev()
            .collect();
        if let Ok(v) = digits.trim().parse::<i32>() {
            return Some(v.clamp(0, 100));
        }
    }
    None
}

fn infer_progress_from_text(status: &str, discharged_flag: &str) -> i32 {
    if discharged_flag.trim().eq_ignore_ascii_case("YES") {
        return 100;
    }
    let lower = status.to_ascii_lowercase();
    if lower.starts_with("no go") || lower.contains("no-go") {
        0
    } else if lower.contains("being discharged") {
        100
    } else if lower.contains("final") || lower.contains("property") {
        80
    } else if lower.contains("processing") || lower.contains("clearing") {
        50
    } else {
        0
    }
}

pub fn parse_board_page(html: &str, page_number: usize) -> ParsedBoardPage {
    let doc = Html::parse_document(html);
    let table_sel = Selector::parse("table").unwrap();
    let th_sel = Selector::parse("table thead th").unwrap();
    let tr_sel = Selector::parse("table tbody tr").unwrap();
    let td_sel = Selector::parse("td").unwrap();
    let progress_sel = Selector::parse(".progress-bar").unwrap();
    let pager_sel = Selector::parse("button[data-page], a[data-page]").unwrap();
    let clock_sel = Selector::parse(".card-header, h4, h5, h6, .text-muted, .card-subtitle, small, p, span").unwrap();

    let has_table = doc.select(&table_sel).next().is_some();
    let headers: Vec<String> = doc
        .select(&th_sel)
        .map(|th| collect_clean_text(&th).to_ascii_lowercase())
        .collect();
    let header_layout = resolve_columns(&headers);

    let mut rows = Vec::new();
    let mut row_idx = 0usize;

    for tr in doc.select(&tr_sel) {
        let cells: Vec<_> = tr.select(&td_sel).collect();
        if cells.len() < 3 {
            continue;
        }

        // Standard live Cook County MvcGrid is 4 columns resolved by header:
        // [0] Booking Number, [1] Progress (inline style="width: X%"), [2] Discharge Status, [3] Discharged (YES/NO).
        // If <thead> is absent, inspect whether cell 0 or cell 1 hosts .progress-bar.
        let layout = match &header_layout {
            Some(l) => ColumnLayout {
                booking_col: l.booking_col,
                progress_col: l.progress_col,
                status_col: l.status_col,
                discharged_col: l.discharged_col,
            },
            None if cells.len() >= 4 => {
                if cells[0].select(&progress_sel).next().is_some()
                    && cells[1].select(&progress_sel).next().is_none()
                {
                    ColumnLayout {
                        booking_col: 1,
                        progress_col: Some(0),
                        status_col: 2,
                        discharged_col: 3,
                    }
                } else {
                    ColumnLayout {
                        booking_col: 0,
                        progress_col: Some(1),
                        status_col: 2,
                        discharged_col: 3,
                    }
                }
            }
            None => ColumnLayout {
                booking_col: 0,
                progress_col: None,
                status_col: 1,
                discharged_col: 2,
            },
        };

        let booking_raw = cells
            .get(layout.booking_col)
            .map(collect_clean_text)
            .unwrap_or_default();
        if booking_raw.eq_ignore_ascii_case("no data found") {
            continue;
        }
        let booking = booking_raw
            .chars()
            .filter(|c| c.is_ascii_alphanumeric())
            .collect::<String>();
        if booking.len() < 5 || !booking.chars().any(|c| c.is_ascii_digit()) {
            continue;
        }

        let status_raw = cells
            .get(layout.status_col)
            .map(collect_clean_text)
            .unwrap_or_default();
        let discharged_raw = cells
            .get(layout.discharged_col)
            .map(collect_clean_text)
            .unwrap_or_default();

        let progress_pct = layout
            .progress_col
            .and_then(|idx| cells.get(idx))
            .and_then(|c| extract_progress_percent(c, &progress_sel))
            .unwrap_or_else(|| infer_progress_from_text(&status_raw, &discharged_raw));

        row_idx += 1;
        rows.push(RawBoardRow {
            booking_number: booking,
            progress_percent: progress_pct.clamp(0, 100),
            discharge_status: if status_raw.is_empty() {
                "Status Unspecified".to_string()
            } else {
                status_raw
            },
            raw_discharged_flag: if discharged_raw.is_empty() {
                "NO".to_string()
            } else {
                discharged_raw.to_uppercase()
            },
            board_page: page_number,
            board_row_on_page: row_idx,
        });
    }

    let mut max_visible_page = page_number.max(1);
    for elem in doc.select(&pager_sel) {
        if let Some(dp) = elem.value().attr("data-page") {
            if let Ok(p) = dp.trim().parse::<usize>() {
                if p > max_visible_page {
                    max_visible_page = p;
                }
            }
        }
    }

    let official_timestamp = extract_official_timestamp(&doc, &clock_sel);

    ParsedBoardPage {
        rows,
        max_visible_page,
        official_timestamp,
        has_table,
    }
}

pub fn extract_embedded_discharge_iframe_url(portal_html: &str, portal_url: &str) -> Option<String> {
    let doc = Html::parse_document(portal_html);
    let base = Url::parse(portal_url).ok()?;

    let preferred_sel = Selector::parse("#detainee-discharge-iframe iframe[src], iframe[src]").unwrap();
    for iframe in doc.select(&preferred_sel) {
        if let Some(raw_src) = iframe.value().attr("src") {
            let trimmed = raw_src.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Ok(resolved) = base.join(trimmed) {
                let candidate = resolved.to_string();
                if is_allowed_iframe_target(&candidate, portal_url) {
                    return Some(candidate);
                }
            }
        }
    }
    None
}

/// Fail-closed host allowlist: when portal is ccsheriff.org, embedded board iframe MUST be
/// https://*.ccsheriff.org. Localhost HTTP is permitted only when portal itself is loopback (tests).
pub fn is_allowed_iframe_target(candidate_url: &str, portal_url: &str) -> bool {
    let Ok(cand) = Url::parse(candidate_url) else {
        return false;
    };
    let Ok(portal) = Url::parse(portal_url) else {
        return false;
    };
    let cand_host = cand.host_str().unwrap_or("").to_ascii_lowercase();
    let portal_host = portal.host_str().unwrap_or("").to_ascii_lowercase();

    if portal_host == "127.0.0.1" || portal_host == "localhost" {
        return (cand.scheme() == "http" || cand.scheme() == "https")
            && (cand_host == "127.0.0.1" || cand_host == "localhost");
    }

    cand.scheme() == "https"
        && (cand_host == "ccsheriff.org" || cand_host.ends_with(".ccsheriff.org"))
}

pub fn build_records(raw_rows: Vec<RawBoardRow>, now_ms: i64) -> Vec<DetaineeRecord> {
    let mut seen = HashSet::with_capacity(raw_rows.len());
    let mut deduped = Vec::with_capacity(raw_rows.len());
    for row in raw_rows {
        if seen.insert(row.booking_number.clone()) {
            deduped.push(row);
        }
    }

    let today_chicago = Utc
        .timestamp_millis_opt(now_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .with_timezone(&Chicago)
        .date_naive();

    let mut records: Vec<DetaineeRecord> = deduped
        .into_iter()
        .map(|row| {
            let category = classify_category(
                &row.discharge_status,
                &row.raw_discharged_flag,
                row.progress_percent,
            );
            let wait = estimate_wait_window(category, row.progress_percent, &row.discharge_status);
            let (intake_iso, age_days) = parse_intake_cohort(&row.booking_number, today_chicago);

            DetaineeRecord {
                booking_number: row.booking_number,
                progress_percent: match category {
                    DischargeCategory::Discharged => 100,
                    _ => row.progress_percent,
                },
                discharge_status: row.discharge_status,
                raw_discharged_flag: row.raw_discharged_flag,
                category,
                board_page: row.board_page,
                board_row_on_page: row.board_row_on_page,
                priority_rank: None,
                estimated_minutes_remaining: wait,
                intake_date_iso: intake_iso,
                intake_age_days: age_days,
            }
        })
        .collect();

    // Assign priority_rank across actively releasing detainees (Imminent first, then higher progress, then board order)
    let mut active_indices: Vec<usize> = records
        .iter()
        .enumerate()
        .filter(|(_, r)| r.category.is_actively_releasing())
        .map(|(i, _)| i)
        .collect();

    active_indices.sort_by(|&a, &b| {
        let ra = &records[a];
        let rb = &records[b];
        ra.category
            .sort_weight()
            .cmp(&rb.category.sort_weight())
            .then_with(|| rb.progress_percent.cmp(&ra.progress_percent))
            .then_with(|| ra.board_page.cmp(&rb.board_page))
            .then_with(|| ra.board_row_on_page.cmp(&rb.board_row_on_page))
    });

    for (rank_zero, idx) in active_indices.into_iter().enumerate() {
        records[idx].priority_rank = Some(rank_zero + 1);
    }

    records
}

fn classify_category(status: &str, discharged_flag: &str, progress: i32) -> DischargeCategory {
    let lower = status.trim().to_ascii_lowercase();
    let flag = discharged_flag.trim().to_ascii_uppercase();

    // 1. Holds / NO GO must always be separated so volunteers are never misled
    if lower.starts_with("no go")
        || lower.contains("no-go")
        || lower.contains("no go")
        || lower.contains("other case")
        || lower.contains("warrant")
        || lower.contains("hold")
        || lower.contains("cancel")
        || lower.contains("not eligible")
        || lower.contains("detainer")
    {
        return DischargeCategory::NoGoHold;
    }

    // 2. Explicitly discharged / completed
    let status_completed = lower == "discharged"
        || lower == "released"
        || lower == "complete"
        || lower == "completed"
        || (lower.contains("discharged")
            && !lower.contains("being")
            && !lower.contains("review")
            && !lower.contains("pending"));
    if flag == "YES" || flag == "TRUE" || status_completed {
        return DischargeCategory::Discharged;
    }

    // 3. Imminent exit (live site displays "Being Discharged" + width: 100%, NO)
    if lower.contains("being discharged")
        || lower.contains("final")
        || lower.contains("property")
        || lower.contains("clothing")
        || lower.contains("exit")
        || lower.contains("ready for release")
        || progress >= 75
    {
        return DischargeCategory::Imminent;
    }

    DischargeCategory::ActiveProcessing
}

fn estimate_wait_window(category: DischargeCategory, progress: i32, status: &str) -> WaitWindow {
    let lower = status.to_ascii_lowercase();
    match category {
        DischargeCategory::Discharged | DischargeCategory::NoGoHold => WaitWindow {
            min_minutes: 0,
            max_minutes: 0,
        },
        DischargeCategory::Imminent => {
            if lower.contains("being discharged") || progress >= 95 {
                WaitWindow {
                    min_minutes: 5,
                    max_minutes: 30,
                }
            } else {
                WaitWindow {
                    min_minutes: 15,
                    max_minutes: 60,
                }
            }
        }
        DischargeCategory::ActiveProcessing => {
            if (50..=74).contains(&progress) {
                WaitWindow {
                    min_minutes: 45,
                    max_minutes: 120,
                }
            } else if (25..=49).contains(&progress)
                || lower.contains("processing")
                || lower.contains("clearing")
            {
                WaitWindow {
                    min_minutes: 60,
                    max_minutes: 180,
                }
            } else if lower.contains("reviewing") {
                WaitWindow {
                    min_minutes: 120,
                    max_minutes: 300,
                }
            } else {
                WaitWindow {
                    min_minutes: 90,
                    max_minutes: 300,
                }
            }
        }
    }
}

pub fn parse_intake_cohort(booking_number: &str, today_chicago: NaiveDate) -> (Option<String>, Option<i32>) {
    if booking_number.len() < 8 || !booking_number[..8].chars().all(|c| c.is_ascii_digit()) {
        return (None, None);
    }
    let year: i32 = match booking_number[0..4].parse() {
        Ok(y) if (2015..=2035).contains(&y) => y,
        _ => return (None, None),
    };
    let month: u32 = match booking_number[4..6].parse() {
        Ok(m) => m,
        _ => return (None, None),
    };
    let day: u32 = match booking_number[6..8].parse() {
        Ok(d) => d,
        _ => return (None, None),
    };
    let Some(date) = NaiveDate::from_ymd_opt(year, month, day) else {
        return (None, None);
    };
    let diff = (today_chicago - date).num_days();
    if !(0..=3650).contains(&diff) {
        return (None, None);
    }
    (Some(date.format("%Y-%m-%d").to_string()), Some(diff as i32))
}

fn extract_width_percent(style: &str) -> Option<i32> {
    let lower = style.to_ascii_lowercase();
    let idx = lower.find("width")?;
    let after = &lower[idx + 5..];
    let colon = after.find(':')?;
    let val_part = after[colon + 1..].trim_start();
    let pct_pos = val_part.find('%')?;
    let num_str = val_part[..pct_pos].trim();
    num_str.parse::<f64>().ok().map(|v| v.round() as i32)
}

fn collect_clean_text(elem: &scraper::ElementRef<'_>) -> String {
    elem.text()
        .collect::<Vec<_>>()
        .join(" ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

fn extract_official_timestamp(doc: &Html, sel: &Selector) -> Option<String> {
    const DAYS: [&str; 7] = [
        "Monday,",
        "Tuesday,",
        "Wednesday,",
        "Thursday,",
        "Friday,",
        "Saturday,",
        "Sunday,",
    ];
    for elem in doc.select(sel) {
        let txt = collect_clean_text(&elem);
        if txt.len() >= 15
            && txt.len() <= 80
            && DAYS.iter().any(|d| txt.contains(d))
            && (txt.contains(" AM") || txt.contains(" PM"))
        {
            return Some(txt);
        }
    }
    None
}
