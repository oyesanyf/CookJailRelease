"use strict";

// Cook County Release Monitor — Windows Desktop UI (v1.3.2)
// Security invariant: zero innerHTML / unsafe HTML sinks; 100% safe DOM node construction.

const uiState = {
  data: null,
  activeTab: "queue",
  searchQuery: "",
  filterCategory: "ALL",
  sortOrder: "RELEASE_PRIORITY",
  // Remember open state of Queue groups across background refreshes
  openQueueGroups: new Set(["IMMINENT", "WATCHED"]),
  lastQueueListKey: "",
  lastMeshChatKey: "",
  breakMetricsExpanded: false,
  toastTimer: null,
};

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = String(text);
  return node;
}

function clear(node) {
  while (node.firstChild) node.removeChild(node.firstChild);
}

function showToast(msg) {
  const banner = document.getElementById("toast-banner");
  banner.textContent = msg;
  banner.classList.remove("hidden");
  if (uiState.toastTimer) clearTimeout(uiState.toastTimer);
  uiState.toastTimer = setTimeout(() => banner.classList.add("hidden"), 3500);
}

async function apiGet(path) {
  const res = await fetch(path, { cache: "no-store" });
  if (!res.ok) throw new Error("HTTP " + res.status);
  return res.json();
}

async function apiPost(path, payload) {
  const res = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: payload ? JSON.stringify(payload) : "{}",
  });
  if (!res.ok) throw new Error("HTTP " + res.status);
  return res.json();
}

async function apiDelete(path) {
  const res = await fetch(path, { method: "DELETE" });
  if (!res.ok) throw new Error("HTTP " + res.status);
  return res.json();
}

function applyTheme(pref) {
  const root = document.documentElement;
  const lbl = document.getElementById("btn-theme-label");
  const select = document.getElementById("pref-theme");
  if (pref === "NIGHT_SHIFT") {
    root.setAttribute("data-theme", "dark");
    lbl.textContent = "Theme: Night";
  } else if (pref === "DAYLIGHT") {
    root.setAttribute("data-theme", "light");
    lbl.textContent = "Theme: Day";
  } else {
    root.removeAttribute("data-theme");
    lbl.textContent = "Theme: System";
  }
  if (select && select.value !== pref) select.value = pref;
}

function categoryMeta(cat) {
  switch (cat) {
    case "IMMINENT":
      return { label: "IMMINENT", pill: "pill-imm", color: "var(--imm-fg)", bg: "var(--imm-bg)" };
    case "ACTIVE_PROCESSING":
      return { label: "REVIEWING", pill: "pill-act", color: "var(--act-fg)", bg: "var(--act-bg)" };
    case "NO_GO_HOLD":
      return { label: "NO GO / HOLD", pill: "pill-nogo", color: "var(--nogo-fg)", bg: "var(--nogo-bg)" };
    case "DISCHARGED":
      return { label: "DISCHARGED", pill: "pill-dis", color: "var(--dis-fg)", bg: "var(--dis-bg)" };
    default:
      return { label: cat, pill: "pill-muted", color: "var(--fg-muted)", bg: "var(--bg-card-alt)" };
  }
}

function formatClock(epochMs) {
  try {
    return new Intl.DateTimeFormat("en-US", {
      timeZone: "America/Chicago",
      month: "short",
      day: "numeric",
      hour: "numeric",
      minute: "2-digit",
      timeZoneName: "short",
    }).format(new Date(epochMs));
  } catch (_) {
    return new Date(epochMs).toLocaleTimeString();
  }
}

function formatShortTime(epochMs) {
  try {
    return new Intl.DateTimeFormat("en-US", {
      timeZone: "America/Chicago",
      hour: "numeric",
      minute: "2-digit",
    }).format(new Date(epochMs));
  } catch (_) {
    return new Date(epochMs).toLocaleTimeString();
  }
}

function formatCountdown(sec) {
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return m + ":" + String(s).padStart(2, "0");
}

function normalizedQuery() {
  return uiState.searchQuery.trim().replace(/^#/, "").replace(/[-\s]/g, "");
}

function computeFilteredRecords(snapshot, watchlistSet) {
  const base = snapshot?.records || [];
  const rawQ = uiState.searchQuery.trim().toLowerCase();
  const normQ = normalizedQuery();
  const isNumeric = normQ.length > 0 && /^\d+$/.test(normQ);

  let afterQ = base;
  if (rawQ.length > 0) {
    if (isNumeric) {
      afterQ = base.filter((r) => r.bookingNumber.includes(normQ));
    } else {
      afterQ = base.filter(
        (r) =>
          r.bookingNumber.toLowerCase().includes(rawQ) ||
          r.dischargeStatus.toLowerCase().includes(rawQ)
      );
    }
  }

  let afterFilter = afterQ;
  if (!isNumeric && uiState.filterCategory !== "ALL") {
    if (uiState.filterCategory === "WATCHED") {
      afterFilter = afterQ.filter((r) => watchlistSet.has(r.bookingNumber));
    } else {
      afterFilter = afterQ.filter((r) => r.category === uiState.filterCategory);
    }
  }

  const weight = { IMMINENT: 0, ACTIVE_PROCESSING: 1, NO_GO_HOLD: 2, DISCHARGED: 3 };
  return afterFilter.slice().sort((a, b) => {
    if (uiState.sortOrder === "BOARD_ORDER") {
      return a.boardPage - b.boardPage || a.boardRowOnPage - b.boardRowOnPage;
    }
    if (uiState.sortOrder === "BOOKING_NUMBER_DESC") {
      return b.bookingNumber.localeCompare(a.bookingNumber);
    }
    return (
      (weight[a.category] ?? 9) - (weight[b.category] ?? 9) ||
      (a.priorityRank ?? 99999) - (b.priorityRank ?? 99999) ||
      b.progressPercent - a.progressPercent ||
      a.boardPage - b.boardPage ||
      a.boardRowOnPage - b.boardRowOnPage
    );
  });
}

function buildBreakCard(snapshot, data, showDetailedMetrics) {
  const adv = snapshot.statistics.breakAdvisory;
  const brk = data.activeBreak;
  const isInterrupted = brk?.interruptedByImminent === true;
  const isOnBreak = brk && !isInterrupted && brk.remainingSec > 0;
  const meshActive = data.mesh?.transportState === "ACTIVE";

  let bannerClass = "break-card";
  let badgeText = "STAY POSTED";
  if (isInterrupted) {
    bannerClass += " banner-nogo";
    badgeText = "RETURN TO DIV 5";
  } else if (isOnBreak) {
    bannerClass += " banner-dis";
    badgeText = "ON BREAK";
  } else if (adv.status === "EXTENDED_BREAK_QUEUE_CLEAR") {
    bannerClass += " banner-dis";
    badgeText = "QUEUE CLEAR";
  } else if (adv.status === "PAUSE_RECOMMENDED_BREAK") {
    bannerClass += " banner-dis";
    badgeText = "DISCHARGE PAUSE";
  } else if (adv.status === "SHORT_ROTATION_ONLY") {
    bannerClass += " banner";
    badgeText = "SHORT ROTATION";
  } else {
    bannerClass += " banner";
  }

  const card = el("div", bannerClass);
  const head = el("div", "banner-head");
  head.appendChild(
    el("div", "summary-title", showDetailedMetrics ? "Volunteer Break & Activity" : "Volunteer Break Window")
  );
  head.appendChild(el("span", "pill pill-muted", badgeText));
  card.appendChild(head);

  if (isInterrupted) {
    card.appendChild(el("div", "row-title", "Imminent release posted — wrap up your break and return to Division 5."));
    card.appendChild(el("div", "body-small", adv.guidance));
    if (meshActive) {
      card.appendChild(el("div", "muted-meta", "Posted early-return alert to Nearby Bluetooth Chat."));
    }
    const endBtn = el("button", "btn btn-primary", "Dismiss / I'm Back at Division 5");
    endBtn.type = "button";
    endBtn.addEventListener("click", handleEndBreak);
    card.appendChild(endBtn);
  } else if (isOnBreak) {
    card.appendChild(
      el("div", "banner-title", "Break Timer: " + formatCountdown(brk.remainingSec) + " remaining (back ~" + brk.returnTimeLabel + ")")
    );
    card.appendChild(
      el(
        "div",
        "body-small",
        meshActive
          ? "Shift Mode (3-min sync), Imminent Release alerts, and Nearby Bluetooth Chat break updates are active."
          : "Shift Mode (3-min auto-refresh) and Imminent Release alerts are active while you step away."
      )
    );
    const endBtn = el("button", "btn btn-ghost", "End Break / I'm Back");
    endBtn.type = "button";
    endBtn.addEventListener("click", handleEndBreak);
    card.appendChild(endBtn);
  } else {
    card.appendChild(el("div", "row-title", adv.headline));
    card.appendChild(el("div", "body-small", adv.guidance));
    card.appendChild(el("div", "muted-meta", adv.evidenceSummary));

    if (adv.recommendedBreakMaxMinutes >= 10 && (adv.isPauseDetected || showDetailedMetrics)) {
      const first = Math.min(Math.max(adv.recommendedBreakMinMinutes, 10), adv.recommendedBreakMaxMinutes);
      const second = Math.min(adv.recommendedBreakMaxMinutes, 45);
      const opts = second - first >= 5 ? [first, second] : [first];
      const row = el("div", "break-actions");
      opts.forEach((mins, idx) => {
        const btn = el("button", idx === 0 && adv.isPauseDetected ? "btn btn-primary" : "btn btn-ghost", "Start " + mins + "m Break");
        btn.type = "button";
        btn.addEventListener("click", () => handleStartBreak(mins));
        row.appendChild(btn);
      });
      card.appendChild(row);
      if (meshActive) {
        card.appendChild(el("div", "muted-meta", "Starting a break automatically posts your return time in Nearby Bluetooth Chat."));
      }
    }
  }

  if (showDetailedMetrics) {
    const det = el("details", "");
    det.open = uiState.breakMetricsExpanded;
    det.addEventListener("toggle", () => {
      uiState.breakMetricsExpanded = det.open;
    });
    const sum = el("summary", "btn btn-link", det.open ? "Hide Activity Details" : "Show Activity Details");
    det.addEventListener("toggle", () => {
      sum.textContent = det.open ? "Hide Activity Details" : "Show Activity Details";
    });
    det.appendChild(sum);

    const rows = el("div", "stack-sm");
    rows.appendChild(statRow("Shift Monitoring Span", adv.monitoringSpanMinutes > 0 ? adv.monitoringSpanMinutes + " min" : "Initial sync"));
    rows.appendChild(
      statRow(
        "Time Since Last Observed Discharge",
        adv.minutesSinceLastDischarge != null ? adv.minutesSinceLastDischarge + " min ago" : "None observed in session"
      )
    );
    rows.appendChild(
      statRow(
        "Board Quiet (No Status Changes)",
        adv.minutesSinceLastBoardActivity != null ? adv.minutesSinceLastBoardActivity + " min" : "Collecting history"
      )
    );
    rows.appendChild(
      statRow(
        "Earliest Active Exit Estimate",
        adv.nearestExpectedExitMinutes != null
          ? ">= " + adv.nearestExpectedExitMinutes + " min (max " + adv.highestActiveProgressPercent + "% progress)"
          : "Clear (0 active)"
      )
    );
    det.appendChild(rows);
    card.appendChild(det);
  }

  return card;
}

function statRow(label, value) {
  const row = el("div", "stat-row");
  row.appendChild(el("span", "stat-row-label", label));
  row.appendChild(el("span", "stat-row-value", value));
  return row;
}

function buildRecordCard(rec, isWatched) {
  const meta = categoryMeta(rec.category);
  const card = el(
    "div",
    "record-card" +
      (rec.category === "IMMINENT" ? " is-imminent" : "") +
      (isWatched ? " is-watched" : "")
  );

  const head = el("div", "record-head");
  const left = el("div");
  left.appendChild(el("div", "record-booking", "Booking #" + rec.bookingNumber));

  const subParts = ["Board Pg " + rec.boardPage + ", Row " + rec.boardRowOnPage];
  if (rec.priorityRank != null) subParts.push("Priority #" + rec.priorityRank);
  if (rec.intakeAgeDays != null) {
    if (rec.intakeAgeDays === 0) subParts.push("Same-day intake");
    else if (rec.intakeAgeDays === 1) subParts.push("1 day ago");
    else subParts.push(rec.intakeAgeDays + " days ago");
  }
  left.appendChild(el("div", "record-meta", subParts.join(" • ")));
  head.appendChild(left);

  const right = el("div", "topbar-actions");
  right.appendChild(el("span", "pill " + meta.pill, meta.label));
  const watchBtn = el("button", "btn btn-ghost", isWatched ? "★ Watching" : "☆ Watch");
  watchBtn.type = "button";
  watchBtn.addEventListener("click", () => handleToggleWatch(rec.bookingNumber, isWatched));
  right.appendChild(watchBtn);
  head.appendChild(right);
  card.appendChild(head);

  const statusLine = el("div", "stat-row");
  statusLine.appendChild(el("span", "row-title", rec.dischargeStatus));
  statusLine.appendChild(el("span", "stat-row-value", rec.progressPercent + "%"));
  card.appendChild(statusLine);

  const track = el("div", "progress-track");
  const fill = el("div", "progress-fill");
  fill.style.width = Math.max(0, Math.min(100, rec.progressPercent)) + "%";
  fill.style.background = meta.color;
  track.appendChild(fill);
  card.appendChild(track);

  let waitText = "";
  if (rec.category === "DISCHARGED") waitText = "Discharged (YES) — check Division 5 exit area";
  else if (rec.category === "NO_GO_HOLD") waitText = "Blocked by hold — excluded from active release ETA";
  else if (rec.category === "IMMINENT") {
    waitText =
      "Est. Remaining: " +
      rec.estimatedMinutesRemaining.minMinutes +
      "–" +
      rec.estimatedMinutesRemaining.maxMinutes +
      " min (imminent exit)";
  } else {
    waitText =
      "Est. Remaining: " +
      rec.estimatedMinutesRemaining.minMinutes +
      "–" +
      rec.estimatedMinutesRemaining.maxMinutes +
      " min (up to 5 hrs total)";
  }
  card.appendChild(el("div", "record-meta", waitText));
  return card;
}

function buildSparklineSvg(ql) {
  const samples = ql.recentSamples || [];
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("class", "sparkline-svg");
  svg.setAttribute("viewBox", "0 0 600 120");
  svg.setAttribute("role", "img");
  svg.setAttribute("aria-label", "Active queue length trend sparkline");

  const defs = document.createElementNS(ns, "defs");
  const grad = document.createElementNS(ns, "linearGradient");
  grad.setAttribute("id", "ccrmSparkGrad");
  grad.setAttribute("x1", "0");
  grad.setAttribute("y1", "0");
  grad.setAttribute("x2", "0");
  grad.setAttribute("y2", "1");
  const s1 = document.createElementNS(ns, "stop");
  s1.setAttribute("offset", "0%");
  s1.setAttribute("stop-color", "var(--accent)");
  s1.setAttribute("stop-opacity", "0.28");
  const s2 = document.createElementNS(ns, "stop");
  s2.setAttribute("offset", "100%");
  s2.setAttribute("stop-color", "var(--accent)");
  s2.setAttribute("stop-opacity", "0.02");
  grad.appendChild(s1);
  grad.appendChild(s2);
  defs.appendChild(grad);
  svg.appendChild(defs);

  const minY = Math.max(0, ql.minLength - 1);
  const maxY = Math.max(ql.minLength + 2, ql.maxLength + 1);
  const span = Math.max(1, maxY - minY);
  const padX = 10;
  const padY = 12;
  const w = 600 - padX * 2;
  const h = 120 - padY * 2;

  const yFor = (val) => padY + h - ((val - minY) / span) * h;

  const meanLine = document.createElementNS(ns, "line");
  const meanY = yFor(ql.meanLength);
  meanLine.setAttribute("x1", String(padX));
  meanLine.setAttribute("x2", String(600 - padX));
  meanLine.setAttribute("y1", meanY.toFixed(1));
  meanLine.setAttribute("y2", meanY.toFixed(1));
  meanLine.setAttribute("stroke", "var(--amber)");
  meanLine.setAttribute("stroke-dasharray", "6 4");
  meanLine.setAttribute("stroke-width", "1.5");
  svg.appendChild(meanLine);

  const coords = samples.map((s, idx) => {
    const x = padX + (idx / Math.max(1, samples.length - 1)) * w;
    const y = yFor(s.activeQueueLength);
    return [x, y];
  });
  const pts = coords.map(([x, y]) => x.toFixed(1) + "," + y.toFixed(1));

  if (coords.length >= 2) {
    const areaPts = [
      coords[0][0].toFixed(1) + "," + (padY + h).toFixed(1),
      ...pts,
      coords[coords.length - 1][0].toFixed(1) + "," + (padY + h).toFixed(1),
    ];
    const area = document.createElementNS(ns, "polygon");
    area.setAttribute("fill", "url(#ccrmSparkGrad)");
    area.setAttribute("points", areaPts.join(" "));
    svg.appendChild(area);
  }

  const poly = document.createElementNS(ns, "polyline");
  poly.setAttribute("fill", "none");
  poly.setAttribute("stroke", "var(--accent)");
  poly.setAttribute("stroke-width", "2.6");
  poly.setAttribute("stroke-linecap", "round");
  poly.setAttribute("stroke-linejoin", "round");
  poly.setAttribute("points", pts.join(" "));
  svg.appendChild(poly);

  if (coords.length > 0) {
    const last = coords[coords.length - 1];
    const dot = document.createElementNS(ns, "circle");
    dot.setAttribute("cx", last[0].toFixed(1));
    dot.setAttribute("cy", last[1].toFixed(1));
    dot.setAttribute("r", "4");
    dot.setAttribute("fill", "var(--accent)");
    svg.appendChild(dot);
  }

  return svg;
}

function renderQueueTab(data) {
  const snapshot = data.snapshot;
  const watchlistSet = new Set((data.watchlist || []).map((w) => w.bookingNumber));

  const bannerEl = document.getElementById("queue-decision-banner");
  const kpiEl = document.getElementById("queue-kpi-strip");
  const breakSlot = document.getElementById("queue-break-slot");
  const inlineStatsEl = document.getElementById("queue-inline-stats");
  const filtersSummaryEl = document.getElementById("filters-summary-line");
  const listRoot = document.getElementById("queue-list-root");
  const searchMeta = document.getElementById("search-meta");

  clear(bannerEl);
  clear(kpiEl);
  clear(breakSlot);
  clear(inlineStatsEl);

  if (!snapshot) {
    clear(listRoot);
    uiState.lastQueueListKey = "";
    bannerEl.className = "banner";
    bannerEl.appendChild(el("div", "banner-title", data.isLoading ? "Syncing Cook County discharge board..." : "No live data loaded yet"));
    bannerEl.appendChild(el("div", "muted-meta", "Connecting to https://iic.ccsheriff.org/DetaineeDischarge"));
    return;
  }

  const st = snapshot.statistics;
  let bClass = "banner ";
  let headline = "";
  let guidance = "";
  if (st.imminentCount > 0) {
    bClass += "banner-imm";
    headline = st.imminentCount + " Imminent Release" + (st.imminentCount === 1 ? "" : "s") + " Now";
    guidance =
      st.imminentCount +
      " marked Being Discharged / final stage (est. 5–30 min exit). " +
      (st.activeProcessingCount > 0 ? st.activeProcessingCount + " more actively reviewing. " : "") +
      (st.noGoHoldCount > 0 ? st.noGoHoldCount + " NO GO hold(s) excluded." : "");
  } else if (st.totalActivelyReleasingCount > 0) {
    bClass += "banner-act";
    headline = st.totalActivelyReleasingCount + " Actively in Release Queue";
    guidance =
      "Mean est. wait ~" +
      Math.round(st.meanEstimatedWaitMin) +
      " min (median " +
      Math.round(st.medianEstimatedWaitMin) +
      " min). " +
      (st.noGoHoldCount > 0 ? st.noGoHoldCount + " NO GO hold(s) separated below." : "No imminent exits posted yet.");
  } else {
    bClass += "banner-clear";
    headline = "Active Release Queue Clear (0 Pending)";
    guidance =
      st.noGoHoldCount > 0
        ? "No active discharges are pending. Only " + st.noGoHoldCount + " NO GO hold(s) and " + st.dischargedOnBoardCount + " already discharged remain."
        : "No active discharges are pending on the Cook County board right now.";
  }

  bannerEl.className = bClass;
  const bHead = el("div", "banner-head");
  bHead.appendChild(el("div", "banner-title", headline));
  if (data.isViaMesh) {
    bHead.appendChild(el("span", "pill pill-act", "VIA MESH"));
  } else if (snapshot.isFromOfflineCache) {
    bHead.appendChild(el("span", "pill pill-nogo", "CACHED"));
  }
  bannerEl.appendChild(bHead);
  bannerEl.appendChild(el("div", "body-small", guidance));

  const bMeta = el("div", "banner-meta");
  bMeta.appendChild(
    el("span", "", snapshot.officialBoardTimestamp || "Synced " + formatClock(snapshot.fetchedAtMs))
  );
  if (data.nextAutoRefreshInSec != null) {
    bMeta.appendChild(el("span", "", "Next shift sync " + formatCountdown(data.nextAutoRefreshInSec)));
  }
  bannerEl.appendChild(bMeta);

  // KPI strip
  const tiles = [
    { key: "IMMINENT", label: "Imminent", val: st.imminentCount, cls: "pill-imm" },
    { key: "ACTIVE_PROCESSING", label: "Reviewing", val: st.activeProcessingCount, cls: "pill-act" },
    { key: "NO_GO_HOLD", label: "No Go", val: st.noGoHoldCount, cls: "pill-nogo" },
    { key: "DISCHARGED", label: "Released", val: st.dischargedOnBoardCount, cls: "pill-dis" },
  ];
  tiles.forEach((t) => {
    const btn = el("button", "kpi-tile " + t.cls + (uiState.filterCategory === t.key ? " selected" : ""));
    btn.type = "button";
    btn.appendChild(el("span", "kpi-value", t.val));
    btn.appendChild(el("span", "kpi-label", t.label));
    btn.addEventListener("click", () => {
      uiState.filterCategory = uiState.filterCategory === t.key ? "ALL" : t.key;
      renderAll();
    });
    kpiEl.appendChild(btn);
  });

  // Volunteer Break Window card on Queue when pause/clear/active break
  const showBreak =
    st.breakAdvisory.isPauseDetected ||
    (data.activeBreak && (data.activeBreak.remainingSec > 0 || data.activeBreak.interruptedByImminent));
  if (showBreak) {
    breakSlot.appendChild(buildBreakCard(snapshot, data, false));
  }

  // Collapsible Live Stats, Filters & Sort summary
  filtersSummaryEl.textContent =
    "Mean " +
    Math.round(st.meanEstimatedWaitMin) +
    "m • " +
    st.releasesLastHour +
    "/hr • Filter: " +
    uiState.filterCategory.replace(/_/g, " ");

  const ql = st.queueLengthStats;
  const quickStats = [
    ["Avg Queue", ql.sampleCount >= 2 ? ql.meanLength.toFixed(1) : String(ql.currentLength)],
    ["Mean Wait", Math.round(st.meanEstimatedWaitMin) + "m"],
    ["Median", Math.round(st.medianEstimatedWaitMin) + "m"],
    ["Pace", st.releasesLastHour + "/hr"],
  ];
  quickStats.forEach(([lbl, val]) => {
    const box = el("div", "mini-stat");
    box.appendChild(el("div", "mini-stat-label", lbl));
    box.appendChild(el("div", "mini-stat-val", val));
    inlineStatsEl.appendChild(box);
  });

  renderFilterAndSortChips(watchlistSet.size);

  // Memoized Records list so 2-second countdown polls do not drop user focus/clicks
  const listKey = [
    snapshot.fetchedAtMs,
    snapshot.records.length,
    Array.from(watchlistSet).sort().join(","),
    uiState.searchQuery,
    uiState.filterCategory,
    uiState.sortOrder,
  ].join("|");
  if (listKey === uiState.lastQueueListKey) {
    return;
  }
  uiState.lastQueueListKey = listKey;
  clear(listRoot);

  const filtered = computeFilteredRecords(snapshot, watchlistSet);
  if (uiState.searchQuery.trim().length > 0) {
    searchMeta.classList.remove("hidden");
    searchMeta.textContent =
      filtered.length + " matching record(s) across all " + snapshot.totalPagesFetched + " board pages";
  } else {
    searchMeta.classList.add("hidden");
  }

  if (filtered.length === 0) {
    const empty = el("div", "banner");
    const normQ = normalizedQuery();
    empty.appendChild(
      el(
        "div",
        "row-title",
        normQ
          ? "Booking #" + normQ + " is not currently listed on the active discharge board."
          : "No detainees match this filter right now."
      )
    );
    if (normQ.length >= 6 && /^\d+$/.test(normQ)) {
      empty.appendChild(
        el(
          "div",
          "muted-meta",
          "Detainees only appear after discharge paperwork starts. Pin this booking number for automatic alerts."
        )
      );
      const pinBtn = el("button", "btn btn-primary", watchlistSet.has(normQ) ? "Watching #" + normQ : "Watch #" + normQ);
      pinBtn.type = "button";
      pinBtn.addEventListener("click", () => handleToggleWatch(normQ, watchlistSet.has(normQ)));
      empty.appendChild(pinBtn);
    }
    listRoot.appendChild(empty);
    return;
  }

  const useAccordion = uiState.searchQuery.trim().length === 0 && uiState.filterCategory === "ALL";
  if (!useAccordion) {
    const stack = el("div", "stack-sm");
    filtered.forEach((rec) => stack.appendChild(buildRecordCard(rec, watchlistSet.has(rec.bookingNumber))));
    listRoot.appendChild(stack);
    return;
  }

  const imminentList = filtered.filter((r) => r.category === "IMMINENT");
  const watchedOther = filtered.filter((r) => watchlistSet.has(r.bookingNumber) && r.category !== "IMMINENT");
  const watchedOtherIds = new Set(watchedOther.map((r) => r.bookingNumber));
  const reviewingList = filtered.filter((r) => r.category === "ACTIVE_PROCESSING" && !watchedOtherIds.has(r.bookingNumber));
  const noGoList = filtered.filter((r) => r.category === "NO_GO_HOLD" && !watchedOtherIds.has(r.bookingNumber));
  const dischargedList = filtered.filter((r) => r.category === "DISCHARGED" && !watchedOtherIds.has(r.bookingNumber));

  const groups = [
    {
      id: "IMMINENT",
      title: "Imminent Exits (Being Discharged)",
      sub: "Est. 5–30 min exit at Division 5",
      pillCls: "pill-imm",
      items: imminentList,
    },
    {
      id: "WATCHED",
      title: "Pinned Watchlist",
      sub: "Your saved bookings currently on the board",
      pillCls: "pill-act",
      items: watchedOther,
    },
    {
      id: "REVIEWING",
      title: "Actively Reviewing",
      sub: "Median est. wait ~" + Math.round(st.medianEstimatedWaitMin) + "m • Click to view list",
      pillCls: "pill-act",
      items: reviewingList,
    },
    {
      id: "NOGO",
      title: "NO GO / Holds",
      sub: "Blocked by hold — excluded from active wait ETA",
      pillCls: "pill-nogo",
      items: noGoList,
    },
    {
      id: "DISCHARGED",
      title: "Already Discharged (YES)",
      sub: "Check Division 5 exit area",
      pillCls: "pill-dis",
      items: dischargedList,
    },
  ].filter((g) => g.items.length > 0);

  const anyClosed = groups.some((g) => !uiState.openQueueGroups.has(g.id));
  const toolbar = el("div", "section-toolbar");
  toolbar.appendChild(el("span", "muted-meta", filtered.length + " total • Click any group to expand"));
  const toggleBtn = el("button", "btn btn-link", anyClosed ? "Expand All" : "Collapse All");
  toggleBtn.type = "button";
  toggleBtn.setAttribute("aria-expanded", String(!anyClosed));
  toggleBtn.addEventListener("click", () => {
    if (anyClosed) groups.forEach((g) => uiState.openQueueGroups.add(g.id));
    else uiState.openQueueGroups.clear();
    uiState.lastQueueListKey = "";
    renderQueueTab(data);
  });
  toolbar.appendChild(toggleBtn);
  listRoot.appendChild(toolbar);

  const stack = el("div", "stack");
  groups.forEach((g) => {
    const det = el("details", "card-details");
    det.open = uiState.openQueueGroups.has(g.id);
    det.addEventListener("toggle", () => {
      if (det.open) uiState.openQueueGroups.add(g.id);
      else uiState.openQueueGroups.delete(g.id);
    });

    const sum = el("summary", "card-summary");
    const txt = el("span", "summary-text");
    txt.appendChild(el("span", "summary-title", g.title));
    txt.appendChild(el("span", "summary-sub", g.sub));
    sum.appendChild(txt);
    sum.appendChild(el("span", "pill " + g.pillCls, String(g.items.length)));
    det.appendChild(sum);

    const body = el("div", "details-body");
    g.items.forEach((rec) => body.appendChild(buildRecordCard(rec, watchlistSet.has(rec.bookingNumber))));
    det.appendChild(body);
    stack.appendChild(det);
  });
  listRoot.appendChild(stack);
}

function renderFilterAndSortChips(watchCount) {
  const filterRow = document.getElementById("filter-chips");
  const sortRow = document.getElementById("sort-chips");
  clear(filterRow);
  clear(sortRow);

  const filters = [
    ["ALL", "All"],
    ["IMMINENT", "Imminent"],
    ["ACTIVE_PROCESSING", "Reviewing"],
    ["NO_GO_HOLD", "No Go / Hold"],
    ["DISCHARGED", "Discharged"],
    ["WATCHED", "Watched (" + watchCount + ")"],
  ];
  filters.forEach(([key, label]) => {
    const btn = el("button", "chip" + (uiState.filterCategory === key ? " selected" : ""), label);
    btn.type = "button";
    btn.addEventListener("click", () => {
      uiState.filterCategory = key;
      renderAll();
    });
    filterRow.appendChild(btn);
  });

  const sorts = [
    ["RELEASE_PRIORITY", "Release Priority"],
    ["BOARD_ORDER", "Official Board Page"],
    ["BOOKING_NUMBER_DESC", "Newest Booking #"],
  ];
  sorts.forEach(([key, label]) => {
    const btn = el("button", "chip" + (uiState.sortOrder === key ? " selected" : ""), label);
    btn.type = "button";
    btn.addEventListener("click", () => {
      uiState.sortOrder = key;
      renderAll();
    });
    sortRow.appendChild(btn);
  });
}

function renderStatsTab(data) {
  const snapshot = data.snapshot;
  const breakSlot = document.getElementById("stats-break-slot");
  clear(breakSlot);
  if (!snapshot) return;

  const st = snapshot.statistics;
  const ql = st.queueLengthStats;
  breakSlot.appendChild(buildBreakCard(snapshot, data, true));

  // 1. Trend
  document.getElementById("stat-trend-summary").textContent =
    "Now " + ql.currentLength + " • Avg " + ql.meanLength.toFixed(1) + " • Peak " + ql.maxLength;
  const badge = document.getElementById("stat-trend-badge");
  if (ql.deltaFromPrevious != null) {
    badge.classList.remove("hidden");
    badge.className = "pill " + (ql.deltaFromPrevious < 0 ? "pill-imm" : ql.deltaFromPrevious > 0 ? "pill-nogo" : "pill-muted");
    badge.textContent = ql.deltaFromPrevious < 0 ? "↓ " + ql.deltaFromPrevious : ql.deltaFromPrevious > 0 ? "↑ +" + ql.deltaFromPrevious : "Steady";
  } else {
    badge.classList.add("hidden");
  }
  const trendBody = document.getElementById("stat-trend-body");
  clear(trendBody);
  if ((ql.recentSamples || []).length >= 2) {
    trendBody.appendChild(buildSparklineSvg(ql));
  } else {
    trendBody.appendChild(
      el("p", "muted-meta", "Recording sample #" + ql.sampleCount + ". Keep Shift Mode enabled to plot the live queue length curve.")
    );
  }
  trendBody.appendChild(statRow("Current Active Queue Length", ql.currentLength + " detainees"));
  trendBody.appendChild(statRow("Mean (Average) Queue Length", ql.meanLength.toFixed(1) + " (n = " + ql.sampleCount + " polls)"));
  trendBody.appendChild(statRow("Median Queue Length (50th %)", ql.medianLength.toFixed(1)));
  trendBody.appendChild(statRow("Min – Peak Range (SD)", ql.minLength + "–" + ql.maxLength + " (±" + ql.stdDevLength.toFixed(1) + ")"));

  // 2. Wait
  document.getElementById("stat-wait-summary").textContent =
    "Mean " + Math.round(st.meanEstimatedWaitMin) + "m • Median " + Math.round(st.medianEstimatedWaitMin) + "m • IQR " + st.iqrLowMin + "–" + st.iqrHighMin + "m";
  const waitBody = document.getElementById("stat-wait-body");
  clear(waitBody);
  waitBody.appendChild(
    el(
      "p",
      "muted-meta",
      "Computed strictly across " + st.totalActivelyReleasingCount + " actively releasing detainees (" + st.noGoHoldCount + " NO GO hold(s) and " + st.dischargedOnBoardCount + " discharged excluded)."
    )
  );
  waitBody.appendChild(statRow("Mean Est. Wait", Math.round(st.meanEstimatedWaitMin) + " min (" + (st.meanEstimatedWaitMin / 60).toFixed(1) + " hrs)"));
  waitBody.appendChild(statRow("Median Wait (50th %)", Math.round(st.medianEstimatedWaitMin) + " min"));
  waitBody.appendChild(statRow("Typical Spread (IQR 25–75%)", st.iqrLowMin + "–" + st.iqrHighMin + " min"));
  waitBody.appendChild(statRow("Std. Deviation (SD)", "±" + Math.round(st.stdDevEstimatedWaitMin) + " min"));

  // 3. Pace
  const etaShort =
    st.totalActivelyReleasingCount === 0
      ? "Clear"
      : st.estimatedClearanceHours != null
      ? "~" + st.estimatedClearanceHours.toFixed(1) + "h ETA"
      : "Paused";
  document.getElementById("stat-pace-summary").textContent =
    st.releasesLastHour + "/hr • " + etaShort + " • " + st.noGoHoldRatePercent + "% NO GO";
  const paceBody = document.getElementById("stat-pace-body");
  clear(paceBody);
  paceBody.appendChild(statRow("Releases Observed (Last 60m)", st.releasesLastHour + " discharged"));
  paceBody.appendChild(statRow("Releases Observed (Last 3h)", st.releasesLast3Hours + " discharged"));
  paceBody.appendChild(
    statRow(
      "Est. Queue Clearance (ETA)",
      st.totalActivelyReleasingCount === 0
        ? "Clear now (0 active)"
        : st.estimatedClearanceHours != null
        ? "~" + st.estimatedClearanceHours.toFixed(1) + " hrs at current pace"
        : "Paused (0/hr observed)"
    )
  );
  paceBody.appendChild(statRow("NO GO / Hold Rate", st.noGoHoldRatePercent + "% (" + st.noGoHoldCount + " holds)"));

  // 4. Empirical
  document.getElementById("stat-empirical-summary").textContent =
    st.observedCompletedCount > 0 && st.observedMeanDurationMin != null
      ? "n = " + st.observedCompletedCount + " • Observed mean " + Math.round(st.observedMeanDurationMin) + "m"
      : "Tracking " + data.trackedObservationsCount + " booking(s) on this PC";
  const empBody = document.getElementById("stat-empirical-body");
  clear(empBody);
  if (st.observedCompletedCount > 0 && st.observedMeanDurationMin != null && st.observedMedianDurationMin != null) {
    const ci = st.observedCi95HalfWidthMin != null ? " (±" + Math.round(st.observedCi95HalfWidthMin) + "m 95% CI)" : "";
    empBody.appendChild(statRow("Tracked Completions", "n = " + st.observedCompletedCount));
    empBody.appendChild(statRow("Observed Mean Duration", Math.round(st.observedMeanDurationMin) + " min" + ci));
    empBody.appendChild(statRow("Observed Median Duration", Math.round(st.observedMedianDurationMin) + " min"));
    empBody.appendChild(statRow("Observed Min – Max Range", st.observedMinDurationMin + "–" + st.observedMaxDurationMin + " min"));
  } else {
    empBody.appendChild(
      el(
        "p",
        "muted-meta",
        "Tracking " +
          data.trackedObservationsCount +
          " booking number(s) locally. The Windows Service timestamps each booking from first-seen to YES discharge to compute empirical turnaround times."
      )
    );
  }

  // 5. Stages
  document.getElementById("stat-stages-title").textContent = "Board Stage Breakdown (" + st.totalBoardCount + " Total)";
  const stages = st.allStageBreakdown || [];
  document.getElementById("stat-stages-summary").textContent =
    stages.length > 0 ? "Top: " + stages[0].stage + " (" + stages[0].count + ") • " + stages.length + " stage(s)" : "No entries on board";
  const stageBody = document.getElementById("stat-stages-body");
  clear(stageBody);
  const totalDenom = Math.max(1, st.totalBoardCount);
  stages.forEach((item) => {
    const pct = Math.round((item.count / totalDenom) * 100);
    const wrap = el("div", "stack-sm");
    wrap.appendChild(statRow(item.stage, item.count + " (" + pct + "%)"));
    const track = el("div", "progress-track");
    const fill = el("div", "progress-fill");
    fill.style.width = pct + "%";
    const lower = item.stage.toLowerCase();
    fill.style.background = lower.includes("no go")
      ? "var(--nogo-fg)"
      : lower.includes("being discharged")
      ? "var(--imm-fg)"
      : lower === "discharged"
      ? "var(--dis-fg)"
      : "var(--act-fg)";
    track.appendChild(fill);
    wrap.appendChild(track);
    stageBody.appendChild(wrap);
  });

  // 6. Cohorts
  document.getElementById("stat-cohorts-summary").textContent =
    "Same-day " + st.sameDayCount + " (" + st.sameDayPercent + "%) • 1–7d: " + st.recent1To7DaysCount + " • >7d: " + st.longTermOver7DaysCount;
  const cohortBody = document.getElementById("stat-cohorts-body");
  clear(cohortBody);
  const activeDenom = Math.max(1, st.totalActivelyReleasingCount);
  [
    ["Same-Day Intakes (0d)", st.sameDayCount, "var(--imm-fg)"],
    ["Recent Intakes (1–7 days)", st.recent1To7DaysCount, "var(--act-fg)"],
    ["Long-Term Detainees (> 7 days)", st.longTermOver7DaysCount, "var(--amber)"],
  ].forEach(([lbl, count, col]) => {
    const pct = Math.round((count / activeDenom) * 100);
    const wrap = el("div", "stack-sm");
    wrap.appendChild(statRow(lbl, count + " (" + pct + "%)"));
    const track = el("div", "progress-track");
    const fill = el("div", "progress-fill");
    fill.style.width = pct + "%";
    fill.style.background = col;
    track.appendChild(fill);
    wrap.appendChild(track);
    cohortBody.appendChild(wrap);
  });
}

function renderNearbyTab(data) {
  const mesh = data.mesh;
  if (!mesh) return;

  const active = mesh.transportState === "ACTIVE";
  const hero = document.getElementById("mesh-hero-card");
  hero.classList.toggle("mesh-active", active);

  const toggle = document.getElementById("mesh-enabled-toggle");
  toggle.checked = active;
  document.getElementById("mesh-toggle-text").textContent = active ? "ON" : "OFF";

  const sub = document.getElementById("mesh-hero-sub");
  if (mesh.statusNote) {
    sub.textContent = mesh.statusNote;
  } else if (active) {
    sub.textContent = "Active as " + mesh.localHandle + " • Interoperates with nearby Android & iPhone volunteers";
  } else {
    sub.textContent = "Off by default • Toggle ON outside Division 5 to chat over Bluetooth with no cell signal";
  }

  document.getElementById("mesh-handle-pill").textContent = "Shift ID: " + mesh.localHandle;
  const rolePill = document.getElementById("mesh-role-pill");
  if (active) {
    rolePill.className = "pill pill-imm";
    const cl = mesh.centralLinks || 0;
    const ps = mesh.peripheralSubscribers || 0;
    rolePill.textContent =
      (mesh.peripheralRoleActive ? "2-Way BLE" : "Central BLE") +
      " (" +
      cl +
      " out / " +
      ps +
      " sub)";
  } else if (mesh.transportState === "BLUETOOTH_DISABLED") {
    rolePill.className = "pill pill-nogo";
    rolePill.textContent = "Bluetooth Radio OFF";
  } else if (mesh.transportState === "UNSUPPORTED") {
    rolePill.className = "pill pill-nogo";
    rolePill.textContent = "No BLE Adapter";
  } else {
    rolePill.className = "pill pill-muted";
    rolePill.textContent = "Radio Idle";
  }

  const shareBoardBtn = document.getElementById("btn-mesh-share-board");
  shareBoardBtn.classList.toggle("hidden", !active || !data.snapshot || data.snapshot.isFromOfflineCache);

  const relayedSlot = document.getElementById("mesh-relayed-slot");
  clear(relayedSlot);
  if (mesh.latestRelayedSummary) {
    const rel = mesh.latestRelayedSummary;
    const box = el("div", "banner banner-act");
    const h = el("div", "banner-head");
    h.appendChild(el("div", "row-title", "Received Offline Board Update (via Bluetooth Mesh)"));
    h.appendChild(el("span", "pill pill-act", rel.hopCount + " hop"));
    box.appendChild(h);
    box.appendChild(
      el(
        "div",
        "body-small",
        "From " +
          (rel.relayedByHandle || "nearby peer") +
          ": " +
          rel.imminentCount +
          " imminent • " +
          rel.activeProcessingCount +
          " reviewing • " +
          rel.noGoHoldCount +
          " NO GO (" +
          (rel.officialBoardTimestamp || formatClock(rel.fetchedAtMs)) +
          ")"
      )
    );
    relayedSlot.appendChild(box);
  }

  const activeArea = document.getElementById("mesh-active-area");
  activeArea.classList.toggle("hidden", !active && (mesh.messages || []).length === 0);

  // Peers list
  const peers = mesh.peers || [];
  const mutedSet = new Set(mesh.mutedPeerIds || []);
  document.getElementById("mesh-peers-title").textContent = "Nearby Volunteers (" + peers.length + ")";
  const peersList = document.getElementById("mesh-peers-list");
  clear(peersList);
  if (peers.length === 0) {
    peersList.appendChild(
      el(
        "span",
        "muted-meta",
        active
          ? "Waiting for nearby Android, iPhone, Windows, or Mac volunteers to link (~30–100 ft). Messages deliver once at least 1 volunteer links."
          : "Turn Nearby Bluetooth Chat ON to discover nearby volunteers."
      )
    );
  } else {
    peers.forEach((p) => {
      const item = el("div", "peer-pill");
      item.appendChild(el("strong", "", p.handle));
      item.appendChild(el("span", "muted-meta", p.rssi + " dBm"));
      const muteBtn = el("button", "btn btn-link", mutedSet.has(p.peerIdHex) ? "Unmute" : "Mute");
      muteBtn.type = "button";
      muteBtn.addEventListener("click", () => handleToggleMutePeer(p.peerIdHex));
      item.appendChild(muteBtn);
      peersList.appendChild(item);
    });
  }

  // Chat feed (memoized to avoid scroll jump during 2s poll)
  const msgs = mesh.messages || [];
  const chatKey = msgs.map((m) => m.id).join(",") + "|" + (mesh.mutedPeerIds || []).join(",");
  if (chatKey !== uiState.lastMeshChatKey) {
    uiState.lastMeshChatKey = chatKey;
    const feed = document.getElementById("mesh-chat-feed");
    clear(feed);
    if (msgs.length === 0) {
      feed.appendChild(
        el(
          "div",
          "muted-meta",
          "No messages yet. Tap a one-tap check-in above or send a message — break timer updates also post automatically when Nearby Chat is ON."
        )
      );
    } else {
      msgs.forEach((m) => {
        const row = el("div", "chat-row " + (m.isFromSelf ? "from-self" : "from-peer"));
        const meta = el("div", "chat-meta");
        meta.appendChild(
          el(
            "span",
            "",
            (m.isFromSelf ? "You (" + m.senderHandle + ")" : m.senderHandle) +
              (m.hopCount > 0 ? " • " + m.hopCount + " hop" : "") +
              " • " +
              formatShortTime(m.timestampMs)
          )
        );
        if (!m.isFromSelf) {
          const mute = el("button", "btn btn-link", "Mute");
          mute.type = "button";
          mute.addEventListener("click", () => handleToggleMutePeer(m.senderIdHex));
          meta.appendChild(mute);
        }
        row.appendChild(meta);
        row.appendChild(el("div", "chat-bubble", m.text));
        feed.appendChild(row);
      });
      feed.scrollTop = feed.scrollHeight;
    }
  }
}

function renderShiftTab(data) {
  const prefs = data.preferences;
  document.getElementById("pref-auto-refresh").checked = !!prefs.autoRefreshEnabled;
  document.getElementById("pref-theme").value = prefs.themePreference || "SYSTEM";
  document.getElementById("pref-notify-watch").checked = !!prefs.notifyWatchlistChanges;
  document.getElementById("pref-notify-imminent").checked = !!prefs.notifyImminentReleases;
  document.getElementById("pref-notify-clear").checked = !!prefs.notifyQueueCleared;

  const themeLabels = { SYSTEM: "System Theme", NIGHT_SHIFT: "Night Shift", DAYLIGHT: "Daylight" };
  document.getElementById("shift-controls-summary").textContent =
    (prefs.autoRefreshEnabled ? "3-min Sync ON" : "Manual Sync") + " • " + (themeLabels[prefs.themePreference] || "System Theme");

  const enabledAlerts = [prefs.notifyWatchlistChanges, prefs.notifyImminentReleases, prefs.notifyQueueCleared].filter(Boolean).length;
  document.getElementById("shift-alerts-summary").textContent =
    enabledAlerts + "/3 alerts ON • " + (data.alerts || []).length + " recent event(s)";

  const svcBox = document.getElementById("service-info-box");
  clear(svcBox);
  svcBox.appendChild(
    statRow("Runtime Mode", data.serviceMode ? "Windows Service (CookJailReleaseService)" : "Foreground Local App")
  );
  svcBox.appendChild(statRow("Local Endpoint", window.location.origin + " (Loopback Only)"));
  svcBox.appendChild(statRow("Bluetooth Mesh Protocol", "Bitchat v2 BLE (Android ↔ iPhone ↔ Windows)"));
  svcBox.appendChild(statRow("On-Device Data Folder", data.dataDir));
  svcBox.appendChild(statRow("App Version", "v" + data.appVersion));

  const alertsFeed = document.getElementById("alerts-feed");
  clear(alertsFeed);
  const alerts = data.alerts || [];
  if (alerts.length === 0) {
    alertsFeed.appendChild(el("div", "muted-meta", "No shift alert events recorded yet in this session."));
  } else {
    alerts.forEach((ev) => {
      const box = el("div", "watch-item");
      const left = el("div");
      left.appendChild(el("div", "row-title", ev.title));
      left.appendChild(el("div", "muted-meta", ev.message + " • " + formatClock(ev.timestampMs)));
      box.appendChild(left);
      alertsFeed.appendChild(box);
    });
  }

  const watch = data.watchlist || [];
  document.getElementById("watchlist-title").textContent = "Pinned Booking Watchlist (" + watch.length + ")";
  document.getElementById("watchlist-summary").textContent =
    watch.length === 0 ? "Click to pin a booking number for alerts" : watch.length + " pinned • Click to manage";

  const byBooking = new Map((data.snapshot?.records || []).map((r) => [r.bookingNumber, r]));
  const watchItems = document.getElementById("watchlist-items");
  clear(watchItems);
  watch.forEach((entry) => {
    const row = el("div", "watch-item");
    const left = el("div");
    left.appendChild(el("div", "row-title", "#" + entry.bookingNumber));
    const live = byBooking.get(entry.bookingNumber);
    left.appendChild(
      el(
        "div",
        "muted-meta",
        live ? live.dischargeStatus + " (" + live.progressPercent + "%) • Pg " + live.boardPage : "Not currently listed on discharge board"
      )
    );
    if (entry.note) left.appendChild(el("div", "muted-meta", entry.note));
    row.appendChild(left);

    const rm = el("button", "btn btn-ghost", "Remove");
    rm.type = "button";
    rm.addEventListener("click", () => handleToggleWatch(entry.bookingNumber, true));
    row.appendChild(rm);
    watchItems.appendChild(row);
  });

  const diag = document.getElementById("diagnostics-line");
  if (data.snapshot) {
    diag.textContent =
      "Diagnostics: " +
      data.snapshot.totalPagesFetched +
      " pages synced in " +
      data.snapshot.syncDurationMs +
      " ms • " +
      data.trackedObservationsCount +
      " observations cached locally (72h window).";
  } else {
    diag.textContent = "";
  }
}

function renderAll() {
  const data = uiState.data;
  if (!data) return;

  applyTheme(data.preferences?.themePreference || "SYSTEM");

  const pill = document.getElementById("service-pill");
  const pillTxt = document.getElementById("service-pill-text");
  if (data.serviceMode) {
    pillTxt.textContent = "Windows Service Active";
    pill.className = "pill pill-service";
  } else {
    pillTxt.textContent = "Local Desktop App";
    pill.className = "pill pill-muted";
  }

  const sub = document.getElementById("topbar-subtitle");
  const qBadge = document.getElementById("tab-badge-queue");
  if (data.snapshot) {
    const activeCount = data.snapshot.statistics.totalActivelyReleasingCount;
    sub.textContent =
      "Division 5 • " +
      activeCount +
      " active • " +
      data.snapshot.totalPagesFetched +
      " board pages" +
      (data.isViaMesh ? " • via Bluetooth Mesh" : "");
    qBadge.textContent = String(activeCount);
    qBadge.classList.remove("hidden");
  } else {
    qBadge.classList.add("hidden");
  }

  const nBadge = document.getElementById("tab-badge-nearby");
  if (data.mesh?.transportState === "ACTIVE") {
    const pc = (data.mesh.peers || []).length;
    nBadge.textContent = pc > 0 ? pc + " peer" + (pc === 1 ? "" : "s") : "ON";
    nBadge.classList.add("tab-badge-active");
  } else {
    nBadge.textContent = "OFF";
    nBadge.classList.remove("tab-badge-active");
  }

  const errEl = document.getElementById("error-banner");
  if (data.errorMessage) {
    errEl.textContent = data.errorMessage;
    errEl.classList.remove("hidden");
  } else {
    errEl.classList.add("hidden");
  }

  const refreshBtn = document.getElementById("btn-refresh");
  const refreshLbl = document.getElementById("btn-refresh-label");
  refreshBtn.disabled = !!data.isLoading;
  refreshLbl.textContent = data.isLoading ? "Syncing..." : "Refresh";

  renderQueueTab(data);
  renderStatsTab(data);
  renderNearbyTab(data);
  renderShiftTab(data);
}

async function pollState() {
  try {
    uiState.data = await apiGet("/api/state");
    renderAll();
  } catch (err) {
    const errEl = document.getElementById("error-banner");
    errEl.textContent = "Unable to reach local monitor service (" + err.message + ").";
    errEl.classList.remove("hidden");
  }
}

async function handleRefresh() {
  try {
    document.getElementById("btn-refresh").disabled = true;
    document.getElementById("btn-refresh-label").textContent = "Syncing...";
    uiState.data = await apiPost("/api/refresh");
    renderAll();
    showToast("Live Cook County discharge board synced.");
  } catch (err) {
    showToast("Sync failed: " + err.message);
  }
}

async function handleToggleWatch(booking, currentlyWatched) {
  try {
    if (currentlyWatched) {
      uiState.data = await apiDelete("/api/watchlist/" + encodeURIComponent(booking));
      showToast("Removed #" + booking + " from watchlist.");
    } else {
      uiState.data = await apiPost("/api/watchlist", { bookingNumber: booking, note: "" });
      showToast("Pinned #" + booking + " to watchlist.");
    }
    renderAll();
  } catch (err) {
    showToast("Watchlist update failed: " + err.message);
  }
}

async function handleStartBreak(minutes) {
  try {
    uiState.data = await apiPost("/api/break/start", { minutes });
    renderAll();
    showToast("Started " + minutes + "-minute guarded break.");
  } catch (err) {
    showToast("Could not start break: " + err.message);
  }
}

async function handleEndBreak() {
  try {
    uiState.data = await apiPost("/api/break/end");
    renderAll();
    showToast("Break ended — welcome back to Division 5.");
  } catch (err) {
    showToast("Could not end break: " + err.message);
  }
}

async function handleToggleMesh(enabled) {
  try {
    uiState.data = await apiPost("/api/mesh/toggle", { enabled });
    renderAll();
    if (enabled && uiState.data.mesh?.transportState === "ACTIVE") {
      showToast("Nearby Bluetooth Chat is ON (" + uiState.data.mesh.localHandle + ").");
    } else if (enabled && uiState.data.mesh?.statusNote) {
      showToast(uiState.data.mesh.statusNote);
    } else {
      showToast("Nearby Bluetooth Chat turned OFF.");
    }
  } catch (err) {
    showToast("Bluetooth toggle failed: " + err.message);
  }
}

async function handleToggleMutePeer(peerIdHex) {
  try {
    uiState.data = await apiPost("/api/mesh/mute", { peerIdHex });
    uiState.lastMeshChatKey = "";
    renderAll();
  } catch (err) {
    showToast("Mute update failed: " + err.message);
  }
}

async function savePreferencesFromUi() {
  if (!uiState.data) return;
  const prefs = {
    autoRefreshEnabled: document.getElementById("pref-auto-refresh").checked,
    themePreference: document.getElementById("pref-theme").value,
    notifyWatchlistChanges: document.getElementById("pref-notify-watch").checked,
    notifyImminentReleases: document.getElementById("pref-notify-imminent").checked,
    notifyQueueCleared: document.getElementById("pref-notify-clear").checked,
  };
  uiState.data = await apiPost("/api/preferences", prefs);
  renderAll();
}

async function handleCopyReport() {
  try {
    const res = await fetch("/api/report", { cache: "no-store" });
    const text = await res.text();
    await navigator.clipboard.writeText(text);
    showToast("Shift Handoff Report copied to clipboard!");
  } catch (err) {
    showToast("Could not copy report: " + err.message);
  }
}

function wireAccordionToggleAll(buttonId, containerId) {
  const btn = document.getElementById(buttonId);
  const container = document.getElementById(containerId);
  const syncLabel = () => {
    const items = Array.from(container.querySelectorAll(":scope > details"));
    const allOpen = items.length > 0 && items.every((d) => d.open);
    btn.setAttribute("aria-expanded", String(allOpen));
    btn.textContent = allOpen ? "Collapse All" : "Expand All";
  };
  btn.addEventListener("click", () => {
    const expand = btn.getAttribute("aria-expanded") !== "true";
    for (const d of container.querySelectorAll(":scope > details")) {
      d.open = expand;
    }
    syncLabel();
  });
  container.addEventListener("toggle", syncLabel, { capture: true });
  syncLabel();
}

function init() {
  // Tabs
  document.querySelectorAll(".tab").forEach((tabBtn) => {
    tabBtn.addEventListener("click", () => {
      const target = tabBtn.dataset.tab;
      uiState.activeTab = target;
      document.querySelectorAll(".tab").forEach((b) => {
        const active = b.dataset.tab === target;
        b.classList.toggle("active", active);
        b.setAttribute("aria-selected", String(active));
      });
      ["queue", "stats", "nearby", "shift"].forEach((id) => {
        document.getElementById("panel-" + id).classList.toggle("hidden", id !== target);
      });
    });
  });

  // Topbar actions
  document.getElementById("btn-refresh").addEventListener("click", handleRefresh);
  document.getElementById("btn-copy-report").addEventListener("click", handleCopyReport);
  document.getElementById("btn-stats-copy-report").addEventListener("click", handleCopyReport);
  document.getElementById("btn-theme").addEventListener("click", async () => {
    const cur = uiState.data?.preferences?.themePreference || "SYSTEM";
    const next = cur === "SYSTEM" ? "NIGHT_SHIFT" : cur === "NIGHT_SHIFT" ? "DAYLIGHT" : "SYSTEM";
    document.getElementById("pref-theme").value = next;
    await savePreferencesFromUi();
  });

  // Search input
  const searchInput = document.getElementById("search-input");
  const clearSearchBtn = document.getElementById("btn-clear-search");
  searchInput.addEventListener("input", () => {
    uiState.searchQuery = searchInput.value;
    clearSearchBtn.classList.toggle("hidden", uiState.searchQuery.length === 0);
    if (uiState.data) renderQueueTab(uiState.data);
  });
  clearSearchBtn.addEventListener("click", () => {
    searchInput.value = "";
    uiState.searchQuery = "";
    clearSearchBtn.classList.add("hidden");
    if (uiState.data) renderQueueTab(uiState.data);
  });

  // Nearby Bluetooth Chat controls
  document.getElementById("mesh-enabled-toggle").addEventListener("change", (e) => {
    handleToggleMesh(e.target.checked);
  });
  document.getElementById("btn-mesh-share-board").addEventListener("click", async () => {
    uiState.data = await apiPost("/api/mesh/broadcast-board");
    renderAll();
    showToast("Relayed public Cook County board summary over Bluetooth.");
  });
  document.querySelectorAll(".beacon-chip").forEach((chip) => {
    chip.addEventListener("click", async () => {
      uiState.data = await apiPost("/api/mesh/beacon", { beacon: chip.dataset.beacon });
      renderAll();
    });
  });
  document.getElementById("btn-mesh-clear").addEventListener("click", async () => {
    uiState.data = await apiPost("/api/mesh/clear");
    uiState.lastMeshChatKey = "";
    renderAll();
    showToast("Cleared local Nearby Chat history.");
  });
  document.getElementById("mesh-chat-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const inp = document.getElementById("mesh-chat-input");
    const txt = inp.value.trim();
    if (!txt) return;
    uiState.data = await apiPost("/api/mesh/message", { text: txt });
    inp.value = "";
    renderAll();
  });

  // Preferences & watchlist form
  ["pref-auto-refresh", "pref-theme", "pref-notify-watch", "pref-notify-imminent", "pref-notify-clear"].forEach(
    (id) => document.getElementById(id).addEventListener("change", savePreferencesFromUi)
  );
  document.getElementById("btn-clear-alerts").addEventListener("click", async () => {
    uiState.data = await apiPost("/api/alerts/clear");
    renderAll();
  });
  document.getElementById("watchlist-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const bInput = document.getElementById("watch-booking-input");
    const nInput = document.getElementById("watch-note-input");
    const digits = bInput.value.replace(/\D/g, "");
    if (digits.length < 4) {
      showToast("Enter at least 4 digits for the booking number.");
      return;
    }
    uiState.data = await apiPost("/api/watchlist", { bookingNumber: digits, note: nInput.value });
    bInput.value = "";
    nInput.value = "";
    renderAll();
    showToast("Pinned #" + digits + " to watchlist.");
  });

  wireAccordionToggleAll("btn-stats-toggle-all", "stats-accordion");
  wireAccordionToggleAll("btn-shift-toggle-all", "shift-accordion");

  pollState();
  // Lightweight 2-second UI refresh from loopback RAM state (zero CCSO network traffic)
  setInterval(pollState, 2000);
}

document.addEventListener("DOMContentLoaded", init);
