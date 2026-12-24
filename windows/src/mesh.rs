use crate::models::{
    BreakWindowStatus, DetaineeRecord, DischargeCategory, QueueLengthStats, QueueSnapshot,
    QueueStatistics, StageCount, VolunteerBreakAdvisory, WaitWindow,
};
use chrono::Utc;
use flate2::read::DeflateDecoder;
use flate2::write::DeflateEncoder;
use flate2::Compression;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Write};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

// Clean-room public-domain Bitchat v2 BLE mesh wire constants (Android <-> iOS <-> Windows interop)
pub const BITCHAT_SERVICE_UUID_U128: u128 = 0xF47B5E2D_4A9E_4C5A_9B3F_8E1D2C3A4B5C;
pub const BITCHAT_CHARACTERISTIC_UUID_U128: u128 = 0xA1B2C3D4_E5F6_4A5B_8C9D_0E1F2A3B4C5D;

pub const PROTOCOL_VERSION: u8 = 0x02;
pub const DEFAULT_TTL: u8 = 4;
pub const MAX_TTL: u8 = 7;
pub const SENDER_ID_LEN: usize = 8;
pub const SIGNATURE_LEN: usize = 64;
pub const MAX_PAYLOAD_BYTES: usize = 4096;
pub const MAX_USER_MESSAGE_CHARS: usize = 240;
pub const DEFAULT_MAX_FRAME_BYTES: usize = 180;

pub const TYPE_ANNOUNCE: u8 = 0x01;
pub const TYPE_MESSAGE: u8 = 0x02;
pub const TYPE_LEAVE: u8 = 0x03;
pub const TYPE_FRAGMENT: u8 = 0x20;

pub const FLAG_HAS_RECIPIENT: u8 = 0x01;
pub const FLAG_HAS_SIGNATURE: u8 = 0x02;
pub const FLAG_IS_COMPRESSED: u8 = 0x04;

const FIXED_HEADER_LEN: usize = 12;
const MAX_MESSAGES_IN_RAM: usize = 80;
const PEER_STALE_MS: i64 = 90_000;
const RELAY_MIN_SPACING_MS: i64 = 180_000;

pub const SNAPSHOT_WIRE_PREFIX: &str = "[CCRM-SNAP-v1]";

pub fn generate_ephemeral_sender_id() -> [u8; SENDER_ID_LEN] {
    let mut bytes = [0u8; SENDER_ID_LEN];
    rand::thread_rng().fill_bytes(&mut bytes);
    bytes
}

pub fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut s, "{b:02x}");
    }
    s
}

pub fn default_ephemeral_handle(sender_id: &[u8; SENDER_ID_LEN]) -> String {
    let hex = to_hex(sender_id);
    format!("Div5-{}", hex[..4].to_ascii_uppercase())
}

pub fn sanitize_user_message(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|c| {
            let cp = c as u32;
            if cp <= 0x1F || cp == 0x7F {
                ' '
            } else {
                c
            }
        })
        .collect();
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    collapsed.chars().take(MAX_USER_MESSAGE_CHARS).collect()
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BitchatPacket {
    pub version: u8,
    pub msg_type: u8,
    pub ttl: u8,
    pub timestamp_ms: i64,
    pub sender_id: [u8; SENDER_ID_LEN],
    pub recipient_id: Option<[u8; SENDER_ID_LEN]>,
    pub payload: Vec<u8>,
    pub signature: Option<[u8; SIGNATURE_LEN]>,
    pub is_compressed: bool,
}

impl BitchatPacket {
    pub fn sender_id_hex(&self) -> String {
        to_hex(&self.sender_id)
    }

    /// Deterministic packet dedup fingerprint excluding the volatile TTL hop byte.
    pub fn dedup_key(&self) -> String {
        let mut hasher = Sha256::new();
        hasher.update([self.version, self.msg_type]);
        hasher.update(self.timestamp_ms.to_be_bytes());
        hasher.update(self.sender_id);
        if let Some(recip) = &self.recipient_id {
            hasher.update(recip);
        }
        hasher.update(&self.payload);
        let digest = hasher.finalize();
        to_hex(&digest[..16])
    }

    pub fn with_decremented_ttl(&self) -> Option<Self> {
        if self.ttl <= 1 {
            return None;
        }
        let mut next = self.clone();
        next.ttl = (self.ttl - 1).clamp(1, MAX_TTL);
        Some(next)
    }
}

pub fn encode_packet(packet: &BitchatPacket, allow_compression: bool) -> Result<Vec<u8>, String> {
    let mut wire_payload = packet.payload.clone();
    let mut compressed = false;
    if allow_compression && packet.msg_type != TYPE_FRAGMENT && wire_payload.len() >= 140 {
        if let Ok(deflated) = deflate_raw(&wire_payload) {
            if deflated.len() < wire_payload.len() {
                wire_payload = deflated;
                compressed = true;
            }
        }
    }
    if wire_payload.len() > MAX_PAYLOAD_BYTES {
        return Err(format!("Payload exceeds {MAX_PAYLOAD_BYTES} bytes"));
    }

    let mut flags: u8 = 0;
    if packet.recipient_id.is_some() {
        flags |= FLAG_HAS_RECIPIENT;
    }
    if packet.signature.is_some() {
        flags |= FLAG_HAS_SIGNATURE;
    }
    if compressed {
        flags |= FLAG_IS_COMPRESSED;
    }

    let total_size = FIXED_HEADER_LEN
        + SENDER_ID_LEN
        + if packet.recipient_id.is_some() { SENDER_ID_LEN } else { 0 }
        + 2
        + wire_payload.len()
        + if packet.signature.is_some() { SIGNATURE_LEN } else { 0 };

    let mut out = Vec::with_capacity(total_size);
    out.push(packet.version);
    out.push(packet.msg_type);
    out.push(packet.ttl.min(MAX_TTL));
    out.extend_from_slice(&packet.timestamp_ms.to_be_bytes());
    out.push(flags);
    out.extend_from_slice(&packet.sender_id);
    if let Some(recip) = &packet.recipient_id {
        out.extend_from_slice(recip);
    }
    out.extend_from_slice(&(wire_payload.len() as u16).to_be_bytes());
    out.extend_from_slice(&wire_payload);
    if let Some(sig) = &packet.signature {
        out.extend_from_slice(sig);
    }
    Ok(out)
}

pub fn decode_packet(bytes: &[u8]) -> Option<BitchatPacket> {
    if bytes.len() < FIXED_HEADER_LEN + SENDER_ID_LEN + 2 {
        return None;
    }
    let version = bytes[0];
    if version != PROTOCOL_VERSION {
        return None;
    }
    let msg_type = bytes[1];
    let ttl = bytes[2].min(MAX_TTL);
    let timestamp_ms = i64::from_be_bytes(bytes[3..11].try_into().ok()?);
    let flags = bytes[11];

    let mut cursor = 12usize;
    let sender_id: [u8; SENDER_ID_LEN] = bytes.get(cursor..cursor + SENDER_ID_LEN)?.try_into().ok()?;
    cursor += SENDER_ID_LEN;

    let recipient_id = if (flags & FLAG_HAS_RECIPIENT) != 0 {
        let r: [u8; SENDER_ID_LEN] = bytes.get(cursor..cursor + SENDER_ID_LEN)?.try_into().ok()?;
        cursor += SENDER_ID_LEN;
        Some(r)
    } else {
        None
    };

    let payload_len = u16::from_be_bytes(bytes.get(cursor..cursor + 2)?.try_into().ok()?) as usize;
    cursor += 2;
    if payload_len > MAX_PAYLOAD_BYTES {
        return None;
    }
    let raw_payload = bytes.get(cursor..cursor + payload_len)?;
    cursor += payload_len;

    let signature = if (flags & FLAG_HAS_SIGNATURE) != 0 {
        let sig: [u8; SIGNATURE_LEN] = bytes.get(cursor..cursor + SIGNATURE_LEN)?.try_into().ok()?;
        Some(sig)
    } else {
        None
    };

    let is_compressed = (flags & FLAG_IS_COMPRESSED) != 0;
    let payload = if is_compressed {
        inflate_raw(raw_payload)?
    } else {
        raw_payload.to_vec()
    };

    Some(BitchatPacket {
        version,
        msg_type,
        ttl,
        timestamp_ms,
        sender_id,
        recipient_id,
        payload,
        signature,
        is_compressed,
    })
}

pub fn split_into_frames(packet: &BitchatPacket, max_frame_bytes: usize) -> Vec<Vec<u8>> {
    let Ok(full) = encode_packet(packet, true) else {
        return Vec::new();
    };
    if full.len() <= max_frame_bytes {
        return vec![full];
    }

    let fragment_overhead = FIXED_HEADER_LEN + SENDER_ID_LEN + 2 + 8;
    let chunk_budget = max_frame_bytes.saturating_sub(fragment_overhead).max(8);
    let total_chunks = (full.len() + chunk_budget - 1) / chunk_budget;
    let transfer_id = ((packet.timestamp_ms ^ (full.len() as i64)) as i32) & 0x7FFF_FFFF;

    let mut frames = Vec::with_capacity(total_chunks);
    for idx in 0..total_chunks {
        let start = idx * chunk_budget;
        let end = (start + chunk_budget).min(full.len());
        let chunk = &full[start..end];

        let mut frag_payload = Vec::with_capacity(8 + chunk.len());
        frag_payload.extend_from_slice(&transfer_id.to_be_bytes());
        frag_payload.extend_from_slice(&(idx as u16).to_be_bytes());
        frag_payload.extend_from_slice(&(total_chunks as u16).to_be_bytes());
        frag_payload.extend_from_slice(chunk);

        let frag_pkt = BitchatPacket {
            version: packet.version,
            msg_type: TYPE_FRAGMENT,
            ttl: packet.ttl,
            timestamp_ms: packet.timestamp_ms,
            sender_id: packet.sender_id,
            recipient_id: None,
            payload: frag_payload,
            signature: None,
            is_compressed: false,
        };
        if let Ok(encoded) = encode_packet(&frag_pkt, false) {
            frames.push(encoded);
        }
    }
    frames
}

// Raw RFC 1951 DEFLATE matching Android Deflater(nowrap=true) & Apple COMPRESSION_ZLIB byte-for-byte
fn deflate_raw(input: &[u8]) -> Result<Vec<u8>, std::io::Error> {
    let mut enc = DeflateEncoder::new(Vec::with_capacity(input.len()), Compression::best());
    enc.write_all(input)?;
    enc.finish()
}

fn inflate_raw(input: &[u8]) -> Option<Vec<u8>> {
    let mut dec = DeflateDecoder::new(input);
    let mut out = Vec::with_capacity(input.len() * 2);
    let mut buf = [0u8; 256];
    let limit = MAX_PAYLOAD_BYTES * 2;
    loop {
        match dec.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if out.len() + n > limit {
                    return None;
                }
                out.extend_from_slice(&buf[..n]);
            }
            Err(_) => return None,
        }
    }
    Some(out)
}

pub struct MeshPacketDeduplicator {
    max_entries: usize,
    order: VecDeque<String>,
    seen: HashSet<String>,
}

impl MeshPacketDeduplicator {
    pub fn new(max_entries: usize) -> Self {
        Self {
            max_entries,
            order: VecDeque::with_capacity(max_entries + 1),
            seen: HashSet::with_capacity(max_entries + 1),
        }
    }

    pub fn mark_if_new(&mut self, key: &str) -> bool {
        if self.seen.contains(key) {
            return false;
        }
        let owned = key.to_string();
        self.seen.insert(owned.clone());
        self.order.push_back(owned);
        while self.order.len() > self.max_entries {
            if let Some(oldest) = self.order.pop_front() {
                self.seen.remove(&oldest);
            }
        }
        true
    }

    pub fn clear(&mut self) {
        self.order.clear();
        self.seen.clear();
    }
}

struct PartialTransfer {
    total: usize,
    created_at_ms: i64,
    chunks: HashMap<usize, Vec<u8>>,
}

pub struct MeshFragmentReassembler {
    max_concurrent: usize,
    expiry_ms: i64,
    order: VecDeque<String>,
    transfers: HashMap<String, PartialTransfer>,
}

impl MeshFragmentReassembler {
    pub fn new(max_concurrent: usize, expiry_ms: i64) -> Self {
        Self {
            max_concurrent,
            expiry_ms,
            order: VecDeque::with_capacity(max_concurrent + 1),
            transfers: HashMap::with_capacity(max_concurrent + 1),
        }
    }

    pub fn ingest(&mut self, packet: BitchatPacket, now_ms: i64) -> Option<BitchatPacket> {
        if packet.msg_type != TYPE_FRAGMENT {
            return Some(packet);
        }
        if packet.payload.len() < 8 {
            return None;
        }
        self.prune_expired(now_ms);

        let transfer_id = i32::from_be_bytes(packet.payload[0..4].try_into().ok()?);
        let index = u16::from_be_bytes(packet.payload[4..6].try_into().ok()?) as usize;
        let total = u16::from_be_bytes(packet.payload[6..8].try_into().ok()?) as usize;
        if total == 0 || total > 64 || index >= total {
            return None;
        }

        let key = format!("{}:{transfer_id}", packet.sender_id_hex());
        if !self.transfers.contains_key(&key) {
            while self.transfers.len() >= self.max_concurrent {
                if let Some(old_key) = self.order.pop_front() {
                    self.transfers.remove(&old_key);
                } else {
                    break;
                }
            }
            self.order.push_back(key.clone());
            self.transfers.insert(
                key.clone(),
                PartialTransfer {
                    total,
                    created_at_ms: now_ms,
                    chunks: HashMap::with_capacity(total),
                },
            );
        }

        let tr = self.transfers.get_mut(&key)?;
        if tr.total != total {
            return None;
        }
        tr.chunks.insert(index, packet.payload[8..].to_vec());
        if tr.chunks.len() < total {
            return None;
        }

        let done = self.transfers.remove(&key)?;
        let mut combined = Vec::new();
        for i in 0..done.total {
            let part = done.chunks.get(&i)?;
            combined.extend_from_slice(part);
        }
        decode_packet(&combined)
    }

    pub fn clear(&mut self) {
        self.order.clear();
        self.transfers.clear();
    }

    fn prune_expired(&mut self, now_ms: i64) {
        let expiry = self.expiry_ms;
        self.transfers
            .retain(|_, tr| now_ms.saturating_sub(tr.created_at_ms) <= expiry);
        self.order.retain(|k| self.transfers.contains_key(k));
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum MeshTransportState {
    Off,
    BluetoothDisabled,
    Unsupported,
    Active,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshPeer {
    pub peer_id_hex: String,
    pub handle: String,
    pub rssi: i32,
    pub last_seen_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshShiftMessage {
    pub id: String,
    pub sender_id_hex: String,
    pub sender_handle: String,
    pub text: String,
    pub timestamp_ms: i64,
    pub hop_count: i32,
    pub is_from_self: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshQueueSummary {
    pub official_board_timestamp: Option<String>,
    pub fetched_at_ms: i64,
    pub total_pages_fetched: usize,
    pub total_board_count: usize,
    pub imminent_count: usize,
    pub active_processing_count: usize,
    pub no_go_hold_count: usize,
    pub discharged_on_board_count: usize,
    pub mean_estimated_wait_min: i32,
    pub median_estimated_wait_min: i32,
    pub iqr_low_min: i32,
    pub iqr_high_min: i32,
    pub releases_last_hour: usize,
    pub break_status: BreakWindowStatus,
    pub break_min_minutes: i32,
    pub break_max_minutes: i32,
    pub break_headline: String,
    pub imminent_bookings: Vec<String>,
    pub relayed_by_handle: String,
    pub hop_count: i32,
}

#[derive(Serialize, Deserialize)]
struct WireSnapshotDto {
    t: Option<String>,
    f: i64,
    p: usize,
    tot: usize,
    imm: usize,
    rev: usize,
    nogo: usize,
    dis: usize,
    mw: i32,
    mdw: i32,
    iqr: [i32; 2],
    rlh: usize,
    brk: BreakWindowStatus,
    bmin: i32,
    bmax: i32,
    bhead: String,
    ib: Vec<String>,
}

impl MeshQueueSummary {
    pub fn from_public_snapshot(snapshot: &QueueSnapshot) -> Self {
        let st = &snapshot.statistics;
        let ba = &st.break_advisory;
        let imminent_ids: Vec<String> = snapshot
            .records
            .iter()
            .filter(|r| r.category == DischargeCategory::Imminent)
            .map(|r| r.booking_number.clone())
            .take(8)
            .collect();

        Self {
            official_board_timestamp: snapshot.official_board_timestamp.clone(),
            fetched_at_ms: snapshot.fetched_at_ms,
            total_pages_fetched: snapshot.total_pages_fetched,
            total_board_count: st.total_board_count,
            imminent_count: st.imminent_count,
            active_processing_count: st.active_processing_count,
            no_go_hold_count: st.no_go_hold_count,
            discharged_on_board_count: st.discharged_on_board_count,
            mean_estimated_wait_min: st.mean_estimated_wait_min as i32,
            median_estimated_wait_min: st.median_estimated_wait_min as i32,
            iqr_low_min: st.iqr_low_min,
            iqr_high_min: st.iqr_high_min,
            releases_last_hour: st.releases_last_hour,
            break_status: ba.status,
            break_min_minutes: ba.recommended_break_min_minutes,
            break_max_minutes: ba.recommended_break_max_minutes,
            break_headline: ba.headline.chars().take(72).collect(),
            imminent_bookings: imminent_ids,
            relayed_by_handle: String::new(),
            hop_count: 0,
        }
    }

    pub fn to_wire_message(&self) -> String {
        let dto = WireSnapshotDto {
            t: self.official_board_timestamp.clone(),
            f: self.fetched_at_ms,
            p: self.total_pages_fetched.max(1),
            tot: self.total_board_count,
            imm: self.imminent_count,
            rev: self.active_processing_count,
            nogo: self.no_go_hold_count,
            dis: self.discharged_on_board_count,
            mw: self.mean_estimated_wait_min.max(0),
            mdw: self.median_estimated_wait_min.max(0),
            iqr: [self.iqr_low_min.max(0), self.iqr_high_min.max(0)],
            rlh: self.releases_last_hour,
            brk: self.break_status,
            bmin: self.break_min_minutes.max(0),
            bmax: self.break_max_minutes.max(0),
            bhead: self.break_headline.chars().take(72).collect(),
            ib: self.imminent_bookings.iter().take(8).cloned().collect(),
        };
        let json = serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_string());
        format!("{SNAPSHOT_WIRE_PREFIX}{json}")
    }

    pub fn decode_wire_message(
        wire_text: &str,
        sender_handle: &str,
        hop_count: i32,
    ) -> Option<Self> {
        let json_part = wire_text.strip_prefix(SNAPSHOT_WIRE_PREFIX)?.trim();
        let dto: WireSnapshotDto = serde_json::from_str(json_part).ok()?;
        let ib: Vec<String> = dto
            .ib
            .into_iter()
            .take(8)
            .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
            .collect();
        Some(Self {
            official_board_timestamp: dto.t.filter(|s| !s.trim().is_empty()),
            fetched_at_ms: dto.f,
            total_pages_fetched: dto.p.max(1),
            total_board_count: dto.tot,
            imminent_count: dto.imm,
            active_processing_count: dto.rev,
            no_go_hold_count: dto.nogo,
            discharged_on_board_count: dto.dis,
            mean_estimated_wait_min: dto.mw.max(0),
            median_estimated_wait_min: dto.mdw.max(0),
            iqr_low_min: dto.iqr[0].max(0),
            iqr_high_min: dto.iqr[1].max(0),
            releases_last_hour: dto.rlh,
            break_status: dto.brk,
            break_min_minutes: dto.bmin.max(0),
            break_max_minutes: dto.bmax.max(0),
            break_headline: dto.bhead,
            imminent_bookings: ib,
            relayed_by_handle: sender_handle.to_string(),
            hop_count,
        })
    }

    pub fn to_relayed_queue_snapshot(&self) -> QueueSnapshot {
        let active_total = self.imminent_count + self.active_processing_count;
        let records: Vec<DetaineeRecord> = self
            .imminent_bookings
            .iter()
            .enumerate()
            .map(|(idx, booking)| DetaineeRecord {
                booking_number: booking.clone(),
                progress_percent: 100,
                discharge_status: "Being Discharged (via Local Mesh)".to_string(),
                raw_discharged_flag: "NO".to_string(),
                category: DischargeCategory::Imminent,
                board_page: 1,
                board_row_on_page: idx + 1,
                priority_rank: Some(idx + 1),
                estimated_minutes_remaining: WaitWindow {
                    min_minutes: 5,
                    max_minutes: 30,
                },
                intake_date_iso: None,
                intake_age_days: None,
            })
            .collect();

        let is_pause = matches!(
            self.break_status,
            BreakWindowStatus::ExtendedBreakQueueClear | BreakWindowStatus::PauseRecommendedBreak
        );
        let sender = if self.relayed_by_handle.trim().is_empty() {
            "nearby volunteer"
        } else {
            self.relayed_by_handle.as_str()
        };
        let hop_s = if self.hop_count == 1 { "" } else { "s" };

        let non_discharged = active_total + self.no_go_hold_count;
        let hold_rate = if non_discharged == 0 {
            0
        } else {
            ((self.no_go_hold_count as f64 / non_discharged as f64) * 100.0) as i32
        };

        let mut active_stages = Vec::new();
        if self.imminent_count > 0 {
            active_stages.push(StageCount {
                stage: "Being Discharged".to_string(),
                count: self.imminent_count,
            });
        }
        if self.active_processing_count > 0 {
            active_stages.push(StageCount {
                stage: "Reviewing for Discharge".to_string(),
                count: self.active_processing_count,
            });
        }
        let mut all_stages = active_stages.clone();
        if self.no_go_hold_count > 0 {
            all_stages.push(StageCount {
                stage: "NO GO / Hold".to_string(),
                count: self.no_go_hold_count,
            });
        }
        if self.discharged_on_board_count > 0 {
            all_stages.push(StageCount {
                stage: "Discharged".to_string(),
                count: self.discharged_on_board_count,
            });
        }

        QueueSnapshot {
            records,
            statistics: QueueStatistics {
                total_board_count: self.total_board_count,
                imminent_count: self.imminent_count,
                active_processing_count: self.active_processing_count,
                total_actively_releasing_count: active_total,
                no_go_hold_count: self.no_go_hold_count,
                discharged_on_board_count: self.discharged_on_board_count,
                queue_length_stats: QueueLengthStats {
                    sample_count: 1,
                    current_length: active_total,
                    mean_length: active_total as f64,
                    median_length: active_total as f64,
                    min_length: active_total,
                    max_length: active_total,
                    std_dev_length: 0.0,
                    delta_from_previous: None,
                    trend_per_hour: None,
                    recent_samples: Vec::new(),
                },
                mean_estimated_wait_min: self.mean_estimated_wait_min as f64,
                median_estimated_wait_min: self.median_estimated_wait_min as f64,
                iqr_low_min: self.iqr_low_min,
                iqr_high_min: self.iqr_high_min,
                std_dev_estimated_wait_min: 0.0,
                observed_completed_count: 0,
                observed_mean_duration_min: None,
                observed_median_duration_min: None,
                observed_min_duration_min: None,
                observed_max_duration_min: None,
                observed_ci95_half_width_min: None,
                observed_imminent_to_exit_count: 0,
                observed_imminent_to_exit_mean_min: None,
                releases_last_hour: self.releases_last_hour,
                releases_last_3_hours: self.releases_last_hour,
                estimated_clearance_hours: if active_total == 0 {
                    Some(0.0)
                } else if self.releases_last_hour > 0 {
                    Some(active_total as f64 / self.releases_last_hour as f64)
                } else {
                    None
                },
                no_go_hold_rate_percent: hold_rate,
                same_day_count: 0,
                same_day_percent: 0,
                recent_1_to_7_days_count: 0,
                long_term_over_7_days_count: 0,
                unknown_intake_date_count: active_total,
                active_stage_breakdown: active_stages,
                all_stage_breakdown: all_stages,
                break_advisory: VolunteerBreakAdvisory {
                    status: self.break_status,
                    is_pause_detected: is_pause,
                    is_verified_by_shift_history: false,
                    recommended_break_min_minutes: self.break_min_minutes,
                    recommended_break_max_minutes: self.break_max_minutes,
                    monitoring_span_minutes: 0,
                    minutes_since_last_discharge: None,
                    minutes_since_last_board_activity: None,
                    nearest_expected_exit_minutes: if self.imminent_count > 0 {
                        Some(5)
                    } else if active_total == 0 {
                        None
                    } else {
                        Some(self.mean_estimated_wait_min)
                    },
                    highest_active_progress_percent: if self.imminent_count > 0 { 100 } else { 0 },
                    longest_active_wait_observed_minutes: 0,
                    headline: if self.break_headline.trim().is_empty() {
                        "Relayed via Local Bluetooth Mesh".to_string()
                    } else {
                        self.break_headline.clone()
                    },
                    guidance: format!(
                        "Relayed over local Bluetooth mesh from {sender} ({} hop{hop_s}). Reconnect to Wi-Fi/internet when available for full row details.",
                        self.hop_count
                    ),
                    evidence_summary: format!(
                        "{} imminent • {} reviewing • {} NO GO • Via Local Mesh",
                        self.imminent_count, self.active_processing_count, self.no_go_hold_count
                    ),
                },
            },
            official_board_timestamp: self.official_board_timestamp.clone(),
            fetched_at_ms: self.fetched_at_ms,
            total_pages_fetched: self.total_pages_fetched,
            sync_duration_ms: 1,
            is_from_offline_cache: true,
            transitions: Vec::new(),
        }
    }
}

pub fn beacon_wire_text(code: &str) -> Option<&'static str> {
    match code {
        "COVERING_DOOR" => Some("[Div5] Covering Division 5 exit door right now."),
        "NEED_BREAK_COVER" => {
            Some("[Div5] Stepping away for a short break — can someone cover Div 5?")
        }
        "HAVE_SUPPLIES" => {
            Some("[Div5] Supplies ready outside Division 5 (warm gear / CTA cards / water).")
        }
        "IMMINENT_OUTSIDE" => {
            Some("[Div5] Active exits coming out now — volunteers standing by at the door.")
        }
        _ => None,
    }
}

/// Automated Division 5 break announcements matching Android & iOS v1.2.1+ byte-for-byte.
pub mod break_announcement {
    pub fn started(duration_min: i32, return_time_label: Option<&str>) -> String {
        let safe = duration_min.clamp(5, 60);
        let clean = return_time_label.unwrap_or("").trim();
        if !clean.is_empty() {
            format!("[Div5] Taking a {safe}-min break (back ~{clean}). Guarded exit alerts ON — can someone cover Div 5?")
        } else {
            format!("[Div5] Taking a {safe}-min break. Guarded exit alerts ON — can someone cover Div 5?")
        }
    }

    pub fn returned() -> String {
        "[Div5] Back at Division 5 from break.".to_string()
    }

    pub fn completed(duration_min: i32) -> String {
        let safe = duration_min.clamp(5, 60);
        format!("[Div5] {safe}-min break finished — heading back to Division 5.")
    }

    pub fn interrupted(imminent_count: usize) -> String {
        let count = imminent_count.max(1);
        let suffix = if count == 1 { "" } else { "s" };
        format!("[Div5] Break cut short — {count} imminent release{suffix} posted! Heading back to Division 5.")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshUiSnapshot {
    pub transport_state: MeshTransportState,
    pub local_handle: String,
    pub local_peer_id_hex: String,
    pub peripheral_role_active: bool,
    pub central_links: usize,
    pub peripheral_subscribers: usize,
    pub peers: Vec<MeshPeer>,
    pub messages: Vec<MeshShiftMessage>,
    pub latest_relayed_summary: Option<MeshQueueSummary>,
    pub muted_peer_ids: Vec<String>,
    pub status_note: Option<String>,
    #[serde(default)]
    pub bridge_version: Option<String>,
}

#[derive(Debug, Clone)]
pub struct OutboundMeshPacket {
    pub packet: BitchatPacket,
    /// Optional BLE address that originated a relayed packet so we never bounce it back onto ingress.
    pub exclude_addr: Option<u64>,
}

struct MeshInner {
    transport_state: MeshTransportState,
    peripheral_role_active: bool,
    central_links: usize,
    peripheral_subscribers: usize,
    ads_seen: usize,
    rx_frames: usize,
    last_diag: Option<String>,
    status_note: Option<String>,
    deduplicator: MeshPacketDeduplicator,
    reassembler: MeshFragmentReassembler,
    peers: HashMap<String, MeshPeer>,
    messages: VecDeque<MeshShiftMessage>,
    muted_peers: HashSet<String>,
    latest_relayed_summary: Option<MeshQueueSummary>,
    last_snapshot_broadcast_ms: i64,
    outbound_tx: Option<tokio::sync::mpsc::Sender<OutboundMeshPacket>>,
    stop_tx: Option<tokio::sync::watch::Sender<bool>>,
    worker_done: Option<Arc<(Mutex<bool>, Condvar)>>,
}

pub struct MeshController {
    local_sender_id: [u8; SENDER_ID_LEN],
    local_peer_id_hex: String,
    local_handle: String,
    inner: Mutex<MeshInner>,
}

impl MeshController {
    pub fn new() -> Arc<Self> {
        let sender_id = generate_ephemeral_sender_id();
        let peer_hex = to_hex(&sender_id);
        let handle = default_ephemeral_handle(&sender_id);
        Arc::new(Self {
            local_sender_id: sender_id,
            local_peer_id_hex: peer_hex,
            local_handle: handle,
            inner: Mutex::new(MeshInner {
                transport_state: MeshTransportState::Off,
                peripheral_role_active: false,
                central_links: 0,
                peripheral_subscribers: 0,
                ads_seen: 0,
                rx_frames: 0,
                last_diag: None,
                status_note: None,
                deduplicator: MeshPacketDeduplicator::new(512),
                reassembler: MeshFragmentReassembler::new(32, 30_000),
                peers: HashMap::new(),
                messages: VecDeque::with_capacity(MAX_MESSAGES_IN_RAM),
                muted_peers: HashSet::new(),
                latest_relayed_summary: None,
                last_snapshot_broadcast_ms: 0,
                outbound_tx: None,
                stop_tx: None,
                worker_done: None,
            }),
        })
    }

    pub fn local_handle(&self) -> &str {
        &self.local_handle
    }

    pub fn local_peer_id_hex(&self) -> &str {
        &self.local_peer_id_hex
    }

    pub fn is_active(&self) -> bool {
        self.inner
            .lock()
            .map(|g| g.transport_state == MeshTransportState::Active)
            .unwrap_or(false)
    }

    pub fn ui_snapshot(&self) -> MeshUiSnapshot {
        let guard = self.inner.lock().unwrap();
        let mut peers: Vec<MeshPeer> = guard.peers.values().cloned().collect();
        peers.sort_by(|a, b| b.last_seen_ms.cmp(&a.last_seen_ms));
        let mut muted: Vec<String> = guard.muted_peers.iter().cloned().collect();
        muted.sort();

        MeshUiSnapshot {
            transport_state: guard.transport_state,
            local_handle: self.local_handle.clone(),
            local_peer_id_hex: self.local_peer_id_hex.clone(),
            peripheral_role_active: guard.peripheral_role_active,
            central_links: guard.central_links,
            peripheral_subscribers: guard.peripheral_subscribers,
            peers,
            messages: guard.messages.iter().cloned().collect(),
            latest_relayed_summary: guard.latest_relayed_summary.clone(),
            muted_peer_ids: muted,
            status_note: guard.status_note.clone(),
            bridge_version: Some(env!("CARGO_PKG_VERSION").to_string()),
        }
    }

    pub fn start_mesh(self: &Arc<Self>) {
        // Ensure any prior WinRT worker thread finishes releasing GattServiceProvider first
        let prev_done = {
            let guard = self.inner.lock().unwrap();
            if guard.transport_state == MeshTransportState::Active {
                return;
            }
            guard.worker_done.clone()
        };
        if let Some(done) = prev_done {
            let (lock, cvar) = &*done;
            if let Ok(g) = lock.lock() {
                let _ = cvar.wait_timeout_while(g, Duration::from_millis(1500), |finished| !*finished);
            }
        }

        let (out_tx, out_rx) = tokio::sync::mpsc::channel::<OutboundMeshPacket>(64);
        let (stop_tx, stop_rx) = tokio::sync::watch::channel(false);
        let done_signal = Arc::new((Mutex::new(false), Condvar::new()));

        {
            let mut guard = self.inner.lock().unwrap();
            guard.outbound_tx = Some(out_tx);
            guard.stop_tx = Some(stop_tx);
            guard.worker_done = Some(Arc::clone(&done_signal));
            guard.ads_seen = 0;
            guard.rx_frames = 0;
            guard.last_diag = None;
            guard.status_note = Some("Initializing Windows Bluetooth Low Energy...".to_string());
        }

        crate::ble_windows::spawn_ble_transport(Arc::clone(self), out_rx, stop_rx, done_signal);
    }

    pub fn stop_mesh(&self) {
        let done_wait = {
            let mut guard = self.inner.lock().unwrap();
            if let Some(stop_tx) = guard.stop_tx.take() {
                let _ = stop_tx.send(true);
            }
            guard.outbound_tx = None;
            guard.transport_state = MeshTransportState::Off;
            guard.peripheral_role_active = false;
            guard.central_links = 0;
            guard.peripheral_subscribers = 0;
            guard.ads_seen = 0;
            guard.rx_frames = 0;
            guard.last_diag = None;
            guard.peers.clear();
            guard.reassembler.clear();
            guard.status_note = None;
            guard.worker_done.take()
        };
        if let Some(done) = done_wait {
            let (lock, cvar) = &*done;
            if let Ok(g) = lock.lock() {
                let _ = cvar.wait_timeout_while(g, Duration::from_millis(1500), |finished| !*finished);
            }
        }
    }

    pub fn set_peripheral_active(&self, active: bool, diag: Option<String>) {
        let mut guard = self.inner.lock().unwrap();
        guard.peripheral_role_active = active;
        if let Some(d) = diag {
            guard.last_diag = Some(d);
        }
        if guard.transport_state == MeshTransportState::Active {
            self.rebuild_status_note_locked(&mut guard);
        }
    }

    pub fn set_transport_status(
        &self,
        state: MeshTransportState,
        peripheral_active: bool,
        note: Option<String>,
    ) {
        let mut guard = self.inner.lock().unwrap();
        guard.transport_state = state;
        guard.peripheral_role_active = peripheral_active;
        guard.status_note = note;
        if state != MeshTransportState::Active {
            guard.central_links = 0;
            guard.peripheral_subscribers = 0;
            guard.outbound_tx = None;
            guard.stop_tx = None;
        }
    }

    pub fn update_link_counts(&self, central_links: usize, peripheral_subscribers: usize) {
        let mut guard = self.inner.lock().unwrap();
        if guard.transport_state != MeshTransportState::Active {
            return;
        }
        if guard.central_links == central_links
            && guard.peripheral_subscribers == peripheral_subscribers
        {
            return;
        }
        guard.central_links = central_links;
        guard.peripheral_subscribers = peripheral_subscribers;
        self.rebuild_status_note_locked(&mut guard);
    }

    pub fn record_ble_diagnostic(&self, increment_ad: bool, diag: Option<String>) {
        let mut guard = self.inner.lock().unwrap();
        if guard.transport_state != MeshTransportState::Active {
            return;
        }
        if increment_ad {
            guard.ads_seen = guard.ads_seen.saturating_add(1);
        }
        if let Some(d) = diag {
            guard.last_diag = Some(d);
        }
        self.rebuild_status_note_locked(&mut guard);
    }

    fn rebuild_status_note_locked(&self, guard: &mut MeshInner) {
        let mode = if guard.peripheral_role_active {
            "2-Way BLE"
        } else {
            "Central BLE"
        };
        let rx_suffix = if guard.rx_frames > 0 {
            format!(" • rx={}", guard.rx_frames)
        } else {
            String::new()
        };
        let diag_suffix = guard
            .last_diag
            .as_deref()
            .filter(|s| !s.is_empty())
            .map(|s| format!(" • {s}"))
            .unwrap_or_default();
        guard.status_note = Some(format!(
            "Active as {} • {} ({} out / {} sub • {} ads{}{})",
            self.local_handle,
            mode,
            guard.central_links,
            guard.peripheral_subscribers,
            guard.ads_seen,
            rx_suffix,
            diag_suffix
        ));
    }

    pub fn build_announce_packet(&self) -> BitchatPacket {
        let packet = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_ANNOUNCE,
            ttl: 2,
            timestamp_ms: Utc::now().timestamp_millis(),
            sender_id: self.local_sender_id,
            recipient_id: None,
            payload: self.local_handle.as_bytes().to_vec(),
            signature: None,
            is_compressed: false,
        };
        if let Ok(mut guard) = self.inner.lock() {
            guard.deduplicator.mark_if_new(&packet.dedup_key());
        }
        packet
    }

    pub fn enqueue_announce(&self) {
        let pkt = self.build_announce_packet();
        let tx_opt = self.inner.lock().ok().and_then(|g| g.outbound_tx.clone());
        if let Some(tx) = tx_opt {
            let _ = tx.try_send(OutboundMeshPacket {
                packet: pkt,
                exclude_addr: None,
            });
        }
    }

    pub fn prune_stale_peers(&self) {
        let now_ms = Utc::now().timestamp_millis();
        if let Ok(mut guard) = self.inner.lock() {
            guard
                .peers
                .retain(|_, p| now_ms.saturating_sub(p.last_seen_ms) <= PEER_STALE_MS);
        }
    }

    pub fn send_shift_message(&self, raw_text: &str) -> bool {
        let clean = sanitize_user_message(raw_text);
        if clean.is_empty() {
            return false;
        }
        let now_ms = Utc::now().timestamp_millis();
        let packet = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_MESSAGE,
            ttl: DEFAULT_TTL,
            timestamp_ms: now_ms,
            sender_id: self.local_sender_id,
            recipient_id: None,
            payload: clean.as_bytes().to_vec(),
            signature: None,
            is_compressed: false,
        };
        let dedup = packet.dedup_key();

        let tx_opt = {
            let mut guard = self.inner.lock().unwrap();
            if guard.transport_state != MeshTransportState::Active {
                return false;
            }
            guard.deduplicator.mark_if_new(&dedup);
            push_msg(
                &mut guard.messages,
                MeshShiftMessage {
                    id: dedup,
                    sender_id_hex: self.local_peer_id_hex.clone(),
                    sender_handle: self.local_handle.clone(),
                    text: clean,
                    timestamp_ms: now_ms,
                    hop_count: 0,
                    is_from_self: true,
                },
            );
            guard.outbound_tx.clone()
        };

        if let Some(tx) = tx_opt {
            let _ = tx.try_send(OutboundMeshPacket {
                packet,
                exclude_addr: None,
            });
        }
        true
    }

    pub fn broadcast_public_board_snapshot(&self, snapshot: &QueueSnapshot, force: bool) -> bool {
        if snapshot.is_from_offline_cache {
            return false;
        }
        let now_ms = Utc::now().timestamp_millis();
        let summary = MeshQueueSummary::from_public_snapshot(snapshot);
        let wire = summary.to_wire_message();
        let packet = BitchatPacket {
            version: PROTOCOL_VERSION,
            msg_type: TYPE_MESSAGE,
            ttl: DEFAULT_TTL,
            timestamp_ms: now_ms,
            sender_id: self.local_sender_id,
            recipient_id: None,
            payload: wire.into_bytes(),
            signature: None,
            is_compressed: false,
        };
        let dedup = packet.dedup_key();

        let tx_opt = {
            let mut guard = self.inner.lock().unwrap();
            if guard.transport_state != MeshTransportState::Active {
                return false;
            }
            if !force && now_ms.saturating_sub(guard.last_snapshot_broadcast_ms) < RELAY_MIN_SPACING_MS
            {
                return false;
            }
            guard.last_snapshot_broadcast_ms = now_ms;
            guard.deduplicator.mark_if_new(&dedup);
            guard.outbound_tx.clone()
        };

        if let Some(tx) = tx_opt {
            let _ = tx.try_send(OutboundMeshPacket {
                packet,
                exclude_addr: None,
            });
        }
        true
    }

    pub fn toggle_mute_peer(&self, peer_id_hex: &str) {
        let clean = peer_id_hex.trim().to_ascii_lowercase();
        if clean.is_empty() {
            return;
        }
        let mut guard = self.inner.lock().unwrap();
        if !guard.muted_peers.remove(&clean) {
            guard.muted_peers.insert(clean.clone());
            guard.messages.retain(|m| m.sender_id_hex != clean);
        }
    }

    pub fn clear_local_history(&self) {
        let mut guard = self.inner.lock().unwrap();
        guard.deduplicator.clear();
        guard.messages.clear();
    }

    #[cfg(test)]
    pub fn attach_test_outbound_channel(&self, tx: tokio::sync::mpsc::Sender<OutboundMeshPacket>) {
        let mut guard = self.inner.lock().unwrap();
        guard.outbound_tx = Some(tx);
    }

    pub fn handle_incoming_frame(&self, bytes: &[u8], rssi: i32) -> Option<String> {
        self.handle_incoming_frame_from(bytes, rssi, None)
    }

    pub fn handle_incoming_frame_from(
        &self,
        bytes: &[u8],
        rssi: i32,
        source_addr: Option<u64>,
    ) -> Option<String> {
        let raw_packet = decode_packet(bytes)?;
        let now_ms = Utc::now().timestamp_millis();

        let mut observed_sender: Option<String> = None;
        let relay_out: Option<(tokio::sync::mpsc::Sender<OutboundMeshPacket>, OutboundMeshPacket)> = {
            let mut guard = self.inner.lock().unwrap();
            let packet = guard.reassembler.ingest(raw_packet, now_ms)?;
            let sender_hex = packet.sender_id_hex();
            if sender_hex == self.local_peer_id_hex {
                return None;
            }
            observed_sender = Some(sender_hex.clone());
            let dedup = packet.dedup_key();
            if !guard.deduplicator.mark_if_new(&dedup) {
                return observed_sender;
            }
            if guard.muted_peers.contains(&sender_hex) {
                return observed_sender;
            }
            guard.rx_frames = guard.rx_frames.saturating_add(1);

            match packet.msg_type {
                TYPE_ANNOUNCE => {
                    let raw_handle = String::from_utf8_lossy(&packet.payload);
                    let clean = sanitize_user_message(&raw_handle);
                    let handle: String = if clean.is_empty() {
                        default_ephemeral_handle(&packet.sender_id)
                    } else {
                        clean.chars().take(24).collect()
                    };
                    guard.peers.insert(
                        sender_hex.clone(),
                        MeshPeer {
                            peer_id_hex: sender_hex,
                            handle,
                            rssi,
                            last_seen_ms: now_ms,
                        },
                    );
                }
                TYPE_LEAVE => {
                    guard.peers.remove(&sender_hex);
                }
                TYPE_MESSAGE => {
                    let text = String::from_utf8_lossy(&packet.payload).trim().to_string();
                    if !text.is_empty() {
                        let sender_handle = guard
                            .peers
                            .get(&sender_hex)
                            .map(|p| p.handle.clone())
                            .unwrap_or_else(|| default_ephemeral_handle(&packet.sender_id));
                        // Ensure peer is visible in Nearby Volunteers even if a chat message precedes ANNOUNCE
                        guard.peers.insert(
                            sender_hex.clone(),
                            MeshPeer {
                                peer_id_hex: sender_hex.clone(),
                                handle: sender_handle.clone(),
                                rssi,
                                last_seen_ms: now_ms,
                            },
                        );
                        let hops = (DEFAULT_TTL as i32 - packet.ttl as i32).max(1);

                        if let Some(summary) =
                            MeshQueueSummary::decode_wire_message(&text, &sender_handle, hops)
                        {
                            let is_newer = guard
                                .latest_relayed_summary
                                .as_ref()
                                .map_or(true, |cur| summary.fetched_at_ms >= cur.fetched_at_ms);
                            if is_newer {
                                guard.latest_relayed_summary = Some(summary);
                            }
                        } else {
                            let sanitized = sanitize_user_message(&text);
                            if !sanitized.is_empty() {
                                push_msg(
                                    &mut guard.messages,
                                    MeshShiftMessage {
                                        id: dedup,
                                        sender_id_hex: sender_hex,
                                        sender_handle,
                                        text: sanitized,
                                        timestamp_ms: packet.timestamp_ms,
                                        hop_count: hops,
                                        is_from_self: false,
                                    },
                                );
                            }
                        }
                    }
                }
                _ => {}
            }

            if guard.transport_state == MeshTransportState::Active {
                self.rebuild_status_note_locked(&mut guard);
            }

            // Controlled multi-hop flood relay (never bounce back onto the ingress BLE link)
            if let (Some(relayed), Some(tx)) =
                (packet.with_decremented_ttl(), guard.outbound_tx.clone())
            {
                Some((
                    tx,
                    OutboundMeshPacket {
                        packet: relayed,
                        exclude_addr: source_addr,
                    },
                ))
            } else {
                None
            }
        };

        if let Some((tx, relayed)) = relay_out {
            let _ = tx.try_send(relayed);
        }
        observed_sender
    }
}

/// Extracts the 8-byte Bitchat peerID from a BLE AD Type 0x21 (128-bit Service Data) payload.
/// Over the air, BLE 128-bit UUIDs are transmitted in little-endian byte order, followed by
/// the 8-byte ephemeral sender ID (matching permissionlesstech/bitchat-android ScanResponse).
pub fn extract_service_data_peer_id(section_bytes: &[u8]) -> Option<String> {
    if section_bytes.len() < 16 + SENDER_ID_LEN {
        return None;
    }
    let expected_uuid_le = BITCHAT_SERVICE_UUID_U128.to_le_bytes();
    if section_bytes[..16] != expected_uuid_le {
        return None;
    }
    Some(to_hex(&section_bytes[16..16 + SENDER_ID_LEN]))
}

/// Per-address exponential backoff preventing Windows BLE Unreachable reconnect storms
/// (mirrors permissionlesstech/bitchat-android MeshConnectionTracker: 5s -> 10s -> 20s -> 30s).
#[derive(Default)]
pub struct BleConnectBackoff {
    entries: HashMap<u64, (u8, Instant)>,
}

impl BleConnectBackoff {
    pub fn delay_for_attempts(attempts: u8) -> Duration {
        if attempts == 0 {
            return Duration::ZERO;
        }
        let shift = (attempts - 1).min(3) as u32;
        let secs = (5u64 << shift).min(30);
        Duration::from_secs(secs)
    }

    pub fn is_allowed(&mut self, addr: u64, now: Instant) -> bool {
        if let Some(&(attempts, last_fail)) = self.entries.get(&addr) {
            let elapsed = now.saturating_duration_since(last_fail);
            if elapsed >= Duration::from_secs(90) {
                self.entries.remove(&addr);
                return true;
            }
            return elapsed >= Self::delay_for_attempts(attempts);
        }
        true
    }

    pub fn record_failure(&mut self, addr: u64, now: Instant) {
        let next = match self.entries.get(&addr) {
            Some(&(attempts, last_fail))
                if now.saturating_duration_since(last_fail) < Duration::from_secs(90) =>
            {
                attempts.saturating_add(1).min(8)
            }
            _ => 1,
        };
        self.entries.insert(addr, (next, now));
    }

    pub fn clear_addr(&mut self, addr: u64) {
        self.entries.remove(&addr);
    }
}

fn push_msg(buf: &mut VecDeque<MeshShiftMessage>, msg: MeshShiftMessage) {
    buf.push_back(msg);
    while buf.len() > MAX_MESSAGES_IN_RAM {
        buf.pop_front();
    }
}
