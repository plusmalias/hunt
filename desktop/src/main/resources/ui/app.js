(() => {
  'use strict';

  const state = {
    meta: null,
    live: null,
    review: null,
    sessions: [],
    annotations: { mine: [], notes: [], bookmarks: [] },
    notesById: new Map(),
    mineSet: new Set(),
    forensics: null,
    lastDiff: null,
    selectedProfile: 'overnight_full',
    selectedCategory: 'ALL',
    selectedHourFilter: null,
    devHideMine: false,
    lastBriefKey: '',
    adbBusy: false,
    myLocation: null, // { lat, lon, accM, source }
    // Spectrum / waterfall / Listen buffers
    peakHold: [],
    waterfallRows: [],
    lastSpecFreqs: [],
    listenTimer: null,
    // Interactive 60 FPS HiDPI Retina Map camera (Mobile parity + Heatmap + Events + Playback + Diff!)
    map: {
      centerLat: -33.8688,
      centerLon: 151.2093,
      zoom: 14.0,
      targetZoom: 14.0,
      targetCenterLat: null,
      targetCenterLon: null,
      zoomAnchorX: null,
      zoomAnchorY: null,
      zoomTier: 14,
      velX: 0, velY: 0,
      lastMoveTs: 0, lastMoveX: 0, lastMoveY: 0,
      threatsOnly: false,
      showEvents: true,
      showHeatmap: false,
      showTracks: true,
      hideMine: false,
      offlineMode: false,
      period: 'all',
      dragging: false,
      dragMoved: false,
      dragStartX: 0, dragStartY: 0,
      dragStartLat: 0, dragStartLon: 0,
      clusters: { singles: [], clusters: [], events: [], total_singles: 0, total_clusters: 0 },
      selectedItem: null,
      diffOverlay: null, // { added:[], persistent:[], removed:[] }
      tileCache: new Map(),
      rafPending: false,
      clusterTimer: null,
      clusterAbort: null,
      devTimer: null,
      // Capture Playback Time-Scrubber
      pbPlaying: false,
      pbUntilT: 0, // 0 = full capture
      pbTimer: null,
      cssW: 900,
      cssH: 600,
    },
  };

  const $ = (id) => document.getElementById(id);

  function toast(msg, isErr = false) {
    const bar = $('toast-bar');
    bar.textContent = msg;
    bar.classList.toggle('err', isErr);
    bar.classList.remove('hidden');
    clearTimeout(toast._t);
    toast._t = setTimeout(() => bar.classList.add('hidden'), 5000);
  }

  function fmtDur(sec) {
    const s = Math.max(0, Math.floor(sec || 0));
    const h = String(Math.floor(s / 3600)).padStart(2, '0');
    const m = String(Math.floor((s % 3600) / 60)).padStart(2, '0');
    const r = String(s % 60).padStart(2, '0');
    return `${h}:${m}:${r}`;
  }

  function fmtSpanShort(sec) {
    const s = Math.max(0, Math.round(sec || 0));
    if (s < 60) return `${s}s`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m}m`;
    const h = Math.floor(m / 60);
    const remM = m % 60;
    if (h < 24) return remM > 0 ? `${h}h ${remM}m` : `${h}h`;
    const d = Math.floor(h / 24);
    return `${d}d ${h % 24}h`;
  }

  function fmtAgo(epochS) {
    if (!epochS) return '';
    const diff = Math.max(0, Math.floor(Date.now() / 1000 - epochS));
    if (diff < 60) return 'just now';
    if (diff < 3600) return `${Math.floor(diff / 60)}m ago`;
    if (diff < 86400) return `${Math.floor(diff / 3600)}h ${Math.floor((diff % 3600) / 60)}m ago`;
    return `${Math.floor(diff / 86400)}d ago`;
  }

  function fmtTime(epochS) {
    if (!epochS) return '—';
    return new Date(epochS * 1000).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit', hour12: true });
  }

  function fmtDateTime(epochS) {
    if (!epochS) return '—';
    return new Date(epochS * 1000).toLocaleString([], { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit', hour12: true });
  }

  function fmtDateTimeSec(epochS) {
    if (!epochS) return '—';
    return new Date(epochS * 1000).toLocaleString([], { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit', second: '2-digit', hour12: true });
  }

  function fmtCapturedRange(firstT, lastT) {
    if (!firstT && !lastT) return '—';
    if (!lastT || Math.abs(lastT - firstT) < 3) return fmtDateTimeSec(firstT || lastT);
    const d1 = new Date(firstT * 1000), d2 = new Date(lastT * 1000);
    if (d1.toDateString() === d2.toDateString()) {
      return `${fmtDateTimeSec(firstT)} → ${fmtTime(lastT)}`;
    }
    return `${fmtDateTime(firstT)} → ${fmtDateTime(lastT)}`;
  }

  function esc(str) {
    return String(str ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  // Mobile-identical Earth-locked zoom tier hysteresis (±0.18 prevents scatter/flicker across zoom boundaries!)
  function resolveZoomTier(zoom, currentTier) {
    const raw = Math.max(2, Math.min(20, Math.floor(zoom)));
    if (currentTier == null) return raw;
    if (zoom >= currentTier + 1.18) return raw;
    if (zoom <= currentTier - 0.18) return raw;
    return currentTier;
  }

  // ---- Navigation ----
  function switchView(view) {
    document.querySelectorAll('.nav-item').forEach((b) => b.classList.toggle('active', b.dataset.view === view));
    document.querySelectorAll('.view').forEach((v) => v.classList.toggle('active', v.id === `view-${view}`));
    if (view === 'map') {
      requestAnimationFrame(() => { resizeMapCanvas(); fetchViewportClusters(true); });
    } else if (view === 'spectrum') {
      drawSpectrum();
      pollListenOnce();
    } else if (view === 'devices') {
      fetchDevices();
    } else if (view === 'forensics') {
      renderAnnotationsPanel();
      if (!state.forensics) runForensics();
    } else if (view === 'review') {
      loadSessions();
    }
  }

  document.querySelectorAll('.nav-item').forEach((btn) => {
    btn.addEventListener('click', () => switchView(btn.dataset.view));
  });

  // ---- API Helpers ----
  async function apiGet(url, signal) {
    const r = await fetch(url, signal ? { signal } : undefined);
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    return r.json();
  }

  async function apiPost(url, body = {}) {
    const r = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    const data = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(data.error || data.message || `HTTP ${r.status}`);
    return data;
  }

  // Unified Export Handler (uses native macOS NSSavePanel inside Hunt Desktop.app, or browser download fallback)
  function triggerExport(fmt, explicitSource = null) {
    const src = explicitSource || $('brief-source')?.value || 'auto';
    const url = `/api/export/${fmt}?source=${encodeURIComponent(src)}`;
    const extMap = { wigle: 'wigle.csv', geojson: 'geojson', kml: 'kml', report: 'morning-briefing.md', case: 'evidence-case-report.md' };
    const sess = (state.review?.name || state.live?.status?.session_name || 'capture').replace(/[^a-zA-Z0-9._-]/g, '_');
    const filename = `hunt-${sess}.${extMap[fmt] || 'txt'}`;
    if (window.webkit?.messageHandlers?.huntSaveExport) {
      window.webkit.messageHandlers.huntSaveExport.postMessage({ url, filename });
    } else {
      const a = document.createElement('a');
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    }
  }

  window.__huntExportSaved = (name) => toast(`Saved export: ${name}`);
  window.__huntExportError = (err) => toast(`Export failed: ${err}`, true);

  document.querySelectorAll('[data-export]').forEach((btn) => {
    btn.addEventListener('click', () => triggerExport(btn.dataset.export, btn.dataset.src || null));
  });

  // ---- Initial Load ----
  async function init() {
    try {
      state.meta = await apiGet('/api/meta');
      applySavedConfig(state.meta.saved_config);
      applyAnnotations(state.meta.annotations);
      renderProfiles();
      updateAdbBadge(state.meta.adb_connected, state.meta.adb_status);
      await loadCurrentReviewWithRetry();
      await loadSessions();
    } catch (e) {
      toast(`Failed to load metadata: ${e.message}`, true);
    }
    setupMapResizeObserver();
    connectStream();
    pollAux();
  }

  function applySavedConfig(cfg) {
    if (!cfg) return;
    if (cfg.profile) state.selectedProfile = cfg.profile;
    if (cfg.lna_db != null) { $('in-lna').value = cfg.lna_db; $('val-lna').textContent = `${cfg.lna_db} dB`; }
    if (cfg.vga_db != null) { $('in-vga').value = cfg.vga_db; $('val-vga').textContent = `${cfg.vga_db} dB`; }
    if (cfg.amp != null) $('in-amp').checked = !!cfg.amp;
    if (cfg.record_sweeps != null) $('in-rec').checked = !!cfg.record_sweeps;
    if (cfg.keep_awake != null) $('in-awake').checked = !!cfg.keep_awake;
    if (cfg.home_lat != null && cfg.home_lon != null) {
      const la = Number(cfg.home_lat), lo = Number(cfg.home_lon);
      $('in-lat').value = la.toFixed(5);
      $('in-lon').value = lo.toFixed(5);
      state.map.centerLat = la;
      state.map.centerLon = lo;
      state.myLocation = { lat: la, lon: lo, accM: 25, source: 'Home Station' };
    }
  }

  function applyAnnotations(ann) {
    if (!ann) return;
    state.annotations = ann;
    state.mineSet = new Set(ann.mine || []);
    state.notesById = new Map((ann.notes || []).map((n) => [n.id, n]));
    renderBookmarks();
    renderAnnotationsPanel();
  }

  async function loadCurrentReviewWithRetry(attempt = 0) {
    const rev = await apiGet('/api/review/current');
    if (rev.loaded && rev.dataset) {
      state.review = rev.dataset;
      onReviewLoaded();
    } else if (attempt < 4) {
      setTimeout(() => loadCurrentReviewWithRetry(attempt + 1), 600);
    }
  }

  function updateAdbBadge(ok, text) {
    $('adb-dot').className = `dot ${ok ? 'ok' : ''}`;
    $('adb-sub').textContent = text || (ok ? 'Connected' : 'No Android device');
  }

  function renderProfiles() {
    const grid = $('profile-grid');
    if (!state.meta) return;
    grid.innerHTML = '';
    for (const p of state.meta.profiles) {
      const el = document.createElement('button');
      el.className = `prof-card ${p.id === state.selectedProfile ? 'selected' : ''}`;
      el.innerHTML = `<div class="prof-title">${esc(p.title)}</div><div class="prof-sub">${esc(p.subtitle)}</div>`;
      el.addEventListener('click', () => {
        state.selectedProfile = p.id;
        renderProfiles();
        persistControlsConfig();
      });
      grid.appendChild(el);
    }
  }

  function persistControlsConfig() {
    const lat = parseFloat($('in-lat').value), lon = parseFloat($('in-lon').value);
    const body = {
      profile: state.selectedProfile,
      lna_db: parseInt($('in-lna').value, 10),
      vga_db: parseInt($('in-vga').value, 10),
      amp: $('in-amp').checked,
      record_sweeps: $('in-rec').checked,
      keep_awake: $('in-awake').checked,
    };
    if (!Number.isNaN(lat) && !Number.isNaN(lon)) {
      body.home_lat = lat; body.home_lon = lon;
      state.myLocation = { lat, lon, accM: 25, source: 'Home Station' };
    }
    apiPost('/api/config', body).catch(() => {});
  }

  // ---- Native CoreLocation + Smart Fallback "My Location" ----
  let locatePurpose = 'map'; // 'map' | 'station'

  function requestMyLocation(purpose = 'map') {
    locatePurpose = purpose;
    if (window.webkit?.messageHandlers?.huntLocateMe) {
      toast('Locating your Mac via CoreLocation…');
      window.webkit.messageHandlers.huntLocateMe.postMessage({});
      return;
    }
    if (navigator.geolocation) {
      navigator.geolocation.getCurrentPosition(
        (pos) => onLocationFound(pos.coords.latitude, pos.coords.longitude, pos.coords.accuracy || 50, 'Device GPS'),
        () => fallbackLocate('Geolocation unavailable'),
        { enableHighAccuracy: true, timeout: 6000 }
      );
      return;
    }
    fallbackLocate('No system location provider');
  }

  function onLocationFound(lat, lon, accM, source = 'macOS Location') {
    state.myLocation = { lat, lon, accM, source };
    if (locatePurpose === 'station' || !$('in-lat').value.trim()) {
      $('in-lat').value = lat.toFixed(5);
      $('in-lon').value = lon.toFixed(5);
      apiPost('/api/config', { home_lat: lat, home_lon: lon }).catch(() => {});
    }
    if (locatePurpose === 'map') {
      flyMapTo(lat, lon, 16.0);
    }
    toast(`Located (${source}): ${lat.toFixed(5)}, ${lon.toFixed(5)} (±${Math.round(accM)} m)`);
  }

  function fallbackLocate(reason) {
    // 1. Saved Home Station coordinates
    const hLat = parseFloat($('in-lat').value), hLon = parseFloat($('in-lon').value);
    if (!Number.isNaN(hLat) && !Number.isNaN(hLon)) {
      onLocationFound(hLat, hLon, 30, 'Saved Home Station');
      return;
    }
    // 2. Latest GPS track point from imported Android walks
    const tracks = state.review?.tracks || [];
    for (let i = tracks.length - 1; i >= 0; i--) {
      const seg = tracks[i];
      if (seg && seg.length) {
        const pt = seg[seg.length - 1];
        onLocationFound(pt[0], pt[1], 20, 'Latest Walk GPS');
        return;
      }
    }
    // 3. Bounds center of loaded capture
    const b = state.review?.bounds;
    if (b) {
      onLocationFound((b.min_lat + b.max_lat) / 2, (b.min_lon + b.max_lon) / 2, 100, 'Capture Area Center');
      return;
    }
    toast(`Location unavailable (${reason}). Enter Station Lat/Lon or allow Location Services for Hunt Desktop in macOS System Settings.`, true);
  }

  window.__huntLocated = (lat, lon, accM) => onLocationFound(lat, lon, accM, 'macOS Location');
  window.__huntLocateError = (msg) => fallbackLocate(msg || 'Location Services denied');

  function flyMapTo(lat, lon, zoom = 16.0) {
    state.map.targetCenterLat = lat;
    state.map.targetCenterLon = lon;
    state.map.zoomAnchorX = null;
    state.map.zoomAnchorY = null;
    state.map.targetZoom = Math.max(2, Math.min(20, zoom));
    scheduleMapDraw();
    scheduleClusterFetch(140);
  }

  // ---- SSE Live Stream ----
  function connectStream() {
    const es = new EventSource('/api/stream');
    es.onmessage = (ev) => {
      try {
        const data = JSON.parse(ev.data);
        state.live = data;
        renderLive(data);
      } catch (_) {}
    };
    es.onerror = () => {
      es.close();
      setTimeout(connectStream, 2500);
    };
  }

  async function pollAux() {
    try {
      const st = await apiGet('/api/status');
      updateAdbBadge(st.adb_connected, st.adb_status);
      if (state.live?.status?.running && $('view-map').classList.contains('active')) {
        fetchViewportClusters(false);
      }
      if ($('view-spectrum').classList.contains('active') || !$('badge-listen').classList.contains('hidden')) {
        await pollListenOnce();
      }
    } catch (_) {}
    setTimeout(pollAux, 1500);
  }

  function renderLive(data) {
    const s = data.status;
    if (!s) return;

    const pill = $('pill-state');
    if (s.running && s.demo_mode) {
      pill.textContent = 'SIMULATION'; pill.className = 'pill sim';
    } else if (s.running) {
      pill.textContent = 'WATCHING'; pill.className = 'pill live';
    } else {
      pill.textContent = 'IDLE'; pill.className = 'pill';
    }
    $('top-phase').textContent = s.running ? `${s.phase} · ${s.profile_title}` : s.hardware_status;
    $('st-uptime').textContent = fmtDur(s.uptime_sec);
    $('st-sweeps').textContent = `${s.sweeps_total} (${Math.round(s.sweeps_per_min)}/m)`;
    $('st-adsb').textContent = String(s.adsb_frames);
    $('st-ble').textContent = String(s.ble_packets);
    $('st-awake').textContent = s.keep_awake_active ? 'ON' : 'Off';

    $('hw-dot').className = `dot ${s.hackrf_connected ? 'ok' : (s.hackrf_tools_found ? 'warn' : 'err')}`;
    $('hw-title').textContent = s.hackrf_connected ? (s.hackrf_board || 'HackRF One') : 'HackRF Not Connected';
    $('hw-sub').textContent = s.hardware_status || 'USB SDR';

    $('btn-top-start').classList.toggle('hidden', s.running);
    $('btn-top-stop').classList.toggle('hidden', !s.running);
    $('btn-start').classList.toggle('hidden', s.running);
    $('btn-stop').classList.toggle('hidden', !s.running);

    if (data.conn_log && data.conn_log.length) $('conn-log').textContent = data.conn_log.join('\n');

    if (s.running || $('view-spectrum').classList.contains('active')) {
      $('engine-status').textContent = data.engine_status || 'idle';
      renderActiveFindings(data.active || []);
      renderLiveFeed(data.events || []);
    }

    if (data.spectrum && data.spectrum.freqs_mhz && data.spectrum.freqs_mhz.length > 0) {
      const freqs = data.spectrum.freqs_mhz;
      const pwr = data.spectrum.power_db;
      if (state.peakHold.length !== pwr.length) {
        state.peakHold = pwr.slice();
      } else {
        for (let i = 0; i < pwr.length; i++) state.peakHold[i] = Math.max(state.peakHold[i] - 0.15, pwr[i]);
      }
      state.lastSpecFreqs = freqs;
      state.waterfallRows.unshift(pwr);
      if (state.waterfallRows.length > 150) state.waterfallRows.pop();
      $('spec-meta').textContent = `${data.spectrum.mode.toUpperCase()} · ${freqs[0].toFixed(1)}–${freqs[freqs.length - 1].toFixed(1)} MHz · ${freqs.length} bins · Click spectrum to tune Listen`;
      if ($('view-spectrum').classList.contains('active')) drawSpectrum();
    }

    const activeRep = pickActiveReport();
    const briefKey = activeRep
      ? `${activeRep.session_name}|${activeRep.total_events}|${activeRep.unique_devices}|${activeRep.unique_aircraft}|${activeRep.sweeps_total}|${$('brief-source').value}|${state.selectedHourFilter || ''}`
      : 'none';
    if (briefKey !== state.lastBriefKey) {
      state.lastBriefKey = briefKey;
      renderBriefing();
    }

    const loud = activeRep?.loud_events || 0;
    const badgeA = $('badge-alerts');
    badgeA.textContent = String(loud);
    badgeA.classList.toggle('hidden', loud === 0);

    const geoCnt = s.running ? (data.report?.unique_devices || 0) : (state.review ? state.review.geo_count : (data.report?.unique_devices || 0));
    const devCnt = s.running ? (data.report?.unique_devices || 0) : (state.review ? state.review.item_count : (data.report?.unique_devices || 0));
    $('badge-map').textContent = String(geoCnt);
    $('badge-devices').textContent = String(devCnt);
  }

  function pickActiveReport() {
    const mode = $('brief-source').value;
    if (mode === 'review') return state.review?.report || null;
    if (mode === 'live') return state.live?.report || null;
    if (state.live?.status?.running) return state.live?.report || null;
    return state.review?.report || state.live?.report || null;
  }

  const FAMILY_MAP = [
    { key: 'Drones', cats: ['Drones', 'Drone control links'] },
    { key: 'Trackers', cats: ['Trackers', 'Following you', 'Fleet & GPS trackers'] },
    { key: 'Cameras', cats: ['Cameras', 'Camera glasses', 'Licence-plate cameras', 'Surveillance & stations'] },
    { key: 'Police', cats: ['Police gear', 'Fire & rescue', 'Ambulance & EMS', 'Emergency services', 'Military & defence', 'Surveillance aircraft'] },
    { key: 'Radio', cats: ['VHF radio', 'UHF CB radio'] },
    { key: 'Cell', cats: ['Fake cell signs', 'New cell carriers', 'Phones transmitting'] },
    { key: 'DEW / Jam', cats: ['Directed energy & radar', 'Jamming & interference'] },
    { key: 'Hacking', cats: ['Hacking tools'] },
  ];

  function renderBriefing() {
    const rep = pickActiveReport();
    if (!rep) return;

    const sev = (rep.severity || 'QUIET').toLowerCase();
    const banner = $('brief-banner');
    banner.className = `brief-banner ${sev}`;
    $('brief-sev').textContent = rep.severity || 'QUIET';
    $('brief-headline').textContent = rep.headline || 'No captures recorded yet';
    const swEl = $('brief-sleep-warn');
    if (swEl) {
      if (rep.sleep_warning) {
        swEl.textContent = `⚠ ${rep.sleep_warning}`;
        swEl.classList.remove('hidden');
      } else {
        swEl.classList.add('hidden');
      }
    }
    $('brief-window').textContent = `${rep.session_name} · ${fmtDateTime(rep.started_t)} → ${fmtDateTime(rep.ended_t)} (${fmtSpanShort(rep.duration_sec)})`;

    $('kpi-loud').textContent = String(rep.loud_events || 0);
    $('kpi-notify').textContent = String(rep.notify_events || 0);
    $('kpi-devs').textContent = String(rep.unique_devices || 0);
    $('kpi-air').textContent = String(rep.unique_aircraft || 0);

    // 8 Android Threat Family summary tiles
    const cc = rep.category_counts || {};
    $('family-strip').innerHTML = FAMILY_MAP.map((f) => {
      const cnt = f.cats.reduce((acc, c) => acc + (cc[c] || 0), 0);
      return `<div class="fam-tile ${cnt > 0 ? 'hot' : ''}"><span>${esc(f.key)}</span><span class="cnt">${cnt}</span></div>`;
    }).join('');

    $('brief-meta').innerHTML = `
      <span>Peak hour: <strong>${esc(rep.peak_hour || 'Quiet')}</strong></span>
      <span>Longest quiet stretch: <strong>${esc(rep.longest_quiet || '—')}</strong></span>
      <span>Threat devices: <strong>${rep.threat_devices || 0}</strong></span>
      <span>Sweeps: <strong>${(rep.sweeps_total || 0).toLocaleString()}</strong></span>
    `;

    // Interactive hourly heatmap bars (click to filter events by hour!)
    const hm = $('heatmap-wrap');
    $('btn-clear-hour').classList.toggle('hidden', !state.selectedHourFilter);
    $('hour-filter-lbl').textContent = state.selectedHourFilter ? `(filtered to ${state.selectedHourFilter})` : '';

    if (!rep.hourly || rep.hourly.length === 0) {
      hm.innerHTML = '<div class="empty-hint">No hourly data yet.</div>';
    } else {
      hm.innerHTML = rep.hourly.map((b) => {
        const cls = b.loud > 0 ? 'loud' : (b.notify > 0 ? 'notify' : 'quiet');
        const h = Math.max(6, Math.round((b.intensity || 0) * 0.68));
        const activeCls = state.selectedHourFilter === b.label ? 'active-hr' : '';
        const tip = `${b.label}: ${b.loud} loud, ${b.notify} notify, ${b.quiet} quiet, ${b.devices} devices, ${b.aircraft} aircraft${b.top_event ? ' · ' + b.top_event : ''}`;
        return `<div class="hm-col ${activeCls}" data-hr="${esc(b.label)}" title="${esc(tip)}">
          <div class="hm-bar-wrap"><div class="hm-bar ${cls}" style="height:${h}px"></div></div>
          <div class="hm-lbl">${esc(b.label)}</div>
        </div>`;
      }).join('');
      hm.querySelectorAll('[data-hr]').forEach((el) => {
        el.addEventListener('click', () => {
          const hr = el.dataset.hr;
          state.selectedHourFilter = state.selectedHourFilter === hr ? null : hr;
          state.lastBriefKey = '';
          renderBriefing();
        });
      });
    }

    const tb = $('brief-highlights');
    const allHi = rep.highlights || [];
    const shownHi = state.selectedHourFilter
      ? allHi.filter((h) => (h.active_hours || []).includes(state.selectedHourFilter))
      : allHi;

    if (!shownHi.length) {
      tb.innerHTML = `<tr><td colspan="6" class="empty-cell">${state.selectedHourFilter ? `No events logged during ${esc(state.selectedHourFilter)}.` : 'No events logged in this window.'}</td></tr>`;
    } else {
      tb.innerHTML = shownHi.slice(0, 60).map((h) => `
        <tr>
          <td><span class="tag ${esc(h.tier)}">${esc(h.tier)}</span></td>
          <td>${esc(h.category)}</td>
          <td>
            <strong>${esc(h.title)}</strong>
            ${h.freq_mhz > 0 ? ` <button class="btn-link mono" data-tune-mhz="${h.freq_mhz.toFixed(4)}" title="Open in Listen & Signal Classifier">${h.freq_mhz.toFixed(2)} MHz 🔊</button>` : ''}
            <div class="muted" style="font-size:11px">${esc(h.detail.slice(0, 160))}</div>
          </td>
          <td class="mono">${h.count}</td>
          <td class="mono">${Math.round(h.peak_db)} dB</td>
          <td class="mono" style="font-size:11px;white-space:nowrap">${esc(fmtCapturedRange(h.first_t, h.last_t))}</td>
        </tr>
      `).join('');
      tb.querySelectorAll('[data-tune-mhz]').forEach((btn) => {
        btn.addEventListener('click', () => jumpToListen(parseFloat(btn.dataset.tuneMhz)));
      });
    }

    const acWrap = $('brief-aircraft');
    if (!rep.watch_aircraft_list || rep.watch_aircraft_list.length === 0) {
      const totalAc = rep.unique_aircraft || 0;
      acWrap.innerHTML = totalAc > 0
        ? `<span class="empty-hint">${totalAc} commercial/general aircraft logged (0 police/military/circling alerts) — view them on the Capture Map or Devices tab.</span>`
        : '<span class="empty-hint">No aircraft logged yet. Click ⌖ Locate Me to anchor Station Lat/Lon for Local CPR 1090 MHz decoding.</span>';
    } else {
      acWrap.innerHTML = rep.watch_aircraft_list.map((line) => `<span class="ac-chip">✈ ${esc(line)}</span>`).join('');
    }
  }

  $('btn-clear-hour').addEventListener('click', () => {
    state.selectedHourFilter = null;
    state.lastBriefKey = '';
    renderBriefing();
  });

  function renderActiveFindings(list) {
    const box = $('active-findings');
    if (!list.length) {
      box.innerHTML = '<div class="empty-hint">No active RF findings right now.</div>';
      return;
    }
    box.innerHTML = list.map((f) => {
      const hasAssess = f.most_likely || (f.evidence_for && f.evidence_for.length) || (f.how_to_confirm && f.how_to_confirm.length);
      return `
        <div class="finding-card ${esc(f.tier)}">
          <div class="finding-head">
            <span class="finding-title">${esc(f.title)}</span>
            <span class="tag ${esc(f.tier)}">${esc(f.tier)} · ${Math.round(f.strength_db)} dB</span>
          </div>
          <div class="finding-detail">
            ${f.freq_mhz > 0 ? `<span class="mono cyan">${f.freq_mhz.toFixed(2)} MHz</span> · ` : ''}
            <span class="mono muted">${fmtTime(f.t)}</span> · ${esc(f.detail)}
          </div>
          ${hasAssess ? `
            <div class="assess-block">
              ${f.most_likely ? `<div><strong>Most likely:</strong> ${esc(f.most_likely)} ${f.likelihood ? `(${esc(f.likelihood)})` : ''}</div>` : ''}
              ${f.evidence_for?.length ? `<div class="muted">+ ${esc(f.evidence_for.slice(0, 2).join(' · '))}</div>` : ''}
              ${f.how_to_confirm?.length ? `<div class="cyan">Confirm: ${esc(f.how_to_confirm[0])}</div>` : ''}
            </div>` : ''}
          <div class="btn-row" style="margin-top:3px">
            ${f.freq_mhz > 0 ? `<button class="btn btn-xs btn-cyan" data-tune-mhz="${f.freq_mhz.toFixed(4)}">🔊 Tune &amp; Classify</button>` : ''}
            ${(f.device || f.fingerprint) ? `<button class="btn btn-xs btn-ghost" data-mark-mine="${esc(f.device || f.fingerprint)}">Mark Mine</button>` : ''}
          </div>
        </div>
      `;
    }).join('');
    box.querySelectorAll('[data-tune-mhz]').forEach((b) => b.addEventListener('click', () => jumpToListen(parseFloat(b.dataset.tuneMhz))));
    box.querySelectorAll('[data-mark-mine]').forEach((b) => b.addEventListener('click', () => toggleMine(b.dataset.markMine, true)));
  }

  function renderLiveFeed(events) {
    const box = $('live-event-feed');
    if (!events.length) {
      box.innerHTML = '<div class="empty-hint">Events appear here in real time.</div>';
      return;
    }
    box.innerHTML = events.slice(0, 50).map((e) => `
      <div class="feed-row">
        <span class="mono muted">${fmtDateTimeSec(e.t)}</span>
        <span class="tag ${esc(e.tier)}">${esc(e.tier)}</span>
        <span>${esc(e.title)}</span>
      </div>
    `).join('');
  }

  // ---- Scan Controls ----
  $('in-lna').addEventListener('input', (e) => { $('val-lna').textContent = `${e.target.value} dB`; });
  $('in-lna').addEventListener('change', persistControlsConfig);
  $('in-vga').addEventListener('input', (e) => { $('val-vga').textContent = `${e.target.value} dB`; });
  $('in-vga').addEventListener('change', persistControlsConfig);
  $('in-amp').addEventListener('change', persistControlsConfig);
  $('in-rec').addEventListener('change', persistControlsConfig);
  $('in-awake').addEventListener('change', persistControlsConfig);
  $('in-lat').addEventListener('change', persistControlsConfig);
  $('in-lon').addEventListener('change', persistControlsConfig);
  $('brief-source').addEventListener('change', () => { state.lastBriefKey = ''; renderBriefing(); });

  $('btn-locate-station').addEventListener('click', () => requestMyLocation('station'));
  $('btn-use-map-center').addEventListener('click', async () => {
    const lat = Number(state.map.centerLat.toFixed(5));
    const lon = Number(state.map.centerLon.toFixed(5));
    $('in-lat').value = String(lat);
    $('in-lon').value = String(lon);
    state.myLocation = { lat, lon, accM: 25, source: 'Map Center' };
    try {
      await apiPost('/api/config', { home_lat: lat, home_lon: lon });
      toast(`Saved Home Station location (${lat}, ${lon}) for Local CPR ADS-B & overnight pins`);
    } catch (e) {
      toast(`Could not save location: ${e.message}`, true);
    }
  });

  async function startScan() {
    const lat = parseFloat($('in-lat').value);
    const lon = parseFloat($('in-lon').value);
    const body = {
      profile: state.selectedProfile,
      lna_db: parseInt($('in-lna').value, 10),
      vga_db: parseInt($('in-vga').value, 10),
      amp: $('in-amp').checked,
      record_sweeps: $('in-rec').checked,
      keep_awake: $('in-awake').checked,
      demo: $('in-demo').checked,
    };
    if (!Number.isNaN(lat) && !Number.isNaN(lon)) {
      body.home_lat = lat; body.home_lon = lon;
      state.map.centerLat = lat; state.map.centerLon = lon;
    }
    try {
      const res = await apiPost('/api/scan/start', body);
      toast(res.message || 'Overnight scan started');
    } catch (e) {
      toast(e.message, true);
    }
  }

  async function stopScan() {
    try {
      const res = await apiPost('/api/scan/stop');
      toast(res.message || 'Scan stopped');
      await loadSessions();
      const latest = state.sessions.find((s) => s.kind === 'desktop');
      if (latest) await loadReviewPath(latest.path);
    } catch (e) {
      toast(e.message, true);
    }
  }

  $('btn-start').addEventListener('click', startScan);
  $('btn-top-start').addEventListener('click', startScan);
  $('btn-stop').addEventListener('click', stopScan);
  $('btn-top-stop').addEventListener('click', stopScan);
  $('btn-reset-peak').addEventListener('click', () => { state.peakHold = []; drawSpectrum(); });
  $('btn-probe').addEventListener('click', async () => {
    try { const p = await apiPost('/api/hackrf/probe'); toast(p.summary); } catch (e) { toast(e.message, true); }
  });

  // ---- Listen (NFM/AM Audio) + SignalClassifier ("Looks Like") + Bookmarks ----
  function jumpToListen(mhz) {
    if (!Number.isFinite(mhz) || mhz <= 0) return;
    $('in-listen-freq').value = mhz.toFixed(4);
    $('in-listen-mode').value = (mhz >= 108 && mhz <= 137) ? 'am' : 'nfm12';
    switchView('spectrum');
    toast(`Tuned Listen console to ${mhz.toFixed(4)} MHz — click ▶ Listen or 🔍 Looks Like`);
  }

  function renderBookmarks() {
    const wrap = $('listen-bookmarks');
    const bms = state.annotations.bookmarks || [];
    wrap.innerHTML = bms.map((b) => `
      <button class="bm-chip" data-bm-f="${b.freq_mhz}" data-bm-am="${b.am ? '1' : '0'}">
        <span class="mono cyan">${Number(b.freq_mhz).toFixed(3)}</span> ${esc(b.label)}
      </button>
    `).join('');
    wrap.querySelectorAll('[data-bm-f]').forEach((btn) => {
      btn.addEventListener('click', () => {
        $('in-listen-freq').value = Number(btn.dataset.bmF).toFixed(4);
        $('in-listen-mode').value = btn.dataset.bmAm === '1' ? 'am' : 'nfm12';
      });
    });
  }

  async function pollListenOnce() {
    try {
      const st = await apiGet('/api/listen/status');
      renderListenStatus(st);
    } catch (_) {}
  }

  function renderListenStatus(st) {
    if (!st) return;
    $('badge-listen').classList.toggle('hidden', !st.active);
    $('btn-listen-start').classList.toggle('hidden', st.active);
    $('btn-listen-stop').classList.toggle('hidden', !st.active);
    $('listen-msg').textContent = st.message || 'Idle';

    const pct = Math.max(0, Math.min(100, ((st.level_db + 95) / 85) * 100));
    const sqPct = Math.max(0, Math.min(100, ((st.squelch_db + 95) / 85) * 100));
    $('smeter-fill').style.width = `${pct.toFixed(1)}%`;
    $('smeter-sq-mark').style.left = `${sqPct.toFixed(1)}%`;
    $('smeter-lbl').textContent = `${st.level_db.toFixed(1)} dB · ${st.active ? (st.squelch_open ? 'OPEN 🔊' : 'SQUELCHED') : 'IDLE'}`;

    // Draw rolling signal strength sparkline
    const cv = $('cv-listen-hist');
    if (cv && cv.clientWidth > 0) {
      const dpr = window.devicePixelRatio || 1;
      const w = cv.clientWidth, h = 58;
      if (cv.width !== Math.round(w * dpr)) { cv.width = Math.round(w * dpr); cv.height = Math.round(h * dpr); }
      const ctx = cv.getContext('2d');
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.fillStyle = '#05090E';
      ctx.fillRect(0, 0, w, h);
      const sqY = h - Math.max(0, Math.min(1, (st.squelch_db + 95) / 85)) * h;
      ctx.strokeStyle = 'rgba(255, 198, 109, 0.45)';
      ctx.setLineDash([4, 4]); ctx.lineWidth = 1;
      ctx.beginPath(); ctx.moveTo(0, sqY); ctx.lineTo(w, sqY); ctx.stroke(); ctx.setLineDash([]);
      const hist = st.history || [];
      if (hist.length > 1) {
        ctx.strokeStyle = '#55E0C3'; ctx.lineWidth = 1.6;
        ctx.beginPath();
        hist.forEach((pt, i) => {
          const x = (i / (hist.length - 1)) * w;
          const y = h - Math.max(0, Math.min(1, (pt[1] + 95) / 85)) * h;
          if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
        });
        ctx.stroke();
      }
    }

    const clsBox = $('classify-box');
    if (st.classification) {
      const c = st.classification;
      clsBox.classList.remove('hidden');
      clsBox.innerHTML = `<strong>Signal Classifier (“Looks Like”):</strong> <span class="cyan">${esc(c.display)}</span> (${Math.round(c.confidence * 100)}% conf · SNR ${c.snr_db} dB · ±${Math.round(c.freq_dev_hz)} Hz dev${c.symbol_rate ? ` · ${Math.round(c.symbol_rate)} baud` : ''})<div class="muted" style="font-size:11px;margin-top:2px">${esc(c.detail)}</div>`;
    } else {
      clsBox.classList.add('hidden');
    }
  }

  $('in-squelch').addEventListener('input', (e) => {
    $('val-squelch').textContent = `${e.target.value} dB`;
    apiPost('/api/listen/squelch', { squelch_db: parseFloat(e.target.value) }).catch(() => {});
  });

  $('btn-listen-start').addEventListener('click', async () => {
    const mhz = parseFloat($('in-listen-freq').value);
    if (Number.isNaN(mhz) || mhz < 1 || mhz > 5999) return toast('Enter a valid frequency between 1 and 5999 MHz', true);
    const mode = $('in-listen-mode').value;
    try {
      const res = await apiPost('/api/listen/start', {
        freq_mhz: mhz,
        am: mode === 'am',
        bw_hz: mode === 'nfm25' ? 25000 : 12500,
        squelch_db: parseFloat($('in-squelch').value),
      });
      renderListenStatus(res.listen);
      toast(res.message);
    } catch (e) { toast(e.message, true); }
  });

  $('btn-listen-stop').addEventListener('click', async () => {
    try {
      const res = await apiPost('/api/listen/stop');
      renderListenStatus(res.listen);
      toast(res.message);
    } catch (e) { toast(e.message, true); }
  });

  $('btn-listen-classify').addEventListener('click', async () => {
    const mhz = parseFloat($('in-listen-freq').value);
    const mode = $('in-listen-mode').value;
    try {
      toast(`Capturing IQ around ${mhz.toFixed(4)} MHz for Signal Classification…`);
      const res = await apiPost('/api/listen/classify', { freq_mhz: mhz, bw_hz: mode === 'nfm25' ? 25000 : 12500 });
      renderListenStatus(res.listen);
      toast(`Classified: ${res.listen.classification?.display || 'Done'}`);
    } catch (e) { toast(e.message, true); }
  });

  $('btn-listen-bm').addEventListener('click', async () => {
    const mhz = parseFloat($('in-listen-freq').value);
    if (Number.isNaN(mhz)) return;
    const am = $('in-listen-mode').value === 'am';
    try {
      const res = await apiPost('/api/annotations/bookmark', { freq_mhz: mhz, label: `${mhz.toFixed(4)} MHz ${am ? 'AM' : 'NFM'}`, am });
      applyAnnotations(res.annotations);
      toast(`Updated bookmark for ${mhz.toFixed(4)} MHz`);
    } catch (e) { toast(e.message, true); }
  });

  $('btn-listen-iq').addEventListener('click', async () => {
    try {
      const res = await apiPost('/api/listen/save-iq');
      toast(res.message);
    } catch (e) { toast(e.message, true); }
  });

  // ---- Spectrum & Waterfall Canvas (Retina Crisp + Click-to-Tune!) ----
  function bandHint(mhz) {
    if (mhz >= 108 && mhz <= 137) return 'Airband AM';
    if (mhz >= 148 && mhz <= 174) return 'VHF Land Mobile';
    if (mhz >= 400 && mhz <= 440) return '400 MHz Police/Gov';
    if (mhz >= 470 && mhz <= 490) return 'UHF CB';
    if (mhz >= 758 && mhz <= 960) return 'Cellular / 915 ISM';
    if (mhz >= 1085 && mhz <= 1095) return '1090 MHz ADS-B';
    if (mhz >= 1215 && mhz <= 1400) return 'L-Band Radar / Video';
    if (mhz >= 1805 && mhz <= 2170) return 'Cellular 1800/2100';
    if (mhz >= 2400 && mhz <= 2500) return '2.4 GHz Drone / Wi-Fi / BLE';
    if (mhz >= 2700 && mhz <= 3500) return 'S-Band Radar / DEW';
    if (mhz >= 5250 && mhz <= 5650) return 'C-Band Radar / 5 GHz';
    if (mhz >= 5640 && mhz <= 5940) return '5.8 GHz FPV / Drone';
    return 'RF Spectrum';
  }

  function colorForDb(db) {
    const t = Math.max(0, Math.min(1, (db + 100) / 70));
    if (t < 0.35) {
      const u = t / 0.35;
      return [Math.round(8 + 18 * u), Math.round(18 + 65 * u), Math.round(36 + 115 * u)];
    } else if (t < 0.7) {
      const u = (t - 0.35) / 0.35;
      return [Math.round(26 + 59 * u), Math.round(83 + 141 * u), Math.round(151 + 44 * u)];
    } else {
      const u = (t - 0.7) / 0.3;
      return [Math.round(85 + 170 * u), Math.round(224 - 110 * u), Math.round(195 - 115 * u)];
    }
  }

  function drawSpectrum() {
    const cv = $('cv-spectrum');
    const wf = $('cv-waterfall');
    const dpr = window.devicePixelRatio || 1;
    const w = cv.clientWidth || 720;
    const h = 190;
    if (cv.width !== Math.round(w * dpr)) { cv.width = Math.round(w * dpr); cv.height = Math.round(h * dpr); }
    if (wf.width !== w) wf.width = w;
    const ctx = cv.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    ctx.fillStyle = '#05090E';
    ctx.fillRect(0, 0, w, h);

    ctx.strokeStyle = 'rgba(28, 45, 64, 0.7)';
    ctx.lineWidth = 1;
    ctx.font = '10px ui-monospace, Menlo, monospace';
    ctx.fillStyle = '#6B829B';
    for (let db = -90; db <= -30; db += 15) {
      const y = h - ((db + 105) / 85) * h;
      ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke();
      ctx.fillText(`${db} dB`, 6, y - 3);
    }

    const row = state.waterfallRows[0];
    if (row && row.length > 1) {
      const xStep = w / (row.length - 1);
      if (state.peakHold.length === row.length) {
        ctx.strokeStyle = 'rgba(255, 198, 109, 0.55)';
        ctx.lineWidth = 1.2;
        ctx.beginPath();
        for (let i = 0; i < row.length; i++) {
          const x = i * xStep;
          const y = h - Math.max(0, Math.min(1, (state.peakHold[i] + 105) / 85)) * h;
          if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
        }
        ctx.stroke();
      }
      ctx.beginPath();
      for (let i = 0; i < row.length; i++) {
        const x = i * xStep;
        const y = h - Math.max(0, Math.min(1, (row[i] + 105) / 85)) * h;
        if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
      }
      ctx.strokeStyle = '#55E0C3';
      ctx.lineWidth = 1.6;
      ctx.stroke();
      ctx.lineTo(w, h); ctx.lineTo(0, h); ctx.closePath();
      const grad = ctx.createLinearGradient(0, 0, 0, h);
      grad.addColorStop(0, 'rgba(85, 224, 195, 0.28)');
      grad.addColorStop(1, 'rgba(85, 224, 195, 0.02)');
      ctx.fillStyle = grad;
      ctx.fill();
    } else {
      ctx.fillStyle = '#6B829B';
      ctx.font = '12.5px sans-serif';
      ctx.fillText('Start an overnight scan, Simulation Mode, or click "Replay Waterfall" on any saved session in Captures & Diff', 18, h / 2);
    }

    const wctx = wf.getContext('2d');
    const wh = wf.height;
    wctx.fillStyle = '#05090E';
    wctx.fillRect(0, 0, w, wh);
    const rows = state.waterfallRows;
    if (rows.length > 0 && rows[0].length > 1) {
      const rowH = Math.max(2, Math.floor(wh / 100));
      const img = wctx.createImageData(w, Math.min(wh, rows.length * rowH));
      const d = img.data;
      const nBins = rows[0].length;
      for (let r = 0; r < rows.length && r * rowH < wh; r++) {
        const line = rows[r];
        for (let x = 0; x < w; x++) {
          const bi = Math.min(nBins - 1, Math.floor((x / w) * nBins));
          const [cr, cg, cb] = colorForDb(line[bi]);
          for (let dy = 0; dy < rowH && r * rowH + dy < wh; dy++) {
            const idx = ((r * rowH + dy) * w + x) * 4;
            d[idx] = cr; d[idx + 1] = cg; d[idx + 2] = cb; d[idx + 3] = 255;
          }
        }
      }
      wctx.putImageData(img, 0, 0);
    }
  }

  $('cv-spectrum').addEventListener('mousemove', (e) => {
    const freqs = state.lastSpecFreqs, row = state.waterfallRows[0];
    if (!freqs.length || !row) return;
    const rect = e.target.getBoundingClientRect();
    const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
    const idx = Math.min(freqs.length - 1, Math.floor(frac * freqs.length));
    $('spec-cursor').textContent = `${freqs[idx].toFixed(2)} MHz · ${row[idx].toFixed(1)} dB · ${bandHint(freqs[idx])}`;
  });
  $('cv-spectrum').addEventListener('click', (e) => {
    const freqs = state.lastSpecFreqs;
    if (!freqs.length) return;
    const rect = e.target.getBoundingClientRect();
    const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
    const f = freqs[Math.min(freqs.length - 1, Math.floor(frac * freqs.length))];
    $('in-listen-freq').value = f.toFixed(4);
    toast(`Set Listen frequency to ${f.toFixed(4)} MHz`);
  });

  // ---- 60 FPS HiDPI Retina Capture Map + My Location + Events + Heatmap + Playback + Diff ----
  function setupMapResizeObserver() {
    const wrap = $('map-canvas-wrap');
    if (typeof ResizeObserver !== 'undefined' && wrap) {
      new ResizeObserver(() => {
        if ($('view-map').classList.contains('active')) resizeMapCanvas();
      }).observe(wrap);
    }
  }

  function combinedAircraft() {
    const src = $('map-source')?.value || 'auto';
    let list;
    if (src === 'live') list = state.live?.aircraft || [];
    else if (src === 'review') list = state.review?.aircraft || [];
    else if (state.live?.status?.running) list = state.live?.aircraft || [];
    else list = state.review?.aircraft?.length ? state.review.aircraft : (state.live?.aircraft || []);
    if (state.map.pbUntilT > 0) {
      return list.filter((a) => !a.first_seen || a.first_seen <= state.map.pbUntilT);
    }
    return list;
  }

  function combinedTracks() {
    if (!state.map.showTracks) return [];
    const src = $('map-source')?.value || 'auto';
    if (src === 'live' || (src === 'auto' && state.live?.status?.running)) return [];
    return state.review?.tracks || [];
  }

  function latLonToWorldPx(lat, lon, zoom) {
    const scale = 256 * Math.pow(2, zoom);
    const x = ((lon + 180) / 360) * scale;
    const sinLat = Math.sin((Math.max(-85, Math.min(85, lat)) * Math.PI) / 180);
    const y = (0.5 - Math.log((1 + sinLat) / (1 - sinLat)) / (4 * Math.PI)) * scale;
    return [x, y];
  }

  function worldPxToLatLon(wx, wy, zoom) {
    const scale = 256 * Math.pow(2, zoom);
    const lon = (wx / scale) * 360 - 180;
    const n = Math.PI - (2 * Math.PI * wy) / scale;
    const lat = (180 / Math.PI) * Math.atan(0.5 * (Math.exp(n) - Math.exp(-n)));
    return [lat, lon];
  }

  function periodSinceEpoch() {
    const p = state.map.period;
    const now = Date.now() / 1000;
    if (p === '12h') return now - 12 * 3600;
    if (p === '24h') return now - 24 * 3600;
    if (p === '7d') return now - 7 * 86400;
    return 0;
  }

  function viewportBounds() {
    const w = state.map.cssW || 900, h = state.map.cssH || 600;
    const [cx, cy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, state.map.zoom);
    const padX = w * 0.9, padY = h * 0.9;
    const [maxLat, minLon] = worldPxToLatLon(cx - padX, cy - padY, state.map.zoom);
    const [minLat, maxLon] = worldPxToLatLon(cx + padX, cy + padY, state.map.zoom);
    return {
      minLat: Math.max(-85, Math.min(minLat, maxLat)),
      maxLat: Math.min(85, Math.max(minLat, maxLat)),
      minLon: Math.max(-180, Math.min(minLon, maxLon)),
      maxLon: Math.min(180, Math.max(minLon, maxLon)),
    };
  }

  function resizeMapCanvas() {
    const wrap = $('map-canvas-wrap');
    const cv = $('cv-map');
    if (!wrap || !cv) return;
    const rect = wrap.getBoundingClientRect();
    const w = Math.max(300, Math.floor(rect.width));
    const h = Math.max(260, Math.floor(rect.height));
    const dpr = window.devicePixelRatio || 1;
    state.map.cssW = w;
    state.map.cssH = h;
    const pw = Math.round(w * dpr), ph = Math.round(h * dpr);
    if (cv.width !== pw || cv.height !== ph) {
      cv.width = pw;
      cv.height = ph;
    }
    scheduleMapDraw();
  }

  function stepMapAnimation() {
    state.map.rafPending = false;
    let keepAnimating = false;

    // 1. Smooth fly-to center animation (for My Location / Locate from Devices)
    if (state.map.targetCenterLat != null && state.map.targetCenterLon != null) {
      const dLat = state.map.targetCenterLat - state.map.centerLat;
      const dLon = state.map.targetCenterLon - state.map.centerLon;
      if (Math.abs(dLat) > 1e-6 || Math.abs(dLon) > 1e-6) {
        state.map.centerLat += dLat * 0.24;
        state.map.centerLon += dLon * 0.24;
        keepAnimating = true;
      } else {
        state.map.centerLat = state.map.targetCenterLat;
        state.map.centerLon = state.map.targetCenterLon;
        state.map.targetCenterLat = null;
        state.map.targetCenterLon = null;
      }
    }

    // 2. Smooth exponential zoom easing anchored to mouse cursor
    const dz = state.map.targetZoom - state.map.zoom;
    if (Math.abs(dz) > 0.004) {
      const w = state.map.cssW || 900, h = state.map.cssH || 600;
      const useAnchor = state.map.zoomAnchorX != null && state.map.targetCenterLat == null;
      const ax = useAnchor ? state.map.zoomAnchorX : w * 0.5;
      const ay = useAnchor ? state.map.zoomAnchorY : h * 0.5;
      let anchorLat = state.map.centerLat, anchorLon = state.map.centerLon;
      if (useAnchor) {
        const [oldCx, oldCy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, state.map.zoom);
        [anchorLat, anchorLon] = worldPxToLatLon(oldCx + (ax - w * 0.5), oldCy + (ay - h * 0.5), state.map.zoom);
      }

      state.map.zoom += dz * 0.28;
      if (Math.abs(state.map.targetZoom - state.map.zoom) <= 0.005) state.map.zoom = state.map.targetZoom;

      if (useAnchor) {
        const [newAx, newAy] = latLonToWorldPx(anchorLat, anchorLon, state.map.zoom);
        const [nLat, nLon] = worldPxToLatLon(newAx - (ax - w * 0.5), newAy - (ay - h * 0.5), state.map.zoom);
        state.map.centerLat = Math.max(-85, Math.min(85, nLat));
        state.map.centerLon = nLon;
      }

      const nextTier = resolveZoomTier(state.map.zoom, state.map.zoomTier);
      if (nextTier !== state.map.zoomTier) {
        state.map.zoomTier = nextTier;
        scheduleClusterFetch(60);
      }
      keepAnimating = true;
    }

    // 3. Smooth momentum pan glide
    if (!state.map.dragging && (Math.abs(state.map.velX) > 0.25 || Math.abs(state.map.velY) > 0.25)) {
      const [cx, cy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, state.map.zoom);
      const [nLat, nLon] = worldPxToLatLon(cx - state.map.velX, cy - state.map.velY, state.map.zoom);
      state.map.centerLat = Math.max(-85, Math.min(85, nLat));
      state.map.centerLon = nLon;
      state.map.velX *= 0.86;
      state.map.velY *= 0.86;
      if (Math.abs(state.map.velX) <= 0.25 && Math.abs(state.map.velY) <= 0.25) {
        state.map.velX = 0; state.map.velY = 0;
        scheduleClusterFetch(40);
      } else {
        keepAnimating = true;
      }
    }

    drawMap();
    if (keepAnimating) scheduleMapDraw();
  }

  function scheduleMapDraw() {
    if (state.map.rafPending) return;
    state.map.rafPending = true;
    requestAnimationFrame(stepMapAnimation);
  }

  function scheduleClusterFetch(delayMs = 70) {
    clearTimeout(state.map.clusterTimer);
    state.map.clusterTimer = setTimeout(() => fetchViewportClusters(false), delayMs);
  }

  async function fetchViewportClusters(immediate = false) {
    if (state.map.clusterAbort) state.map.clusterAbort.abort();
    const ctrl = new AbortController();
    state.map.clusterAbort = ctrl;
    const zTier = resolveZoomTier(state.map.zoom, state.map.zoomTier);
    state.map.zoomTier = zTier;
    const src = $('map-source').value;
    const b = viewportBounds();
    const since = periodSinceEpoch();
    const until = state.map.pbUntilT;
    const url = `/api/map/clusters?zoom=${zTier}&source=${src}&threats=${state.map.threatsOnly ? 1 : 0}&hideMine=${state.map.hideMine ? 1 : 0}` +
      (since > 0 ? `&since=${Math.floor(since)}` : '') +
      (until > 0 ? `&until=${Math.floor(until)}` : '') +
      `&minLat=${b.minLat.toFixed(5)}&maxLat=${b.maxLat.toFixed(5)}&minLon=${b.minLon.toFixed(5)}&maxLon=${b.maxLon.toFixed(5)}`;
    try {
      state.map.clusters = await apiGet(url, ctrl.signal);
      scheduleMapDraw();
    } catch (err) {
      if (err.name !== 'AbortError' && immediate) scheduleMapDraw();
    }
  }

  function fitMapBounds() {
    const b = state.review?.bounds;
    if (b) {
      state.map.targetCenterLat = null; state.map.targetCenterLon = null;
      state.map.centerLat = (b.min_lat + b.max_lat) / 2;
      state.map.centerLon = (b.min_lon + b.max_lon) / 2;
      const span = Math.max(b.max_lat - b.min_lat, b.max_lon - b.min_lon, 0.002);
      const z = Math.max(4, Math.min(17, Math.log2(220 / (span * 111))));
      state.map.zoom = z; state.map.targetZoom = z;
      state.map.zoomTier = Math.floor(z);
      fetchViewportClusters(true);
      return;
    }
    const acs = combinedAircraft().filter((a) => a.lat != null && a.lon != null);
    if (acs.length) {
      flyMapTo(acs[0].lat, acs[0].lon, 11);
    } else if (state.myLocation) {
      flyMapTo(state.myLocation.lat, state.myLocation.lon, 15);
    }
  }

  function getTile(z, x, y, offlineOnly) {
    const maxT = 1 << z;
    const wx = ((x % maxT) + maxT) % maxT;
    if (y < 0 || y >= maxT) return null;
    const key = `${z}/${wx}/${y}/${offlineOnly ? 1 : 0}`;
    if (state.map.tileCache.has(key)) return state.map.tileCache.get(key);
    const img = new Image();
    img.decoding = 'async';
    img.onload = () => scheduleMapDraw();
    img.src = `/api/tiles/${z}/${wx}/${y}.png${offlineOnly ? '?offline=1' : ''}`;
    state.map.tileCache.set(key, img);
    if (state.map.tileCache.size > 380) {
      const first = state.map.tileCache.keys().next().value;
      state.map.tileCache.delete(first);
    }
    return img;
  }

  function pinColor(item) {
    if (item.threat) return '#FF5A70';
    if (item.layer === 'AIRCRAFT') return '#38BDF8';
    if (item.layer === 'WIFI') return '#818CF8';
    if (item.layer === 'CELL') return '#FBBF24';
    return '#55E0C3';
  }

  function drawMap() {
    const cv = $('cv-map');
    const ctx = cv.getContext('2d', { alpha: false });
    const dpr = window.devicePixelRatio || 1;
    const w = state.map.cssW || 900, h = state.map.cssH || 600;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    ctx.fillStyle = '#070D15';
    ctx.fillRect(0, 0, w, h);

    const zoom = state.map.zoom;
    const zInt = Math.max(2, Math.min(19, Math.round(zoom)));
    const scale = 256 * Math.pow(2, zoom);
    const [cx, cy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, zoom);
    const halfW = w * 0.5, halfH = h * 0.5;
    const tileScale = Math.pow(2, zoom - zInt);
    const tSize = 256 * tileScale;
    const cxZ = cx / tileScale;
    const cyZ = cy / tileScale;
    const tx0 = Math.floor((cxZ - halfW / tileScale) / 256) - 1;
    const tx1 = Math.ceil((cxZ + halfW / tileScale) / 256) + 1;
    const ty0 = Math.floor((cyZ - halfH / tileScale) / 256) - 1;
    const ty1 = Math.ceil((cyZ + halfH / tileScale) / 256) + 1;

    // 1. Pre-darkened GPU blitted OSM tiles
    let drawnTiles = 0;
    for (let tx = tx0; tx <= tx1; tx++) {
      const sx = halfW + (tx * 256 - cxZ) * tileScale;
      for (let ty = ty0; ty <= ty1; ty++) {
        const img = getTile(zInt, tx, ty, state.map.offlineMode);
        if (img && img.complete && img.naturalWidth > 0) {
          const sy = halfH + (ty * 256 - cyZ) * tileScale;
          ctx.drawImage(img, sx, sy, tSize + 0.6, tSize + 0.6);
          drawnTiles++;
        }
      }
    }
    if (drawnTiles === 0) {
      ctx.strokeStyle = 'rgba(85, 224, 195, 0.08)';
      ctx.lineWidth = 1;
      for (let gx = halfW % 64; gx < w; gx += 64) { ctx.beginPath(); ctx.moveTo(gx, 0); ctx.lineTo(gx, h); ctx.stroke(); }
      for (let gy = halfH % 64; gy < h; gy += 64) { ctx.beginPath(); ctx.moveTo(0, gy); ctx.lineTo(w, gy); ctx.stroke(); }
    }

    const inv360 = scale / 360;
    const piOver180 = Math.PI / 180;
    const inv4Pi = 1 / (4 * Math.PI);
    const projX = (lon) => halfW + ((lon + 180) * inv360 - cx);
    const projY = (lat) => {
      const s = Math.sin(lat * piOver180);
      return halfH + ((0.5 - Math.log((1 + s) / (1 - s)) * inv4Pi) * scale - cy);
    };

    const singles = state.map.clusters.singles || [];
    const clusters = state.map.clusters.clusters || [];
    const events = state.map.showEvents ? (state.map.clusters.events || []) : [];
    const acs = combinedAircraft();
    const renderedAirIcaos = new Set(acs.filter((a) => a.lat != null && a.lon != null).map((a) => a.icao));

    // 2. Optional RF Capture Density Heatmap Glow!
    if (state.map.showHeatmap) {
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      for (const c of clusters) {
        const sx = projX(c.lon), sy = projY(c.lat);
        if (sx < -80 || sx > w + 80 || sy < -80 || sy > h + 80) continue;
        const r = Math.min(72, 22 + Math.log2(c.count + 1) * 9);
        const g = ctx.createRadialGradient(sx, sy, 2, sx, sy, r);
        const hot = c.threats > 0;
        g.addColorStop(0, hot ? 'rgba(255, 90, 112, 0.32)' : 'rgba(85, 224, 195, 0.24)');
        g.addColorStop(0.55, hot ? 'rgba(255, 198, 109, 0.14)' : 'rgba(56, 189, 248, 0.10)');
        g.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = g;
        ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2); ctx.fill();
      }
      for (const m of singles) {
        const sx = projX(m.lon), sy = projY(m.lat);
        if (sx < -40 || sx > w + 40 || sy < -40 || sy > h + 40) continue;
        const r = m.threat ? 30 : 20;
        const g = ctx.createRadialGradient(sx, sy, 1, sx, sy, r);
        g.addColorStop(0, m.threat ? 'rgba(255, 90, 112, 0.25)' : 'rgba(85, 224, 195, 0.15)');
        g.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = g;
        ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2); ctx.fill();
      }
      ctx.restore();
    }

    // 3. Walk tracks (crisp glowing dual-pass cyan stroke)
    const tracks = combinedTracks();
    if (tracks.length > 0) {
      ctx.strokeStyle = 'rgba(85, 224, 195, 0.38)';
      ctx.lineWidth = 2.0;
      ctx.beginPath();
      for (let s = 0; s < tracks.length; s++) {
        const seg = tracks[s];
        if (seg.length < 2) continue;
        for (let i = 0; i < seg.length; i++) {
          const sx = projX(seg[i][1]), sy = projY(seg[i][0]);
          if (i === 0) ctx.moveTo(sx, sy); else ctx.lineTo(sx, sy);
        }
      }
      ctx.stroke();
    }

    // 4. Visual Walk Diff Overlay mode (if active from Captures & Diff!)
    const diff = state.map.diffOverlay;
    if (diff) {
      const drawSet = (arr, fill, stroke, r, dashed = false) => {
        ctx.fillStyle = fill; ctx.strokeStyle = stroke; ctx.lineWidth = 1.5;
        if (dashed) ctx.setLineDash([2, 2]);
        for (const m of arr) {
          if (!m.lat && !m.lon) continue;
          const sx = projX(m.lon), sy = projY(m.lat);
          if (sx < -20 || sx > w + 20 || sy < -20 || sy > h + 20) continue;
          ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2); ctx.fill(); ctx.stroke();
        }
        if (dashed) ctx.setLineDash([]);
      };
      drawSet(diff.removed || [], 'rgba(130,155,181,0.22)', '#829BB5', 4.5, true);
      drawSet(diff.persistent || [], 'rgba(85,224,195,0.45)', '#05090E', 4.2);
      drawSet(diff.added || [], '#E879F9', '#FFFFFF', 6.5);
    } else {
      // 5. Selected item 2D trilateration uncertainty circle + dashed bearing rays
      const sel = state.map.selectedItem;
      if (sel && (sel.lat !== 0 || sel.lon !== 0)) {
        const sx = projX(sel.lon), sy = projY(sel.lat);
        if (sel.radius_m > 0) {
          const mPerPx = (156543.03392 * Math.cos(state.map.centerLat * piOver180)) / Math.pow(2, zoom);
          const rPx = Math.max(8, Math.min(260, sel.radius_m / mPerPx));
          ctx.beginPath(); ctx.arc(sx, sy, rPx, 0, Math.PI * 2);
          ctx.fillStyle = sel.threat ? 'rgba(255, 90, 112, 0.14)' : 'rgba(85, 224, 195, 0.14)';
          ctx.fill();
          ctx.strokeStyle = sel.threat ? 'rgba(255, 90, 112, 0.8)' : 'rgba(85, 224, 195, 0.8)';
          ctx.setLineDash([4, 4]); ctx.lineWidth = 1.6; ctx.stroke(); ctx.setLineDash([]);
        }
        if (sel.readings && sel.readings.length >= 2) {
          ctx.strokeStyle = sel.threat ? 'rgba(255, 198, 109, 0.6)' : 'rgba(85, 224, 195, 0.55)';
          ctx.setLineDash([3, 4]); ctx.lineWidth = 1.25;
          ctx.beginPath();
          for (const r of sel.readings.slice(0, 8)) {
            ctx.moveTo(projX(r.lon), projY(r.lat)); ctx.lineTo(sx, sy);
          }
          ctx.stroke(); ctx.setLineDash([]);
          ctx.fillStyle = '#FFC66D';
          for (const r of sel.readings.slice(0, 8)) {
            ctx.beginPath(); ctx.arc(projX(r.lon), projY(r.lat), 2.7, 0, Math.PI * 2); ctx.fill();
          }
        }
      }

      // 6. Non-threat single pins (skip AIRCRAFT pins already drawn as rotated plane icons so aircraft never duplicate!)
      const selKey = sel?.key || null;
      ctx.lineWidth = 1.25;
      for (let i = 0; i < singles.length; i++) {
        const m = singles[i];
        if (m.threat || m.key === selKey) continue;
        if (m.layer === 'AIRCRAFT' && renderedAirIcaos.has((m.key || '').split('|')[1])) continue;
        const sx = projX(m.lon), sy = projY(m.lat);
        if (sx < -16 || sx > w + 16 || sy < -16 || sy > h + 16) continue;
        ctx.beginPath(); ctx.arc(sx, sy, 4.3, 0, Math.PI * 2);
        ctx.fillStyle = pinColor(m); ctx.fill();
        ctx.strokeStyle = '#05090E'; ctx.stroke();
      }

      // 7. Earth-locked clusters (sleek glass ring + crisp count)
      ctx.font = '700 11px ui-monospace, Menlo, monospace';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      for (let i = 0; i < clusters.length; i++) {
        const c = clusters[i];
        const sx = projX(c.lon), sy = projY(c.lat);
        if (sx < -28 || sx > w + 28 || sy < -28 || sy > h + 28) continue;
        const r = Math.min(22, 11.5 + Math.log2(c.count) * 2.3);
        ctx.beginPath(); ctx.arc(sx, sy, r + 3, 0, Math.PI * 2);
        ctx.fillStyle = c.threats > 0 ? 'rgba(255, 90, 112, 0.2)' : 'rgba(85, 224, 195, 0.16)';
        ctx.fill();
        ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2);
        ctx.fillStyle = c.threats > 0 ? 'rgba(225, 62, 85, 0.92)' : 'rgba(15, 36, 52, 0.94)';
        ctx.fill();
        ctx.strokeStyle = c.threats > 0 ? '#FFD0D6' : '#55E0C3';
        ctx.lineWidth = 1.6; ctx.stroke();
        ctx.fillStyle = '#FFFFFF';
        ctx.fillText(String(c.count), sx, sy + 0.5);
      }

      // 8. Positioned RF/Alert Event Diamonds (Android Map parity!)
      for (let i = 0; i < events.length; i++) {
        const e = events[i];
        const sx = projX(e.lon), sy = projY(e.lat);
        if (sx < -16 || sx > w + 16 || sy < -16 || sy > h + 16) continue;
        const rad = e.tier === 'LOUD' ? 7.5 : 6.0;
        ctx.beginPath();
        ctx.moveTo(sx, sy - rad); ctx.lineTo(sx + rad, sy); ctx.lineTo(sx, sy + rad); ctx.lineTo(sx - rad, sy);
        ctx.closePath();
        ctx.fillStyle = e.tier === 'LOUD' ? '#FF5A70' : (e.tier === 'NOTIFY' ? '#FFC66D' : '#64748B');
        ctx.fill();
        ctx.strokeStyle = '#05090E'; ctx.lineWidth = 1.3; ctx.stroke();
      }

      // 9. Threat & Selected pins ALWAYS on top with subtle glow
      for (let i = 0; i < singles.length; i++) {
        const m = singles[i];
        if (!m.threat && m.key !== selKey) continue;
        if (m.layer === 'AIRCRAFT' && renderedAirIcaos.has((m.key || '').split('|')[1])) continue;
        const sx = projX(m.lon), sy = projY(m.lat);
        if (sx < -18 || sx > w + 18 || sy < -18 || sy > h + 18) continue;
        const isSel = m.key === selKey;
        if (m.threat) {
          ctx.beginPath(); ctx.arc(sx, sy, isSel ? 12 : 9.5, 0, Math.PI * 2);
          ctx.fillStyle = 'rgba(255, 90, 112, 0.24)'; ctx.fill();
        }
        ctx.beginPath(); ctx.arc(sx, sy, isSel ? 7.5 : 5.8, 0, Math.PI * 2);
        ctx.fillStyle = pinColor(m); ctx.fill();
        ctx.strokeStyle = isSel ? '#FFFFFF' : '#26080E';
        ctx.lineWidth = isSel ? 2.2 : 1.4; ctx.stroke();
      }
    }

    // 10. My Location / Home Station Reticle!
    if (state.myLocation) {
      const mx = projX(state.myLocation.lon), my = projY(state.myLocation.lat);
      if (mx > -30 && mx < w + 30 && my > -30 && my < h + 30) {
        ctx.beginPath(); ctx.arc(mx, my, 15, 0, Math.PI * 2);
        ctx.fillStyle = 'rgba(56, 189, 248, 0.16)'; ctx.fill();
        ctx.strokeStyle = 'rgba(56, 189, 248, 0.85)'; ctx.lineWidth = 1.5; ctx.stroke();
        ctx.beginPath(); ctx.arc(mx, my, 5, 0, Math.PI * 2);
        ctx.fillStyle = '#38BDF8'; ctx.fill();
        ctx.strokeStyle = '#FFFFFF'; ctx.lineWidth = 1.8; ctx.stroke();
      }
    }

    // 11. Rotated ADS-B Aircraft + Trails
    for (let i = 0; i < acs.length; i++) {
      const a = acs[i];
      if (a.lat == null || a.lon == null) continue;
      if (a.trail && a.trail.length > 1) {
        ctx.strokeStyle = a.role === 'POLICE' || a.circling ? 'rgba(255, 90, 112, 0.7)' : 'rgba(56, 189, 248, 0.6)';
        ctx.lineWidth = 1.8;
        ctx.beginPath();
        for (let k = 0; k < a.trail.length; k++) {
          const tx = projX(a.trail[k][1]), ty = projY(a.trail[k][0]);
          if (k === 0) ctx.moveTo(tx, ty); else ctx.lineTo(tx, ty);
        }
        ctx.stroke();
      }
      const sx = projX(a.lon), sy = projY(a.lat);
      const rad = ((a.heading_deg || 0) * piOver180);
      ctx.save();
      ctx.translate(sx, sy); ctx.rotate(rad);
      ctx.beginPath();
      ctx.moveTo(0, -10.5); ctx.lineTo(7.5, 8); ctx.lineTo(0, 4); ctx.lineTo(-7.5, 8); ctx.closePath();
      ctx.fillStyle = a.role === 'POLICE' || a.circling ? '#FF5A70' : '#38BDF8';
      ctx.fill(); ctx.strokeStyle = '#05090E'; ctx.lineWidth = 1.2; ctx.stroke();
      ctx.restore();
      ctx.font = '700 10.5px ui-monospace, Menlo, monospace';
      ctx.fillStyle = '#E0F2FE'; ctx.textAlign = 'left'; ctx.textBaseline = 'middle';
      ctx.fillText(a.callsign || a.icao, sx + 11, sy);
    }

    // 12. Crisp Map HUD: Dynamic Scale Bar + North Compass Badge (top-right / top-left)
    const mPerPx = (156543.03392 * Math.cos(state.map.centerLat * piOver180)) / Math.pow(2, zoom);
    const niceSteps = [10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000];
    let stepM = niceSteps[0];
    for (const s of niceSteps) if (s / mPerPx <= 125) stepM = s;
    const barPx = Math.max(24, stepM / mPerPx);
    const scaleLbl = stepM >= 1000 ? `${stepM / 1000} km` : `${stepM} m`;
    ctx.fillStyle = 'rgba(8, 14, 21, 0.78)';
    ctx.fillRect(10, 10, barPx + 18, 24);
    ctx.strokeStyle = '#55E0C3'; ctx.lineWidth = 2;
    ctx.beginPath(); ctx.moveTo(19, 28); ctx.lineTo(19, 23); ctx.moveTo(19, 28); ctx.lineTo(19 + barPx, 28); ctx.lineTo(19 + barPx, 23); ctx.stroke();
    ctx.font = '700 10px ui-monospace, Menlo, monospace';
    ctx.fillStyle = '#E6F0FA'; ctx.textAlign = 'left'; ctx.textBaseline = 'top';
    ctx.fillText(scaleLbl, 21, 13);

    // North Compass badge (top-right)
    const nx = w - 26, ny = 24;
    ctx.beginPath(); ctx.arc(nx, ny, 14, 0, Math.PI * 2);
    ctx.fillStyle = 'rgba(8, 14, 21, 0.82)'; ctx.fill();
    ctx.strokeStyle = 'rgba(85, 224, 195, 0.45)'; ctx.lineWidth = 1.2; ctx.stroke();
    ctx.fillStyle = '#FF5A70';
    ctx.beginPath(); ctx.moveTo(nx, ny - 9); ctx.lineTo(nx + 4, ny - 2); ctx.lineTo(nx - 4, ny - 2); ctx.closePath(); ctx.fill();
    ctx.font = '800 9px ui-monospace, Menlo, monospace';
    ctx.fillStyle = '#E6F0FA'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.fillText('N', nx, ny + 5);

    ctx.textAlign = 'left';
    const shownPinCount = singles.filter((m) => !(m.layer === 'AIRCRAFT' && renderedAirIcaos.has((m.key || '').split('|')[1]))).length;
    $('map-hud').textContent = `Z${zoom.toFixed(1)} · ${shownPinCount} pins · ${clusters.length} clusters · ${events.length} events · ${acs.length} air`;
  }

  function hitTestMap(mx, my) {
    const w = state.map.cssW || 900, h = state.map.cssH || 600;
    const [cx, cy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, state.map.zoom);
    const toScreen = (la, lo) => {
      const [px, py] = latLonToWorldPx(la, lo, state.map.zoom);
      return [w / 2 + (px - cx), h / 2 + (py - cy)];
    };
    const acs = combinedAircraft();
    const airIcaos = new Set(acs.filter((a) => a.lat != null && a.lon != null).map((a) => a.icao));
    for (const a of acs) {
      if (a.lat == null || a.lon == null) continue;
      const [sx, sy] = toScreen(a.lat, a.lon);
      if (Math.hypot(sx - mx, sy - my) <= 16) return { type: 'aircraft', item: a };
    }
    if (state.map.showEvents) {
      for (const ev of (state.map.clusters.events || [])) {
        const [sx, sy] = toScreen(ev.lat, ev.lon);
        if (Math.hypot(sx - mx, sy - my) <= 13) return { type: 'event', item: ev };
      }
    }
    let bestPin = null, bestD = 15;
    for (const m of (state.map.clusters.singles || [])) {
      if (m.layer === 'AIRCRAFT' && airIcaos.has((m.key || '').split('|')[1])) continue;
      const [sx, sy] = toScreen(m.lat, m.lon);
      const d = Math.hypot(sx - mx, sy - my);
      if (d < bestD || (d < 15 && m.threat && !bestPin?.threat)) { bestD = d; bestPin = m; }
    }
    if (bestPin) return { type: 'pin', item: bestPin };
    for (const c of (state.map.clusters.clusters || [])) {
      const [sx, sy] = toScreen(c.lat, c.lon);
      if (Math.hypot(sx - mx, sy - my) <= 22) return { type: 'cluster', item: c };
    }
    return null;
  }

  // Smooth pan with velocity inertia + cursor-anchored zoom + hover tooltip + cursor lat/lon readout
  const mapCv = $('cv-map');
  const mapTip = $('map-tooltip');

  mapCv.addEventListener('mousedown', (e) => {
    state.map.dragging = true;
    state.map.dragMoved = false;
    state.map.targetCenterLat = null; state.map.targetCenterLon = null;
    state.map.velX = 0; state.map.velY = 0;
    state.map.dragStartX = e.clientX; state.map.dragStartY = e.clientY;
    state.map.lastMoveX = e.clientX; state.map.lastMoveY = e.clientY;
    state.map.lastMoveTs = performance.now();
    state.map.dragStartLat = state.map.centerLat; state.map.dragStartLon = state.map.centerLon;
    mapTip.classList.add('hidden');
  });

  window.addEventListener('mousemove', (e) => {
    if (state.map.dragging) {
      const now = performance.now();
      const dt = Math.max(8, now - state.map.lastMoveTs);
      state.map.velX = state.map.velX * 0.4 + ((e.clientX - state.map.lastMoveX) * 16 / dt) * 0.6;
      state.map.velY = state.map.velY * 0.4 + ((e.clientY - state.map.lastMoveY) * 16 / dt) * 0.6;
      state.map.lastMoveX = e.clientX; state.map.lastMoveY = e.clientY; state.map.lastMoveTs = now;
      const dx = e.clientX - state.map.dragStartX, dy = e.clientY - state.map.dragStartY;
      if (Math.abs(dx) > 3 || Math.abs(dy) > 3) state.map.dragMoved = true;
      const [wx, wy] = latLonToWorldPx(state.map.dragStartLat, state.map.dragStartLon, state.map.zoom);
      const [nLat, nLon] = worldPxToLatLon(wx - dx, wy - dy, state.map.zoom);
      state.map.centerLat = Math.max(-85, Math.min(85, nLat));
      state.map.centerLon = nLon;
      scheduleMapDraw();
      return;
    }
    if (!$('view-map').classList.contains('active')) return;
    const rect = mapCv.getBoundingClientRect();
    const mx = e.clientX - rect.left, my = e.clientY - rect.top;
    if (mx < 0 || my < 0 || mx > rect.width || my > rect.height) { mapTip.classList.add('hidden'); return; }

    // Live cursor Lat/Lon readout
    const [cx, cy] = latLonToWorldPx(state.map.centerLat, state.map.centerLon, state.map.zoom);
    const [cLat, cLon] = worldPxToLatLon(cx + (mx - rect.width * 0.5), cy + (my - rect.height * 0.5), state.map.zoom);
    $('map-cursor-coords').textContent = `${cLat.toFixed(5)}, ${cLon.toFixed(5)}`;

    const hit = hitTestMap(mx, my);
    if (!hit) { mapTip.classList.add('hidden'); return; }
    if (hit.type === 'pin') {
      const m = hit.item;
      mapTip.innerHTML = `<div class="tt-title">${esc(m.label)}</div>` +
        `<div class="tt-sub">${esc(m.layer)} · ${esc(m.cat_short || '')} · ${m.rssi} dBm (${m.n || 1} hits)</div>` +
        `<div class="tt-time">Captured: ${esc(fmtCapturedRange(m.first_t, m.last_t))}</div>`;
    } else if (hit.type === 'event') {
      const ev = hit.item;
      mapTip.innerHTML = `<div class="tt-title">◆ [${esc(ev.tier)}] ${esc(ev.title)}</div>` +
        `<div class="tt-sub">${esc(ev.category)}${ev.freq_mhz > 0 ? ` · ${ev.freq_mhz.toFixed(2)} MHz` : ''} · ${Math.round(ev.strength_db)} dB</div>` +
        `<div class="tt-time">Captured: ${esc(fmtDateTimeSec(ev.t))}</div>`;
    } else if (hit.type === 'cluster') {
      const c = hit.item;
      mapTip.innerHTML = `<div class="tt-title">${c.count} devices here${c.threats ? ` (${c.threats} threats)` : ''}</div>` +
        `<div class="tt-sub">Top: ${esc(c.top_label)} · Click to inspect list</div>` +
        `<div class="tt-time">Window: ${esc(fmtCapturedRange(c.first_t, c.last_t))}</div>`;
    } else {
      const a = hit.item;
      mapTip.innerHTML = `<div class="tt-title">✈ ${esc(a.callsign || a.icao)} (${esc(a.role_label)})</div>` +
        `<div class="tt-sub">${esc(a.telemetry || a.icao)}</div>` +
        `<div class="tt-time">Seen: ${esc(fmtCapturedRange(a.first_seen, a.last_seen))}</div>`;
    }
    mapTip.style.left = `${Math.min(rect.width - 295, mx + 14)}px`;
    mapTip.style.top = `${Math.max(12, Math.min(rect.height - 90, my + 12))}px`;
    mapTip.classList.remove('hidden');
  });

  window.addEventListener('mouseup', () => {
    if (state.map.dragging) {
      state.map.dragging = false;
      if (state.map.dragMoved) {
        if (performance.now() - state.map.lastMoveTs > 90) { state.map.velX = 0; state.map.velY = 0; }
        scheduleMapDraw();
        scheduleClusterFetch(90);
      }
    }
  });

  mapCv.addEventListener('mouseleave', () => mapTip.classList.add('hidden'));
  mapCv.addEventListener('wheel', (e) => {
    e.preventDefault();
    state.map.targetCenterLat = null; state.map.targetCenterLon = null;
    const rect = mapCv.getBoundingClientRect();
    state.map.zoomAnchorX = e.clientX - rect.left;
    state.map.zoomAnchorY = e.clientY - rect.top;
    const raw = -e.deltaY * (e.deltaMode === 1 ? 0.08 : 0.0038);
    state.map.targetZoom = Math.max(2, Math.min(20, state.map.targetZoom + Math.max(-0.55, Math.min(0.55, raw))));
    scheduleMapDraw();
    scheduleClusterFetch(110);
  }, { passive: false });

  mapCv.addEventListener('click', async (e) => {
    if (state.map.dragMoved) return;
    const rect = mapCv.getBoundingClientRect();
    const hit = hitTestMap(e.clientX - rect.left, e.clientY - rect.top);
    if (!hit) return;
    if (hit.type === 'aircraft') showAircraftInspector(hit.item);
    else if (hit.type === 'event') showEventInspector(hit.item);
    else if (hit.type === 'cluster') showClusterPicker(hit.item);
    else await inspectMapKey(hit.item.key);
  });

  async function inspectMapKey(key, panToItem = false) {
    try {
      const full = await apiGet(`/api/item/inspect?key=${encodeURIComponent(key)}`);
      state.map.selectedItem = full;
      if (panToItem && (full.lat !== 0 || full.lon !== 0)) {
        flyMapTo(full.lat, full.lon, Math.max(state.map.zoom, 17));
      }
      showItemInspector(full);
      scheduleMapDraw();
    } catch (err) {
      toast(`Could not inspect target: ${err.message}`, true);
    }
  }

  function showClusterPicker(c) {
    const members = c.members || [];
    const listHtml = members.map((m) => `
      <button class="cluster-pick-row ${m.threat ? 'threat' : ''}" data-pick-key="${esc(m.key)}">
        <div style="display:flex;justify-content:space-between;gap:6px">
          <strong>${esc(m.label)}</strong>
          <span class="mono cyan">${m.rssi} dBm</span>
        </div>
        <div class="muted" style="font-size:10px">${esc(m.layer)} · ${esc(m.cat_short || '')} · ${m.n || 1} hits · ${esc(fmtDateTime(m.last_t || m.first_t))}</div>
      </button>
    `).join('');
    $('map-detail').innerHTML = `
      <div><span class="tag BLE">CLUSTER · ${c.count} DEVICES</span> ${c.threats ? `<span class="tag threat">${c.threats} THREATS</span>` : ''}</div>
      <div class="insp-kv"><span class="muted">Captured Window</span><span class="mono" style="font-size:11px">${esc(fmtCapturedRange(c.first_t, c.last_t))}</span></div>
      <button class="btn btn-xs btn-cyan full-w" id="btn-zoom-cluster">Zoom Into Cluster</button>
      <div class="subhead">Devices Here (showing ${members.length} of ${c.count})</div>
      <div class="cluster-pick-list">${listHtml}</div>
    `;
    $('btn-zoom-cluster').addEventListener('click', () => flyMapTo(c.lat, c.lon, Math.min(20, Math.floor(state.map.zoom) + 2)));
    $('map-detail').querySelectorAll('[data-pick-key]').forEach((btn) => {
      btn.addEventListener('click', () => inspectMapKey(btn.dataset.pickKey, false));
    });
  }

  function renderNoteEditorHtml(targetId) {
    const existing = state.notesById.get(targetId);
    const curTag = existing?.tag || 'INVESTIGATING';
    const curNote = existing?.note || '';
    return `
      <div class="note-editor">
        <div class="form-label"><span>Analyst Tag &amp; Note</span>${existing ? `<span class="tag ${esc(curTag)}">${esc(curTag)}</span>` : ''}</div>
        <select id="insp-note-tag" class="select-full">
          <option value="INVESTIGATING" ${curTag === 'INVESTIGATING' ? 'selected' : ''}>Investigating</option>
          <option value="THREAT" ${curTag === 'THREAT' ? 'selected' : ''}>Confirmed Threat</option>
          <option value="BENIGN" ${curTag === 'BENIGN' ? 'selected' : ''}>Benign / Neighbour</option>
          <option value="MINE" ${curTag === 'MINE' ? 'selected' : ''}>My Device (Suppress)</option>
        </select>
        <textarea id="insp-note-text" placeholder="Add evidence note (included in exported Case Report)…">${esc(curNote)}</textarea>
        <div class="btn-row">
          <button class="btn btn-xs btn-cyan" id="btn-save-note">Save Note</button>
          ${existing ? '<button class="btn btn-xs btn-ghost" id="btn-clear-note">Clear</button>' : ''}
        </div>
      </div>
    `;
  }

  function wireNoteEditor(targetId, refreshFn) {
    $('btn-save-note')?.addEventListener('click', async () => {
      try {
        const res = await apiPost('/api/annotations/note', {
          id: targetId,
          tag: $('insp-note-tag').value,
          note: $('insp-note-text').value,
        });
        applyAnnotations(res.annotations);
        toast('Saved investigation note');
        if (refreshFn) refreshFn();
      } catch (e) { toast(e.message, true); }
    });
    $('btn-clear-note')?.addEventListener('click', async () => {
      try {
        const res = await apiPost('/api/annotations/note', { id: targetId, tag: 'CLEAR', note: '' });
        applyAnnotations(res.annotations);
        toast('Cleared note');
        if (refreshFn) refreshFn();
      } catch (e) { toast(e.message, true); }
    });
  }

  function showItemInspector(m) {
    const spanSec = Math.max(0, (m.last_t || 0) - (m.first_t || 0));
    const isMine = state.mineSet.has(m.id);
    $('map-detail').innerHTML = `
      <div><span class="tag ${esc(m.layer)}">${esc(m.layer)}</span> ${m.threat ? '<span class="tag threat">THREAT</span>' : ''} ${isMine ? '<span class="tag MINE">MINE</span>' : ''} <span class="tag QUIET">${esc(m.place_badge)}</span></div>
      <div style="font-size:15px;font-weight:700">${esc(m.label)}</div>
      <div class="muted">${esc(m.cat_title)} · ${esc(m.vendor || 'Unknown vendor')}</div>
      <div class="btn-row">
        <button class="btn btn-xs ${isMine ? 'btn-danger' : 'btn-ghost'}" id="btn-insp-mine">${isMine ? 'Unmark Mine' : '✓ Mark as Mine'}</button>
        <button class="btn btn-xs btn-ghost" id="btn-insp-home">Set as Home</button>
      </div>
      <div class="insp-kv"><span class="muted">ID / MAC</span><span class="mono">${esc(m.id)}</span></div>
      <div class="insp-kv"><span class="muted">First Captured</span><span class="mono cyan">${esc(fmtDateTimeSec(m.first_t))}</span></div>
      <div class="insp-kv"><span class="muted">Last Captured</span><span class="mono cyan">${esc(fmtDateTimeSec(m.last_t))} (${esc(fmtAgo(m.last_t))})</span></div>
      <div class="insp-kv"><span class="muted">Seen Span / Hits</span><span class="mono">${fmtSpanShort(spanSec)} · ${m.n} sightings</span></div>
      <div class="insp-kv"><span class="muted">Best Signal</span><span class="mono">${m.best_rssi} dBm</span></div>
      <div class="insp-kv"><span class="muted">Location Fit</span><span class="mono">±${m.radius_m} m (${m.spot_count} spots)</span></div>
      ${m.path_loss_n > 0 ? `<div class="insp-kv"><span class="muted">Path-Loss n / Err</span><span class="mono">n=${m.path_loss_n} · ${m.fit_error_db} dB</span></div>` : ''}
      <div class="insp-kv"><span class="muted">Coords</span><span class="mono">${m.lat.toFixed(5)}, ${m.lon.toFixed(5)}</span></div>
      ${m.flag ? `<div class="insp-tip" style="border-color:rgba(255,90,112,0.5);color:#FF9AA8;background:rgba(255,90,112,0.12)">⚠ ${esc(m.flag)}</div>` : ''}
      ${m.guidance ? `<div class="insp-tip">🧭 ${esc(m.guidance)}</div>` : ''}
      ${m.adv ? `<div class="insp-kv"><span class="muted">Advert IDs</span><span class="mono" style="font-size:10px">${esc(m.adv)}</span></div>` : ''}
      ${m.detail ? `<div class="muted" style="font-size:11px;white-space:pre-wrap">${esc(m.detail)}</div>` : ''}
      ${renderNoteEditorHtml(m.id)}
    `;
    $('btn-insp-mine').addEventListener('click', async () => {
      await toggleMine(m.id, !isMine);
      showItemInspector(m);
    });
    $('btn-insp-home').addEventListener('click', async () => {
      $('in-lat').value = m.lat.toFixed(5);
      $('in-lon').value = m.lon.toFixed(5);
      state.myLocation = { lat: m.lat, lon: m.lon, accM: 25, source: 'Home Station' };
      await apiPost('/api/config', { home_lat: m.lat, home_lon: m.lon });
      scheduleMapDraw();
      toast(`Saved Home Station to ${m.lat.toFixed(5)}, ${m.lon.toFixed(5)}`);
    });
    wireNoteEditor(m.id, () => showItemInspector(m));
  }

  function showEventInspector(ev) {
    $('map-detail').innerHTML = `
      <div><span class="tag ${esc(ev.tier)}">${esc(ev.tier)}</span> <span class="tag QUIET">${esc(ev.category)}</span></div>
      <div style="font-size:15px;font-weight:700">◆ ${esc(ev.title)}</div>
      <div class="insp-kv"><span class="muted">Captured</span><span class="mono cyan">${esc(fmtDateTimeSec(ev.t))} (${esc(fmtAgo(ev.t))})</span></div>
      ${ev.freq_mhz > 0 ? `<div class="insp-kv"><span class="muted">Frequency</span><span class="mono cyan">${ev.freq_mhz.toFixed(3)} MHz</span></div>` : ''}
      <div class="insp-kv"><span class="muted">Strength</span><span class="mono">${Math.round(ev.strength_db)} dB</span></div>
      ${ev.most_likely ? `<div class="insp-tip"><strong>Most likely:</strong> ${esc(ev.most_likely)} ${ev.likelihood ? `(${esc(ev.likelihood)})` : ''}</div>` : ''}
      ${ev.freq_mhz > 0 ? `<button class="btn btn-xs btn-cyan full-w" id="btn-ev-tune">🔊 Tune &amp; Classify ${ev.freq_mhz.toFixed(2)} MHz</button>` : ''}
      ${ev.detail ? `<div class="muted" style="font-size:11px;white-space:pre-wrap">${esc(ev.detail)}</div>` : ''}
      ${ev.device ? renderNoteEditorHtml(ev.device) : ''}
    `;
    $('btn-ev-tune')?.addEventListener('click', () => jumpToListen(ev.freq_mhz));
    if (ev.device) wireNoteEditor(ev.device, () => showEventInspector(ev));
  }

  function showVisitorInspector(v) {
    const isMine = state.mineSet.has(v.id);
    $('map-detail').innerHTML = `
      <div>${v.co_travel ? '<span class="tag COTRAVEL">CO-TRAVEL</span>' : '<span class="tag NOTIFY">REPEAT VISITOR</span>'} <span class="tag ${esc(v.layer)}">${esc(v.layer)}</span> ${isMine ? '<span class="tag MINE">MINE</span>' : ''}</div>
      <div style="font-size:15px;font-weight:700">${esc(v.label)}</div>
      <div class="muted">${esc(v.cat_short)} · Seen across ${v.sessions_count} separate sessions</div>
      <div class="btn-row">
        <button class="btn btn-xs ${isMine ? 'btn-danger' : 'btn-ghost'}" id="btn-insp-mine">${isMine ? 'Unmark Mine' : '✓ Mark as Mine'}</button>
      </div>
      <div class="insp-kv"><span class="muted">ID / MAC</span><span class="mono">${esc(v.id)}</span></div>
      <div class="insp-kv"><span class="muted">Sessions (${v.sessions_count})</span><span class="mono" style="font-size:10.5px">${esc((v.sessions || []).join(', '))}</span></div>
      <div class="insp-kv"><span class="muted">Cross-Walk Spread</span><span class="mono">${v.max_spread_m >= 10 ? `${Math.round(v.max_spread_m)} m` : 'Stationary'}</span></div>
      <div class="insp-kv"><span class="muted">First → Last Seen</span><span class="mono cyan" style="font-size:11px">${esc(fmtCapturedRange(v.first_t, v.last_t))}</span></div>
      <div class="insp-kv"><span class="muted">Best Signal / Hits</span><span class="mono">${v.best_rssi} dBm · ${v.total_hits} hits</span></div>
      ${renderNoteEditorHtml(v.id)}
    `;
    $('btn-insp-mine').addEventListener('click', async () => { await toggleMine(v.id, !isMine); showVisitorInspector(v); });
    wireNoteEditor(v.id, () => showVisitorInspector(v));
  }

  function showAircraftInspector(a) {
    $('map-detail').innerHTML = `
      <div><span class="tag AIRCRAFT">ADS-B 1090 MHz</span> ${a.circling ? '<span class="tag threat">CIRCLING</span>' : ''}</div>
      <div style="font-size:15px;font-weight:700">✈ ${esc(a.callsign || a.icao)}</div>
      <div class="muted">${esc(a.role_label)} · ICAO ${esc(a.icao)}</div>
      <div class="insp-kv"><span class="muted">First Seen</span><span class="mono sky">${esc(fmtDateTimeSec(a.first_seen))}</span></div>
      <div class="insp-kv"><span class="muted">Last Seen</span><span class="mono sky">${esc(fmtDateTimeSec(a.last_seen))} (${esc(fmtAgo(a.last_seen))})</span></div>
      <div class="insp-kv"><span class="muted">Telemetry</span><span class="mono">${esc(a.telemetry || '—')}</span></div>
      <div class="insp-kv"><span class="muted">Position</span><span class="mono">${a.lat != null ? `${a.lat.toFixed(4)}, ${a.lon.toFixed(4)}` : 'Unpositioned'}</span></div>
      <div class="insp-kv"><span class="muted">Messages</span><span class="mono">${a.messages || 0}</span></div>
      ${renderNoteEditorHtml(a.icao)}
    `;
    wireNoteEditor(a.icao, () => showAircraftInspector(a));
  }

  // Map Toolbar Controls
  $('btn-map-locate').addEventListener('click', () => requestMyLocation('map'));
  $('map-source').addEventListener('change', () => { state.map.selectedItem = null; fetchViewportClusters(true); });
  $('map-period').addEventListener('change', (e) => { state.map.period = e.target.value; fetchViewportClusters(true); });
  $('btn-map-fit').addEventListener('click', fitMapBounds);
  $('btn-map-zin').addEventListener('click', () => {
    state.map.targetCenterLat = null; state.map.targetCenterLon = null;
    state.map.zoomAnchorX = null; state.map.zoomAnchorY = null;
    state.map.targetZoom = Math.min(20, state.map.targetZoom + 1);
    scheduleMapDraw(); scheduleClusterFetch(110);
  });
  $('btn-map-zout').addEventListener('click', () => {
    state.map.targetCenterLat = null; state.map.targetCenterLon = null;
    state.map.zoomAnchorX = null; state.map.zoomAnchorY = null;
    state.map.targetZoom = Math.max(2, state.map.targetZoom - 1);
    scheduleMapDraw(); scheduleClusterFetch(110);
  });
  $('btn-map-threats').addEventListener('click', (e) => {
    state.map.threatsOnly = !state.map.threatsOnly;
    e.target.classList.toggle('active-toggle', state.map.threatsOnly);
    fetchViewportClusters(true);
  });
  $('btn-map-events').addEventListener('click', (e) => {
    state.map.showEvents = !state.map.showEvents;
    e.target.classList.toggle('active-cyan', state.map.showEvents);
    scheduleMapDraw();
  });
  $('btn-map-heat').addEventListener('click', (e) => {
    state.map.showHeatmap = !state.map.showHeatmap;
    e.target.classList.toggle('active-toggle', state.map.showHeatmap);
    scheduleMapDraw();
  });
  $('btn-map-tracks').addEventListener('click', (e) => {
    state.map.showTracks = !state.map.showTracks;
    e.target.classList.toggle('active-cyan', state.map.showTracks);
    scheduleMapDraw();
  });
  $('btn-map-hidemine').addEventListener('click', (e) => {
    state.map.hideMine = !state.map.hideMine;
    e.target.classList.toggle('active-cyan', state.map.hideMine);
    fetchViewportClusters(true);
  });
  $('btn-map-offline').addEventListener('click', (e) => {
    state.map.offlineMode = !state.map.offlineMode;
    e.target.classList.toggle('active-cyan', state.map.offlineMode);
    scheduleMapDraw();
  });
  $('btn-clear-diff-map').addEventListener('click', () => {
    state.map.diffOverlay = null;
    $('map-diff-banner').classList.add('hidden');
    scheduleMapDraw();
  });

  // ---- Capture Playback Time-Scrubber ----
  function syncPlaybackRange() {
    const tMin = state.review?.time_min || 0, tMax = state.review?.time_max || 0;
    const bar = $('playback-bar');
    if (tMax > tMin + 10) {
      bar.style.opacity = '1';
      $('pb-slider').disabled = false;
    } else {
      bar.style.opacity = '0.55';
      $('pb-slider').disabled = true;
    }
    stopPlayback(true);
  }

  function stopPlayback(resetFull = false) {
    state.map.pbPlaying = false;
    clearInterval(state.map.pbTimer);
    $('btn-pb-play').textContent = '▶ Replay';
    if (resetFull) {
      state.map.pbUntilT = 0;
      $('pb-slider').value = '1000';
      $('pb-time').textContent = 'Full Capture';
    }
  }

  function applyPlaybackSlider(val) {
    const tMin = state.review?.time_min || 0, tMax = state.review?.time_max || 0;
    if (tMax <= tMin || val >= 1000) {
      state.map.pbUntilT = 0;
      $('pb-time').textContent = 'Full Capture';
    } else {
      const t = tMin + (val / 1000) * (tMax - tMin);
      state.map.pbUntilT = t;
      $('pb-time').textContent = fmtDateTime(t);
    }
    scheduleClusterFetch(45);
  }

  $('pb-slider').addEventListener('input', (e) => applyPlaybackSlider(parseInt(e.target.value, 10)));
  $('btn-pb-reset').addEventListener('click', () => { stopPlayback(true); fetchViewportClusters(true); });
  $('btn-pb-play').addEventListener('click', () => {
    const tMin = state.review?.time_min || 0, tMax = state.review?.time_max || 0;
    if (tMax <= tMin + 5) return toast('Load a multi-minute walk or overnight capture first to replay on the map', true);
    if (state.map.pbPlaying) { stopPlayback(false); return; }
    state.map.pbPlaying = true;
    $('btn-pb-play').textContent = '⏸ Pause';
    if (parseInt($('pb-slider').value, 10) >= 995) $('pb-slider').value = '0';
    state.map.pbTimer = setInterval(() => {
      const speed = parseFloat($('pb-speed').value) || 60;
      const span = Math.max(1, tMax - tMin);
      const stepVal = Math.max(2, (speed * 0.4 / span) * 1000);
      const next = Math.min(1000, parseFloat($('pb-slider').value) + stepVal);
      $('pb-slider').value = String(Math.round(next));
      applyPlaybackSlider(next);
      if (next >= 1000) stopPlayback(false);
    }, 350);
  });

  // ---- Devices & Aircraft (All 41 Categories, Flex-Sized!) ----
  async function fetchDevices() {
    const layer = $('dev-layer').value;
    const q = $('dev-search').value.trim();
    const url = `/api/devices?cat=${encodeURIComponent(state.selectedCategory)}&layer=${encodeURIComponent(layer)}&q=${encodeURIComponent(q)}&hideMine=${state.devHideMine ? 1 : 0}&limit=250`;
    try {
      const res = await apiGet(url);
      const counts = res.category_counts || {};
      const cats = state.meta?.categories || [];
      const catGrid = $('cat-grid');
      const allBtn = `<button class="cat-btn ${state.selectedCategory === 'ALL' ? 'active' : ''}" data-cat="ALL"><span>All</span><span class="cat-cnt">${res.total || 0}</span></button>`;
      const catBtns = cats.map((c) => {
        const cnt = counts[c.id] || 0;
        const cls = `cat-btn ${c.threat ? 'threat' : ''} ${state.selectedCategory === c.id ? 'active' : ''}`;
        return `<button class="${cls}" data-cat="${esc(c.id)}" title="${esc(c.title)}"><span>${esc(c.short)}</span><span class="cat-cnt">${cnt}</span></button>`;
      }).join('');
      catGrid.innerHTML = allBtn + catBtns;
      catGrid.querySelectorAll('.cat-btn').forEach((b) => {
        b.addEventListener('click', () => { state.selectedCategory = b.dataset.cat; fetchDevices(); });
      });

      const rows = res.items || [];
      $('dev-summary').textContent = `Showing top ${rows.length} of ${res.matched.toLocaleString()} matching (${res.total.toLocaleString()} total)`;
      const tb = $('dev-tbody');
      if (!rows.length) {
        tb.innerHTML = '<tr><td colspan="10" class="empty-cell">No matching devices in this filter.</td></tr>';
        return;
      }
      tb.innerHTML = rows.map((m) => {
        const isMine = state.mineSet.has(m.id);
        const note = state.notesById.get(m.id);
        return `
          <tr class="dev-row-click" data-dev-key="${esc(m.key)}" data-has-pos="${m.lat || m.lon ? '1' : '0'}">
            <td><span class="tag ${esc(m.layer)}">${esc(m.layer)}</span></td>
            <td>${m.threat ? '<span class="tag threat">!</span> ' : ''}${esc(m.cat_short)}</td>
            <td><strong>${esc(m.label)}</strong> ${isMine ? '<span class="tag MINE">MINE</span>' : ''} ${note ? `<span class="tag ${esc(note.tag)}">NOTE</span>` : ''}${m.vendor ? `<div class="muted" style="font-size:10.5px">${esc(m.vendor)}</div>` : ''}</td>
            <td class="mono" style="font-size:11px">${esc(m.id)}</td>
            <td class="mono cyan">${m.best_rssi} dBm</td>
            <td class="mono" style="font-size:11px;white-space:nowrap">${esc(fmtDateTime(m.first_t))}</td>
            <td class="mono" style="font-size:11px;white-space:nowrap">${esc(fmtDateTime(m.last_t))}</td>
            <td class="mono" style="font-size:10.5px">${esc(m.place_badge)}</td>
            <td class="mono">${m.n}</td>
            <td style="white-space:nowrap">
              ${(m.lat || m.lon) ? `<button class="btn btn-xs btn-cyan" data-go-map="${esc(m.key)}">Map</button>` : ''}
              <button class="btn btn-xs btn-ghost" data-dev-mine="${esc(m.id)}" data-cur-mine="${isMine ? '1' : '0'}">${isMine ? 'Unmine' : 'Mine'}</button>
            </td>
          </tr>
        `;
      }).join('');
      tb.querySelectorAll('.dev-row-click').forEach((tr) => {
        tr.addEventListener('click', () => {
          switchView('map');
          inspectMapKey(tr.dataset.devKey, tr.dataset.hasPos === '1');
        });
      });
      tb.querySelectorAll('[data-go-map]').forEach((b) => {
        b.addEventListener('click', (ev) => { ev.stopPropagation(); switchView('map'); inspectMapKey(b.dataset.goMap, true); });
      });
      tb.querySelectorAll('[data-dev-mine]').forEach((b) => {
        b.addEventListener('click', async (ev) => {
          ev.stopPropagation();
          await toggleMine(b.dataset.devMine, b.dataset.curMine !== '1');
          fetchDevices();
        });
      });
    } catch (_) {}
  }

  $('dev-search').addEventListener('input', () => { clearTimeout(state.map.devTimer); state.map.devTimer = setTimeout(fetchDevices, 120); });
  $('dev-layer').addEventListener('change', fetchDevices);
  $('btn-dev-hidemine').addEventListener('click', (e) => {
    state.devHideMine = !state.devHideMine;
    e.target.classList.toggle('active-cyan', state.devHideMine);
    fetchDevices();
  });

  // ---- Forensics (Cross-Session Repeat Visitors / Co-Travel) & Annotations ----
  async function toggleMine(id, mine) {
    try {
      const res = await apiPost('/api/annotations/mine', { id, mine });
      applyAnnotations(res.annotations);
      toast(mine ? `Marked ${id} as Mine (suppressed from alerts)` : `Removed ${id} from My Devices`);
    } catch (e) { toast(e.message, true); }
  }

  function renderAnnotationsPanel() {
    const notes = state.annotations.notes || [];
    const mine = state.annotations.mine || [];
    $('notes-count').textContent = String(notes.length);
    $('mine-count').textContent = String(mine.length);

    const nBox = $('notes-list');
    if (!notes.length) {
      nBox.innerHTML = '<div class="empty-hint">Click any device on the Map to attach an investigation tag &amp; note.</div>';
    } else {
      nBox.innerHTML = notes.map((n) => `
        <div class="finding-card ${n.tag === 'THREAT' ? 'LOUD' : (n.tag === 'INVESTIGATING' ? 'NOTIFY' : '')}">
          <div class="finding-head">
            <span class="mono" style="font-weight:700">${esc(n.id)}</span>
            <span class="tag ${esc(n.tag)}">${esc(n.tag)}</span>
          </div>
          <div class="finding-detail">${esc(n.note || '(tagged without note)')}</div>
        </div>
      `).join('');
    }

    const mBox = $('mine-list');
    if (!mine.length) {
      mBox.innerHTML = '<span class="empty-hint">No devices marked as yours yet.</span>';
    } else {
      mBox.innerHTML = mine.map((id) => `<span class="mine-chip mono">${esc(id)} <button data-rm-mine="${esc(id)}" title="Remove">×</button></span>`).join('');
      mBox.querySelectorAll('[data-rm-mine]').forEach((b) => {
        b.addEventListener('click', () => toggleMine(b.dataset.rmMine, false));
      });
    }
  }

  $('btn-add-mine').addEventListener('click', async () => {
    const id = $('in-add-mine').value.trim();
    if (!id) return;
    await toggleMine(id, true);
    $('in-add-mine').value = '';
  });

  async function runForensics() {
    const minS = $('forensics-min').value || '2';
    try {
      toast('Scanning all overnight sessions & walks for repeat visitors and co-travelers…');
      const rep = await apiGet(`/api/forensics/repeats?minSessions=${minS}`);
      state.forensics = rep;
      $('fk-sessions').textContent = String(rep.sessions_scanned || 0);
      $('fk-repeats').textContent = String(rep.repeat_count || 0);
      $('fk-cotravel').textContent = String(rep.co_travel_count || 0);
      $('fk-unique').textContent = String(rep.total_unique_devices || 0);
      const badgeC = $('badge-cotravel');
      badgeC.textContent = String(rep.co_travel_count || 0);
      badgeC.classList.toggle('hidden', !rep.co_travel_count);

      const tb = $('forensics-tbody');
      const list = rep.visitors || [];
      if (!list.length) {
        tb.innerHTML = `<tr><td colspan="7" class="empty-cell">No devices appeared in ${minS}+ separate sessions yet.</td></tr>`;
        return;
      }
      tb.innerHTML = list.map((v) => `
        <tr>
          <td>${v.co_travel ? '<span class="tag COTRAVEL">CO-TRAVEL</span>' : (v.threat ? '<span class="tag threat">THREAT</span>' : `<span class="tag ${esc(v.layer)}">REPEAT</span>`)}</td>
          <td><strong>${esc(v.label)}</strong><div class="muted" style="font-size:10.5px">${esc(v.layer)} · ${esc(v.cat_short)} · ${v.best_rssi} dBm (${v.total_hits} hits)</div></td>
          <td class="mono" style="font-size:11px">${esc(v.id)}</td>
          <td class="mono cyan">${v.sessions_count}<div class="muted" style="font-size:10px">${esc((v.sessions || []).slice(0, 3).join(', '))}</div></td>
          <td class="mono">${v.max_spread_m >= 10 ? `${Math.round(v.max_spread_m)} m` : 'Stationary'}</td>
          <td class="mono" style="font-size:10.5px;white-space:nowrap">${esc(fmtCapturedRange(v.first_t, v.last_t))}</td>
          <td style="white-space:nowrap">
            ${(v.lat || v.lon) ? `<button class="btn btn-xs btn-cyan" data-f-map="${esc(v.key)}" data-f-lat="${v.lat}" data-f-lon="${v.lon}">Map</button>` : ''}
            <button class="btn btn-xs btn-ghost" data-f-mine="${esc(v.id)}">Mine</button>
          </td>
        </tr>
      `).join('');
      tb.querySelectorAll('[data-f-map]').forEach((b) => {
        b.addEventListener('click', async () => {
          const visitor = list.find((x) => x.key === b.dataset.fMap);
          switchView('map');
          flyMapTo(parseFloat(b.dataset.fLat), parseFloat(b.dataset.fLon), 16.5);
          try {
            const full = await apiGet(`/api/item/inspect?key=${encodeURIComponent(b.dataset.fMap)}`);
            state.map.selectedItem = full;
            showItemInspector(full);
            scheduleMapDraw();
          } catch (_) {
            if (visitor) showVisitorInspector(visitor);
          }
        });
      });
      tb.querySelectorAll('[data-f-mine]').forEach((b) => {
        b.addEventListener('click', async () => { await toggleMine(b.dataset.fMine, true); runForensics(); });
      });
    } catch (e) { toast(e.message, true); }
  }

  $('btn-run-forensics').addEventListener('click', runForensics);
  $('forensics-min').addEventListener('change', runForensics);

  // ---- Review Sessions, ADB Pull, RF Replay & Visual Walk Diff ----
  async function loadSessions() {
    try {
      const res = await apiGet('/api/sessions');
      state.sessions = res.sessions || [];
      renderSessions();
    } catch (_) {}
  }

  function renderSessions() {
    const list = $('sessions-list');
    const baseSel = $('diff-base');
    const currSel = $('diff-curr');
    if (!state.sessions.length) {
      list.innerHTML = '<div class="empty-hint">No sessions recorded yet. Start an overnight scan or pull captures from Android.</div>';
      baseSel.innerHTML = '<option value="">No sessions yet</option>';
      currSel.innerHTML = '<option value="">No sessions yet</option>';
      return;
    }
    list.innerHTML = state.sessions.map((s) => {
      const parts = [];
      if (s.started_t) parts.push(fmtCapturedRange(s.started_t, s.ended_t || (s.modified_ms / 1000)));
      else if (s.modified_ms) parts.push(fmtDateTime(s.modified_ms / 1000));
      if (s.sweeps_total > 0) parts.push(`${s.sweeps_total.toLocaleString()} sweeps`);
      if (s.ble_packets > 0) parts.push(`${s.ble_packets.toLocaleString()} BLE`);
      if (s.adsb_frames > 0) parts.push(`${s.adsb_frames} ADS-B`);
      if (s.events_count > 0) parts.push(`${s.events_count} events`);
      if (s.has_db) parts.push('map.db');
      return `
        <div class="sess-card">
          <div>
            <div class="sess-name">${esc(s.name)} <span class="tag ${s.kind === 'desktop' ? 'BLE' : 'WIFI'}">${esc(s.kind)}</span></div>
            <div class="sess-meta">${esc(parts.join(' · '))}</div>
          </div>
          <div class="btn-row">
            ${s.has_sweeps ? `<button class="btn btn-xs btn-ghost" data-replay="${esc(s.path)}" title="Replay recorded RF waterfall">Waterfall</button>` : ''}
            <button class="btn btn-xs btn-cyan" data-open="${esc(s.path)}">Load</button>
          </div>
        </div>
      `;
    }).join('');
    list.querySelectorAll('[data-open]').forEach((btn) => btn.addEventListener('click', () => loadReviewPath(btn.dataset.open)));
    list.querySelectorAll('[data-replay]').forEach((btn) => btn.addEventListener('click', () => replaySessionWaterfall(btn.dataset.replay)));

    const opts = state.sessions.map((s) => `<option value="${esc(s.path)}">${esc(s.name)} (${esc(s.kind)})</option>`).join('');
    baseSel.innerHTML = opts;
    currSel.innerHTML = opts;
    if (state.sessions.length > 1) baseSel.selectedIndex = 1;
  }

  async function replaySessionWaterfall(path) {
    try {
      toast('Replaying recorded sweeps.rec.gz through Hunt RF engine…');
      const res = await apiPost('/api/review/replay-session', { path });
      state.lastSpecFreqs = res.replay_freqs_mhz || [];
      state.waterfallRows = (res.replay_waterfall || []).map((r) => r.db);
      state.peakHold = state.waterfallRows[0]?.slice() || [];
      $('spec-meta').textContent = `REPLAY: ${res.name} · ${(res.sweeps || 0).toLocaleString()} sweeps · ${res.events} findings`;
      switchView('spectrum');
      drawSpectrum();
      toast(`Loaded RF waterfall replay (${(res.sweeps || 0).toLocaleString()} sweeps)`);
    } catch (e) { toast(e.message, true); }
  }

  async function loadReviewPath(path) {
    if (!path) return;
    try {
      toast(`Loading ${path}…`);
      const res = await apiPost('/api/review/load', { path });
      state.review = res.dataset;
      onReviewLoaded();
      toast(`Loaded ${res.dataset.name}: ${res.dataset.item_count.toLocaleString()} devices, ${res.dataset.event_count.toLocaleString()} events, ${(res.dataset.aircraft || []).length} aircraft`);
    } catch (e) { toast(e.message, true); }
  }

  function onReviewLoaded() {
    const ds = state.review;
    if (!ds) return;
    state.map.selectedItem = null;
    state.map.diffOverlay = null;
    $('map-diff-banner').classList.add('hidden');
    state.selectedHourFilter = null;
    state.lastBriefKey = '';
    syncPlaybackRange();
    renderBriefing();
    $('badge-map').textContent = String(ds.geo_count || 0);
    $('badge-devices').textContent = String(ds.item_count || 0);
    if ($('view-devices').classList.contains('active')) fetchDevices();
    if (ds.replay_waterfall && ds.replay_waterfall.length > 0) {
      state.lastSpecFreqs = ds.replay_freqs_mhz || [];
      state.waterfallRows = ds.replay_waterfall.map((r) => r.db);
      state.peakHold = state.waterfallRows[0]?.slice() || [];
      drawSpectrum();
    }
    fitMapBounds();
  }

  async function pullAdb() {
    if (state.adbBusy) return;
    state.adbBusy = true;
    const b1 = $('btn-adb-pull'), b2 = $('btn-adb-quick');
    b1.disabled = true; b2.disabled = true;
    b1.textContent = 'Syncing Phone…'; b2.textContent = 'Syncing…';
    try {
      toast('Syncing Hunt captures from Android phone (incremental, read-only)…');
      const res = await apiPost('/api/review/adb-pull');
      state.review = res.dataset;
      onReviewLoaded();
      await loadSessions();
      toast(res.message || 'Synced Android captures');
    } catch (e) {
      toast(e.message, true);
    } finally {
      state.adbBusy = false;
      b1.disabled = false; b2.disabled = false;
      b1.textContent = 'Pull from Android Phone (ADB)'; b2.textContent = 'Pull Captures (ADB)';
    }
  }

  $('btn-load-path').addEventListener('click', () => loadReviewPath($('in-load-path').value.trim()));
  if (window.webkit?.messageHandlers?.huntPickPath) {
    const browseBtn = $('btn-browse-path');
    browseBtn.classList.remove('hidden');
    browseBtn.addEventListener('click', () => window.webkit.messageHandlers.huntPickPath.postMessage({}));
    window.__huntPathPicked = (path) => { if (path) { $('in-load-path').value = path; loadReviewPath(path); } };
  }
  $('btn-refresh-sessions').addEventListener('click', loadSessions);
  $('btn-adb-pull').addEventListener('click', pullAdb);
  $('btn-adb-quick').addEventListener('click', pullAdb);

  $('btn-run-diff').addEventListener('click', async () => {
    const basePath = $('diff-base').value, currPath = $('diff-curr').value;
    if (!basePath || !currPath) return toast('Select two sessions to compare', true);
    try {
      const res = await apiPost('/api/review/diff', { baseline_path: basePath, current_path: currPath });
      state.lastDiff = res;
      $('btn-diff-map').classList.remove('hidden');
      $('diff-result').classList.remove('hidden');
      $('diff-summary').textContent = res.summary;
      const box = $('diff-added');
      if (!res.added || !res.added.length) {
        box.innerHTML = '<div class="empty-hint">No new devices appeared compared to baseline.</div>';
      } else {
        box.innerHTML = res.added.slice(0, 60).map((m) => `
          <div class="finding-card ${m.threat ? 'LOUD' : ''}">
            <div class="finding-head">
              <span class="finding-title">${esc(m.label)}</span>
              <span class="tag ${esc(m.layer)}">${esc(m.cat_short)} · ${m.best_rssi} dBm</span>
            </div>
            <div class="finding-detail mono">${esc(m.id)} ${m.vendor ? '· ' + esc(m.vendor) : ''} · ${esc(fmtDateTime(m.first_t))}</div>
          </div>
        `).join('');
      }
    } catch (e) { toast(e.message, true); }
  });

  $('btn-diff-map').addEventListener('click', () => {
    if (!state.lastDiff) return;
    state.map.diffOverlay = state.lastDiff;
    $('map-diff-text').textContent = `Walk Diff Overlay: ${state.lastDiff.added_count} NEW (magenta) · ${state.lastDiff.persistent_count} persistent (cyan) · ${state.lastDiff.removed_count} gone`;
    $('map-diff-banner').classList.remove('hidden');
    switchView('map');
    scheduleMapDraw();
  });

  window.addEventListener('resize', () => {
    if ($('view-map').classList.contains('active')) { resizeMapCanvas(); scheduleClusterFetch(100); }
    if ($('view-spectrum').classList.contains('active')) drawSpectrum();
  });

  init();
})();
