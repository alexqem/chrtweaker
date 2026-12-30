/* Tabs, HUD mirror + WakeLock, and localized ECU Tweaks controller. */
(() => {
  const { getTr, getLang, getNorms, registerLangHook } = window.ChrDashboard;
  const NORMS = getNorms();
  const [TH_LO] = NORMS.thermostat_open_c;
  const [, ECT_HI] = NORMS.warm_coolant_c;

  let activeTab = 'telemetry';
  let tweaksLoaded = false;
  let cachedTweaks = null;
  let cachedStates = {};
  let cachedSupported = {};
  let hudMirrorOn = false;
  let hudWakeLock = null;
  let lastHudRow = null;

  function localizedField(t, field) {
    const lang = getLang();
    if (lang === 'en') return t[`${field}_en`] || t[field] || '';
    if (lang === 'ja') return t[`${field}_ja`] || t[`${field}_en`] || t[field] || '';
    return t[field] || '';
  }

  function switchTab(name, btn) {
    activeTab = name;
    document.getElementById('tab-telemetry').style.display = name === 'telemetry' ? '' : 'none';
    document.getElementById('tab-hud').style.display = name === 'hud' ? '' : 'none';
    document.getElementById('tab-tweaks').style.display = name === 'tweaks' ? '' : 'none';
    document.querySelectorAll('.tab-btn[data-tab]').forEach(b => b.classList.remove('active'));
    if (btn) btn.classList.add('active');
    hudKeepScreenOn(name === 'hud');
    if (name === 'tweaks' && !tweaksLoaded) loadTweaks();
  }

  function showTweakBanner(kind, text) {
    const el = document.getElementById('tweak-banner');
    el.className = 'tweak-banner show ' + kind;
    document.getElementById('tweak-banner-text').textContent = text;
  }

  function renderTweaks() {
    if (!cachedTweaks) return;
    const tDict = getTr().tweaks;
    const grid = document.getElementById('tweak-grid');
    grid.innerHTML = '';
    for (const t of cachedTweaks) {
      const isSup = cachedSupported[t.id] === true;
      const isChecked = !!cachedStates[t.id];
      const card = document.createElement('div');
      card.className = 'tweak-card';
      if (!isSup) card.style.opacity = '0.45';

      const info = document.createElement('div');
      const titleEl = document.createElement('div');
      titleEl.className = 'tweak-title';
      titleEl.textContent = localizedField(t, 'title');
      const dot = document.createElement('span');
      dot.className = `dot ${isSup ? 'dot-read' : 'dot-unknown'}`;
      dot.title = isSup ? tDict.read_ok : tDict.read_unknown;
      titleEl.appendChild(dot);

      const descEl = document.createElement('div');
      descEl.className = 'tweak-desc';
      descEl.textContent = isSup
        ? localizedField(t, 'description')
        : (cachedSupported[t.id] === false ? tDict.unsupported : tDict.not_read);
      info.append(titleEl, descEl);

      if (t.verified === false) {
        const warnEl = document.createElement('div');
        warnEl.className = 'tweak-warn';
        warnEl.textContent = tDict.unverified;
        info.appendChild(warnEl);
      }
      const metaEl = document.createElement('div');
      metaEl.className = 'tweak-meta';
      metaEl.textContent = `${t.ecu} · ${t.protocol}`;
      info.appendChild(metaEl);
      card.appendChild(info);

      if (t.kind === 'switch') {
        const label = document.createElement('label');
        label.className = 'switch';
        const input = document.createElement('input');
        input.type = 'checkbox';
        input.checked = isChecked;
        input.disabled = !isSup;
        input.addEventListener('change', () => runTweak(t.id, input.checked, input));
        const slider = document.createElement('span');
        slider.className = 'slider';
        label.append(input, slider);
        card.appendChild(label);
      } else {
        const btn = document.createElement('button');
        btn.className = 'tweak-btn';
        btn.disabled = !isSup;
        btn.textContent = tDict.execute;
        btn.addEventListener('click', () => runTweak(t.id, true, btn));
        card.appendChild(btn);
      }
      grid.appendChild(card);
    }
  }

  async function loadTweaks() {
    tweaksLoaded = true;
    try {
      const [res, stateRes] = await Promise.all([fetch('/api/tweaks'), fetch('/api/tweaks/states')]);
      const data = await res.json();
      const stateData = await stateRes.json();
      cachedTweaks = data.tweaks || [];
      cachedStates = stateData.states || {};
      cachedSupported = stateData.supported || {};
      renderTweaks();
    } catch (e) {
      showTweakBanner('err', getTr().tweaks.load_err + e);
    }
  }

  async function runTweak(id, enabled, el) {
    const tDict = getTr().tweaks;
    showTweakBanner('busy', `${tDict.sending} (${id})...`);
    if (el) el.disabled = true;
    try {
      const res = await fetch('/api/tweak', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id, enabled })
      });
      const data = await res.json();
      showTweakBanner(data.ok ? 'ok' : 'err', (data.ok ? '✅ ' : '❌ ') + data.message);
      if (data.ok) cachedStates[id] = enabled;
      else if (el && el.type === 'checkbox') el.checked = !enabled;
      const log = document.getElementById('tweak-log');
      log.value += (log.value ? '\n' : '') + (data.log_line || JSON.stringify(data));
      log.scrollTop = log.scrollHeight;
    } catch (e) {
      showTweakBanner('err', tDict.req_err + e);
      if (el && el.type === 'checkbox') el.checked = !enabled;
    } finally {
      if (el) el.disabled = false;
    }
  }

  async function hudKeepScreenOn(on) {
    try {
      if (on && navigator.wakeLock) hudWakeLock = await navigator.wakeLock.request('screen');
      else { hudWakeLock?.release(); hudWakeLock = null; }
    } catch (_) { hudWakeLock = null; }
  }
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible' && activeTab === 'hud') hudKeepScreenOn(true);
  });

  function toggleHudMirror() {
    hudMirrorOn = !hudMirrorOn;
    document.getElementById('hud-grid').style.transform = hudMirrorOn ? 'scaleX(-1)' : '';
    const hDict = getTr().hud;
    document.getElementById('hud-mirror-btn').textContent = hudMirrorOn ? hDict.mirror_on : hDict.mirror_off;
  }

  function updateHud(row) {
    if (!row) return;
    lastHudRow = row;
    const hDict = getTr().hud;
    const hudCoolantColor = v => {
      if (v == null) return 'var(--muted-foreground)';
      if (v < TH_LO) return 'var(--coolant)';
      if (v <= ECT_HI) return 'var(--ok)';
      return 'var(--warn)';
    };
    const set = (id, val, unit, d = 0, color = null) => {
      const el = document.getElementById(id);
      if (!el) return;
      const txt = (val !== null && val !== undefined && !Number.isNaN(Number(val))) ? Number(val).toFixed(d) : '—';
      el.innerHTML = `${txt}<span class="hud-unit">${unit}</span>`;
      if (color) el.style.color = color;
    };
    set('hud-speed', row.speed, hDict.unit_kmh, 0);
    set('hud-rpm', row.rpm, 'RPM', 0);
    set('hud-coolant', row.coolant, '°C', 1, hudCoolantColor(row.coolant));
    set('hud-oil', row.oil_temp, '°C', 1);
    set('hud-stft', row.stft, '%', 1);
    set('hud-ltft', row.ltft, '%', 1);
    set('hud-volt', row.voltage, 'V', 2);
    set('hud-cvt', row.cvt_temp, '°C', 1);
  }

  function applyTexts(dict) {
    document.querySelectorAll('.tab-btn[data-tab]').forEach(btn => {
      const key = btn.dataset.tab;
      if (dict.tabs[key]) btn.textContent = dict.tabs[key];
    });
    document.getElementById('hud-note').textContent = dict.hud.keep_screen_on;
    document.getElementById('hud-mirror-btn').textContent = hudMirrorOn ? dict.hud.mirror_on : dict.hud.mirror_off;
    document.querySelectorAll('[data-hud-label]').forEach(el => {
      const key = el.dataset.hudLabel;
      if (dict.hud[key]) el.textContent = dict.hud[key];
    });
    document.getElementById('tweak-dismiss-btn').textContent = dict.tweaks.dismiss;
    document.getElementById('tweak-log-title').textContent = dict.tweaks.log_title;
    document.getElementById('tweak-copy-btn').textContent = dict.tweaks.copy_log;
    document.getElementById('tweak-log').placeholder = dict.tweaks.log_placeholder;
    if (lastHudRow) updateHud(lastHudRow);
    if (cachedTweaks) renderTweaks();
  }

  document.querySelectorAll('.tab-btn[data-tab]').forEach(btn => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab, btn));
  });
  document.getElementById('hud-mirror-btn').addEventListener('click', toggleHudMirror);
  document.getElementById('tweak-dismiss-btn').addEventListener('click', () => {
    document.getElementById('tweak-banner').classList.remove('show');
  });
  document.getElementById('tweak-copy-btn').addEventListener('click', () => {
    navigator.clipboard?.writeText(document.getElementById('tweak-log').value);
  });

  window.ChrHud = { update: updateHud };
  registerLangHook(applyTexts);
})();
