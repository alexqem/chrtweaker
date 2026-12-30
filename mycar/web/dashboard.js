/* Live telemetry dashboard: i18n, stat cards, Chart.js, WebSocket stream. */
(() => {
  const CFG = window.CHR_CONFIG || {};
  const NORMS = CFG.norms;
  const I18N = CFG.i18n;
  const RECONNECT_MS = 2000;
  const RESET_NOTE_MS = 3500;
  const RATE_WINDOW_S = 60;
  const LOOP_CLOSED = 2;

  const [TH_LO, TH_HI] = NORMS.thermostat_open_c;
  const [IDLE_LO, IDLE_HI] = NORMS.idle_rpm_cvt;
  const [TRIM_LO, TRIM_HI] = NORMS.stft_ltft_normal_pct;
  const [ECT_LO, ECT_HI] = NORMS.warm_coolant_c;
  const [RAIL_LO, RAIL_HI] = NORMS.fuel_pressure_idle_kpa;

  /* ===== 1. SVG Icons ===== */
  const ICONS = {
    temp:   '<path d="M12.5 4v9.2a4 4 0 1 1-3 0V4a1.5 1.5 0 0 1 3 0Z"/><circle cx="11" cy="17.2" r="1.7"/>',
    engine: '<path d="M6.5 8h4V6h4v2h3.5l3 3v6.5h-4l-2.5 2.5H8L5.5 17H4v-6h2.5Z"/><path d="M10 12h5M4.5 11H2.8M20 12h2.2"/>',
    clock:  '<circle cx="12.5" cy="12.5" r="8.5"/><path d="M12.5 7.5v5l3.4 2"/>',
    air:    '<path d="M3 9h11a3 3 0 1 0-3-3M3 13h15a3 3 0 1 1-3 3M3 17h7"/>',
    trim:   '<path d="M4 8h17M4 17h17"/><circle cx="9" cy="8" r="2.4"/><circle cx="16" cy="17" r="2.4"/>',
    batt:   '<rect x="3" y="8" width="17" height="9.5" rx="2"/><path d="M20.5 11v3.5M7.5 11v3.5M11 11v3.5"/>',
    oil:    '<path d="M12.5 3.5S6.5 10 6.5 14.3a6 6 0 0 0 12 0C18.5 10 12.5 3.5 12.5 3.5Z"/>',
  };
  const renderIcon = (key, size = 16) =>
    `<svg width="${size}" height="${size}" viewBox="0 0 25 25" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${ICONS[key] || ''}</svg>`;

  document.querySelectorAll('.chart-header .ic').forEach(el => {
    el.innerHTML = renderIcon(el.dataset.ic, 15);
  });

  /* ===== 2. Language & Formatting ===== */
  let curLang = localStorage.getItem('chr_lang') || 'ru';
  if (!I18N[curLang]) curLang = 'ru';
  const tr = () => I18N[curLang];
  const langHooks = [];
  let lastMeta = null;

  const fmt = (v, d = 1) => v == null || isNaN(v) ? '—' : (Math.round(v * 10 ** d) / 10 ** d).toLocaleString(tr().locale);
  const mmss = s => {
    s = Math.max(0, Math.round(s));
    return `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
  };
  const loopLabel = v => v == null ? '—' : (tr().loop[String(v)] || `#${v}`);
  const tpl = (s, vals) => s.replace(/\{(\w+)\}/g, (_, k) => vals[k] ?? '');

  /* ===== 3. Stat Cards ===== */
  const STATS = [
    { ic: 'engine', unit: 'rpm', val: c => fmt(c.rpm, 0) },
    { ic: 'temp', unit: '°C', val: c => fmt(c.coolant), hi: c => c.coolant != null && c.coolant >= NORMS.warm_target_c },
    { ic: 'temp', unit: '°C/min', val: c => c._rate == null ? '—' : (c._rate >= 0 ? '+' : '') + fmt(c._rate) },
    { ic: 'oil', unit: '°C', val: c => fmt(c.oil_temp) },
    { ic: 'temp', unit: '°C', val: c => fmt(c.catalyst, 0) },
    { ic: 'engine', unit: '', val: c => loopLabel(c.fuel_status), hi: c => c.fuel_status === LOOP_CLOSED },
    { ic: 'clock', unit: '', val: c => mmss(c.ts) },
    { ic: 'air', unit: 'g/s', val: c => fmt(c.maf) },
    { ic: 'trim', unit: '%', val: c => c.stft == null ? '—' : `${fmt(c.stft)} / ${fmt(c.ltft)}` },
    { ic: 'batt', unit: 'V', val: c => fmt(c.voltage) },
  ];

  document.getElementById('stats').innerHTML = STATS.map((s, i) => `
    <div class="card stat" id="st${i}">
      <div class="stat-header">
        <span class="stat-title"></span>
        <span class="ic">${renderIcon(s.ic, 14)}</span>
      </div>
      <div class="stat-val">—</div>
      <div class="stat-sub"></div>
    </div>`).join('');

  function renderChips() {
    const ch = tr().chips;
    const loc = tr().locale;
    const items = [
      tpl(ch.idle, { lo: IDLE_LO, hi: IDLE_HI }),
      tpl(ch.ect, { lo: ECT_LO, hi: ECT_HI }),
      tpl(ch.trims, { hi: TRIM_HI }),
      tpl(ch.rail, { lo: RAIL_LO.toLocaleString(loc), hi: RAIL_HI.toLocaleString(loc) }),
      tpl(ch.thermo, { lo: TH_LO, hi: TH_HI }),
    ];
    document.getElementById('chips').innerHTML = items.map(t => `<span class="chip">${t}</span>`).join('');
  }

  /* ===== 4. Charts (Chart.js) ===== */
  const cssVar = n => getComputedStyle(document.documentElement).getPropertyValue(n).trim();
  const C = {
    coolant: cssVar('--coolant'), oil: cssVar('--oil'), iat: cssVar('--iat'),
    rpm: cssVar('--rpm'), maf: cssVar('--maf'), cat: cssVar('--cat'),
    stft: cssVar('--stft'), ltft: cssVar('--ltft'), volt: cssVar('--volt'),
  };
  const T = {
    legend: cssVar('--chart-legend'), tick: cssVar('--chart-tick'),
    grid: cssVar('--chart-grid'), band: cssVar('--chart-band'),
    tipBg: cssVar('--secondary'), tipBorder: cssVar('--border'),
    tipTitle: cssVar('--foreground'), tipBody: cssVar('--secondary-foreground'),
  };
  const bandSet = (label, y) => ({ l: label, c: T.band, d: [4, 4], band: y });

  const mkChart = (id, sets) => {
    const ds = sets.map(s => ({
      label: s.l, data: [], borderColor: s.c,
      backgroundColor: s.c.startsWith('#') ? s.c + '18' : s.c,
      borderWidth: 1.75, pointRadius: 0, tension: 0.3, borderDash: s.d || [],
      key: s.k, band: s.band,
    }));
    return new Chart(document.getElementById(id), {
      type: 'line',
      data: { datasets: ds },
      options: {
        animation: false,
        maintainAspectRatio: false,
        interaction: { mode: 'nearest', intersect: false },
        plugins: {
          legend: { labels: { color: T.legend, boxWidth: 8, boxHeight: 2, font: { size: 10 } } },
          tooltip: {
            backgroundColor: T.tipBg, borderColor: T.tipBorder, borderWidth: 1,
            titleColor: T.tipTitle, bodyColor: T.tipBody,
            callbacks: { title: it => mmss(it[0].parsed.x) }
          }
        },
        scales: {
          x: { type: 'linear', ticks: { color: T.tick, font: { size: 9.5 }, maxTicksLimit: 8, callback: v => mmss(v) }, grid: { color: T.grid } },
          y: { ticks: { color: T.tick, font: { size: 9.5 } }, grid: { color: T.grid } }
        }
      }
    });
  };

  const chTemps = mkChart('chTemps', [
    { l: 'ECT', k: 'coolant', c: C.coolant }, { l: 'Oil', k: 'oil_temp', c: C.oil }, { l: 'IAT', k: 'iat', c: C.iat },
    bandSet(`${TH_HI}`, TH_HI), bandSet(`${TH_LO}`, TH_LO),
  ]);
  const chRpm = mkChart('chRpm', [
    { l: 'RPM', k: 'rpm', c: C.rpm },
    bandSet(`${IDLE_HI}`, IDLE_HI), bandSet(`${IDLE_LO}`, IDLE_LO),
  ]);
  const chAir = mkChart('chAir', [{ l: 'MAF g/s', k: 'maf', c: C.maf }]);
  const chTrims = mkChart('chTrims', [
    { l: 'STFT', k: 'stft', c: C.stft }, { l: 'LTFT', k: 'ltft', c: C.ltft },
    bandSet(`+${TRIM_HI}%`, TRIM_HI), bandSet(`${TRIM_LO}%`, TRIM_LO),
  ]);
  const chCat = mkChart('chCat', [{ l: 'Cat °C', k: 'catalyst', c: C.cat }]);
  const chVolt = mkChart('chVolt', [{ l: 'V', k: 'voltage', c: C.volt }]);
  const ALL_CHARTS = [chTemps, chRpm, chAir, chTrims, chCat, chVolt];

  /* ===== 5. Data Model ===== */
  const series = {};
  let cols = [], lastSeq = 0, resetSeq = 0, viewT0 = null;

  function resetView() {
    for (const k of Object.keys(series)) delete series[k];
    cols.forEach(k => { series[k] = []; });
    viewT0 = null;
  }

  function pushRow(row) {
    for (const k of cols) {
      const v = row[k];
      const n = (v == null || v === '') ? null : +v;
      (series[k] ||= []).push(k === 'ts' ? +v : (n != null && !isNaN(n) ? n : (v ?? null)));
    }
    if (viewT0 == null && series.ts?.length) viewT0 = series.ts[0];
  }

  function ingest(row) {
    if (row.seq != null) {
      if (row.seq <= lastSeq || row.seq <= resetSeq) return false;
      lastSeq = row.seq;
    }
    pushRow(row);
    return true;
  }

  function absorbSnapshot(msg) {
    cols = msg.columns;
    resetView();
    if (msg.rows?.length && window.ChrHud) window.ChrHud.update(msg.rows[msg.rows.length - 1]);
    for (const row of msg.rows) {
      if (row.seq != null) {
        if (row.seq <= resetSeq) continue;
        lastSeq = Math.max(lastSeq, row.seq);
      }
      pushRow(row);
    }
  }

  const viewX = () => {
    const ts = series.ts || [], t0 = viewT0 ?? 0;
    return ts.map(t => t - t0);
  };

  /* ===== 6. Rendering & Meta ===== */
  function repaint(full = true) {
    const xv = viewX(), n = xv.length;
    for (const ch of ALL_CHARTS) {
      ch.data.datasets.forEach(ds => {
        if (ds.band !== undefined) {
          ds.data = n ? [{ x: xv[0], y: ds.band }, { x: xv[n - 1], y: ds.band }] : [];
          return;
        }
        const src = series[ds.key] || [];
        if (full || ds.data.length > n) ds.data = [];
        for (let i = ds.data.length; i < n; i++) ds.data.push({ x: xv[i], y: src[i] });
      });
      ch.update('none');
    }

    const last = {};
    for (const k of cols) last[k] = series[k]?.at(-1);
    last.ts = xv.at(-1) ?? 0;

    const tWin = (series.ts?.at(-1) ?? 0) - RATE_WINDOW_S;
    let ref = null;
    for (let i = (series.ts?.length ?? 0) - 1; i >= 0; i--) {
      if (series.ts[i] <= tWin) { ref = series.coolant[i]; break; }
    }
    const nowC = series.coolant?.at(-1);
    last._rate = (ref != null && nowC != null) ? nowC - ref : null;

    STATS.forEach((s, i) => {
      const el = document.getElementById('st' + i);
      const val = s.val(last);
      el.querySelector('.stat-val').innerHTML = val === '—' ? '—' : val + (s.unit ? `<small>${s.unit}</small>` : '');
      el.classList.toggle('hi', !!(s.hi && s.hi(last)));
    });
  }

  function metaUpd(m) {
    if (!m) return;
    lastMeta = m;
    const dict = tr();
    document.getElementById('clock').innerHTML = `${renderIcon('clock', 12)} <span>${mmss(viewX().at(-1) ?? 0)}</span>`;

    const w = document.getElementById('warmed');
    if (m.warm_at_s != null) { w.textContent = `${dict.warmed} ${mmss(m.warm_at_s)}`; w.className = 'badge on'; }
    else { w.textContent = dict.warming; w.className = 'badge off'; }

    const ad = document.getElementById('adapter');
    if (m.adapter && ad) {
      const parts = [];
      if (m.adapter.profile) parts.push(m.adapter.profile);
      if (m.adapter.ati && m.adapter.ati !== 'SIM') parts.push(m.adapter.ati);
      if (m.adapter.profile !== 'sim') {
        parts.push(m.adapter.physical_atsh ? dict.adapter.physical_ok : dict.adapter.clone_7df);
      }
      ad.textContent = parts.join(' · ');
      ad.style.display = parts.length ? '' : 'none';
      ad.className = 'badge ' + (m.adapter.physical_atsh ? 'on' : 'off');
      ad.title = m.adapter.physical_atsh ? dict.adapter.title_ok : dict.adapter.title_clone;
    }

    const mode = document.getElementById('mode');
    if (m.finished) { mode.textContent = dict.done; mode.className = 'badge on'; return; }
    mode.textContent = m.mode === 'cold' ? dict.cold : dict.warm;
    mode.className = 'badge ' + (m.mode === 'cold' ? 'cold' : 'warm');
  }

  function applyLang(lang) {
    curLang = I18N[lang] ? lang : 'ru';
    localStorage.setItem('chr_lang', curLang);
    document.documentElement.lang = curLang;
    const sel = document.getElementById('lang-select');
    if (sel) sel.value = curLang;

    const dict = tr();
    const rst = document.getElementById('reset');
    rst.textContent = dict.reset;
    rst.title = dict.reset_title;
    document.getElementById('footer-text').textContent = dict.footer;

    STATS.forEach((s, i) => {
      const el = document.getElementById('st' + i);
      if (!el || !dict.stats[i]) return;
      el.querySelector('.stat-title').textContent = dict.stats[i][0];
      el.querySelector('.stat-sub').textContent = dict.stats[i][1] + (s.unit ? ' · ' + s.unit : '');
    });
    document.querySelectorAll('.chart-header h2').forEach((h2, i) => {
      if (dict.charts[i]) h2.textContent = dict.charts[i];
    });

    chTemps.data.datasets[0].label = dict.series.coolant;
    chTemps.data.datasets[1].label = dict.series.oil;
    chTemps.data.datasets[2].label = dict.series.iat;
    chTemps.data.datasets[3].label = `${TH_HI} ${dict.series.thermo}`;
    chTemps.data.datasets[4].label = `${TH_LO} ${dict.series.thermo}`;
    chRpm.data.datasets[1].label = `${IDLE_HI} ${dict.series.idle_norm}`;
    chRpm.data.datasets[2].label = `${IDLE_LO} ${dict.series.idle_norm}`;
    chCat.data.datasets[0].label = dict.series.catalyst;

    renderChips();
    const live = document.getElementById('live');
    const tx = document.getElementById('live-tx');
    if (live && tx) tx.textContent = live.classList.contains('on') ? dict.online : dict.offline;
    if (lastMeta) metaUpd(lastMeta);
    langHooks.forEach(fn => fn(dict, curLang));
    repaint(false);
  }

  /* ===== 7. Reset View & WebSocket ===== */
  document.getElementById('reset').addEventListener('click', () => {
    resetSeq = lastSeq;
    resetView();
    repaint();
    const n = document.getElementById('reset-note');
    n.textContent = tr().reset_note;
    n.style.opacity = '1';
    setTimeout(() => { n.style.opacity = '0'; }, RESET_NOTE_MS);
  });

  let ws = null, wsGen = 0, runId = null;
  function connect() {
    const gen = ++wsGen;
    if (ws) { ws.onclose = null; try { ws.close(); } catch (_) {} }
    const wsProto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const sock = new WebSocket(`${wsProto}//${location.host}/ws`);
    ws = sock;
    const live = document.getElementById('live');
    const tx = document.getElementById('live-tx');

    sock.onopen = () => {
      if (gen !== wsGen) return;
      tx.textContent = tr().online;
      live.className = 'badge on';
    };
    sock.onclose = () => {
      if (gen !== wsGen) return;
      tx.textContent = tr().offline;
      live.className = 'badge off';
      setTimeout(connect, RECONNECT_MS);
    };
    sock.onmessage = ev => {
      if (gen !== wsGen) return;
      const msg = JSON.parse(ev.data);
      if (msg.run && msg.run !== runId) { runId = msg.run; lastSeq = 0; resetSeq = 0; }
      let added = false;
      if (msg.type === 'snapshot') { absorbSnapshot(msg); added = true; }
      else if (msg.type === 'samples') {
        if (msg.rows?.length && window.ChrHud) window.ChrHud.update(msg.rows[msg.rows.length - 1]);
        for (const row of msg.rows) { if (ingest(row)) added = true; }
      }
      metaUpd(msg.meta);
      if (added) repaint(msg.type === 'snapshot');
    };
  }

  window.ChrDashboard = {
    getTr: tr,
    getLang: () => curLang,
    getNorms: () => NORMS,
    registerLangHook: fn => { langHooks.push(fn); fn(tr(), curLang); },
  };

  document.getElementById('lang-select').addEventListener('change', e => applyLang(e.target.value));
  applyLang(curLang);
  connect();
})();
