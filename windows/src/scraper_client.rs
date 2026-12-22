use crate::analytics::QueueAnalyticsEngine;
use crate::models::QueueSnapshot;
use crate::parser::{
    build_records, extract_embedded_discharge_iframe_url, parse_board_page, RawBoardRow,
    FALLBACK_BOARD_URL, OFFICIAL_PORTAL_URL,
};
use crate::storage::LocalDataStore;
use chrono::Utc;
use futures::stream::{FuturesUnordered, StreamExt};
use reqwest::header::{HeaderMap, HeaderValue, REFERER, USER_AGENT};
use std::collections::HashSet;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{RwLock, Semaphore};
use url::Url;

const MAX_CONCURRENT_PAGES: usize = 4;
const MAX_PAGES_HARD_CAP: usize = 50;

pub struct DischargeRepository {
    client: reqwest::Client,
    portal_url: String,
    resolved_board_url: RwLock<Option<String>>,
    store: LocalDataStore,
    analytics: QueueAnalyticsEngine,
}

impl DischargeRepository {
    pub fn new(store: LocalDataStore) -> Self {
        Self::with_portal_url(store, OFFICIAL_PORTAL_URL.to_string())
    }

    pub fn with_portal_url(store: LocalDataStore, portal_url: String) -> Self {
        let mut headers = HeaderMap::new();
        headers.insert(
            USER_AGENT,
            HeaderValue::from_static(concat!(
                "CookCountyReleaseMonitor/",
                env!("CARGO_PKG_VERSION"),
                " (+https://github.com/oyesanyf/CookJailRelease)"
            )),
        );
        let client = reqwest::Client::builder()
            .default_headers(headers)
            .connect_timeout(Duration::from_secs(12))
            .timeout(Duration::from_secs(20))
            .pool_max_idle_per_host(MAX_CONCURRENT_PAGES)
            .build()
            .expect("reqwest HTTP client");

        Self {
            client,
            portal_url,
            resolved_board_url: RwLock::new(None),
            store,
            analytics: QueueAnalyticsEngine::default(),
        }
    }

    pub fn get_last_cached_snapshot(&self) -> Option<QueueSnapshot> {
        self.store.load_last_snapshot()
    }

    pub async fn fetch_full_queue_snapshot(&self) -> Result<QueueSnapshot, String> {
        let started = Instant::now();
        let (board_url, first_html) = self.fetch_page_one_with_discovery().await?;

        let first_parsed = parse_board_page(&first_html, 1);
        if !first_parsed.has_table && first_parsed.rows.is_empty() {
            return Err("Cook County discharge board HTML did not contain a table".to_string());
        }

        let mut official_clock = first_parsed.official_timestamp.clone();
        let mut all_rows: Vec<RawBoardRow> = first_parsed.rows;
        let mut fetched_pages: HashSet<usize> = HashSet::from([1]);
        let mut highest_known_page = first_parsed.max_visible_page.min(MAX_PAGES_HARD_CAP);

        let sem = Arc::new(Semaphore::new(MAX_CONCURRENT_PAGES));

        // Sliding-pager concurrent fetch loop (up to MAX_PAGES_HARD_CAP)
        loop {
            let pending: Vec<usize> = (2..=highest_known_page)
                .filter(|p| !fetched_pages.contains(p))
                .collect();
            if pending.is_empty() {
                break;
            }

            let mut futs = FuturesUnordered::new();
            for page_num in pending {
                fetched_pages.insert(page_num);
                let client = self.client.clone();
                let base_url = board_url.clone();
                let referer = self.portal_url.clone();
                let sem_clone = Arc::clone(&sem);

                futs.push(async move {
                    let _permit = sem_clone.acquire_owned().await.ok();
                    let html = fetch_xhr_page(&client, &base_url, &referer, page_num).await;
                    (page_num, html)
                });
            }

            let mut page_results: Vec<(usize, String)> = Vec::new();
            while let Some((page_num, res)) = futs.next().await {
                if let Ok(html) = res {
                    page_results.push((page_num, html));
                }
            }
            page_results.sort_by_key(|(p, _)| *p);

            let mut discovered_higher = highest_known_page;
            for (page_num, html) in page_results {
                let parsed = parse_board_page(&html, page_num);
                if official_clock.is_none() && parsed.official_timestamp.is_some() {
                    official_clock = parsed.official_timestamp;
                }
                if parsed.max_visible_page > discovered_higher {
                    discovered_higher = parsed.max_visible_page.min(MAX_PAGES_HARD_CAP);
                }
                all_rows.extend(parsed.rows);
            }

            if discovered_higher <= highest_known_page {
                break;
            }
            highest_known_page = discovered_higher;
        }

        let now_ms = Utc::now().timestamp_millis();
        let records = build_records(all_rows, now_ms);

        let existing_obs = self.store.load_observations();
        let existing_history = self.store.load_queue_history();
        let analytics = self.analytics.record_and_compute(
            &records,
            &existing_obs,
            now_ms,
            &existing_history,
        );

        let snapshot = QueueSnapshot {
            records,
            statistics: analytics.statistics,
            official_board_timestamp: official_clock,
            fetched_at_ms: now_ms,
            total_pages_fetched: fetched_pages.len(),
            sync_duration_ms: started.elapsed().as_millis() as i64,
            is_from_offline_cache: false,
            transitions: analytics.transitions,
        };

        self.store.save_observations(&analytics.updated_observations);
        self.store.save_queue_history(&analytics.updated_queue_history);
        self.store.save_last_snapshot(&snapshot);

        Ok(snapshot)
    }

    async fn fetch_page_one_with_discovery(&self) -> Result<(String, String), String> {
        // Fast path: reuse cached validated board iframe URL if available
        if let Some(cached_url) = self.resolved_board_url.read().await.clone() {
            if let Ok(html) = self.fetch_html(&cached_url, Some(&self.portal_url)).await {
                if parse_board_page(&html, 1).has_table {
                    return Ok((cached_url, html));
                }
            }
            // Cached URL failed or stopped returning a table -> rediscover from portal
            *self.resolved_board_url.write().await = None;
        }

        // Portal-first fetch (https://iic.ccsheriff.org/DetaineeDischarge)
        let portal_html = self.fetch_html(&self.portal_url, None).await;
        if let Ok(html) = portal_html {
            let direct = parse_board_page(&html, 1);
            if direct.has_table && !direct.rows.is_empty() {
                *self.resolved_board_url.write().await = Some(self.portal_url.clone());
                return Ok((self.portal_url.clone(), html));
            }
            if let Some(iframe_url) =
                extract_embedded_discharge_iframe_url(&html, &self.portal_url)
            {
                let board_html = self
                    .fetch_html(&iframe_url, Some(&self.portal_url))
                    .await?;
                *self.resolved_board_url.write().await = Some(iframe_url.clone());
                return Ok((iframe_url, board_html));
            }
        }

        // Last-resort fallback only for real CCSO portal URL
        if self.portal_url == OFFICIAL_PORTAL_URL {
            let board_html = self
                .fetch_html(FALLBACK_BOARD_URL, Some(&self.portal_url))
                .await?;
            *self.resolved_board_url.write().await = Some(FALLBACK_BOARD_URL.to_string());
            return Ok((FALLBACK_BOARD_URL.to_string(), board_html));
        }

        Err("Could not discover discharge table from portal URL".to_string())
    }

    async fn fetch_html(&self, url: &str, referer: Option<&str>) -> Result<String, String> {
        let mut req = self.client.get(url);
        if let Some(ref_url) = referer {
            if let Ok(hv) = HeaderValue::from_str(ref_url) {
                req = req.header(REFERER, hv);
            }
        }
        let resp = req.send().await.map_err(|e| e.to_string())?;
        if !resp.status().is_success() {
            return Err(format!("HTTP {} from {}", resp.status().as_u16(), url));
        }
        resp.text().await.map_err(|e| e.to_string())
    }
}

async fn fetch_xhr_page(
    client: &reqwest::Client,
    board_base_url: &str,
    referer: &str,
    page: usize,
) -> Result<String, String> {
    let mut url = Url::parse(board_base_url).map_err(|e| e.to_string())?;
    url.query_pairs_mut().append_pair("page", &page.to_string());

    let mut req = client
        .get(url.as_str())
        .header("X-Requested-With", "XMLHttpRequest");
    if let Ok(hv) = HeaderValue::from_str(referer) {
        req = req.header(REFERER, hv);
    }

    let resp = req.send().await.map_err(|e| e.to_string())?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {} on page {page}", resp.status().as_u16()));
    }
    resp.text().await.map_err(|e| e.to_string())
}
