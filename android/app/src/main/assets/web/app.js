/* «Садок» — одностраничное PWA без сборки. Ванильный JS, ES2020+. */
'use strict';

/* ============================================================
   1. КОНСТАНТЫ И УТИЛИТЫ
   ============================================================ */
const TABS = ['today', 'settings'];
const TAB_META = {
  today: { icon: '🏡', label: 'Главная' },
  settings: { icon: '⚙️', label: 'Настройки' },
};
// Подстраницы главной: открываются плашками, с кнопкой возврата на главную (вкладка «Главная» остаётся активной)
const SUBPAGE_META = {
  library: { icon: '📚', label: 'Библиотека растений' },
  agronom: { icon: '🩺', label: 'Агроном' },
  garden: { icon: '🌱', label: 'Мой сад' },
};
const CAT_ICONS = {
  frost: '❄️', heat: '🔥', watering: '💧', soil: '🌱', sensor: '📡', disease: '🦠', pest: '🐛',
  feeding: '🧪', pruning: '✂️', seasonal: '📅', weather: '🌤️', settings: '⚙️', garden: '🌱', shelter: '🏠',
};
const MONTHS_NOM = ['', 'январь', 'февраль', 'март', 'апрель', 'май', 'июнь', 'июль', 'август', 'сентябрь', 'октябрь', 'ноябрь', 'декабрь'];
const CARE_KINDS = {
  watering: { icon: '💧', label: 'Полив' }, treatment: { icon: '🧪', label: 'Обработка' },
  feeding: { icon: '🌿', label: 'Подкормка' }, pruning: { icon: '✂️', label: 'Обрезка' },
  planting: { icon: '🌱', label: 'Посадка' }, cover: { icon: '🏠', label: 'Укрытие' },
  harvest: { icon: '🧺', label: 'Урожай' }, other: { icon: '📝', label: 'Другое' },
};
const SUN_LABELS = { sun: '☀️ Солнце', partial: '⛅ Полутень', shade: '🌥️ Тень' };
const WATER_LABELS = { low: 'низкая', medium: 'средняя', high: 'высокая' };
const REASON_SHORT = {
  disabled: 'выключен для зоны', paused: 'на паузе', no_device: 'нет контроллера', offline: 'контроллер не на связи',
  watering: 'идёт полив', command_pending: 'команда отправлена', no_sensor: 'нет датчика', sensor_stale: 'датчик устарел',
  outside_window: 'вне окна полива', moisture_ok: 'влажность в норме', rain_expected: 'ожидается дождь',
  daily_limit: 'суточный лимит исчерпан', cooldown: 'пауза после полива', settling: 'ждём отклика датчика',
  no_effect: 'полив не повышает влажность', low_moisture: 'нужен полив',
};
const EVENT_STATUS = { active: 'идёт', done: 'завершён', stopped: 'остановлен', error: 'ошибка' };
const COMMAND_STATUS = { pending: 'в очереди', sent: 'отправлена', done: 'выполнена', failed: 'ошибка', expired: 'истекла', cancelled: 'отменена' };

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

function esc(value) {
  return String(value ?? '').replace(/[&<>"']/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]));
}
function fmtNum(value, digits = 0) {
  const n = Number(value);
  if (!isFinite(n)) return '—';
  return digits > 0 ? n.toFixed(digits).replace(/\.?0+$/, '') : String(Math.round(n));
}
function fmtTemp(v) {
  if (v === null || v === undefined || !isFinite(Number(v))) return '—';
  const r = Math.round(Number(v));
  return (r > 0 ? '+' : r < 0 ? '−' : '') + Math.abs(r) + '°';
}
function fmtC(v) {
  if (v === null || v === undefined) return '—';
  const r = Math.round(Number(v));
  return r > 0 ? `+${r} °C` : r < 0 ? `−${Math.abs(r)} °C` : '0 °C';
}
function pad2(n) { return String(n).padStart(2, '0'); }
function fmtTime(iso) {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return '—';
  return pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}
function fmtDateTime(iso) {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return '—';
  return d.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' }) + ', ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}
function fmtDate(iso) {
  if (!iso) return '—';
  if (/^\d{4}-\d{2}-\d{2}$/.test(iso)) {
    const [y, m, d] = iso.split('-').map(Number);
    return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString('ru-RU', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' });
  }
  const d = new Date(iso);
  return isNaN(d.getTime()) ? '—' : d.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short', year: 'numeric' });
}
function weekdayShort(dateStr) {
  const [y, m, d] = String(dateStr).split('-').map(Number);
  return ['Вс', 'Пн', 'Вт', 'Ср', 'Чт', 'Пт', 'Сб'][new Date(Date.UTC(y, m - 1, d)).getUTCDay()];
}
function timeOfNaive(s) { return s ? String(s).slice(11, 16) : ''; }
function secLabel(sec) {
  sec = Math.max(0, Math.round(Number(sec) || 0));
  if (sec < 60) return `${sec} с`;
  const m = Math.floor(sec / 60), s = sec % 60;
  return s ? `${m} мин ${s} с` : `${m} мин`;
}
function mmss(sec) {
  sec = Math.max(0, Math.round(Number(sec) || 0));
  return `${Math.floor(sec / 60)}:${pad2(sec % 60)}`;
}
function ageLabel(min) {
  if (min === null || min === undefined) return '';
  const m = Number(min);
  if (m < 1) return 'только что';
  if (m < 60) return `${Math.round(m)} мин назад`;
  const h = Math.floor(m / 60), rest = Math.round(m % 60);
  return rest ? `${h} ч ${rest} мин назад` : `${h} ч назад`;
}
function monthsLabel(arr) { return (arr || []).map((m) => MONTHS_NOM[m] || m).join(', '); }
function plural(n, one, few, many) {
  const n10 = n % 10, n100 = n % 100;
  if (n10 === 1 && n100 !== 11) return one;
  if (n10 >= 2 && n10 <= 4 && (n100 < 12 || n100 > 14)) return few;
  return many;
}
function shortName(name) { return String(name || '').replace(/^Зона\s+/i, ''); }

function toast(message, type = '') {
  const root = $('#toast-root');
  const el = document.createElement('div');
  el.className = 'toast ' + (type === 'err' ? 'err' : type === 'ok' ? 'ok' : '');
  el.textContent = message;
  root.appendChild(el);
  setTimeout(() => { el.style.opacity = '0'; el.style.transition = 'opacity .25s'; setTimeout(() => el.remove(), 260); }, type === 'err' ? 4200 : 2800);
}

async function copyText(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) { await navigator.clipboard.writeText(text); toast('Скопировано в буфер обмена', 'ok'); return; }
  } catch (e) { /* fallback ниже */ }
  try {
    const ta = document.createElement('textarea');
    ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
    document.body.appendChild(ta); ta.focus(); ta.select();
    const ok = document.execCommand('copy'); ta.remove();
    toast(ok ? 'Скопировано в буфер обмена' : 'Не удалось скопировать — выделите текст вручную', ok ? 'ok' : 'err');
  } catch (e) { toast('Не удалось скопировать — выделите текст вручную', 'err'); }
}

/* ============================================================
   2. API, ОШИБКИ, АВТОРИЗАЦИЯ
   ============================================================ */
class ApiError extends Error {
  constructor(message, status = 0) { super(message); this.name = 'ApiError'; this.status = status; }
}
const FIELD_NAMES = {
  name: 'название', lat: 'широта', lon: 'долгота', timezone: 'часовой пояс', password: 'пароль', new_password: 'новый пароль',
  current_password: 'текущий пароль', zone_id: 'зона', duration_sec: 'длительность', plant_id: 'растение', title: 'заголовок',
  moisture_min: 'мин. влажность', moisture_target: 'целевая влажность', window1_start: 'окно 1', window1_end: 'окно 1',
  window2_start: 'окно 2', window2_end: 'окно 2', pulse_sec: 'длительность пульса', max_daily_sec: 'суточный лимит',
  relay_channel: 'канал реле', sensor_channel: 'канал датчика', device_id: 'контроллер', kind: 'тип', category: 'категория',
};
function detailToMessage(detail, status) {
  if (typeof detail === 'string') return detail;
  if (Array.isArray(detail)) {
    return detail.map((d) => {
      const last = Array.isArray(d.loc) ? d.loc[d.loc.length - 1] : '';
      const field = FIELD_NAMES[last] || last;
      let msg = String(d.msg || 'некорректное значение');
      msg = msg.replace('Field required', 'обязательное поле')
        .replace('Input should be a valid number', 'должно быть числом')
        .replace('Input should be a valid integer', 'должно быть целым числом')
        .replace('Input should be greater than or equal to', 'минимум')
        .replace('Input should be less than or equal to', 'максимум')
        .replace('String should have at least', 'минимум символов:')
        .replace('String should have at most', 'максимум символов:');
      return (field ? field + ': ' : '') + msg;
    }).join('; ');
  }
  return 'Ошибка запроса (' + status + ')';
}

async function api(path, { method = 'GET', body } = {}) {
  const headers = {};
  const opts = { method, headers, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) { headers['Content-Type'] = 'application/json'; opts.body = JSON.stringify(body); }
  if (method !== 'GET' && state.auth.csrf) headers['X-CSRF-Token'] = state.auth.csrf;
  let res;
  try {
    res = await fetch('/api/v1' + path, opts);
  } catch (e) {
    throw new ApiError('Нет связи с сервером. Проверьте Wi-Fi и что сервер «Садка» запущен.', 0);
  }
  const text = await res.text();
  let data = null;
  if (text) { try { data = JSON.parse(text); } catch (e) { data = null; } }
  if (res.status === 401) {
    state.auth.authenticated = false;
    showLogin();
    throw new ApiError('Требуется вход в приложение', 401);
  }
  if (!res.ok) throw new ApiError(detailToMessage(data && data.detail, res.status), res.status);
  return data;
}

async function authCall(path, body) {
  let res;
  try {
    const headers = { 'Content-Type': 'application/json' };
    if (state.auth.csrf) headers['X-CSRF-Token'] = state.auth.csrf;
    res = await fetch('/api/auth' + path, {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify(body || {}),
    });
  } catch (e) { throw new ApiError('Нет связи с сервером', 0); }
  const text = await res.text();
  let data = null;
  if (text) { try { data = JSON.parse(text); } catch (e) { data = null; } }
  if (!res.ok) throw new ApiError(detailToMessage(data && data.detail, res.status), res.status);
  return data;
}

/* ============================================================
   3. СОСТОЯНИЕ
   ============================================================ */
const state = {
  auth: { password_set: false, authenticated: true, csrf: null },
  tab: 'today',
  rendered: false,
  advice: null,
  overview: null,
  reminders: null,
  settings: null,
  devices: null,
  events: null,
  garden: [],
  careLog: [],
  zones: [],
  groups: null,
  plants: null,
  libGroup: 'all',
  libQuery: '',
  plantDetail: null,
  plantDetailId: null,
  geocodeResults: null,
  geoQuery: '',
  modalOpen: false,
  autoRefreshPaused: false,
  locationName: null,
  locationKnown: false,
  nativeMode: false,
  server: null,
  serverUrl: null,
  relay: null,
  update: null,
  updatePollTimer: null,
  // Агроном: офлайн-диагностика по фото, план ухода по дням, журнал определений
  agro: {
    info: null,
    crops: null, // компактный список всех культур библиотеки (знания агронома)
    history: [],
    total: 0,
    result: null,
    photo: null, // dataURL подготовленного снимка (до диагностики)
    thumb: '', // миниатюра для журнала
    mode: agroStoredMode(),
    busy: false,
    planBusy: false,
    error: null,
    manual: { open: false, query: '', loading: false, crop: null },
  },
};

/* ============================================================
   4. КАРКАС, РОУТИНГ, ОПРОС
   ============================================================ */
function renderShell() {
  $('#app').innerHTML = `
    <header class="topbar">
      <div class="topbar-inner">
        <div class="logo">
          <img class="logo-mark" src="/static/icons/icon-192.png" alt="" aria-hidden="true">
          <div style="min-width:0">
            <div class="logo-name">Садок</div>
            <div class="logo-sub" id="topbar-sub">помощник садовода</div>
          </div>
        </div>
        <div class="grow"></div>
        <button class="btn-icon" data-action="global-refresh" title="Обновить данные" aria-label="Обновить данные">⟳</button>
      </div>
    </header>
    <main class="view" id="view" tabindex="-1"></main>
    <nav class="tabbar" aria-label="Разделы">
      ${TABS.map((t) => `<button class="tab-btn" data-action="go" data-tab="${t}" id="tabbtn-${t}">
        <span class="tab-ico" aria-hidden="true">${TAB_META[t].icon}</span><span>${TAB_META[t].label}</span>
        ${t === 'today' ? '<span class="tab-badge hidden" id="today-badge"></span>' : ''}
      </button>`).join('')}
    </nav>`;
  state.rendered = true;
}

function setActiveTab(tab) {
  const active = TABS.includes(tab) ? tab : 'today';
  $$('.tab-btn').forEach((b) => b.classList.toggle('active', b.dataset.tab === active));
}

function updateChrome() {
  const sub = $('#topbar-sub');
  if (sub) {
    let text = 'помощник садовода';
    if (state.locationKnown) text = state.locationName ? '🌍 ' + state.locationName : '🌍 место сада не указано';
    sub.textContent = text;
  }
  const badge = $('#today-badge');
  if (badge) {
    const n = state.advice && state.advice.summary && state.advice.summary.by_priority ? Number(state.advice.summary.by_priority['1'] || 0) : 0;
    if (n > 0) { badge.textContent = String(n); badge.classList.remove('hidden'); } else { badge.classList.add('hidden'); }
  }
}

let waterPollTimer = null;
function scheduleWaterPoll() {
  clearTimeout(waterPollTimer);
  if (state.tab !== 'water' || !state.overview) return;
  const busy = state.overview.zones.some((z) => z.active_event || z.pending_command);
  if (!busy) return;
  waterPollTimer = setTimeout(async () => {
    if (state.tab !== 'water' || state.modalOpen || document.hidden || state.auth.authenticated === false) { scheduleWaterPoll(); return; }
    try { await showTab('water', { silent: true, keepScroll: true }); } catch (e) { /* повторим позже */ scheduleWaterPoll(); }
  }, 2000);
}

function closeDetailDom() {
  closePhotoLightbox();
  const d = $('#plant-detail');
  if (d) d.remove();
  state.plantDetail = null;
  state.plantDetailId = null;
}

/* Фото болезней и вредителей: допустимы только пути внутри img/diseases/. */
const DISEASE_PHOTO_RE = /^img\/diseases\/[a-z0-9_]+\.(jpg|jpeg|png|webp)$/;

function diseasePhotoHtml(d) {
  const photo = typeof d.photo === 'string' ? d.photo.trim() : '';
  if (!DISEASE_PHOTO_RE.test(photo)) return '';
  const title = String(d.name || '');
  const credit = typeof d.credit === 'string' ? d.credit.trim() : '';
  return `<img class="disease-photo" loading="lazy" src="/static/${encodeURI(photo)}" alt="${esc(title)}" data-action="open-photo" data-photo="${esc(photo)}" data-title="${esc(title)}" data-credit="${esc(credit)}">`;
}

function closePhotoLightbox() {
  const box = $('.photo-lightbox');
  if (!box) return false;
  box.remove();
  return true;
}

function openPhotoLightbox(photo, title, credit) {
  const path = typeof photo === 'string' ? photo.trim() : '';
  if (!DISEASE_PHOTO_RE.test(path)) return;
  closePhotoLightbox();
  const safeTitle = String(title || 'Фото');
  const safeCredit = String(credit || '').trim();
  const box = document.createElement('div');
  box.className = 'photo-lightbox';
  box.dataset.action = 'close-photo';
  box.setAttribute('role', 'dialog');
  box.setAttribute('aria-modal', 'true');
  box.setAttribute('aria-label', safeTitle);
  box.innerHTML = `<button type="button" class="photo-lightbox-close" aria-label="Закрыть">✕</button>
    <img src="/static/${encodeURI(path)}" alt="${esc(safeTitle)}">
    <div class="photo-lightbox-caption"><span class="photo-title">${esc(safeTitle)}</span>${safeCredit ? `<span class="photo-credit">${esc(safeCredit)}</span>` : ''}</div>`;
  document.body.appendChild(box);
}

async function handleHash() {
  const raw = decodeURIComponent(location.hash.replace(/^#/, ''));
  if (raw.startsWith('library/')) {
    const id = raw.slice('library/'.length);
    const already = state.tab === 'library' && state.rendered && $('#view').innerHTML.trim() !== '';
    closeDetailDom();
    if (!already) await showTab('library');
    setActiveTab('library');
    await openPlantDetail(id);
    return;
  }
  closeDetailDom();
  let tab = 'today';
  if (TABS.includes(raw)) tab = raw;
  else if (SUBPAGE_META[raw]) tab = raw;
  await showTab(tab);
}

function subnavHtml(tab) {
  const m = SUBPAGE_META[tab] || { icon: '', label: '' };
  return `<div class="subnav">
    <button type="button" class="subnav-back" data-action="go" data-tab="today"><span class="subnav-arrow" aria-hidden="true">‹</span> Главная</button>
    <span class="subnav-title">${esc(m.icon)} ${esc(m.label)}</span>
  </div>`;
}

function loadingHtml(tab) {
  if (tab === 'settings') return '<div class="card"><span class="spinner"></span> Загружаем настройки…</div>';
  return '<div class="skeleton"></div><div class="skeleton" style="height:150px"></div><div class="skeleton"></div><div class="skeleton"></div>';
}
function errorHtml(err) {
  return `<div class="empty"><div class="empty-ico">😕</div><h3>Не удалось загрузить данные</h3><p>${esc(err && err.message ? err.message : 'Неизвестная ошибка')}</p><button class="btn btn-primary mt12" data-action="global-refresh">Повторить</button></div>`;
}

async function showTab(tab, { silent = false, keepScroll = false, force = false } = {}) {
  const view = $('#view');
  const y = window.scrollY;
  clearTimeout(state.updatePollTimer);
  state.tab = tab;
  setActiveTab(tab);
  if (!silent) view.innerHTML = loadingHtml(tab);
  try {
    let html;
    if (tab === 'today') { await loadToday(force); html = todayHtml(); }
    else if (tab === 'agronom') { await loadAgroTab(); html = agronomHtml(); }
    else if (tab === 'library') { await loadLibrary(force); html = libraryHtml(); }
    else if (tab === 'garden') { await loadGardenTab(); html = gardenHtml(); }
    else if (tab === 'settings') { await loadSettingsTab(); html = settingsHtml(); }
    if (SUBPAGE_META[tab] && tab !== 'agronom') html = subnavHtml(tab) + html;
    view.innerHTML = html;
    view.classList.remove('view-enter');
    void view.offsetWidth;
    view.classList.add('view-enter');
    if (tab === 'library') renderLibraryList();
    updateChrome();
    if (tab === 'settings') startUpdatePoll();
    if (keepScroll) requestAnimationFrame(() => window.scrollTo(0, y));
    else if (!silent) window.scrollTo(0, 0);
  } catch (e) {
    if (e && e.status === 401) return;
    view.innerHTML = errorHtml(e);
  }
}

async function refreshCurrent({ forceWeather = false } = {}) {
  if (forceWeather && state.tab === 'today') {
    try { await api('/weather/refresh', { method: 'POST' }); }
    catch (e) { if (e.status !== 401 && e.status !== 400) toast(e.message, 'err'); }
  }
  await showTab(state.tab, { silent: true, keepScroll: true });
}

function showLogin() {
  closeModal();
  clearTimeout(waterPollTimer);
  state.rendered = false;
  $('#app').innerHTML = `
    <div class="login-screen">
      <div class="login-card">
        <img class="logo-mark" src="/static/icons/icon-192.png" alt="" aria-hidden="true">
        <h1>Садок</h1>
        <p>Введите пароль владельца, чтобы открыть сад</p>
        <form data-form="login" autocomplete="on">
          <div class="field">
            <label for="login-pass">Пароль</label>
            <input id="login-pass" name="password" type="password" autocomplete="current-password" required autofocus>
          </div>
          <button class="btn btn-primary btn-lg btn-block" type="submit">Войти</button>
          <div class="login-err" id="login-err" role="alert"></div>
        </form>
      </div>
    </div>`;
}

/* ============================================================
   5. ЗАГРУЗЧИКИ
   ============================================================ */
/* Настройки и статус MQTT-ретранслятора. Есть только в Android-приложении; Python-backend отвечает 404 → null. */
async function loadRelay() {
  state.relay = await api('/relay').catch(() => null);
}

async function loadToday(force = false) {
  const [advice, overview, upd, rem] = await Promise.all([
    api('/advice'), api('/watering/overview'), api('/update/status').catch(() => null), api('/reminders').catch(() => null),
  ]);
  state.advice = advice;
  state.overview = overview;
  state.reminders = rem || null;
  if (upd) state.update = upd;
  state.locationKnown = true;
  state.locationName = advice.location ? advice.location.name : null;
  if (overview.server) {
    state.nativeMode = true;
    state.server = overview.server;
    state.serverUrl = overview.server.url || null;
  }
}

async function loadLibrary(force = false) {
  if (!state.groups || !state.plants || force) {
    const [g, p] = await Promise.all([api('/library/groups'), api('/library/plants')]);
    state.groups = g.groups;
    state.plants = p.plants;
  }
}

async function loadGardenTab() {
  const [garden, log] = await Promise.all([api('/garden'), api('/care-log?limit=60')]);
  state.garden = garden.items;
  state.careLog = log.items;
}

async function loadWaterTab() {
  const [overview, devices, relay] = await Promise.all([api('/watering/overview'), api('/devices'), api('/relay').catch(() => null)]);
  state.overview = overview;
  state.devices = devices.devices;
  state.relay = relay || null;
}

async function loadSettingsTab() {
  const [settings, events, upd] = await Promise.all([api('/settings'), api('/events?limit=40'), api('/update/status').catch(() => null)]);
  state.settings = settings;
  state.events = events.events;
  if (upd) state.update = upd;
  state.locationKnown = true;
  state.locationName = settings.location ? settings.location.name : null;
  state.nativeMode = !!settings.native_server;
  if (settings.server) {
    state.server = settings.server;
    state.serverUrl = settings.server.url || null;
  }
}

/* ============================================================
   6. ВКЛАДКА «СЕГОДНЯ»
   ============================================================ */
/* Статус MQTT-ретранслятора → CSS-класс и короткая подпись. */
function relayStatusInfo(r) {
  const st = (r && r.status) || {};
  const s = st.state || 'disabled';
  if (s === 'connected') {
    return { state: s, cls: 'ok', text: 'подключено' + (r.host ? ` · ${r.host}:${r.port}` : '') + ` · устройств онлайн: ${Number(st.devices_online) || 0}` };
  }
  if (s === 'connecting' || s === 'reconnecting') return { state: s, cls: 'warn', text: 'подключение…' };
  if (s === 'error') return { state: s, cls: 'err', text: 'ошибка' + (st.last_error ? `: ${st.last_error}` : '') };
  return { state: 'disabled', cls: 'muted', text: 'выключено' };
}

/* Карточка «Сервер на этом телефоне» — показывается только в Android-приложении (native_server). */
function serverCardHtml() {
  const s = state.server || {};
  const url = s.url || state.serverUrl;
  const running = !!s.running;
  const hasIp = !!s.ip;
  const relay = state.relay;
  const relayInfo = relay ? relayStatusInfo(relay) : null;
  return `<div class="card server-card">
    <div class="row between" style="align-items:flex-start;gap:10px">
      <div style="min-width:0"><div class="sc-title">📱 Сервер на этом телефоне</div>
        <div class="small muted">${running
          ? (hasIp ? 'Телефон и ESP32 должны быть в одной Wi-Fi сети сада' : 'Подключите телефон к Wi-Fi сети сада — иначе контроллеры не смогут передавать данные')
          : esc(s.error || 'Сервер полива не запущен')}</div></div>
      <span class="status-pill ${running ? 'on' : 'warn'}" style="flex:0 0 auto">${running ? '● запущен' : '○ остановлен'}</span>
    </div>
    ${url ? `<div class="server-url-row mt8"><code class="server-url">${esc(url)}</code><button class="btn btn-soft btn-sm" data-action="copy-server-url">📋 Копировать</button></div>
      <div class="small muted mt8">Адрес для прошивки ESP32: <b>SERVER_BASE_URL</b> = <code>${esc(url)}</code> (порт ${esc(String(s.port || 8000))}). Не выгружайте приложение из памяти и отключите для него жёсткую экономию батареи — сервис с уведомлением «Садок» должен работать.</div>`
    : `<div class="small muted mt8">Порт ${esc(String(s.port || 8000))}. Нужна Wi-Fi сеть, к которой подключён телефон.</div>`}
    ${relay ? `<div class="relay-card mt12">
      <div class="row between" style="align-items:flex-start;gap:10px">
        <div style="min-width:0"><div class="sc-title">☁️ Удалённое управление (MQTT)</div>
          <div class="small muted">ESP32 и телефон сами подключаются к брокеру — телефону не нужен публичный IP и общая Wi-Fi с контроллером. Локальный HTTP остаётся запасным вариантом.</div></div>
        <span class="relay-status ${relayInfo.cls}" style="flex:0 0 auto">${esc(relayInfo.text)}</span>
      </div>
      <div class="row wrap mt8"><button class="btn btn-soft btn-sm" data-action="goto-relay">Настроить</button></div>
    </div>` : ''}
  </div>`;
}

/* Карточка настроек MQTT-ретранслятора для вкладки «Настройки» (только Android). */
function relaySettingsCardHtml() {
  const r = state.relay;
  if (!r) return '';
  const info = relayStatusInfo(r);
  const st = r.status || {};
  const stateLabel = { connected: 'подключено', connecting: 'подключение…', reconnecting: 'переподключение…', error: 'ошибка', disabled: 'выключено' }[info.state] || info.state;
  const broker = r.host ? `${r.host}:${r.port}${r.tls ? ' (TLS)' : ' (без TLS)'}` : 'брокер не указан';
  const online = info.state === 'connected' ? ` · устройств онлайн: ${Number(st.devices_online) || 0}` : '';
  const errLine = st.last_error ? `<div class="relay-error">Последняя ошибка: ${esc(st.last_error)}</div>` : '';
  const pwPlaceholder = r.password_set ? 'Сохранён — оставьте пустым, чтобы не менять' : 'Не задан';
  return `<div class="section-title"><h2>Удалённое управление (MQTT)</h2></div>
    <div class="card relay-card" id="relay-card">
      <form data-form="relay-form">
        <label class="form-check" style="padding-top:0"><span class="fc-text">Включить удалённое управление через MQTT-брокер<span class="hint" style="display:block">Телефон подключается к брокеру исходящим соединением и не работает как сервер</span></span>
          <input type="checkbox" class="switch" name="enabled" ${r.enabled ? 'checked' : ''}></label>
        <div class="form-grid">
          <div class="field span2"><label for="relay-host">Адрес брокера</label>
            <input id="relay-host" name="host" type="text" value="${esc(r.host || '')}" placeholder="broker.hivemq.cloud" autocomplete="off" autocapitalize="off" spellcheck="false"></div>
          <div class="field"><label for="relay-port">Порт</label>
            <input id="relay-port" name="port" type="number" min="1" max="65535" value="${esc(String(r.port || (r.tls ? 8883 : 1883)))}"></div>
          <div class="field"><label for="relay-username">Логин (необязательно)</label>
            <input id="relay-username" name="username" type="text" value="${esc(r.username || '')}" autocomplete="off" autocapitalize="off" spellcheck="false"></div>
          <div class="field span2"><label for="relay-password">Пароль</label>
            <input id="relay-password" name="password" type="password" value="" autocomplete="new-password" placeholder="${pwPlaceholder}"></div>
        </div>
        <label class="form-check"><span class="fc-text">TLS / SSL (рекомендуется)<span class="hint" style="display:block">Проверка сертификата и имени хоста; без TLS данные идут открытым текстом</span></span>
          <input type="checkbox" class="switch" name="tls" data-change="relay-tls" ${r.tls ? 'checked' : ''}></label>
        ${r.password_set ? `<label class="form-check"><span class="fc-text">Очистить сохранённый пароль</span><input type="checkbox" class="switch" name="password_clear"></label>` : ''}
        <button type="submit" class="btn btn-primary">Сохранить</button>
      </form>
      <div class="relay-state mt12">
        <span class="relay-status ${info.cls}">${esc(stateLabel)}</span>
        <span class="small muted">${esc(broker)}${online}</span>
      </div>
      ${errLine}
      <div class="relay-hint mt12">Укажите в <code>config.h</code> прошивки ESP32: <code>MQTT_HOST</code>, <code>MQTT_PORT</code>, <code>MQTT_TLS</code> (1/0), <code>MQTT_USER</code>, <code>MQTT_PASSWORD</code> и тот же <code>DEVICE_TOKEN</code>, что в приложении. Темы MQTT строятся автоматически из SHA-256 токена устройства — телефон и ESP32 могут находиться в разных сетях с интернетом: оба подключаются к брокеру исходящим соединением. Рекомендуется брокер с TLS и логином/паролем (HiveMQ Cloud, EMQX Cloud или собственный Mosquitto); локальный HTTP-сервер остаётся запасным вариантом дома.</div>
    </div>`;
}

/* ---------- автообновления Android-приложения (GitHub Releases) ---------- */
function fmtSize(bytes) {
  const b = Number(bytes) || 0;
  if (b >= 1048576) return (b / 1048576).toFixed(1).replace('.', ',') + ' МБ';
  return Math.max(1, Math.round(b / 1024)) + ' КБ';
}

function updateBannerHtml() {
  const u = state.update;
  if (!state.nativeMode || !u || !u.available) return '';
  const label = u.state === 'ready'
    ? `⬆️ Обновление «Садок» ${esc(u.latest_version || '')} скачано — установить`
    : `⬆️ Доступно обновление «Садок» ${esc(u.latest_version || '')}`;
  return `<button class="update-banner" data-action="go" data-tab="settings"><span>${label}</span><span class="nowrap">Открыть →</span></button>`;
}

function updatesCardHtml() {
  const u = state.update || {};
  const cur = u.current_version || '—';
  const st = u.state || 'idle';
  const busy = ['checking', 'downloading', 'installing'].includes(st);
  const canInstall = u.can_install !== false;
  const checkBtn = `<button class="btn btn-secondary btn-sm" data-action="update-check" ${busy ? 'disabled' : ''}>↻ Проверить обновления</button>`;
  let line = '';
  let extra = '';
  // Кнопка проверки показывается во всех состояниях (в занятых — заблокирована);
  // ветки ниже заменяют её набором основных действий.
  let actions = checkBtn;
  if (st === 'checking') {
    line = 'Проверяем обновления на GitHub…';
  } else if (st === 'up_to_date') {
    line = `Установлена последняя версия${u.latest_version ? ' (' + esc(u.latest_version) + ')' : ''}.`;
  } else if (st === 'idle') {
    line = 'Проверьте, есть ли новая версия на GitHub. Обновления также проверяются автоматически в фоне.';
  } else if (st === 'available') {
    line = `Доступна новая версия ${esc(u.latest_version || '')}${u.published_at ? ' от ' + esc(fmtDate(u.published_at)) : ''}.`;
    if (u.notes) extra = `<div class="update-notes"><b>Что нового:</b>\n${esc(u.notes)}</div>`;
    actions = `<button class="btn btn-primary btn-sm" data-action="update-download">⬇ Скачать обновление${u.apk_size ? ' (' + fmtSize(u.apk_size) + ')' : ''}</button>` + checkBtn;
  } else if (st === 'downloading') {
    line = `Скачивание обновления… ${u.progress || 0}%`;
    extra = `<div class="update-progress"><div style="width:${Math.max(2, u.progress || 0)}%"></div></div>`;
  } else if (st === 'ready') {
    line = `Обновление ${esc(u.latest_version || '')} скачано и проверено. Нажмите «Установить обновление» и подтвердите установку в системном окне Android.`;
    if (u.notes) extra = `<div class="update-notes"><b>Что нового:</b>\n${esc(u.notes)}</div>`;
    actions = `<button class="btn btn-primary btn-sm" data-action="update-install">⬆ Установить обновление</button>` + checkBtn;
  } else if (st === 'need_permission') {
    line = canInstall
      ? 'Разрешение получено. Нажмите «Установить обновление» и подтвердите установку.'
      : 'Android требует разрешить установку обновлений для «Садка». Нажмите кнопку, включите переключатель «Разрешить из этого источника» и вернитесь в приложение.';
    actions = `<button class="btn btn-primary btn-sm" data-action="update-install">${canInstall ? '⬆ Установить обновление' : '⚙ Разрешить установку'}</button>`;
  } else if (st === 'installing') {
    line = 'Подтвердите установку в системном окне. После установки приложение перезапустится автоматически.';
  } else if (st === 'installed') {
    line = 'Обновление установлено. Перезапустите приложение, если оно не перезапустилось само.';
  } else if (st === 'error') {
    line = `Ошибка: ${esc(u.error || 'не удалось выполнить действие')}`;
    if (u.available && u.download_url) {
      if (u.notes) extra = `<div class="update-notes"><b>Что нового:</b>\n${esc(u.notes)}</div>`;
      actions = `<button class="btn btn-primary btn-sm" data-action="update-download">⬇ Скачать обновление заново${u.apk_size ? ' (' + fmtSize(u.apk_size) + ')' : ''}</button>` + checkBtn;
    } else if (u.downloaded) {
      actions = `<button class="btn btn-primary btn-sm" data-action="update-install">⬆ Установить обновление</button>` + checkBtn;
    }
  }
  return `<div class="card update-card">
    <div class="row between" style="align-items:flex-start;gap:10px">
      <div style="min-width:0"><div class="sc-title">⬆️ Обновления приложения</div>
        <div class="small muted">Установлена версия <b>${esc(cur)}</b>${u.state === 'available' ? '' : (u.latest_version && st !== 'idle' && st !== 'error' ? ' · на GitHub: ' + esc(u.latest_version) : '')}</div></div>
    </div>
    <div class="mt8" style="font-size:14px">${line}</div>
    ${st === 'downloading' ? extra : ''}
    ${st !== 'downloading' ? extra : ''}
    <div class="update-actions">${actions}</div>
    <div class="small muted mt8">Обновления загружаются из GitHub-релизов <code>${esc(u.repo || '')}</code>${u.last_checked_at ? ' · проверено ' + esc(fmtDateTime(u.last_checked_at)) : ''}. APK проверяется по контрольной сумме и подписи.</div>
  </div>`;
}

function refreshUpdateCard() {
  const el = $('#update-card');
  if (el) el.innerHTML = updatesCardHtml();
}

function startUpdatePoll() {
  clearTimeout(state.updatePollTimer);
  if (!state.nativeMode || state.tab !== 'settings' || !$('#update-card')) return;
  const st = state.update && state.update.state;
  if (!st || !['downloading', 'installing', 'need_permission'].includes(st)) return;
  const delay = st === 'downloading' ? 900 : 2500;
  state.updatePollTimer = setTimeout(async () => {
    if (state.tab !== 'settings' || !$('#update-card')) return;
    try {
      const prev = state.update && state.update.state;
      const u = await api('/update/status');
      state.update = u;
      refreshUpdateCard();
      if (prev !== u.state) {
        if (u.state === 'ready') toast('Обновление скачано — можно устанавливать', 'ok');
        if (u.state === 'error') toast(u.error || 'Ошибка обновления', 'err');
        if (u.state === 'need_permission') toast('Разрешите установку для «Садка» и вернитесь в приложение', '');
      }
    } catch (e) { /* повторим на следующем шаге */ }
    startUpdatePoll();
  }, delay);
}

window.addEventListener('focus', async () => {
  if (!state.nativeMode || state.auth.authenticated === false || !state.update) return;
  try {
    const prev = state.update.state;
    const u = await api('/update/status');
    state.update = u;
    if (state.tab === 'settings' && $('#update-card')) { refreshUpdateCard(); startUpdatePoll(); }
    if (prev === 'installing' && u.state === 'ready') toast('Установка не завершена — попробуйте ещё раз', '');
    if (u.state === 'installed') toast('Обновление установлено', 'ok');
  } catch (e) { /* игнорируем */ }
});

function weatherHtml(advice) {
  if (!advice.location) {
    return `<section class="wx-compact wx-compact-empty">
      <div class="wx-main">
        <div class="wx-emoji" aria-hidden="true">📍</div>
        <div class="wx-empty-text"><b>Укажите место сада</b><span class="small muted">Покажем погоду и подскажем дела по сезону</span></div>
        <button type="button" class="btn btn-primary btn-sm" data-action="go" data-tab="settings">Указать</button>
      </div>
    </section>`;
  }
  const w = advice.weather;
  if (!w) {
    return `<section class="wx-compact wx-compact-empty">
      <div class="wx-main">
        <div class="wx-emoji" aria-hidden="true">🌤️</div>
        <div class="wx-empty-text"><b>Прогноз недоступен</b><span class="small muted">${esc((advice.weather_info && advice.weather_info.error) || 'Нет связи с Open-Meteo')}</span></div>
        <button type="button" class="btn btn-secondary btn-sm" data-action="refresh-weather">Повторить</button>
      </div>
    </section>`;
  }
  const cur = w.current || {};
  const daily = w.daily || [];
  const d0 = daily[0] || {};
  const days = daily.slice(0, 4).map((d, i) => {
    const label = i === 0 ? 'Сегодня' : weekdayShort(d.date);
    const pop = d.precip_prob_max || 0;
    return `<div class="wx-mini-day"><span class="wx-mini-dn">${label}</span><span class="wx-mini-ico" aria-hidden="true">${esc(d.emoji || '🌡️')}</span><span class="wx-mini-t">${fmtTemp(d.temp_max)} <small>${fmtTemp(d.temp_min)}</small></span>${pop >= 20 ? `<span class="wx-mini-pop">💧${Math.round(pop)}%</span>` : ''}</div>`;
  }).join('');
  const stale = w.stale
    ? `<div class="wx-stale">⚠️ Прогноз устарел${w.fetched_at ? ' (' + esc(fmtDateTime(w.fetched_at)) + ')' : ''}</div>`
    : '';
  return `<section class="wx-compact${w.stale ? ' is-stale' : ''}" aria-label="Погода">
    <div class="wx-main">
      <div class="wx-emoji" aria-hidden="true">${esc(cur.emoji || '🌡️')}</div>
      <div class="wx-now">
        <div class="wx-temp">${fmtTemp(cur.temperature)}</div>
        <div class="wx-desc">${esc(cur.description || 'Погода')}<span class="wx-feel"> ощущается ${fmtTemp(cur.feels_like)}</span></div>
      </div>
      <div class="wx-side">
        <div class="wx-loc">📍 ${esc((advice.location && advice.location.name) || 'Сад')}</div>
        <div class="wx-meta">💨 ${fmtNum(cur.wind_speed, 1)} м/с · 💧 ${fmtNum(cur.humidity)}%</div>
      </div>
      <button type="button" class="wx-refresh" data-action="refresh-weather" aria-label="Обновить погоду" title="Обновить погоду">↻</button>
    </div>
    <div class="wx-days">${days}</div>
    ${stale}
    <div class="wx-foot"><span>Open-Meteo · ${esc(fmtTime(w.fetched_at))}</span>${d0.sunrise ? `<span>🌅 ${timeOfNaive(d0.sunrise)}</span>` : ''}${d0.sunset ? `<span>🌇 ${timeOfNaive(d0.sunset)}</span>` : ''}</div>
  </section>`;
}

function zoneMiniHtml(z) {
  const has = z.moisture !== null && z.moisture !== undefined;
  const low = has && z.moisture <= z.moisture_min;
  const dotCls = z.active_event ? 'water' : (z.device_online ? 'ok' : '');
  const val = has ? `<span style="color:${low ? 'var(--danger)' : 'var(--text)'}">${fmtNum(z.moisture)}%</span><small>порог ${fmtNum(z.moisture_min)}%</small>` : '<span class="muted" style="font-size:15px">нет данных</span>';
  return `<button class="zone-mini" data-action="go" data-tab="water" aria-label="Зона ${esc(z.name)}">
    <div class="zm-name"><span class="zm-dot ${dotCls}"></span>${esc(z.name)}</div>
    <div class="zm-val">${val}</div>
    <div class="small muted" style="margin-top:2px">${z.active_event ? '💦 идёт полив' : (has ? (low ? '💧 нужен полив' : '✅ влажность в норме') : (z.device_online ? 'датчик не передаёт данные' : 'контроллер не на связи'))}</div>
  </button>`;
}

function recCardHtml(c) {
  const icon = CAT_ICONS[c.category] || '📌';
  const names = c.plant_names || [];
  const plants = names.slice(0, 5).map((n) => `<span class="chip chip-plain">${esc(n)}</span>`).join('') +
    (names.length > 5 ? `<span class="chip chip-plain">+${names.length - 5}</span>` : '');
  const actions = (c.actions || []).map((a) => `<li>${esc(a)}</li>`).join('');
  let button = '';
  if (c.done_kind) {
    button = `<button class="btn btn-soft btn-sm" data-action="complete-advice" data-id="${esc(c.id)}">✓ Выполнено</button>`;
  } else if (['watering', 'soil', 'sensor'].includes(c.category)) {
    button = `<button class="btn btn-ghost btn-sm" data-action="go" data-tab="water">Открыть полив →</button>`;
  } else if (c.category === 'settings') {
    button = `<button class="btn btn-ghost btn-sm" data-action="go" data-tab="settings">Настройки →</button>`;
  } else if (c.category === 'garden') {
    button = `<button class="btn btn-ghost btn-sm" data-action="go" data-tab="library">В библиотеку →</button>`;
  }
  return `<article class="rec p${c.priority}" data-rec-id="${esc(c.id)}">
    <div class="rec-badges">
      <span class="badge b-p${c.priority}">${esc(c.priority_label)}</span>
      <span class="badge b-neutral">${icon} ${esc(c.category_label)}</span>
      ${c.time_window ? `<span class="rec-window">⏰ ${esc(c.time_window)}</span>` : ''}
    </div>
    <h3>${esc(c.title)}</h3>
    <p class="rec-detail">${esc(c.detail)}</p>
    ${actions ? `<ul class="rec-actions">${actions}</ul>` : ''}
    ${c.reason ? `<details class="rec-reason"><summary>Почему так</summary><p>${esc(c.reason)}</p></details>` : ''}
    ${(plants || button) ? `<div class="rec-foot">${plants ? `<div class="rec-plants">${plants}</div>` : '<div class="grow"></div>'}${button}</div>` : ''}
  </article>`;
}

const ADVICE_VISIBLE_LIMIT = 8;

function adviceListHtml(recs) {
  if (recs.length <= ADVICE_VISIBLE_LIMIT) return recs.map(recCardHtml).join('');
  const first = recs.slice(0, ADVICE_VISIBLE_LIMIT).map(recCardHtml).join('');
  const restCount = recs.length - ADVICE_VISIBLE_LIMIT;
  const rest = recs.slice(ADVICE_VISIBLE_LIMIT).map(recCardHtml).join('');
  return `${first}<div id="advice-more" class="hidden">${rest}</div>
    <button class="btn btn-secondary btn-block mt8" id="advice-more-btn" data-action="show-more-advice">Показать ещё ${restCount} ${plural(restCount, 'рекомендацию', 'рекомендации', 'рекомендаций')}</button>`;
}

function plantPhotoSrc(p) {
  const ph = p && typeof p.photo === 'string' ? p.photo.trim() : '';
  return /^img\/plants\/[a-z0-9_\-]+\.(jpg|jpeg|png|webp)$/.test(ph) ? '/static/' + encodeURI(ph) : '';
}

function plantThumbHtml(p, cls = '') {
  const src = plantPhotoSrc(p);
  if (src) return `<img class="plant-photo ${cls}" loading="lazy" decoding="async" src="${src}" alt="${esc((p && p.name) || 'Растение')}">`;
  return `<span class="plant-emoji ${cls}" aria-hidden="true">${esc((p && p.image_emoji) || '🌱')}</span>`;
}

function homeHeroHtml(advice) {
  const loc = advice && advice.location && advice.location.name;
  const todayLabel = new Date().toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' });
  return `<section class="home-hero">
    <img class="home-hero-art" src="/static/img/ui/hero_botanical.svg" alt="" aria-hidden="true">
    <div class="home-hero-body">
      <div class="home-hero-greet">🌿 Садок · ${esc(todayLabel)}</div>
      <h1 class="home-hero-title">Ваш сад под присмотром</h1>
      <div class="home-hero-meta">${loc ? `📍 ${esc(loc)}` : '📍 Укажите место сада в настройках'}</div>
    </div>
  </section>`;
}

function homeTilesHtml() {
  const tiles = [
    { tab: 'library', cls: 'tile-library', icon: '/static/img/ui/tile_library.svg', emoji: '📚', title: 'Библиотека растений', sub: 'Все культуры России: уход, болезни, вредители и фото' },
    { tab: 'agronom', cls: 'tile-agronom', icon: '/static/img/ui/tile_agronom.svg', emoji: '🩺', title: 'Агроном', sub: 'Фото-диагностика, подбор по культуре и план по погоде' },
    { tab: 'garden', cls: 'tile-garden', icon: '/static/img/ui/tile_garden.svg', emoji: '🌱', title: 'Мой сад', sub: 'Ваши растения, дела на сегодня и журнал ухода' },
  ];
  return `<nav class="home-tiles" aria-label="Разделы">
    ${tiles.map((t, i) => `<button type="button" class="home-tile ${t.cls}" style="--i:${i}" data-action="go" data-tab="${t.tab}">
      <span class="home-tile-art"><span class="home-tile-emoji" aria-hidden="true">${t.emoji}</span><img src="${t.icon}" alt="" aria-hidden="true" loading="eager" onerror="this.remove()"></span>
      <span class="home-tile-body"><span class="home-tile-title">${esc(t.title)}</span><span class="home-tile-sub">${esc(t.sub)}</span></span>
      <span class="home-tile-go" aria-hidden="true">›</span>
    </button>`).join('')}
  </nav>`;
}

function todayHtml() {
  const advice = state.advice || {};
  let recs = advice.recommendations || [];
  if (!advice.location) recs = recs.filter((c) => c.rule !== 'setup_location');
  const bp = {};
  recs.forEach((c) => { bp[c.priority] = (bp[c.priority] || 0) + 1; });
  const badges = [];
  if (bp['1']) badges.push(`<span class="badge b-p1">Срочно: ${bp['1']}</span>`);
  if (bp['2']) badges.push(`<span class="badge b-p2">Важно: ${bp['2']}</span>`);
  if (bp['3']) badges.push(`<span class="badge b-p3">Рекомендации: ${bp['3']}</span>`);
  if (bp['4']) badges.push(`<span class="badge b-p4">К сведению: ${bp['4']}</span>`);
  return `
    ${homeHeroHtml(advice)}
    ${weatherHtml(advice)}
    ${homeTilesHtml()}
    ${updateBannerHtml()}
    ${state.nativeMode && (!state.server || !state.server.running || !state.server.ip) ? serverCardHtml() : ''}
    ${remindersBlockHtml()}
    <div class="section-title"><h2>Рекомендации на сегодня</h2><span class="sub">${recs.length} ${plural(recs.length, 'совет', 'совета', 'советов')}</span></div>
    <div class="advice-summary">${badges.join('')}</div>
    <div class="mt12" id="advice-list">
      ${recs.length ? adviceListHtml(recs) : `<div class="empty"><div class="empty-ico">🌿</div><h3>Срочных дел нет</h3><p>Сад под контролем. Загляните позже или проверьте прогноз.</p></div>`}
    </div>
    <p class="small muted mt12" style="text-align:center;line-height:1.45">Рекомендации носят справочный характер. Препараты применяйте строго по инструкции производителя, соблюдайте сроки ожидания до сбора урожая и меры безопасности.</p>`;
}

function reminderMetaHtml(t) {
  const kind = esc(t.kind_label || '');
  if (t.done) {
    return `<span class="reminder-meta">${kind}${t.completed_at ? ' · выполнено в ' + esc(fmtTime(t.completed_at)) : ' · выполнено'}</span>`;
  }
  const parts = [];
  if (kind) parts.push(kind);
  if (t.deadline_at) parts.push('до ' + esc(fmtTime(t.deadline_at)));
  let left = '';
  const dl = t.deadline_at ? new Date(t.deadline_at).getTime() : NaN;
  // Сервер уже посчитал remaining_sec относительно своих часов (учитывает и демо-время) — используем его.
  const leftMs = typeof t.remaining_sec === 'number' ? t.remaining_sec * 1000 : (isNaN(dl) ? NaN : dl - Date.now());
  if (!isNaN(leftMs)) {
    const diffMin = Math.floor(leftMs / 60000);
    if (t.overdue || diffMin < 0) left = ' <span class="reminder-meta overdue">срок истёк</span>';
    else if (diffMin < 1) left = ' <span class="reminder-meta">осталось меньше минуты</span>';
    else if (diffMin < 60) left = ` <span class="reminder-meta">осталось ${diffMin} мин</span>`;
    else left = ` <span class="reminder-meta">осталось ${Math.floor(diffMin / 60)} ч ${diffMin % 60} мин</span>`;
  }
  return `<span class="reminder-meta">${parts.join(' · ')}</span>${left}`;
}

function remindersBlockHtml() {
  const rem = state.reminders;
  if (!rem || !Array.isArray(rem.tasks)) return '';
  const tasks = rem.tasks;
  const hints = [];
  if (rem.enabled === false) hints.push('Напоминания выключены в настройках.');
  if (rem.notifications_allowed === false) hints.push('Разрешите уведомления для «Садка» в настройках Android, чтобы получать напоминания.');
  if (!tasks.length && !hints.length) return '';
  const pendingCount = tasks.filter((t) => !t.done).length;
  const items = tasks.map((t) => {
    const done = !!t.done;
    const title = esc(t.title || t.kind_label || 'Дело');
    return `<div class="reminder-item${done ? ' done' : ''}">
      <button type="button" class="reminder-check${done ? ' done' : ''}" role="checkbox" aria-checked="${done ? 'true' : 'false'}" aria-pressed="${done ? 'true' : 'false'}" aria-label="${done ? 'Выполнено' : 'Отметить выполненным'}: ${title}" data-action="complete-reminder" data-key="${esc(t.key || '')}"${done ? ' disabled' : ''}>${done ? '✓' : ''}</button>
      <div class="reminder-main">
        <div class="reminder-title${done ? ' done' : ''}">${title}</div>
        <div class="reminder-sub">${reminderMetaHtml(t)}</div>
      </div>
    </div>`;
  }).join('');
  return `
    <div class="section-title"><h2>Дела на сегодня</h2><span class="sub reminder-count">${tasks.length ? (pendingCount ? `осталось ${pendingCount}` : 'всё выполнено') : ''}</span></div>
    <div class="card reminder-card">
      ${hints.map((h) => `<div class="reminder-hint">${esc(h)}</div>`).join('')}
      ${items}
    </div>`;
}

async function onCompleteReminder(key, btn) {
  if (!key || !btn || btn.disabled) return;
  btn.disabled = true;
  try {
    await api('/reminders/complete', { method: 'POST', body: { key } });
    toast('Готово: отмечено', 'ok');
    await showTab('today', { silent: true, keepScroll: true });
  } catch (e) {
    btn.disabled = false;
    if (e && e.status !== 401) toast((e && e.message) || String(e), 'err');
  }
}

async function onCompleteAdvice(cardId, btn) {
  const rec = ((state.advice && state.advice.recommendations) || []).find((c) => c.id === cardId);
  if (!rec) return;
  btn.disabled = true;
  try {
    const res = await api('/advice/complete', { method: 'POST', body: {
      category: rec.category, title: rec.title, plant_ids: rec.plants || [], zone_id: rec.zone_id === undefined ? null : rec.zone_id,
    } });
    toast(`Отмечено выполненным: ${rec.title}${res.created > 1 ? ` (${res.created} раст.)` : ''}`, 'ok');
    await showTab('today', { silent: true, keepScroll: true });
  } catch (e) {
    if (e.status !== 401) toast(e.message, 'err');
    btn.disabled = false;
  }
}

/* ============================================================
   7. БИБЛИОТЕКА
   ============================================================ */
function libraryHtml() {
  const total = state.plants.length;
  const chips = [{ id: 'all', name: 'Все', icon: '🌿', count: total }, ...state.groups].map((g) =>
    `<button class="chip ${state.libGroup === g.id ? 'active' : ''}" data-action="lib-group" data-group="${esc(g.id)}">${esc(g.icon || '📚')} ${esc(g.name)} <span style="opacity:.7;font-weight:600">${g.count}</span></button>`).join('');
  return `
    <div class="search-box"><span class="s-ico" aria-hidden="true">🔍</span>
      <input id="lib-search" type="search" placeholder="Поиск: яблоня, парша, тля, «томат»…" value="${esc(state.libQuery)}" autocomplete="off" aria-label="Поиск по библиотеке растений">
    </div>
    <div class="chips-row mt12" id="lib-chips" role="tablist" aria-label="Группы растений">${chips}</div>
    <div class="row between" style="margin:2px 2px 9px">
      <span class="small muted" id="lib-count"></span>
      <button class="btn btn-ghost btn-sm" data-action="lib-reset-filter" id="lib-reset">Сбросить</button>
    </div>
    <div class="lib-grid" id="lib-list"></div>`;
}

function filteredPlants() {
  const q = state.libQuery.trim().toLowerCase();
  const words = q.split(/\s+/).filter(Boolean);
  return state.plants.filter((p) => {
    if (state.libGroup !== 'all' && p.group !== state.libGroup) return false;
    if (!words.length) return true;
    const hay = [p.name, p.latin, p.summary, (p.tags || []).join(' '), (p.diseases || []).join(' '), (p.pests || []).join(' '), p.watering || ''].join(' ').toLowerCase();
    return words.every((w) => hay.includes(w));
  });
}

function plantCardHtml(p) {
  const tags = (p.tags || []).slice(0, 3).map((t) => `<span class="tag">${esc(t)}</span>`).join('');
  return `<button class="plant-card" data-action="open-plant" data-id="${esc(p.id)}">
    ${plantThumbHtml(p, 'pc-photo')}
    <div class="pc-body">
      <h3>${esc(p.name)} <span class="latin">${esc(p.latin)}</span></h3>
      <div class="pc-sum">${esc(p.summary)}</div>
      <div class="tag-row">${tags}</div>
      <div class="plant-meta"><span>${SUN_LABELS[p.sun] || '☀️'}</span><span>💧 ${WATER_LABELS[p.water_need] || 'средняя'}</span><span>❄️ зона ${esc(p.hardiness_zone || '—')}</span></div>
    </div>
  </button>`;
}

function renderLibraryList() {
  const list = $('#lib-list');
  if (!list) return;
  const items = filteredPlants();
  list.innerHTML = items.length ? items.map(plantCardHtml).join('') :
    `<div class="empty" style="grid-column:1/-1"><div class="empty-ico">🔎</div><h3>Ничего не найдено</h3><p>Попробуйте изменить запрос или выбрать другую группу.</p></div>`;
  const cnt = $('#lib-count');
  if (cnt) {
    const g = state.libGroup === 'all' ? null : state.groups.find((x) => x.id === state.libGroup);
    cnt.textContent = `${items.length} ${plural(items.length, 'растение', 'растения', 'растений')}${g ? ' · ' + g.name : ''}${state.libQuery.trim() ? ' · поиск «' + state.libQuery.trim() + '»' : ''}`;
  }
  const reset = $('#lib-reset');
  if (reset) reset.classList.toggle('hidden', state.libGroup === 'all' && !state.libQuery.trim());
}

async function openPlantDetail(id) {
  closeDetailDom();
  state.plantDetailId = id;
  const overlay = document.createElement('div');
  overlay.className = 'plant-detail';
  overlay.id = 'plant-detail';
  overlay.innerHTML = `<div class="detail-bar"><button class="btn-icon" data-action="close-plant" aria-label="Назад">←</button><div class="db-title">Загрузка…</div></div><div class="detail-body"><div class="skeleton" style="height:90px"></div><div class="skeleton" style="height:180px"></div><div class="skeleton"></div></div>`;
  document.body.appendChild(overlay);
  try {
    const p = await api('/library/plants/' + encodeURIComponent(id));
    if (state.plantDetailId !== id) return;
    state.plantDetail = p;
    overlay.innerHTML = detailHtml(p);
  } catch (e) {
    if (e.status === 401) return;
    overlay.innerHTML = `<div class="detail-bar"><button class="btn-icon" data-action="close-plant" aria-label="Назад">←</button><div class="db-title">Ошибка</div></div><div class="detail-body"><div class="empty"><div class="empty-ico">😕</div><h3>Не удалось открыть растение</h3><p>${esc(e.message)}</p></div></div>`;
  }
}

function detailHtml(p) {
  const water = p.water || {};
  const care = p.care || {};
  const planting = p.planting || {};
  const pruning = care.pruning || {};
  const facts = [
    ['☀️ Свет', SUN_LABELS[p.sun] || '—'],
    ['💧 Полив', `${WATER_LABELS[water.need] || '—'}${water.mm_per_day ? ` · ${fmtNum(water.mm_per_day, 1)} мм/сут` : ''}`],
    ['🔥 Жара', `стресс выше ${fmtC(p.heat_sensitive_above_c)}`],
    ['❄️ Морозостойкость', `зона ${p.hardiness_zone || '—'} · до ${fmtC(p.frost_tolerance_c)}`],
    ['🧪 pH почвы', p.ph || '—'],
    ['📏 Посадка', `${p.planting && planting.spacing_cm ? planting.spacing_cm + ' см шаг' : '—'}${planting.depth_cm ? ' · ' + planting.depth_cm + ' см' : ''}`],
    ['🛡️ Риск болезней', { low: 'низкий', medium: 'средний', high: 'высокий' }[p.disease_risk] || '—'],
    ['🌍 Группа', p.group_name || '—'],
  ].map(([k, v]) => `<div class="fact"><div class="f-k">${k}</div><div class="f-v">${esc(v)}</div></div>`).join('');

  const ferts = (care.fertilizing || []).map((f) => `<div class="fert-item"><div class="fm">${esc(monthsLabel(f.months))}</div><div>${esc(f.what)}</div>${f.why ? `<div class="small muted">Зачем: ${esc(f.why)}</div>` : ''}</div>`).join('');
  const seasonal = (p.seasonal || []).map((b) => `<div class="date-row"><span class="date-badge">${esc(monthsLabel(b.months))}</span></div><ul class="info-list" style="margin-bottom:10px">${(b.tasks || []).map((t) => `<li>${esc(t)}</li>`).join('')}</ul>`).join('');
  const diseases = (p.diseases || []).map((d) => accHtml('🦠', d.name, `
    <div class="sym"><b>Симптомы:</b> ${esc(d.symptoms)}</div>
    ${diseasePhotoHtml(d)}
    <h4>Как лечить</h4><ul>${(d.treatment || []).map((t) => `<li>${esc(t)}</li>`).join('')}</ul>
    <h4>Профилактика</h4><ul>${(d.prevention || []).map((t) => `<li>${esc(t)}</li>`).join('')}</ul>`)).join('');
  const pests = (p.pests || []).map((d) => accHtml('🐛', d.name, `
    <div class="sym"><b>Признаки:</b> ${esc(d.symptoms)}</div>
    ${diseasePhotoHtml(d)}
    <h4>Как обрабатывать</h4><ul>${(d.treatment || []).map((t) => `<li>${esc(t)}</li>`).join('')}</ul>
    <h4>Профилактика</h4><ul>${(d.prevention || []).map((t) => `<li>${esc(t)}</li>`).join('')}</ul>`)).join('');
  const good = (p.companions_good || []).map((x) => `<span class="chip chip-plain">✅ ${esc(x)}</span>`).join('');
  const bad = (p.companions_bad || []).map((x) => `<span class="chip chip-plain">⛔ ${esc(x)}</span>`).join('');
  const tags = (p.tags || []).map((t) => `<span class="tag">${esc(t)}</span>`).join('');

  return `<div class="detail-bar">
      <button class="btn-icon" data-action="close-plant" aria-label="Назад к библиотеке">←</button>
      <div class="db-title">${esc(p.name)}</div><div class="grow"></div>
      <button class="btn btn-primary btn-sm" data-action="add-plant" data-id="${esc(p.id)}">＋ В сад</button>
    </div>
    <div class="detail-body">
      <div class="detail-hero detail-hero-photo">
        ${plantThumbHtml(p, 'detail-photo')}
        <div class="detail-hero-text"><h1>${esc(p.name)}</h1><div class="latin">${esc(p.latin)}</div>
          ${p.photo_credit ? `<div class="photo-credit-line">${esc(p.photo_credit)}</div>` : ''}
          <div class="tag-row mt8">${tags}</div></div>
      </div>
      <div class="card">
        <p style="font-size:14.5px;line-height:1.5">${esc(p.summary)}</p>
        <div class="facts-grid mt12">${facts}</div>
      </div>
      <div class="section-title"><h2>Уход</h2></div>
      <div class="card">
        <div class="care-block"><div class="cb-title">💧 Полив</div><p>${esc(care.watering || '—')}</p>${water.notes ? `<p class="small muted mt8">${esc(water.notes)}</p>` : ''}</div>
        <div class="care-block"><div class="cb-title">🌱 Почва и посадка</div><p>${esc(p.soil || '—')}${p.ph ? ` · pH ${esc(p.ph)}` : ''}</p>
          <p class="small muted mt8">Когда сажать: ${esc(planting.when || '—')}${planting.notes ? '. ' + esc(planting.notes) : ''}</p></div>
        <div class="care-block"><div class="cb-title">✂️ Обрезка${pruning.when_months && pruning.when_months.length ? ` <span class="badge b-neutral">${esc(monthsLabel(pruning.when_months))}</span>` : ''}</div><p>${esc(pruning.how || '—')}</p></div>
        <div class="care-block"><div class="cb-title">🧪 Подкормка</div>${ferts || '<p>—</p>'}</div>
        <div class="care-block"><div class="cb-title">🍂 Мульчирование</div><p>${esc(care.mulching || '—')}</p></div>
        <div class="care-block" style="margin-bottom:0"><div class="cb-title">❄️ Зимовка</div><p>${esc(care.winterizing || '—')}</p></div>
      </div>
      <div class="section-title"><h2>Календарь сезонных работ</h2></div>
      <div class="card">${seasonal || '<p class="muted">—</p>'}</div>
      <div class="section-title"><h2>Болезни</h2><span class="sub">${(p.diseases || []).length}</span></div>
      ${diseases || '<div class="card muted">Нет данных</div>'}
      <div class="section-title"><h2>Вредители</h2><span class="sub">${(p.pests || []).length}</span></div>
      ${pests || '<div class="card muted">Нет данных</div>'}
      <div class="section-title"><h2>Соседи по грядке</h2></div>
      <div class="card"><div class="tag-row">${good || '<span class="muted">—</span>'}</div>
        ${bad ? `<div class="small muted mt12" style="margin-bottom:5px">Не стоит сажать рядом:</div><div class="tag-row">${bad}</div>` : ''}</div>
      <div class="danger-note mt12">⚠️ Препараты применяйте строго по инструкции производителя, соблюдайте срок ожидания до сбора урожая и меры личной безопасности. Не опрыскивайте инсектицидами цветущие растения днём — это губит пчёл. Сведения носят справочный характер.</div>
      <button class="btn btn-primary btn-lg btn-block fab-add" data-action="add-plant" data-id="${esc(p.id)}">＋ Добавить «${esc(p.name)}» в «Мой сад»</button>
    </div>`;
}

function accHtml(icon, title, body) {
  return `<details class="acc"><summary><span aria-hidden="true">${icon}</span><span>${esc(title)}</span><span class="acc-arrow">▶</span></summary><div class="acc-body">${body}</div></details>`;
}

/* ---------- модалка «Добавить растение в сад» ---------- */
async function openAddPlantModal(plantId) {
  const prof = state.plantDetail && state.plantDetail.id === plantId ? state.plantDetail : (state.plants || []).find((p) => p.id === plantId);
  const name = prof ? prof.name : plantId;
  openModal(`
    <div class="sheet-head"><h3>В «Мой сад»: ${esc(name)}</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <form data-form="add-plant" data-plant="${esc(plantId)}">
      <div class="form-grid">
        <div class="field"><label for="ap-nick">Сорт или подпись</label><input id="ap-nick" name="nickname" type="text" maxlength="80" placeholder="например, Антоновка"></div>
        <div class="field"><label for="ap-qty">Количество</label><input id="ap-qty" name="quantity" type="number" min="1" max="9999" value="1" inputmode="numeric"></div>
        <div class="field"><label for="ap-date">Когда посажено</label><input id="ap-date" name="planted_on" type="date"></div>
        <div class="field"><label for="ap-notes">Заметка</label><input id="ap-notes" name="notes" type="text" maxlength="200" placeholder="место, особенности"></div>
      </div>
      <div class="sheet-actions"><button type="button" class="btn btn-secondary" data-action="close-modal">Отмена</button><button type="submit" class="btn btn-primary">Добавить в сад</button></div>
    </form>`);
}

/* ============================================================
   8. «МОЙ САД»
   ============================================================ */
function gardenHtml() {
  const items = state.garden;
  const plantCards = items.length ? items.map((it) => {
    const p = it.plant || {};
    const meta = [];
    if (it.planted_on) meta.push('посажено ' + fmtDate(it.planted_on));
    if (it.quantity > 1) meta.push(it.quantity + ' шт.');
    return `<div class="card">
      <div class="garden-item">
        ${plantThumbHtml(p, 'gi-photo')}
        <div class="gi-body">
          <div class="row between" style="align-items:flex-start"><h3>${esc(p.name || it.plant_id)}${it.nickname ? ` <span class="muted" style="font-weight:600">· ${esc(it.nickname)}</span>` : ''}</h3></div>
          <div class="gi-sub">${esc(meta.join(' · ') || 'в саду')}</div>
          ${it.notes ? `<div class="gi-note">📝 ${esc(it.notes)}</div>` : ''}
          <div class="gi-actions">
            <button class="btn btn-secondary btn-sm" data-action="open-plant" data-id="${esc(it.plant_id)}">📖 Карточка</button>
            <button class="btn btn-secondary btn-sm" data-action="edit-garden" data-id="${it.id}">✏️ Изменить</button>
            <button class="btn btn-danger btn-sm" data-action="delete-garden" data-id="${it.id}">Удалить</button>
          </div>
        </div>
      </div>
    </div>`;
  }).join('') : `<div class="empty"><div class="empty-ico">🌱</div><h3>В саду пока пусто</h3><p>Добавьте культуры из библиотеки — рекомендации станут персональными.</p>
      <button class="btn btn-primary mt12" data-action="go" data-tab="library">Открыть библиотеку</button></div>`;

  const kinds = Object.keys(CARE_KINDS);
  const logHtml = state.careLog.length ? state.careLog.map((e) => `<div class="event-row">
      <div class="ev-ico" aria-hidden="true">${(CARE_KINDS[e.kind] || CARE_KINDS.other).icon}</div>
      <div class="ev-main"><div class="ev-title">${esc(e.title)}</div>
        <div class="ev-sub">${esc(fmtDateTime(e.ts))} · ${esc((CARE_KINDS[e.kind] || CARE_KINDS.other).label)}${e.plant_name ? ' · ' + esc(e.plant_name) : ''}${e.zone_name ? ' · ' + esc(e.zone_name) : ''}${e.product ? ' · ' + esc(e.product) : ''}</div>
        ${e.note ? `<div class="ev-sub">${esc(e.note)}</div>` : ''}</div>
      <button class="btn-icon" data-action="delete-care-log" data-id="${e.id}" aria-label="Удалить запись" title="Удалить запись" style="width:32px;height:32px;font-size:14px">🗑</button>
    </div>`).join('') : '<p class="muted small">Журнал пуст. Отмечайте выполненные рекомендации на главной — записи появятся здесь.</p>';

  return `
    <div class="section-title"><h2>Растения в саду</h2><span class="sub">${items.length} ${plural(items.length, 'позиция', 'позиции', 'позиций')}</span></div>
    ${!items.length ? plantCards : plantCards + `<button class="btn btn-secondary btn-block mt8" data-action="go" data-tab="library">＋ Добавить растение из библиотеки</button>`}
    <div class="section-title"><h2>Журнал ухода</h2><button class="btn btn-soft btn-sm" data-action="add-care-log">＋ Запись</button></div>
    <div class="card" id="care-log-list">${logHtml}</div>`;
}

async function openGardenEditModal(itemId) {
  const item = state.garden.find((x) => x.id === itemId);
  if (!item) return;
  openModal(`
    <div class="sheet-head"><h3>${esc((item.plant && item.plant.name) || item.plant_id)}</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <form data-form="garden-edit" data-id="${item.id}">
      <div class="form-grid">
        <div class="field"><label for="ge-nick">Сорт или подпись</label><input id="ge-nick" name="nickname" type="text" maxlength="80" value="${esc(item.nickname || '')}"></div>
        <div class="field"><label for="ge-qty">Количество</label><input id="ge-qty" name="quantity" type="number" min="1" max="9999" value="${item.quantity}" inputmode="numeric"></div>
        <div class="field"><label for="ge-date">Когда посажено</label><input id="ge-date" name="planted_on" type="date" value="${esc(item.planted_on || '')}"></div>
        <div class="field"><label for="ge-notes">Заметка</label><input id="ge-notes" name="notes" type="text" maxlength="200" value="${esc(item.notes || '')}"></div>
      </div>
      <div class="sheet-actions"><button type="submit" class="btn btn-primary">Сохранить</button></div>
    </form>`);
}

function openCareLogModal() {
  const plantOpts = [];
  const seen = new Set();
  state.garden.forEach((it) => {
    const pid = it.plant_id;
    if (seen.has(pid)) return; seen.add(pid);
    plantOpts.push(`<option value="${esc(pid)}">${esc((it.plant && it.plant.name) || pid)}</option>`);
  });
  const kindOpts = Object.entries(CARE_KINDS).map(([k, v]) => `<option value="${k}">${v.icon} ${v.label}</option>`).join('');
  openModal(`
    <div class="sheet-head"><h3>Новая запись в журнал</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <form data-form="care-log">
      <div class="form-grid">
        <div class="field"><label for="cl-kind">Тип работы</label><select id="cl-kind" name="kind">${kindOpts}</select></div>
        <div class="field"><label for="cl-plant">Растение</label><select id="cl-plant" name="plant_id"><option value="">— любое / общее —</option>${plantOpts.join('')}</select></div>
      </div>
      <div class="field"><label for="cl-title">Что сделано</label><input id="cl-title" name="title" type="text" maxlength="200" required placeholder="например, Профилактическая обработка от парши"></div>
      <div class="field"><label for="cl-product">Препарат или удобрение</label><input id="cl-product" name="product" type="text" maxlength="200" placeholder="необязательно"></div>
      <div class="field"><label for="cl-note">Заметка</label><textarea id="cl-note" name="note" maxlength="1000" placeholder="дозировка, погода, результат…"></textarea></div>
      <div class="sheet-actions"><button type="button" class="btn btn-secondary" data-action="close-modal">Отмена</button><button type="submit" class="btn btn-primary">Сохранить запись</button></div>
    </form>`);
}

/* ============================================================
   9. ПОЛИВ
   ============================================================ */
function waterHtml() {
  const ov = state.overview;
  const cfg = ov.config;
  const zones = ov.zones || [];
  const devices = state.devices || [];
  const cfgEnabled = !!cfg.enabled;
  const onlineDevices = devices.filter((d) => d.online).length;

  const autoCard = `<div class="card">
    <div class="automation-bar">
      <div class="ab-text"><div class="ab-title">Автополив</div>
        <div class="small muted">${cfgEnabled ? 'Автоматика включена: зоны поливаются по датчикам и прогнозу' : 'Автоматика на паузе — решения не выполняются'}</div></div>
      <label class="row" style="cursor:pointer"><input type="checkbox" class="switch" data-change="toggle-auto" ${cfgEnabled ? 'checked' : ''} aria-label="Включить автополив"><span class="small" style="font-weight:700">${cfgEnabled ? 'Вкл' : 'Выкл'}</span></label>
    </div>
    <div class="row wrap mt12">
      <span class="status-pill ${onlineDevices ? 'on' : ''}">📡 Контроллеры: ${onlineDevices} из ${devices.length} онлайн</span>
      <span class="status-pill">⏱ Мин. пауза ${cfg.min_interval_min} мин</span>
      <span class="status-pill">🌧 Дождь ≥ ${fmtNum(cfg.rain_mm_threshold, 1)} мм / ${cfg.rain_prob_threshold}%</span>
      <span class="grow"></span>
      <button class="btn btn-danger btn-sm" data-action="stop-all" ${devices.length ? '' : 'disabled'}>■ Стоп всё</button>
    </div>
  </div>`;

  const zoneCards = zones.map(zoneCardHtml).join('');
  const noZones = `<div class="empty mt12"><div class="empty-ico">💧</div><h3>Зон полива пока нет</h3>
      <p>Создайте зону, привяжите её к контроллеру и каналам реле/датчика — «Садок» начнёт следить за влажностью и поливать автоматически.</p>
      <button class="btn btn-primary mt12" data-action="add-zone">＋ Создать зону</button></div>`;

  const deviceCards = devices.length ? devices.map((d) => {
    const kindLabel = d.kind === 'simulator' ? 'виртуальный (симулятор)' : 'ESP32';
    const stateRelays = d.state && d.state.relays ? Object.entries(d.state.relays) : [];
    const relaysTxt = stateRelays.length ? stateRelays.map(([ch, st]) => `реле ${esc(ch)}: ${st === 'on' ? 'открыто' : 'закрыто'}`).join(' · ') : '';
    return `<div class="card"><div class="device-card">
      <div class="dv-ico" aria-hidden="true">${d.kind === 'simulator' ? '🖥️' : '🔌'}</div>
      <div class="grow" style="min-width:0">
        <div class="row between" style="align-items:flex-start"><h3 style="font-size:15.5px;font-weight:800">${esc(d.name)}</h3>
          <span class="status-pill ${d.online ? 'on' : 'warn'}" style="font-size:11.5px;padding:2px 8px">${d.online ? '● онлайн' : '○ офлайн'}</span></div>
        <div class="small muted">${kindLabel}${d.firmware ? ` · прошивка ${esc(d.firmware)}` : ''} · ${d.last_seen_at ? 'на связи ' + esc(ageLabel(d.last_seen_age_sec !== null && d.last_seen_age_sec !== undefined ? d.last_seen_age_sec / 60 : null)) : 'ни разу не выходил на связь'}</div>
        ${d.zones && d.zones.length ? `<div class="tag-row mt8">${d.zones.map((z) => `<span class="tag">💧 ${esc(z.name)}</span>`).join('')}</div>` : '<div class="small muted mt8">Зоны не привязаны</div>'}
        ${relaysTxt ? `<div class="small muted mt8">${relaysTxt}</div>` : ''}
        ${d.state && d.state.rssi !== undefined && d.state.rssi !== null ? `<div class="small muted">Wi-Fi: ${esc(d.state.rssi)} dBm</div>` : ''}
        <div class="gi-actions">
          <button class="btn btn-secondary btn-sm" data-action="rotate-device" data-id="${d.id}">🔑 Новый токен</button>
          <button class="btn btn-danger btn-sm" data-action="delete-device" data-id="${d.id}">Удалить</button>
        </div>
      </div></div></div>`;
  }).join('') : '<p class="muted small">Контроллеров пока нет. Добавьте ESP32 или виртуальный контроллер-симулятор для проверки.</p>';

  const events = ov.events || [];
  const eventsHtml = events.length ? events.map(eventRowHtml).join('') : '<p class="muted small">Поливов пока не было.</p>';

  return `
    ${state.nativeMode ? serverCardHtml() : ''}
    ${autoCard}
    <div class="section-title"><h2>Зоны</h2>${zones.length ? '<button class="btn btn-soft btn-sm" data-action="add-zone">＋ Зона</button>' : ''}</div>
    ${zones.length ? zoneCards : noZones}
    <div class="section-title"><h2>Контроллеры</h2><button class="btn btn-soft btn-sm" data-action="add-device">＋ Добавить</button></div>
    ${deviceCards}
    <div class="section-title"><h2>Последние поливы</h2><span class="sub">${events.length ? 'журнал' : ''}</span></div>
    <div class="card" id="watering-events">${eventsHtml}</div>
    <p class="small muted mt12" style="line-height:1.45">🔒 Химические обработки через автополив в этой версии отключены. Автополив — только вода; для обработок используйте отдельный опрыскиватель и отмечайте их в журнале ухода.</p>`;
}

function decisionText(z) {
  const dec = z.decision || {};
  if (z.active_event) {
    const rem = z.active_event.remaining_sec !== null && z.active_event.remaining_sec !== undefined ? z.active_event.remaining_sec : 0;
    return `Идёт полив: осталось ~${secLabel(rem)} (${z.active_event.source === 'manual' ? 'вручную' : 'автополив'}).`;
  }
  if (z.pending_command) return 'Команда отправлена контроллеру, ожидаем подтверждения…';
  const code = dec.reason_code;
  if (code === 'low_moisture') return `Нужен полив: ${dec.reason}.`;
  return dec.reason ? dec.reason.charAt(0).toUpperCase() + dec.reason.slice(1) + '.' : 'Нет данных для решения.';
}

function zoneCardHtml(z) {
  const has = z.moisture !== null && z.moisture !== undefined;
  const mcls = !has ? 'none' : z.moisture <= z.moisture_min ? 'low' : z.moisture < z.moisture_target ? 'mid' : 'ok';
  const fillW = has ? Math.max(0, Math.min(100, z.moisture)) : 0;
  const markL = Math.max(0, Math.min(100, z.moisture_min));
  const dec = z.decision || {};
  const code = dec.reason_code;
  const isActive = !!z.active_event;
  let decCls = '';
  let decIco = '⏱️';
  if (isActive) { decCls = 'active'; decIco = '💦'; }
  else if (code === 'moisture_ok') { decCls = 'ok'; decIco = '✅'; }
  else if (code === 'rain_expected') { decIco = '🌧️'; }
  else if (['disabled', 'paused', 'offline', 'no_device', 'no_sensor', 'sensor_stale', 'daily_limit', 'no_effect'].includes(code)) { decCls = 'warn'; decIco = '⚠️'; }
  else if (code === 'command_pending' || code === 'outside_window' || code === 'cooldown' || code === 'settling') { decIco = '⏳'; }
  const pulse = isActive && z.active_event.planned_sec ? Math.max(0, Math.min(100, (Math.max(0, z.active_event.remaining_sec || 0) / z.active_event.planned_sec) * 100)) : 0;
  const devDot = z.active_event ? 'watering' : (z.device_online ? 'online' : 'offline');
  const relayTxt = z.relay_state === 'on' ? '<span class="badge b-sky">клапан открыт</span>' : z.relay_state === 'off' ? '<span class="badge b-neutral">клапан закрыт</span>' : '';
  const canManual = z.device_online && !isActive && !z.pending_command;
  const stats = [
    `порог ${fmtNum(z.moisture_min)}% · цель ${fmtNum(z.moisture_target)}%`,
    `пульс ${secLabel(z.pulse_sec)}`,
    `сегодня ${secLabel(z.auto_used_today_sec)} из ${secLabel(z.max_daily_sec)}`,
    `окна ${z.window1_start}–${z.window1_end}, ${z.window2_start}–${z.window2_end}`,
  ];
  if (z.crop_note) stats.unshift('🪴 ' + z.crop_note);
  return `<div class="zone-card ${isActive ? 'watering' : ''}" data-zone-card="${z.id}">
    <div class="zone-head">
      <div class="grow" style="min-width:0">
        <h3>${esc(z.name)}</h3>
        <div class="zone-sub"><span class="dot ${devDot}"></span>${z.device_id ? esc(z.device_name || 'Контроллер') + (z.device_online ? '' : ' · офлайн') : 'без контроллера'} · реле ${z.relay_channel} / датчик ${z.sensor_channel} ${relayTxt}</div>
      </div>
      <label class="row" style="cursor:pointer;gap:5px" title="Автополив зоны"><input type="checkbox" class="switch" data-change="toggle-zone" data-zone="${z.id}" ${z.auto_enabled ? 'checked' : ''} aria-label="Автополив зоны ${esc(z.name)}"></label>
    </div>
    <div class="zone-moisture-row">
      <div class="moist-val ${mcls}">${has ? fmtNum(z.moisture) + '%' : 'нет данных'}</div>
      <div class="gauge">
        <div class="gauge-bar"><div class="gauge-fill" style="width:${fillW}%"></div><div class="gauge-mark" style="left:${markL}%" title="Порог полива"></div></div>
        <div class="gauge-scale"><span>0%</span><span>${has ? 'замер ' + esc(ageLabel(z.moisture_age_min)) : 'датчик не передаёт влажность'}</span><span>100%</span></div>
      </div>
    </div>
    <div class="zone-stats">${stats.map((s) => `<span class="stat-pill">${esc(s)}</span>`).join('')}</div>
    <div class="zone-decision ${decCls}"><span class="zd-ico" aria-hidden="true">${decIco}</span><span>${esc(decisionText(z))}</span></div>
    ${isActive ? `<div class="pulse-bar"><div style="width:${pulse}%"></div></div>` : ''}
    <div class="zone-actions">
      <button class="btn btn-primary" data-action="manual-water" data-zone="${z.id}" ${canManual ? '' : 'disabled'}>💧 Полить</button>
      ${(isActive || z.pending_command) ? `<button class="btn btn-danger" data-action="stop-zone" data-zone="${z.id}" ${z.device_online ? '' : 'disabled'}>■ Стоп</button>` : ''}
      <button class="btn btn-secondary" data-action="edit-zone" data-zone="${z.id}">⚙️ Настроить</button>
    </div>
  </div>`;
}

function eventRowHtml(e) {
  const icon = e.status === 'active' ? '💦' : e.status === 'stopped' ? '⏹' : e.status === 'error' ? '⚠️' : '✅';
  const src = e.source === 'manual' ? 'вручную' : 'автополив';
  const dur = e.stopped_at ? secLabel(e.actual_sec) : (e.planned_sec ? 'план ' + secLabel(e.planned_sec) : '');
  let moist = '';
  if (e.moisture_before !== null && e.moisture_before !== undefined) {
    moist = ` · влажность ${fmtNum(e.moisture_before)}%`;
    if (e.moisture_after !== null && e.moisture_after !== undefined) moist += ` → ${fmtNum(e.moisture_after)}%`;
    if (e.effect_finalized && e.effect_pp !== null && e.effect_pp !== undefined) moist += ` (${e.effect_pp >= 0 ? '+' : '−'}${fmtNum(Math.abs(e.effect_pp), 1)} п.п.)`;
  }
  return `<div class="event-row"><div class="ev-ico" aria-hidden="true">${icon}</div>
    <div class="ev-main"><div class="ev-title">${esc(e.zone_name || 'Зона')} — ${esc(dur)} <span class="badge ${e.status === 'active' ? 'b-sky' : 'b-neutral'}" style="font-weight:650">${esc(EVENT_STATUS[e.status] || e.status)}</span></div>
      <div class="ev-sub">${esc(fmtDateTime(e.started_at))} · ${src}${moist}${e.reason ? ' · ' + esc(e.reason) : ''}</div></div></div>`;
}

/* ---------- ручной полив ---------- */
function openManualWaterModal(zoneId) {
  const z = (state.overview.zones || []).find((x) => x.id === zoneId);
  if (!z) return;
  const cfg = state.overview.config;
  const maxSec = Math.min(cfg.max_manual_sec, cfg.device_max_sec);
  const opts = [[60, '1 мин'], [180, '3 мин'], [300, '5 мин'], [600, '10 мин']].filter(([s]) => s <= maxSec);
  if (!opts.length) opts.push([Math.max(5, Math.min(maxSec, 30)), secLabel(Math.max(5, Math.min(maxSec, 30)))]);
  openModal(`
    <div class="sheet-head"><h3>💧 Полив: ${esc(z.name)}</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <p class="small muted">Влажность сейчас: <b>${z.moisture !== null && z.moisture !== undefined ? fmtNum(z.moisture) + '%' : 'нет данных'}</b> (порог ${fmtNum(z.moisture_min)}%). Контроллер включит клапан и сам выключит его по таймеру.</p>
    <form data-form="manual-water" data-zone="${z.id}">
      <div class="field-label mt12">Длительность</div>
      <div class="duration-opts">${opts.map(([sec, label], i) => `<label><input type="radio" name="dur" value="${sec}" ${i === 1 || (opts.length === 1 && i === 0) ? 'checked' : ''}><span>${label}</span></label>`).join('')}</div>
      <div class="field"><label for="mw-custom">Своё время, секунд (необязательно)</label>
        <input id="mw-custom" name="custom" type="number" min="5" max="${maxSec}" step="5" inputmode="numeric" placeholder="от 5 до ${maxSec}">
        <span class="hint">Если указать своё время, оно заменит выбранную кнопку. Максимум: ${secLabel(maxSec)}.</span></div>
      <div class="sheet-actions"><button type="button" class="btn btn-secondary" data-action="close-modal">Отмена</button><button type="submit" class="btn btn-primary">Включить полив</button></div>
    </form>`);
}

/* ---------- зона: создание/редактирование ---------- */
function openZoneModal(zoneId) {
  const z = zoneId ? (state.overview.zones || []).find((x) => x.id === zoneId) : null;
  const devices = state.devices || [];
  const devOpts = `<option value="">Без контроллера</option>` + devices.map((d) => `<option value="${d.id}" ${z && z.device_id === d.id ? 'selected' : ''}>${esc(d.name)}${d.kind === 'simulator' ? ' (симулятор)' : ''}</option>`).join('');
  const v = (key, def) => z && z[key] !== undefined && z[key] !== null ? z[key] : def;
  openModal(`
    <div class="sheet-head"><h3>${z ? 'Зона: ' + esc(z.name) : 'Новая зона полива'}</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <form data-form="zone" data-zone="${z ? z.id : ''}">
      <div class="field"><label for="zn-name">Название</label><input id="zn-name" name="name" type="text" maxlength="80" required value="${esc(z ? z.name : '')}" placeholder="например, Теплица или Ягодник"></div>
      <div class="form-grid">
        <div class="field span2"><label for="zn-device">Контроллер</label><select id="zn-device" name="device_id">${devOpts}</select></div>
        <div class="field"><label for="zn-relay">Канал реле (клапан)</label><input id="zn-relay" name="relay_channel" type="number" min="1" max="16" value="${v('relay_channel', 1)}" inputmode="numeric"></div>
        <div class="field"><label for="zn-sensor">Канал датчика влажности</label><input id="zn-sensor" name="sensor_channel" type="number" min="1" max="16" value="${v('sensor_channel', 1)}" inputmode="numeric"></div>
        <div class="field"><label for="zn-min">Порог полива, %</label><input id="zn-min" name="moisture_min" type="number" min="5" max="80" value="${v('moisture_min', 30)}" inputmode="decimal"><span class="hint">Ниже порога — нужен полив</span></div>
        <div class="field"><label for="zn-target">Целевая влажность, %</label><input id="zn-target" name="moisture_target" type="number" min="10" max="95" value="${v('moisture_target', 45)}" inputmode="decimal"><span class="hint">Ориентир после полива</span></div>
        <div class="field"><label for="zn-pulse">Пульс полива, сек</label><input id="zn-pulse" name="pulse_sec" type="number" min="10" max="1800" value="${v('pulse_sec', 90)}" inputmode="numeric"><span class="hint">Один автозапуск клапана</span></div>
        <div class="field"><label for="zn-daily">Суточный лимит, сек</label><input id="zn-daily" name="max_daily_sec" type="number" min="30" max="14400" value="${v('max_daily_sec', 600)}" inputmode="numeric"><span class="hint">Суммарно для автополива</span></div>
      </div>
      <div class="field-label">Окна автополива</div>
      <div class="form-grid">
        <div class="field"><label for="zn-w1s">Утро: с</label><input id="zn-w1s" name="window1_start" type="time" value="${esc(v('window1_start', '06:00'))}"></div>
        <div class="field"><label for="zn-w1e">Утро: до</label><input id="zn-w1e" name="window1_end" type="time" value="${esc(v('window1_end', '09:00'))}"></div>
        <div class="field"><label for="zn-w2s">Вечер: с</label><input id="zn-w2s" name="window2_start" type="time" value="${esc(v('window2_start', '18:00'))}"></div>
        <div class="field"><label for="zn-w2e">Вечер: до</label><input id="zn-w2e" name="window2_end" type="time" value="${esc(v('window2_end', '21:00'))}"></div>
      </div>
      <div class="field"><label for="zn-note">Что растёт в зоне</label><input id="zn-note" name="crop_note" type="text" maxlength="300" value="${esc(v('crop_note', ''))}" placeholder="например, томаты, огурцы, перец"></div>
      <label class="form-check"><span class="fc-text">Автополив зоны<span class="hint" style="display:block">Разрешить автоматические команды по датчику</span></span>
        <input type="checkbox" class="switch" name="auto_enabled" ${v('auto_enabled', true) ? 'checked' : ''}></label>
      <div class="sheet-actions">
        ${z ? `<button type="button" class="btn btn-danger" data-action="delete-zone" data-zone="${z.id}">Удалить</button>` : ''}
        <button type="button" class="btn btn-secondary" data-action="close-modal">Отмена</button>
        <button type="submit" class="btn btn-primary">${z ? 'Сохранить' : 'Создать зону'}</button>
      </div>
    </form>`);
}

/* ---------- контроллеры ---------- */
function openDeviceModal() {
  openModal(`
    <div class="sheet-head"><h3>Новый контроллер</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <form data-form="device">
      <div class="field"><label for="dv-name">Название</label><input id="dv-name" name="name" type="text" maxlength="80" required placeholder="например, ESP32 в беседке"></div>
      <div class="field"><label for="dv-kind">Тип</label><select id="dv-kind" name="kind">
        <option value="esp32">ESP32 (реальное железо)</option>
        <option value="simulator">Симулятор (проверка без железа)</option></select>
        <span class="hint">Прошивка для ESP32 и инструкция по сборке — в папке <b>firmware/</b> и <b>docs/hardware.md</b>. Симулятор запускается скриптом <b>scripts/simulate_device.py</b>.</span></div>
      <div class="sheet-actions"><button type="button" class="btn btn-secondary" data-action="close-modal">Отмена</button><button type="submit" class="btn btn-primary">Создать и получить токен</button></div>
    </form>`);
}

function openTokenModal(device, token) {
  state.tokenShown = token;
  openModal(`
    <div class="sheet-head"><h3>🔑 Токен контроллера</h3><button class="sheet-close" data-action="close-modal" aria-label="Закрыть">✕</button></div>
    <p class="small">Контроллер <b>${esc(device.name)}</b> создан. Скопируйте токен в настройки прошивки (<code>config.h</code> → <code>DEVICE_TOKEN</code>) или в аргументы симулятора.</p>
    <div class="token-box mt12" id="token-box">${esc(token)}</div>
    <button class="btn btn-soft btn-block mt12" data-action="copy-token">📋 Скопировать токен</button>
    <div class="danger-note mt12">Токен показывается один раз — сохраните его. Если потеряете, перевыпустите новый кнопкой «Новый токен». Сервер и контроллер должны быть в одной Wi-Fi сети; ${state.nativeMode ? 'адрес сервера — IP этого телефона (см. блок «Сервер на этом телефоне» на вкладке «Полив»).' : 'адрес сервера — IP компьютера/сервера с портом 8000.'}</div>
    <div class="sheet-actions"><button type="button" class="btn btn-primary" data-action="close-modal">Готово</button></div>`);
}

/* ============================================================
   10. НАСТРОЙКИ
   ============================================================ */
function numField(name, label, value, { min, max, step = 1, hint = '' } = {}) {
  return `<div class="field"><label for="wc-${name}">${esc(label)}</label>
    <input id="wc-${name}" name="${name}" type="number" value="${esc(value)}" ${min !== undefined ? `min="${min}"` : ''} ${max !== undefined ? `max="${max}"` : ''} step="${step}" inputmode="decimal">
    ${hint ? `<span class="hint">${esc(hint)}</span>` : ''}</div>`;
}

function settingsHtml() {
  const s = state.settings;
  const cfg = s.watering;
  const loc = s.location;
  const tzList = ['Europe/Kaliningrad', 'Europe/Moscow', 'Europe/Volgograd', 'Europe/Saratov', 'Europe/Samara', 'Asia/Yekaterinburg', 'Asia/Omsk', 'Asia/Novosibirsk', 'Asia/Krasnoyarsk', 'Asia/Irkutsk', 'Asia/Yakutsk', 'Asia/Vladivostok', 'Asia/Magadan', 'Asia/Kamchatka'];
  const geo = state.geocodeResults;
  const geoHtml = geo === null ? '' : (geo.length ? `<div class="mt12 stack">${geo.map((g, i) => `<button type="button" class="card" style="text-align:left;cursor:pointer;display:flex;gap:10px;align-items:center" data-action="pick-geo" data-idx="${i}">
      <span style="font-size:20px">📍</span><span><b>${esc(g.label || g.name)}</b><br><span class="small muted">${esc(fmtCoord(g))} · ${esc(g.timezone || '')}</span></span></button>`).join('')}</div>`
    : `<p class="small muted mt8">Ничего не найдено. Попробуйте другое название или введите координаты вручную ниже.</p>`);

  const secHtml = state.nativeMode
    ? `<p class="small muted">Приложение работает автономно на телефоне: сад, растения, рекомендации и автополив хранятся в памяти устройства. Доступ к ним защищён блокировкой экрана телефона — отдельный пароль не нужен.</p>`
    : s.password_set
    ? `<form data-form="password">
        <p class="small muted mb8">Пароль установлен. Для смены укажите текущий и новый; чтобы снять пароль — оставьте новое поле пустым.</p>
        <div class="field"><label for="pw-cur">Текущий пароль</label><input id="pw-cur" name="current_password" type="password" autocomplete="current-password" required></div>
        <div class="field"><label for="pw-new">Новый пароль</label><input id="pw-new" name="new_password" type="password" autocomplete="new-password" placeholder="минимум 8 символов"></div>
        <div class="field"><label for="pw-new2">Повторите новый пароль</label><input id="pw-new2" name="new_password2" type="password" autocomplete="new-password"></div>
        <div class="row wrap"><button type="submit" class="btn btn-primary">Сохранить пароль</button><button type="button" class="btn btn-secondary" data-action="logout">Выйти</button></div>
      </form>`
    : `<p class="small muted mb8">Приложение доступно всем в вашей Wi-Fi сети. Установите пароль, чтобы закрыть доступ к саду с чужих устройств.</p>
      <form data-form="password-setup">
        <div class="form-grid">
          <div class="field"><label for="pw-set1">Пароль</label><input id="pw-set1" name="password" type="password" autocomplete="new-password" required placeholder="минимум 8 символов"></div>
          <div class="field"><label for="pw-set2">Повторите пароль</label><input id="pw-set2" name="password2" type="password" autocomplete="new-password" required></div>
        </div>
        <button type="submit" class="btn btn-primary">Установить пароль</button>
      </form>`;

  const events = state.events || [];
  const eventsHtml = events.length ? events.map((e) => `<div class="event-row"><div class="ev-ico" aria-hidden="true">${e.level === 'error' ? '⛔' : e.level === 'warning' ? '⚠️' : '•'}</div>
      <div class="ev-main"><div class="ev-title" style="font-weight:600">${esc(e.message)}</div><div class="ev-sub">${esc(fmtDateTime(e.ts))} · ${esc(e.category)}</div></div></div>`).join('') : '<p class="muted small">Событий пока нет.</p>';

  const remSettings = s.reminders && typeof s.reminders === 'object' ? s.reminders : null;
  const remindersCard = remSettings ? `
    <div class="section-title"><h2>Напоминания</h2></div>
    <div class="card">
      <label class="form-check" style="padding-top:0"><span class="fc-text">Напоминать о поливе, обработках и других делах<span class="hint" style="display:block">Первое уведомление — в начале окна, второе — за час до дедлайна. Для зон с автополивом ручной полив не напоминается.</span></span>
        <input type="checkbox" class="switch" data-change="reminders-enabled" ${remSettings.enabled ? 'checked' : ''}></label>
      ${remSettings.notifications_allowed === false ? '<p class="reminder-hint mt8">Уведомления для «Садка» запрещены в настройках Android — разрешите их, чтобы получать напоминания.</p>' : ''}
    </div>` : '';

  return `
    <div class="section-title"><h2>Местоположение сада</h2></div>
    <div class="card">
      ${loc ? `<div class="row" style="gap:8px;margin-bottom:10px"><span style="font-size:20px">📍</span><div><b>${esc(loc.name)}</b><div class="small muted">${esc(fmtCoord(loc))} · ${esc(loc.timezone)}</div></div></div>`
    : '<div class="danger-note mb8">Место сада не указано — прогноз и погодные рекомендации недоступны.</div>'}
      <form data-form="geocode">
        <div class="field"><label for="geo-q">Найти по названию</label>
          <div class="input-row"><input id="geo-q" name="q" type="search" minlength="2" placeholder="город, посёлок, СНТ…" value="${esc(state.geoQuery)}" autocomplete="off"><button type="submit" class="btn btn-primary">Найти</button></div>
          <span class="hint">Поиск через Open-Meteo Geocoding. Для точности потом можно поправить координаты вручную.</span></div>
      </form>
      ${geoHtml}
      <details class="acc mt12" ${loc ? '' : 'open'}><summary><span>✏️ Координаты вручную</span><span class="acc-arrow">▶</span></summary>
        <div class="acc-body">
          <form data-form="location">
            <div class="field"><label for="loc-name">Название места</label><input id="loc-name" name="name" type="text" maxlength="120" value="${esc(loc ? loc.name : '')}" placeholder="Мой сад"></div>
            <div class="form-grid">
              <div class="field"><label for="loc-lat">Широта (°)</label><input id="loc-lat" name="lat" type="number" step="0.0001" min="-90" max="90" value="${loc ? loc.lat : ''}" placeholder="55.7558" inputmode="decimal"></div>
              <div class="field"><label for="loc-lon">Долгота (°)</label><input id="loc-lon" name="lon" type="number" step="0.0001" min="-180" max="180" value="${loc ? loc.lon : ''}" placeholder="37.6173" inputmode="decimal"></div>
              <div class="field span2"><label for="loc-tz">Часовой пояс</label><input id="loc-tz" name="timezone" type="text" list="tz-list" value="${esc(loc ? loc.timezone : 'Europe/Moscow')}"><datalist id="tz-list">${tzList.map((t) => `<option value="${t}">`).join('')}</datalist></div>
            </div>
            <button type="submit" class="btn btn-primary">Сохранить место</button>
          </form>
        </div>
      </details>
    </div>

    ${state.nativeMode ? serverCardHtml() : ''}
    ${state.nativeMode ? `<div id="update-card">${updatesCardHtml()}</div>` : ''}

    ${remindersCard}

    <div class="section-title"><h2>Безопасность</h2></div>
    <div class="card">${secHtml}</div>

    <div class="section-title"><h2>Журнал событий</h2><span class="sub">${events.length ? 'последние ' + events.length : ''}</span></div>
    <details class="acc"><summary><span>🗂 Показать журнал системы</span><span class="acc-arrow">▶</span></summary><div class="acc-body">${eventsHtml}</div></details>

    <div class="section-title"><h2>О приложении</h2></div>
    <div class="card">
      <p><b>Садок</b> · версия ${esc(s.version || '1.0.0')}</p>
      <p class="small muted mt8">Все культуры России (более 300), встроенный офлайн-агроном (фото-диагностика и подбор по культуре), персональные рекомендации по погоде, напоминания и «Мой сад». Данные хранятся локально на телефоне (SQLite), наружу уходят только запросы прогноза погоды (Open-Meteo) и проверка обновлений GitHub.</p>
      <p class="small muted mt8">API и документация: <a href="/docs" target="_blank" rel="noopener">/docs</a>. Инструкции — в файлах README.md и docs/ проекта.</p>
    </div>`;
}

function fmtCoord(loc) {
  const lat = Number(loc.lat), lon = Number(loc.lon);
  return `${Math.abs(lat).toFixed(4)}° ${lat >= 0 ? 'с.ш.' : 'ю.ш.'}, ${Math.abs(lon).toFixed(4)}° ${lon >= 0 ? 'в.д.' : 'з.д.'}`;
}

/* ============================================================
   11. МОДАЛКИ
   ============================================================ */
function openModal(innerHtml) {
  const root = $('#modal-root');
  root.innerHTML = `<div class="modal-backdrop"><div class="sheet" role="dialog" aria-modal="true"><div class="sheet-handle"></div>${innerHtml}</div></div>`;
  state.modalOpen = true;
  document.body.style.overflow = 'hidden';
}
function closeModal() {
  const root = $('#modal-root');
  if (root) root.innerHTML = '';
  state.modalOpen = false;
  document.body.style.overflow = '';
}
let confirmResolver = null;
function confirmDialog({ title, text, confirmText = 'Подтвердить', danger = false }) {
  return new Promise((resolve) => {
    confirmResolver = resolve;
    openModal(`<div class="sheet-head"><h3>${esc(title)}</h3><button class="sheet-close" data-action="confirm-no" aria-label="Закрыть">✕</button></div>
      <p style="font-size:14.5px;line-height:1.5">${esc(text)}</p>
      <div class="sheet-actions"><button type="button" class="btn btn-secondary" data-action="confirm-no">Отмена</button>
      <button type="button" class="btn ${danger ? 'btn-danger-solid' : 'btn-primary'}" data-action="confirm-yes">${esc(confirmText)}</button></div>`);
  });
}
function resolveConfirm(value) {
  const fn = confirmResolver; confirmResolver = null;
  closeModal();
  if (fn) fn(value);
}

/* ============================================================
   12. ОБРАБОТЧИКИ ДЕЙСТВИЙ
   ============================================================ */
async function handleAction(el) {
  const action = el.dataset.action;
  switch (action) {
    case 'go': {
      const tab = el.dataset.tab;
      if (el.tagName === 'A') return; // обычная навигация по href
      if (location.hash === '#' + tab) await handleHash(); else location.hash = '#' + tab;
      return;
    }
    case 'global-refresh': {
      el.disabled = true;
      try { await refreshCurrent({ forceWeather: state.tab === 'today' }); } finally { el.disabled = false; }
      return;
    }
    case 'refresh-weather': {
      el.disabled = true;
      try { await api('/weather/refresh', { method: 'POST' }); toast('Прогноз обновлён', 'ok'); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      finally { el.disabled = false; }
      await showTab('today', { silent: true, keepScroll: true });
      return;
    }
    case 'complete-advice': return onCompleteAdvice(el.dataset.id, el);
    case 'complete-reminder': return onCompleteReminder(el.dataset.key, el);
    case 'show-more-advice': {
      const more = $('#advice-more'); const btn = $('#advice-more-btn');
      if (!more || !btn) return;
      const hidden = more.classList.toggle('hidden');
      btn.textContent = hidden ? `Показать ещё ${more.children.length} ${plural(more.children.length, 'рекомендацию', 'рекомендации', 'рекомендаций')}` : 'Свернуть список';
      if (hidden) { const list = $('#advice-list'); if (list) list.scrollIntoView({ behavior: 'smooth', block: 'start' }); }
      return;
    }
    case 'goto-relay': {
      if (state.tab !== 'settings') await showTab('settings');
      const card = $('#relay-card');
      if (card && card.scrollIntoView) card.scrollIntoView({ behavior: 'smooth', block: 'start' });
      return;
    }
    case 'open-plant': {
      location.hash = '#library/' + encodeURIComponent(el.dataset.id);
      return;
    }
    case 'open-photo': {
      openPhotoLightbox(el.dataset.photo, el.dataset.title, el.dataset.credit);
      return;
    }
    case 'close-photo': {
      closePhotoLightbox();
      return;
    }
    case 'close-plant': {
      closeDetailDom();
      if (location.hash !== '#library') {
        history.replaceState(null, '', '#library');
        if (state.tab !== 'library' || !state.rendered) await showTab('library');
      } else if (state.tab !== 'library') {
        await showTab('library');
      } else {
        setActiveTab('library');
      }
      return;
    }
    case 'add-plant': return openAddPlantModal(el.dataset.id);
    case 'lib-group': {
      state.libGroup = el.dataset.group;
      $$('#lib-chips .chip').forEach((c) => c.classList.toggle('active', c.dataset.group === state.libGroup));
      renderLibraryList();
      return;
    }
    case 'lib-reset-filter': {
      state.libGroup = 'all'; state.libQuery = '';
      const inp = $('#lib-search'); if (inp) inp.value = '';
      $$('#lib-chips .chip').forEach((c) => c.classList.toggle('active', c.dataset.group === 'all'));
      renderLibraryList();
      return;
    }
    case 'edit-garden': return openGardenEditModal(Number(el.dataset.id));
    case 'delete-garden': {
      const ok = await confirmDialog({ title: 'Удалить растение из сада?', text: 'Растение будет убрано из «Моего сада». Карточка в библиотеке и журнал ухода сохранятся.', confirmText: 'Удалить', danger: true });
      if (!ok) return;
      try { await api('/garden/' + el.dataset.id, { method: 'DELETE' }); toast('Растение удалено из сада', 'ok'); await showTab('garden', { silent: true, keepScroll: true }); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'add-care-log': return openCareLogModal();
    case 'delete-care-log': {
      const ok = await confirmDialog({ title: 'Удалить запись журнала?', text: 'Запись будет удалена. Если она подавляла повторную рекомендацию, совет может появиться снова.', confirmText: 'Удалить', danger: true });
      if (!ok) return;
      try { await api('/care-log/' + el.dataset.id, { method: 'DELETE' }); toast('Запись удалена', 'ok'); await showTab('garden', { silent: true, keepScroll: true }); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'manual-water': return openManualWaterModal(Number(el.dataset.zone));
    case 'stop-zone': {
      try { await api('/watering/stop', { method: 'POST', body: { zone_id: Number(el.dataset.zone) } }); toast('Команда остановки отправлена контроллеру', 'ok'); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      await showTab('water', { silent: true, keepScroll: true });
      return;
    }
    case 'stop-all': {
      const ok = await confirmDialog({ title: 'Остановить весь полив?', text: 'Все контроллеры получат команду закрыть клапаны. Неподтверждённые команды полива будут отменены.', confirmText: 'Стоп всё', danger: true });
      if (!ok) return;
      try { const res = await api('/watering/stop-all', { method: 'POST' }); toast(`Команда «Стоп всё» отправлена (${res.commands.length})`, 'ok'); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      await showTab('water', { silent: true, keepScroll: true });
      return;
    }
    case 'add-zone': return openZoneModal(null);
    case 'edit-zone': return openZoneModal(Number(el.dataset.zone));
    case 'delete-zone': {
      const zid = Number(el.dataset.zone);
      const z = (state.overview.zones || []).find((x) => x.id === zid);
      const ok = await confirmDialog({ title: 'Удалить зону?', text: `Зона «${z ? z.name : zid}» и её журнал поливов будут удалены. Растения сада останутся, но без зоны.`, confirmText: 'Удалить зону', danger: true });
      if (!ok) return;
      try { await api('/zones/' + zid, { method: 'DELETE' }); closeModal(); toast('Зона удалена', 'ok'); await showTab('water', { silent: true, keepScroll: true }); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'add-device': return openDeviceModal();
    case 'rotate-device': {
      const ok = await confirmDialog({ title: 'Выпустить новый токен?', text: 'Старый токен перестанет работать. Контроллер нужно будет перенастроить с новым токеном.', confirmText: 'Выпустить новый', danger: true });
      if (!ok) return;
      try { const res = await api(`/devices/${el.dataset.id}/token`, { method: 'POST' }); openTokenModal(res.device, res.token); await loadWaterTab(); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'delete-device': {
      const ok = await confirmDialog({ title: 'Удалить контроллер?', text: 'Контроллер и его показания датчиков будут удалены. Зоны останутся, но потеряют привязку к устройству.', confirmText: 'Удалить', danger: true });
      if (!ok) return;
      try { await api('/devices/' + el.dataset.id, { method: 'DELETE' }); toast('Контроллер удалён', 'ok'); await showTab('water', { silent: true, keepScroll: true }); }
      catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'copy-token': return copyText(state.tokenShown || '');
    case 'copy-server-url': return copyText(state.serverUrl || (state.server && state.server.url) || '');
    case 'update-check': {
      if (el) el.disabled = true;
      try {
        const u = await api('/update/check', { method: 'POST', body: {} });
        state.update = u;
        if (u.state === 'available') toast(`Доступна версия ${u.latest_version}`, 'ok');
        else if (u.state === 'up_to_date') toast('Установлена последняя версия', 'ok');
        else if (u.state === 'error') toast(u.error || 'Не удалось проверить обновления', 'err');
      } catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      refreshUpdateCard(); startUpdatePoll();
      return;
    }
    case 'update-download': {
      if (el) el.disabled = true;
      try {
        state.update = await api('/update/download', { method: 'POST', body: {} });
        if (state.update && state.update.state === 'error') toast(state.update.error || 'Не удалось скачать обновление', 'err');
      } catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      refreshUpdateCard(); startUpdatePoll();
      return;
    }
    case 'update-install': {
      if (el) el.disabled = true;
      try {
        state.update = await api('/update/install', { method: 'POST', body: {} });
        if (state.update && state.update.state === 'need_permission' && state.update.can_install === false) {
          toast('Разрешите установку для «Садка» в настройках Android и вернитесь в приложение', '');
        }
      } catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      refreshUpdateCard(); startUpdatePoll();
      return;
    }
    case 'pick-geo': {
      const g = (state.geocodeResults || [])[Number(el.dataset.idx)];
      if (!g) return;
      try {
        await api('/settings/location', { method: 'PUT', body: { name: g.label || g.name, lat: g.lat, lon: g.lon, timezone: g.timezone || 'Europe/Moscow' } });
        state.geocodeResults = null; state.geoQuery = '';
        toast('Местоположение сохранено', 'ok');
        await showTab('settings', { silent: true, keepScroll: true });
      } catch (e) { if (e.status !== 401) toast(e.message, 'err'); }
      return;
    }
    case 'logout': {
      try { await authCall('/logout', {}); } catch (e) { /* игнорируем */ }
      state.auth = { password_set: true, authenticated: false, csrf: null };
      showLogin();
      return;
    }
    case 'close-modal': closeModal(); return;
    case 'confirm-yes': resolveConfirm(true); return;
    case 'confirm-no': resolveConfirm(false); return;

    /* ---------- агроном: фото → диагноз → лечение/подкормка → план по дням ---------- */
    case 'agro-pick': {
      const inp = $('#agro-file');
      if (inp && !state.agro.busy) inp.click();
      return;
    }
    case 'agro-mode': {
      await agroSetMode(el.dataset.mode);
      return;
    }
    case 'agro-diagnose': {
      await diagnoseAgroPhoto(el);
      return;
    }
    case 'agro-reset': {
      state.agro.result = null; state.agro.photo = null; state.agro.thumb = '';
      state.agro.error = null;
      state.agro.manual = { open: false, query: '', loading: false, crop: null };
      renderAgro(false);
      window.scrollTo(0, 0);
      return;
    }
    case 'agro-manual-open': {
      state.agro.manual.open = true;
      renderAgro(true);
      requestAnimationFrame(() => agroManualScroll());
      return;
    }
    case 'agro-manual-pick-again': {
      state.agro.manual = { open: true, query: '', loading: false, crop: null };
      renderAgro(true);
      requestAnimationFrame(() => agroManualScroll());
      return;
    }
    case 'agro-manual-close': {
      state.agro.manual.open = false; state.agro.manual.crop = null; state.agro.manual.query = '';
      renderAgro(true);
      return;
    }
    case 'agro-manual-back': {
      state.agro.manual.crop = null; state.agro.manual.query = '';
      renderAgro(true);
      requestAnimationFrame(() => agroManualScroll());
      return;
    }
    case 'agro-crop-select': {
      await selectAgroCrop(el.dataset.id);
      return;
    }
    case 'agro-crop-issue': {
      await runAgroCropIssue(el);
      return;
    }
    case 'agro-refresh-plan': {
      await refreshAgroPlan(el);
      return;
    }
    case 'agro-history-open': {
      await openAgroHistory(Number(el.dataset.id));
      return;
    }
    case 'agro-history-del': {
      const id = Number(el.dataset.id);
      if (!Number.isFinite(id)) return;
      const yesDel = await confirmDialog({
        title: 'Удалить запись?',
        text: 'Определение и план ухода будут удалены из журнала на этом телефоне.',
        confirmText: 'Удалить', danger: true,
      });
      if (!yesDel) return;
      try {
        await api('/agro/history/' + id, { method: 'DELETE' });
        if (state.agro.result && Number(state.agro.result.id) === id) state.agro.result = null;
        await loadAgroTab();
        renderAgro();
      } catch (e) {
        if (e.status !== 401) toast(e.message || 'Не удалось удалить запись', 'err');
      }
      return;
    }
    case 'agro-history-clear': {
      const yesClear = await confirmDialog({
        title: 'Очистить журнал?',
        text: 'Все сохранённые определения агронома будут удалены с телефона.',
        confirmText: 'Очистить', danger: true,
      });
      if (!yesClear) return;
      try {
        await api('/agro/history', { method: 'DELETE' });
        state.agro.result = null;
        await loadAgroTab();
        renderAgro();
      } catch (e) {
        if (e.status !== 401) toast(e.message || 'Не удалось очистить журнал', 'err');
      }
      return;
    }
    default: return;
  }
}

/* ---------- формы ---------- */
async function handleSubmit(form) {
  const kind = form.dataset.form;
  const fd = new FormData(form);
  const submitBtn = form.querySelector('button[type="submit"]');
  const setBusy = (busy) => { if (submitBtn) { submitBtn.disabled = busy; if (busy) submitBtn.dataset.label = submitBtn.textContent; if (busy) submitBtn.innerHTML = '<span class="spinner"></span> Подождите…'; } };
  const restore = () => { if (submitBtn) { submitBtn.disabled = false; if (submitBtn.dataset.label) submitBtn.textContent = submitBtn.dataset.label; } };
  const fail = (e) => { restore(); if (e.status !== 401) toast(e.message, 'err'); };
  const num = (name) => { const v = fd.get(name); if (v === null || String(v).trim() === '') return null; const n = Number(String(v).replace(',', '.')); return isFinite(n) ? n : NaN; };

  if (kind === 'login') {
    const errEl = $('#login-err');
    if (errEl) errEl.textContent = '';
    setBusy(true);
    try {
      const res = await authCall('/login', { password: fd.get('password') || '' });
      state.auth = { password_set: true, authenticated: true, csrf: res.csrf };
      if (!state.rendered) renderShell();
      await handleHash();
    } catch (e) { restore(); if (errEl) errEl.textContent = e.message; }
    return;
  }

  switch (kind) {
    case 'geocode': {
      const q = String(fd.get('q') || '').trim();
      if (q.length < 2) { toast('Введите минимум 2 символа', 'err'); return; }
      setBusy(true);
      try {
        const res = await api('/geocode?q=' + encodeURIComponent(q));
        state.geoQuery = q; state.geocodeResults = res.results || [];
      } catch (e) { fail(e); return; }
      await showTab('settings', { silent: true, keepScroll: true });
      return;
    }
    case 'location': {
      const lat = num('lat'), lon = num('lon');
      if (lat === null || lon === null || isNaN(lat) || isNaN(lon)) { toast('Укажите широту и долготу числами', 'err'); return; }
      setBusy(true);
      try {
        await api('/settings/location', { method: 'PUT', body: { name: String(fd.get('name') || '').trim() || 'Мой сад', lat, lon, timezone: String(fd.get('timezone') || 'Europe/Moscow').trim() } });
        state.geocodeResults = null;
        toast('Местоположение сохранено', 'ok');
        await showTab('settings', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'relay-form': {
      const enabledEl = form.querySelector('[name="enabled"]');
      const tlsEl = form.querySelector('[name="tls"]');
      const host = String(fd.get('host') || '').trim();
      const port = num('port');
      if (!port || isNaN(port) || port < 1 || port > 65535) { toast('Укажите порт брокера от 1 до 65535', 'err'); return; }
      const body = {
        enabled: !!(enabledEl && enabledEl.checked),
        host,
        port: Math.round(port),
        tls: !!(tlsEl && tlsEl.checked),
        username: String(fd.get('username') || ''),
      };
      const pw = String(fd.get('password') || '');
      if (pw) body.password = pw;
      const clearEl = form.querySelector('[name="password_clear"]');
      if (clearEl && clearEl.checked) body.password_clear = true;
      if (body.enabled && !host) { toast('Укажите адрес MQTT-брокера', 'err'); return; }
      setBusy(true);
      try {
        state.relay = await api('/relay', { method: 'PUT', body });
        toast('Сохранено', 'ok');
        await loadRelay();
        await showTab('settings', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'watering-config': {
      const names = ['min_interval_min', 'settle_min', 'sensor_max_age_min', 'rain_lookahead_hours', 'rain_mm_threshold', 'rain_prob_threshold', 'max_manual_sec', 'device_max_sec', 'online_timeout_sec', 'command_ttl_sec'];
      const body = { enabled: form.querySelector('[name="enabled"]').checked };
      for (const n of names) { const v = num(n); if (v === null || isNaN(v)) { toast('Заполните все числовые поля корректно', 'err'); return; } body[n] = v; }
      setBusy(true);
      try { await api('/watering/config', { method: 'PUT', body }); toast('Параметры автоматики сохранены', 'ok'); await showTab('settings', { silent: true, keepScroll: true }); }
      catch (e) { fail(e); }
      return;
    }
    case 'password-setup': {
      const p1 = String(fd.get('password') || ''), p2 = String(fd.get('password2') || '');
      if (p1.length < 8) { toast('Пароль должен быть не короче 8 символов', 'err'); return; }
      if (p1 !== p2) { toast('Пароли не совпадают', 'err'); return; }
      setBusy(true);
      try {
        const res = await authCall('/setup', { password: p1 });
        state.auth = { password_set: true, authenticated: true, csrf: res.csrf };
        toast('Пароль установлен. Теперь вход нужен с каждого устройства.', 'ok');
        await showTab('settings', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'password': {
      const cur = String(fd.get('current_password') || ''), np = String(fd.get('new_password') || ''), np2 = String(fd.get('new_password2') || '');
      if (np !== np2) { toast('Новые пароли не совпадают', 'err'); return; }
      if (np && np.length < 8) { toast('Новый пароль должен быть не короче 8 символов', 'err'); return; }
      if (!np) {
        const ok = await confirmDialog({ title: 'Снять пароль?', text: 'Приложение снова станет доступно всем в вашей Wi-Fi сети без входа.', confirmText: 'Снять пароль', danger: true });
        if (!ok) return;
      }
      setBusy(true);
      try {
        const res = await authCall('/password', { current_password: cur, new_password: np });
        state.auth.csrf = res.csrf || null;
        toast(np ? 'Пароль изменён. Другие сессии завершены.' : 'Пароль снят', 'ok');
        await showTab('settings', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'add-plant': {
      const pid = form.dataset.plant;
      const qty = num('quantity');
      if (!qty || qty < 1) { toast('Количество должно быть не меньше 1', 'err'); return; }
      setBusy(true);
      try {
        await api('/garden', { method: 'POST', body: { plant_id: pid, nickname: String(fd.get('nickname') || '').trim(), planted_on: String(fd.get('planted_on') || '') || null, quantity: Math.round(qty), notes: String(fd.get('notes') || '').trim() } });
        closeModal();
        toast('Растение добавлено в «Мой сад»', 'ok');
      } catch (e) { fail(e); }
      return;
    }
    case 'garden-edit': {
      const id = form.dataset.id; const qty = num('quantity');
      if (!qty || qty < 1) { toast('Количество должно быть не меньше 1', 'err'); return; }
      const body = { nickname: String(fd.get('nickname') || '').trim(), planted_on: String(fd.get('planted_on') || '') || null, quantity: Math.round(qty), notes: String(fd.get('notes') || '').trim() };
      setBusy(true);
      try { await api('/garden/' + id, { method: 'PATCH', body }); closeModal(); toast('Сохранено', 'ok'); await showTab('garden', { silent: true, keepScroll: true }); }
      catch (e) { fail(e); }
      return;
    }
    case 'care-log': {
      const title = String(fd.get('title') || '').trim();
      if (title.length < 2) { toast('Опишите, что сделано', 'err'); return; }
      setBusy(true);
      try {
        await api('/care-log', { method: 'POST', body: { kind: String(fd.get('kind') || 'other'), title, plant_id: String(fd.get('plant_id') || '') || null, product: String(fd.get('product') || '').trim(), note: String(fd.get('note') || '').trim() } });
        closeModal(); toast('Запись добавлена в журнал', 'ok'); await showTab('garden', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'zone': {
      const zid = form.dataset.zone;
      const min = num('moisture_min'), target = num('moisture_target');
      if (min === null || target === null || isNaN(min) || isNaN(target)) { toast('Проверьте пороги влажности', 'err'); return; }
      if (target < min) { toast('Целевая влажность должна быть не меньше порога полива', 'err'); return; }
      const devRaw = String(fd.get('device_id') || '');
      const body = {
        name: String(fd.get('name') || '').trim(), device_id: devRaw ? Number(devRaw) : null,
        relay_channel: Math.round(num('relay_channel')), sensor_channel: Math.round(num('sensor_channel')),
        moisture_min: min, moisture_target: target, pulse_sec: Math.round(num('pulse_sec')), max_daily_sec: Math.round(num('max_daily_sec')),
        window1_start: String(fd.get('window1_start') || '06:00'), window1_end: String(fd.get('window1_end') || '09:00'),
        window2_start: String(fd.get('window2_start') || '18:00'), window2_end: String(fd.get('window2_end') || '21:00'),
        crop_note: String(fd.get('crop_note') || '').trim(), auto_enabled: form.querySelector('[name="auto_enabled"]').checked,
      };
      if ([body.relay_channel, body.sensor_channel, body.pulse_sec, body.max_daily_sec].some((v) => !isFinite(v))) { toast('Заполните числовые поля зоны', 'err'); return; }
      setBusy(true);
      try {
        if (zid) {
          if (!devRaw) body.clear_device = true;
          await api('/zones/' + zid, { method: 'PATCH', body });
          toast('Зона сохранена', 'ok');
        } else {
          await api('/zones', { method: 'POST', body });
          toast('Зона создана', 'ok');
        }
        closeModal();
        await showTab('water', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    case 'device': {
      const name = String(fd.get('name') || '').trim();
      if (!name) { toast('Укажите название контроллера', 'err'); return; }
      setBusy(true);
      try {
        const res = await api('/devices', { method: 'POST', body: { name, kind: String(fd.get('kind') || 'esp32') } });
        await loadWaterTab();
        if (state.tab === 'water') { const view = $('#view'); view.innerHTML = waterHtml(); scheduleWaterPoll(); updateChrome(); }
        openTokenModal(res.device, res.token);
      } catch (e) { fail(e); }
      return;
    }
    case 'manual-water': {
      const zid = Number(form.dataset.zone);
      const custom = num('custom');
      const picked = form.querySelector('input[name="dur"]:checked');
      const duration = custom !== null && !isNaN(custom) && custom > 0 ? Math.round(custom) : (picked ? Number(picked.value) : 0);
      if (!duration || duration < 5) { toast('Укажите длительность не меньше 5 секунд', 'err'); return; }
      setBusy(true);
      try {
        await api('/watering/manual', { method: 'POST', body: { zone_id: zid, duration_sec: duration } });
        closeModal();
        toast(`Команда отправлена: полив ${secLabel(duration)}`, 'ok');
        await showTab('water', { silent: true, keepScroll: true });
      } catch (e) { fail(e); }
      return;
    }
    default: return;
  }
}

/* ---------- change / input ---------- */
async function handleChange(el) {
  if (el.dataset.change === 'agro-file') {
    const file = el.files && el.files[0];
    el.value = '';
    if (file) await onAgroFileSelected(file);
    return;
  }
  if (el.dataset.change === 'relay-tls') {
    const form = el.closest('form');
    const portEl = form && form.querySelector('[name="port"]');
    if (portEl) {
      const cur = Number(portEl.value);
      if (cur === 8883 || cur === 1883) portEl.value = el.checked ? '8883' : '1883';
    }
    return;
  }
  if (el.dataset.change === 'reminders-enabled') {
    const enabled = el.checked;
    try {
      await api('/reminders/settings', { method: 'PUT', body: { enabled } });
      toast(enabled ? 'Напоминания включены' : 'Напоминания выключены', 'ok');
      state.reminders = null;
    } catch (e) {
      el.checked = !enabled;
      if (e.status !== 401) toast(e.message, 'err');
    }
    await showTab(state.tab, { silent: true, keepScroll: true });
    return;
  }
  if (el.dataset.change === 'toggle-auto') {
    const enabled = el.checked;
    try { await api('/watering/config', { method: 'PUT', body: { enabled } }); toast(enabled ? 'Автополив включён' : 'Автополив поставлен на паузу', 'ok'); }
    catch (e) { el.checked = !enabled; if (e.status !== 401) toast(e.message, 'err'); }
    await showTab(state.tab, { silent: true, keepScroll: true });
  } else if (el.dataset.change === 'toggle-zone') {
    const zid = Number(el.dataset.zone);
    try { await api('/zones/' + zid, { method: 'PATCH', body: { auto_enabled: el.checked } }); toast(el.checked ? 'Автополив зоны включён' : 'Автополив зоны выключен', 'ok'); }
    catch (e) { el.checked = !el.checked; if (e.status !== 401) toast(e.message, 'err'); }
    await showTab('water', { silent: true, keepScroll: true });
  }
}

function handleInput(e) {
  if (e.target && e.target.id === 'agro-crop-search') {
    state.agro.manual.query = e.target.value || '';
    renderAgroCropList();
    return;
  }
  if (e.target && e.target.id === 'lib-search') {
    state.libQuery = e.target.value || '';
    renderLibraryList();
  } else if (e.target && e.target.id === 'geo-q') {
    state.geoQuery = e.target.value || '';
  }
}

document.addEventListener('click', (e) => {
  // Клик по затемнённому фону модалки (не по самой карточке) закрывает её.
  if (e.target && e.target.classList && e.target.classList.contains('modal-backdrop')) {
    if (confirmResolver) resolveConfirm(false); else closeModal();
    return;
  }
  const el = e.target.closest('[data-action]');
  if (!el) return;
  if (el.dataset.action === 'go' && el.tagName === 'A') return; // пусть работает ссылка
  e.preventDefault();
  handleAction(el).catch((err) => { if (err && err.status !== 401) toast(err.message || String(err), 'err'); });
});
document.addEventListener('submit', (e) => {
  const form = e.target.closest('form[data-form]');
  if (!form) return;
  e.preventDefault();
  handleSubmit(form).catch((err) => { if (err && err.status !== 401) toast(err.message || String(err), 'err'); });
});
document.addEventListener('change', (e) => {
  if (e.target && e.target.dataset && e.target.dataset.change) handleChange(e.target);
});
document.addEventListener('input', handleInput);
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') {
    if (closePhotoLightbox()) return;
    if (confirmResolver) resolveConfirm(false);
    else if (state.modalOpen) closeModal();
    else if ($('#plant-detail')) handleAction({ dataset: { action: 'close-plant' }, tagName: 'BUTTON' });
  }
});
window.addEventListener('hashchange', () => { if (state.auth.authenticated) handleHash(); });
document.addEventListener('visibilitychange', () => {
  if (!document.hidden && state.auth.authenticated && state.rendered && !state.modalOpen && ['today', 'water'].includes(state.tab)) {
    showTab(state.tab, { silent: true, keepScroll: true });
  }
});
document.addEventListener('visibilitychange', () => {
  // При возврате в приложение освежаем только главную (погода/дела); автополив из UI убран
  if (!document.hidden && state.tab === 'today' && state.auth.authenticated && !state.modalOpen) {
    loadToday(true).then(() => {
      const view = $('#view');
      if (state.tab === 'today' && !state.modalOpen && view && !$('.plant-detail')) { view.innerHTML = todayHtml(); updateChrome(); }
    }).catch(() => {});
  }
});

/* ============================================================
   12.5. АГРОНОМ: ФОТО → ДИАГНОЗ → ЛЕЧЕНИЕ/ПОДКОРМКА → ПЛАН ПО ДНЯМ
   ============================================================ */
function agroStoredMode() {
  try { return localStorage.getItem('sadok_agro_mode') === 'indoor' ? 'indoor' : 'outdoor'; }
  catch (e) { return 'outdoor'; }
}
function agroStoreMode(mode) {
  try { localStorage.setItem('sadok_agro_mode', mode); } catch (e) { /* ignore */ }
}
function agroKindBadge(r) {
  if (r.kind === 'healthy') return { cls: 'b-ok', icon: '✅' };
  if (r.kind === 'pest') return { cls: 'b-p1', icon: '🐛' };
  return { cls: 'b-p2', icon: '🦠' };
}

async function loadAgroTab() {
  const a = state.agro;
  if (!a.info) a.info = await api('/agro/info');
  if (!Array.isArray(a.crops)) {
    const cr = await api('/agro/crops');
    a.crops = (cr && cr.items) || [];
  }
  const res = await api('/agro/history?limit=20');
  a.history = (res && res.items) || [];
  a.total = Number(res && res.total) || a.history.length;
}

function agroBannerHtml() {
  return `<button type="button" class="agro-promo" data-action="go" data-tab="agronom">
    <span class="agro-promo-ico" aria-hidden="true">🩺</span>
    <span class="agro-promo-text"><b>Агроном по фото</b><span>Определить растение и болезнь, лечение, подкормка и план ухода по погоде — бесплатно и офлайн</span></span>
    <span class="agro-promo-arrow" aria-hidden="true">›</span>
  </button>`;
}

function agroHeroHtml() {
  const info = state.agro.info || {};
  const photoCrops = (info.crops || []).map((c) => esc(c)).join(', ');
  const totalCrops = (state.agro.crops || []).length;
  const cover = info.classes_count
    ? `Фото-модель знает ${info.classes_count} состояний по ${info.crops_count} культурам (${photoCrops}). А в библиотеке и знаниях агронома — ${totalCrops || 'все'} культур, которые выращивают в России: от яблони и томата до арбуза, риса, льна и лимона. Для любой культуры, которой нет среди 14, выберите её вручную — агроном подберёт болезнь или вредителя по признакам, лечение, подкормку и план по погоде.`
    : 'Сфотографируйте растение или выберите культуру из библиотеки — агроном подскажет диагноз, уход и план по погоде.';
  return `<div class="card agro-hero">
    <div class="agro-hero-head">
      <div class="agro-hero-ico" aria-hidden="true">🩺</div>
      <div style="min-width:0">
        <h2>Агроном</h2>
        <div class="small muted">Бесплатно · офлайн · фото не покидает телефон</div>
      </div>
    </div>
    <p class="agro-hero-p">Сфотографируйте лист или растение целиком — агроном определит культуру, болезнь или вредителя, подскажет лечение и подкормку и распишет уход по дням с учётом погоды в вашем саду. Если растение не из 14 культур фото-модели — выберите его в библиотеке: подберём болезнь или вредителя по признакам.</p>
    <p class="agro-hero-p small">${cover}</p>
  </div>`;
}

function agroModeHtml() {
  const m = state.agro.mode;
  return `<div class="card agro-mode-card">
    <div class="small muted" style="margin-bottom:6px">Где находится растение — от этого зависят план и погодные задачи:</div>
    <div class="agro-mode-row" role="group" aria-label="Где растёт растение">
      <button type="button" class="chip${m === 'indoor' ? '' : ' active'}" data-action="agro-mode" data-mode="outdoor">🌳 На участке</button>
      <button type="button" class="chip${m === 'indoor' ? ' active' : ''}" data-action="agro-mode" data-mode="indoor">🏠 В теплице / дома</button>
    </div>
  </div>`;
}

function agroPhotoHtml() {
  const a = state.agro;
  if (a.busy) {
    if (a.manual.open) return ''; // индикатор показывает карточка подбора по культуре
    return `<div class="card agro-busy"><span class="spinner"></span><div>
      <b>Агроном изучает фото…</b>
      <div class="small muted">Нейросеть работает прямо на телефоне, затем сверяет лечение с библиотекой и прогнозом погоды. Обычно 3–10 секунд.</div>
    </div></div>`;
  }
  if (a.photo) {
    return `<div class="card agro-draft">
      <div class="agro-preview"><img src="${a.photo}" alt="Фото растения для диагностики"></div>
      <div class="agro-draft-actions">
        <button type="button" class="btn btn-primary btn-lg" style="flex:1;min-width:0" data-action="agro-diagnose">🔎 Определить растение и диагноз</button>
        <button type="button" class="btn btn-secondary btn-icon" data-action="agro-pick" aria-label="Выбрать другое фото" title="Выбрать другое фото">🔄</button>
      </div>
      <div class="small muted mt8">Фото уменьшено для анализа и обрабатывается только на устройстве. Режим: ${a.mode === 'indoor' ? 'в теплице / дома' : 'на участке'}.</div>
    </div>`;
  }
  const total = (state.agro.crops || []).length || 1;
  return `<div class="card agro-pick-card">
    <button type="button" class="btn btn-primary btn-lg btn-block" data-action="agro-pick">📷 Сфотографировать или выбрать фото</button>
    <div class="small muted mt8">Лучше всего — один лист или небольшой участок растения крупным планом при дневном свете. Фото-модель распознаёт 14 культур (яблоня, голубика, вишня, кукуруза, виноград, апельсин, персик, перец, картофель, малина, соя, тыква/кабачок, земляника, томат).</div>
    <button type="button" class="btn btn-secondary btn-block mt10" data-action="agro-manual-open">🌱 Выбрать культуру из библиотеки (${total})</button>
    <div class="small muted mt8">Любая культура, которую выращивают в России: подберём болезнь или вредителя по признакам, лечение, подкормку и план по погоде — без фото-модели.</div>
  </div>`;
}

function cropPhotoSrc(photo) {
  const ph = typeof photo === 'string' ? photo.trim() : '';
  return /^img\/(plants|diseases)\/[a-z0-9_\-]+\.(jpg|jpeg|png|webp)$/.test(ph) ? '/static/' + encodeURI(ph) : '';
}

function agroReqHtml(req) {
  if (!req) return '';
  const DRAIN = { low: 'дренаж не требуется', medium: 'нужен дренаж', high: 'нужен хороший дренаж' };
  const TOL = { low: 'низкая', medium: 'средняя', high: 'высокая' };
  const chips = [];
  if (req.ph_min != null && req.ph_max != null) chips.push(`pH ${fmtNum(req.ph_min, 1)}–${fmtNum(req.ph_max, 1)} · ${esc(req.ph_label || '')}`);
  if (req.moisture_need) chips.push(`💧 влага: ${esc(WATER_LABELS[req.moisture_need] || req.moisture_need)}`);
  if (req.drainage) chips.push(`🚿 ${esc(DRAIN[req.drainage] || req.drainage)}`);
  if (req.drought_tolerance) chips.push(`☀️ засухоустойчивость: ${esc(TOL[req.drought_tolerance] || req.drought_tolerance)}`);
  if (req.waterlogging_tolerance) chips.push(`🌊 застой воды: ${esc(TOL[req.waterlogging_tolerance] || req.waterlogging_tolerance)}`);
  if (req.wind_tolerance) chips.push(`💨 ветер: ${esc(TOL[req.wind_tolerance] || req.wind_tolerance)}`);
  if (req.frost_c != null) chips.push(`❄️ зимостойкость до ${fmtTemp(req.frost_c)}`);
  if (req.heat_c != null) chips.push(`🔥 жара выше ${fmtTemp(req.heat_c)}`);
  const notes = [req.moisture_note, req.weather_note, req.care_tip].filter((t) => t && String(t).trim()).map((t) => `<div class="agro-req-note">${esc(t)}</div>`).join('');
  const subs = (req.subtypes || []).map((x) => `<div class="agro-subtype"><b>${esc(x.name)}.</b> ${esc(x.note)}</div>`).join('');
  return `<div class="agro-req">
    <div class="agro-req-title">🌡 Условия культуры</div>
    <div class="agro-req-chips">${chips.map((c) => `<span class="agro-req-chip">${c}</span>`).join('')}</div>
    ${notes}
    ${subs ? `<div class="agro-subtypes"><div class="agro-req-title" style="margin:5px 0 2px">Виды и группы сортов</div>${subs}</div>` : ''}
  </div>`;
}

function agroCropListHtml() {
  const a = state.agro, m = a.manual;
  const all = a.crops || [];
  const norm = (s) => String(s || '').toLowerCase().replace(/ё/g, 'е');
  const q = norm(m.query).trim();
  const items = q ? all.filter((c) => norm(c.name + ' ' + c.latin + ' ' + c.group_name).includes(q)) : all;
  if (!items.length) {
    return `<div class="small muted" style="padding:14px 4px">Ничего не нашлось. Попробуйте другое название или очистите поиск.</div>`;
  }
  let html = '';
  let lastGroup = '';
  for (const c of items) {
    if (c.group_name !== lastGroup) {
      lastGroup = c.group_name;
      html += `<div class="agro-crop-group">${esc(c.group_name)}</div>`;
    }
    const psrc = cropPhotoSrc(c.photo);
    html += `<button type="button" class="agro-crop-item" data-action="agro-crop-select" data-id="${esc(c.id)}">
      ${psrc ? `<img class="agro-crop-photo" loading="lazy" decoding="async" src="${psrc}" alt="">` : `<span class="agro-crop-photo agro-crop-ico" aria-hidden="true">🌿</span>`}
      <span class="agro-crop-name"><b>${esc(c.name)}</b><span class="small muted">${esc(c.latin)}</span></span>
      ${c.photo_classes_count ? `<span class="badge b-sky" title="Культуру распознаёт и фото-модель">📷 ${c.photo_classes_count}</span>` : ''}
      <span class="agro-crop-arrow" aria-hidden="true">›</span>
    </button>`;
  }
  return html;
}

function agroIssueBtn(kind, name, title, sub, icon) {
  return `<button type="button" class="agro-issue-btn" data-action="agro-crop-issue" data-kind="${esc(kind)}"${name ? ` data-name="${esc(name)}"` : ''}>
    <span class="agro-issue-ico" aria-hidden="true">${icon}</span>
    <span class="agro-issue-text"><b>${esc(title)}</b><span class="small muted">${esc(sub || '')}</span></span>
    <span class="agro-crop-arrow" aria-hidden="true">›</span>
  </button>`;
}

function agroManualCropHtml(c) {
  const busy = state.agro.busy;
  const head = `<div class="section-title"><h2>Подбор по культуре</h2><button type="button" class="btn btn-ghost btn-sm" data-action="agro-manual-close">Закрыть</button></div>`;
  if (busy) {
    return `<div id="agro-manual">${head}<div class="card agro-busy"><span class="spinner"></span><div>
      <b>Агроном подбирает лечение и план…</b>
      <div class="small muted">${esc(c.name)}: сверяем признаки с болезнями и вредителями, составляем уход и план по погоде.</div>
    </div></div></div>`;
  }
  const diseases = (c.diseases || []).map((d) => agroIssueBtn('disease', d.name, d.name, d.symptoms, '🦠')).join('');
  const pests = (c.pests || []).map((d) => agroIssueBtn('pest', d.name, d.name, d.symptoms, '🐛')).join('');
  const photoBadge = (c.photo_classes || []).length
    ? `<span class="badge b-sky">📷 фото-модель: ${c.photo_classes.length} классов</span>`
    : `<span class="badge b-neutral">подбор по признакам</span>`;
  return `<div id="agro-manual">${head}
    <div class="card agro-manual-crop">
      <div class="agro-manual-head">
        <button type="button" class="btn btn-secondary btn-sm" data-action="agro-manual-back">‹ Другая культура</button>
        ${photoBadge}
      </div>
      ${(() => { const psrc = cropPhotoSrc(c.photo); return `<div class="agro-manual-head-photo">
        ${psrc ? `<img class="agro-crop-card-photo" loading="lazy" decoding="async" src="${psrc}" alt="${esc(c.name)}">` : `<span class="agro-crop-card-photo agro-crop-ico" aria-hidden="true">🌿</span>`}
        <div class="agro-crop-title" style="margin-top:0"><b>${esc(c.name)}</b> <span class="small muted">${esc(c.latin || '')}${c.group_name ? ' · ' + esc(c.group_name) : ''}</span>${c.photo_credit ? `<div class="small muted" style="font-size:10px;font-weight:500;margin-top:2px">${esc(c.photo_credit)}</div>` : ''}</div>
      </div>`; })()}
      <p class="small muted agro-manual-summary">${esc(c.summary || '')}</p>
      ${agroReqHtml(c.requirements)}
      <div class="agro-block-title" style="margin-top:12px">Шаг 2 из 2 — что беспокоит?</div>
      <div class="agro-issue-list">
        ${agroIssueBtn('healthy', '', 'Растение здорово / общий уход', 'Профилактика, подкормка по сезону и план работ по погоде', '🌿')}
        ${diseases}${pests}
      </div>
      <div class="small muted mt8">Болезни, вредители, лечение и профилактика — из знаний агронома по этой культуре (препараты проверены по рознице РФ, аудит 19.12.2026).</div>
    </div>
  </div>`;
}

function agroManualHtml() {
  const a = state.agro, m = a.manual;
  if (!m.open) return '';
  if (m.loading) {
    return `<div id="agro-manual"><div class="section-title"><h2>Подбор по культуре</h2><button type="button" class="btn btn-ghost btn-sm" data-action="agro-manual-close">Закрыть</button></div>
      <div class="card agro-busy"><span class="spinner"></span><div><b>Загружаем знания по культуре…</b></div></div></div>`;
  }
  if (m.crop) return agroManualCropHtml(m.crop);
  const total = (a.crops || []).length;
  return `<div id="agro-manual">
    <div class="section-title"><h2>Подбор по культуре и признакам</h2><button type="button" class="btn btn-ghost btn-sm" data-action="agro-manual-close">Закрыть</button></div>
    <div class="card agro-manual-pick">
      <div class="small muted" style="margin-bottom:8px">Шаг 1 из 2 — выберите культуру (${total} культур, которые выращивают в России). Шаг 2 — выберите, что беспокоит, или «здорово».</div>
      <input type="search" id="agro-crop-search" class="agro-search" placeholder="Поиск: томат, огурец, рожь, лимон…" value="${esc(m.query || '')}" autocomplete="off" aria-label="Поиск культуры">
      <div id="agro-crop-list" class="agro-crop-list">${agroCropListHtml()}</div>
    </div>
  </div>`;
}

function agroErrorHtml() {
  const e = state.agro.error;
  if (!e) return '';
  return `<div class="agro-error" role="alert">⚠️ ${esc(e)}</div>`;
}

function agroListHtml(items, cls) {
  const arr = (items || []).map((x) => String(x || '').trim()).filter(Boolean);
  if (!arr.length) return '';
  return `<ul class="${cls}">${arr.map((x) => `<li>${esc(x)}</li>`).join('')}</ul>`;
}

function agroPlanHtml(plan) {
  if (!plan) return '';
  const modeLabel = plan.mode_label || (plan.mode === 'indoor' ? 'В теплице / дома' : 'На участке');
  const place = plan.place ? plan.place : 'место сада не указано';
  const weatherSrc = plan.has_weather ? 'прогноз Open-Meteo' : 'без прогноза погоды';
  const daysHtml = (plan.days || []).map((d) => {
    const temps = (d.tmin !== null && d.tmin !== undefined && d.tmax !== null && d.tmax !== undefined)
      ? `${fmtTemp(d.tmin)}…${fmtTemp(d.tmax)}` : '';
    const rain = (d.precip !== null && d.precip !== undefined && Number(d.precip) >= 0.1)
      ? ` · 💧 ${fmtNum(d.precip, 1)} мм` : '';
    const wind = (d.wind !== null && d.wind !== undefined && Number(d.wind) >= 0.5)
      ? ` · 💨 ${fmtNum(d.wind, 0)} м/с` : '';
    const tasks = (d.tasks || []).map((t) => `<div class="agro-task">
        <div class="agro-task-ico" aria-hidden="true">${esc(t.icon || '•')}</div>
        <div class="agro-task-body">
          <div class="agro-task-title">${esc(t.title || '')}${t.window ? ` <span class="badge b-sky">⏰ ${esc(t.window)}</span>` : ''}</div>
          <div class="agro-task-detail">${esc(t.detail || '')}</div>
        </div>
      </div>`).join('');
    const body = tasks || `<div class="agro-task-empty small muted">${esc(d.empty_note || 'Плановых работ нет')}</div>`;
    return `<div class="agro-day${d.is_today ? ' today' : ''}${tasks ? '' : ' calm'}">
      <div class="agro-day-head">
        <div class="agro-day-date"><b>${esc(d.day_label || d.weekday || '')}</b><span>${esc(d.date_label || '')}</span></div>
        <div class="agro-day-weather">${esc(d.emoji || '📅')} <span>${esc(d.description || '')}</span>${temps ? ` <b class="nowrap">${esc(temps)}</b>` : ''}<span class="agro-day-extra">${rain}${wind}</span></div>
      </div>
      ${body}
    </div>`;
  }).join('');
  const notes = (plan.notes || []).map((n) => `<div class="agro-note">ℹ️ ${esc(n)}</div>`).join('');
  const cta = !plan.has_weather
    ? `<div class="mt8"><button type="button" class="btn btn-secondary btn-sm" data-action="go" data-tab="settings">⚙️ Указать место сада</button></div>` : '';
  return `<div class="section-title"><h2>План ухода по дням</h2><span class="sub">${esc(modeLabel)} · ${esc(plan.season_label || '')}</span></div>
  <div class="card agro-plan">
    <div class="agro-plan-meta">
      <span>📍 ${esc(place)}</span><span>🌤 ${esc(weatherSrc)}</span><span>🗓 ${esc(plan.generated_label || '')}</span>
    </div>
    ${notes}
    <div class="agro-days">${daysHtml}</div>
    <div class="agro-plan-foot small muted">План учитывает прогноз погоды в точке сада. Кнопка «Обновить план по погоде» пересчитает его по свежему прогнозу.${plan.has_weather ? '' : ' Сейчас прогноз недоступен — задачи составлены по сезону.'}</div>
    ${cta}
  </div>`;
}

function renderAgroCropList() {
  const el = $('#agro-crop-list');
  if (el) el.innerHTML = agroCropListHtml();
}

function agroManualScroll() {
  const el = $('#agro-manual');
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' });
}

async function selectAgroCrop(id) {
  const a = state.agro, m = a.manual;
  if (!id || m.loading || a.busy) return;
  m.loading = true;
  renderAgro(true);
  try {
    const crop = await api('/agro/crop/' + encodeURIComponent(id));
    m.crop = crop;
    m.query = '';
  } catch (e) {
    if (e.status === 401) { m.loading = false; return; }
    toast(e.message || 'Не удалось открыть культуру', 'err');
  } finally {
    m.loading = false;
  }
  renderAgro(true);
  requestAnimationFrame(() => agroManualScroll());
}

async function runAgroCropIssue(el) {
  const a = state.agro, m = a.manual;
  const crop = m.crop;
  if (!crop || a.busy) return;
  const kind = el.dataset.kind || 'healthy';
  const name = kind === 'healthy' ? undefined : (el.dataset.name || '');
  if (kind !== 'healthy' && !name) return;
  a.busy = true;
  a.error = null;
  renderAgro(true);
  try {
    const body = { plant_id: crop.id, kind, mode: a.mode };
    if (name) body.name = name;
    const res = await api('/agro/crop/result', { method: 'POST', body });
    a.result = res;
    m.open = false; m.crop = null; m.query = '';
    try { await loadAgroTab(); } catch (e2) { /* журнал догрузится позже */ }
  } catch (e) {
    if (e && e.status === 401) { a.busy = false; return; }
    a.error = (e && e.message) || 'Не удалось подобрать лечение. Попробуйте ещё раз.';
  } finally {
    a.busy = false;
  }
  renderAgro(true);
  const anchor = $('#agro-result-anchor');
  if (anchor && a.result) anchor.scrollIntoView({ behavior: 'smooth', block: 'start' });
}

function agroResultHtml(r) {
  if (!r) return '';
  const isLib = r.source === 'library';
  const kb = agroKindBadge(r);
  const lib = r.library || {};
  const thumb = r.thumb
    ? `<img class="agro-thumb" src="${esc(r.thumb)}" alt="">`
    : (isLib && lib.photo ? `<img class="agro-thumb" src="/static/${encodeURI(lib.photo)}" alt="">`
      : (isLib && cropPhotoSrc(r.crop_photo) ? `<img class="agro-thumb" src="${cropPhotoSrc(r.crop_photo)}" alt="">` : ''));
  const top = (r.top || []).filter((t) => t.label !== r.label).slice(0, 2);
  const pct = Math.round(Number(r.confidence || 0) * 100);
  const altText = top.map((t) => `${esc(t.crop)} — ${esc(t.condition)} (${Math.round(Number(t.confidence || 0) * 100)}%)`).join('; ');
  const variants = Number(r.variants || 0);
  const agreement = r.agreement === null || r.agreement === undefined ? 1 : Number(r.agreement);
  const agreed = Math.round(agreement * (variants || 1));
  const splitCheck = variants > 1 && agreement < 0.8;
  const lowNote = !isLib && !r.confident
    ? `<div class="agro-warn">⚠️ <b>${pct < 40 ? 'Низкая уверенность' : 'Модель не уверена'} (${pct}%).</b> ${splitCheck ? `Проверка кадра в ${variants} вариантах (зеркало, масштаб, яркость) дала разные ответы — совпали ${agreed} из ${variants}. Вероятно, снимок нечёткий или это не крупный план растения. ` : ''}Возможно, растение не из поддерживаемых культур${altText ? `. Похожие варианты: ${altText}` : ''}. Сфотографируйте один лист крупным планом при хорошем дневном свете или выберите культуру вручную ниже.</div>`
    : '';
  const checkLine = !isLib && variants > 1
    ? `<div class="agro-check small muted">🔍 Проверка кадра: ${variants} вариантов (зеркало, масштаб, яркость), согласие ${Math.round(agreement * 100)}%${splitCheck ? ' — ответам стоит доверять с осторожностью' : ''}.</div>`
    : '';
  const libHtml = lib.plant_id
    ? `<div class="agro-lib">
        <button type="button" class="btn btn-secondary btn-sm" data-action="open-plant" data-id="${esc(lib.plant_id)}">📚 ${esc(lib.plant_name || 'Карточка культуры')} в библиотеке</button>
        ${lib.disease_name ? `<span class="small muted">${isLib ? 'Болезнь/вредитель' : 'Статья'}: ${esc(lib.disease_name)}</span>` : ''}
      </div>` : '';
  const treatments = (r.treatment || []).map((x) => String(x || '').trim()).filter(Boolean);
  const modeLabel = (r.plan && r.plan.mode_label) || (r.mode === 'indoor' ? 'В теплице / дома' : 'На участке');
  const kindBadge = isLib
    ? `<span class="badge b-p3">🌱 Подбор по культуре</span>`
    : `<span class="badge ${r.confident ? 'b-p3' : 'b-p2'}">${esc(r.confidence_label || (pct + '%'))}</span>`;
  const disclaimer = isLib
    ? `⚠️ Подбор по признакам носит рекомендательный характер и не заменяет лабораторный анализ. Препараты и удобрения применяйте строго по инструкции производителя, соблюдайте срок ожидания до сбора урожая и меры личной безопасности; во время обработки рядом не должны находиться дети, беременные и домашние животные.`
    : `⚠️ Диагноз по фото носит рекомендательный характер и не заменяет лабораторный анализ. Препараты и удобрения применяйте строго по инструкции производителя, соблюдайте срок ожидания до сбора урожая и меры личной безопасности; во время обработки рядом не должны находиться дети, беременные и домашние животные.`;
  return `<div id="agro-result-anchor"></div>
  <div class="section-title"><h2>Заключение агронома</h2><span class="sub">${esc(fmtDateTime(r.created_at))}</span></div>
  <div class="card agro-result">
    <div class="agro-result-head">
      ${thumb}
      <div class="agro-result-title">
        <div class="agro-crop">${esc(r.crop)}${r.crop_latin ? ` <span class="small muted">${esc(r.crop_latin)}</span>` : ''}</div>
        <h3 class="agro-condition">${esc(r.condition)}</h3>
        <div class="tag-row">
          <span class="badge ${kb.cls}">${kb.icon} ${esc(r.kind_label)}</span>
          ${kindBadge}
          <span class="badge b-neutral">${esc(modeLabel)}</span>
        </div>
      </div>
    </div>
    ${lowNote}
    <p class="agro-summary">${esc(r.summary || '')}</p>
    ${checkLine}
    ${agroReqHtml(r.requirements)}
    ${r.symptoms ? `<div class="agro-block"><div class="agro-block-title">🔎 Признаки</div><p class="agro-text">${esc(r.symptoms)}</p></div>` : ''}
    ${treatments.length ? `<div class="agro-block"><div class="agro-block-title">🧪 Что делать</div><ol class="steps">${treatments.map((x) => `<li>${esc(x)}</li>`).join('')}</ol></div>` : ''}
    ${(r.prevention || []).length ? `<div class="agro-block"><div class="agro-block-title">🛡 Профилактика</div>${agroListHtml(r.prevention, 'info-list')}</div>` : ''}
    ${(r.fertilizing || []).length ? `<div class="agro-block"><div class="agro-block-title">🌿 Подкормка</div>${agroListHtml(r.fertilizing, 'info-list')}</div>` : ''}
    ${libHtml}
    <div class="danger-note mt12">${esc(disclaimer)}</div>
    <div class="agro-result-actions">
      <button type="button" class="btn btn-primary btn-block" data-action="agro-refresh-plan"${state.agro.planBusy ? ' disabled' : ''}>${state.agro.planBusy ? '<span class="spinner"></span> Считаем прогноз…' : '🔄 Обновить план по погоде'}</button>
      ${isLib
        ? `<button type="button" class="btn btn-secondary btn-block" data-action="agro-manual-pick-again">🌱 Выбрать другую культуру или признак</button>`
        : `<button type="button" class="btn btn-secondary btn-block" data-action="agro-manual-open">🌱 Другая культура — подобрать по признакам</button>`}
      <button type="button" class="btn btn-secondary btn-block" data-action="agro-reset">📷 Определить другое растение</button>
    </div>
  </div>
  ${agroPlanHtml(r.plan)}`;
}

function agroHistoryHtml() {
  const a = state.agro;
  if (!a.history.length) return '';
  const items = a.history.map((it) => {
    const kb = agroKindBadge(it);
    return `<div class="agro-hist-row">
      <button type="button" class="agro-hist-main" data-action="agro-history-open" data-id="${esc(String(it.id))}">
        ${it.thumb ? `<img src="${esc(it.thumb)}" alt="">` : `<span class="agro-hist-ico" aria-hidden="true">🩺</span>`}
        <span class="agro-hist-text"><b>${esc(it.crop)} — ${esc(it.condition)}</b><span class="small muted">${esc(fmtDateTime(it.created_at))} · ${esc(it.confidence_label || '')}</span></span>
        <span class="badge ${kb.cls}">${esc(it.kind_label)}</span>
      </button>
      <button type="button" class="agro-hist-del" data-action="agro-history-del" data-id="${esc(String(it.id))}" aria-label="Удалить запись" title="Удалить запись">✕</button>
    </div>`;
  }).join('');
  return `<div class="section-title"><h2>Журнал определений</h2>${a.total ? `<button type="button" class="btn btn-ghost btn-sm" data-action="agro-history-clear">Очистить</button>` : ''}</div>
  <div class="card agro-history">${items}</div>`;
}

function agronomHtml() {
  return `${subnavHtml('agronom')}${agroHeroHtml()}
    ${agroModeHtml()}
    ${agroManualHtml()}
    ${agroErrorHtml()}
    ${agroPhotoHtml()}
    ${agroResultHtml(state.agro.result)}
    ${agroHistoryHtml()}
    <input type="file" id="agro-file" accept="image/*" hidden tabindex="-1" data-change="agro-file" aria-label="Фото растения">
  `;
}

function renderAgro(keepScroll = true) {
  if (state.tab !== 'agronom') return;
  const view = $('#view');
  if (!view) return;
  const y = window.scrollY;
  view.innerHTML = agronomHtml();
  if (keepScroll) requestAnimationFrame(() => window.scrollTo(0, y));
}

function loadAgroImage(file) {
  return new Promise((resolve, reject) => {
    let url = '';
    try { url = URL.createObjectURL(file); } catch (e) { reject(new Error('файл недоступен')); return; }
    const img = new Image();
    img.onload = () => { URL.revokeObjectURL(url); resolve(img); };
    img.onerror = () => { URL.revokeObjectURL(url); reject(new Error('формат не поддерживается')); };
    img.src = url;
  });
}

function drawAgroJpeg(img, maxSide, quality) {
  const w0 = img.naturalWidth || img.width || 0;
  const h0 = img.naturalHeight || img.height || 0;
  if (!w0 || !h0) throw new Error('пустое изображение');
  const scale = Math.min(1, maxSide / Math.max(w0, h0));
  const w = Math.max(1, Math.round(w0 * scale));
  const h = Math.max(1, Math.round(h0 * scale));
  const c = document.createElement('canvas');
  c.width = w; c.height = h;
  const ctx = c.getContext('2d');
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(0, 0, w, h);
  ctx.drawImage(img, 0, 0, w, h); // EXIF-ориентация учитывается браузером
  return c.toDataURL('image/jpeg', quality);
}

async function onAgroFileSelected(file) {
  const a = state.agro;
  a.error = null;
  if (!file) return;
  const isImageType = /^image\//.test(file.type || '');
  const okName = /\.(jpe?g|png|webp|bmp|gif|heic|heif)$/i.test(file.name || '');
  if (!isImageType && !okName) {
    a.error = 'Это не похоже на фото. Выберите изображение (JPG или PNG).';
    renderAgro();
    return;
  }
  if (file.size > 30 * 1024 * 1024) {
    a.error = 'Файл слишком большой (больше 30 МБ). Выберите фото поменьше.';
    renderAgro();
    return;
  }
  try {
    const img = await loadAgroImage(file);
    const main = drawAgroJpeg(img, 720, 0.84);
    const thumb = drawAgroJpeg(img, 144, 0.72);
    if (main.length > 1800000) {
      throw new Error('снимок слишком детальный');
    }
    a.photo = main;
    a.thumb = thumb;
    a.result = null;
  } catch (e) {
    a.photo = null; a.thumb = ''; a.result = null;
    a.error = 'Не удалось прочитать фото' + (e && e.message ? ' (' + e.message + ')' : '') + '. Попробуйте JPG или PNG, снятый камерой телефона.';
  }
  renderAgro(false);
  requestAnimationFrame(() => {
    const target = document.querySelector('.agro-draft, .agro-error');
    if (target) target.scrollIntoView({ behavior: 'smooth', block: 'center' });
    else window.scrollTo(0, 0);
  });
}

async function diagnoseAgroPhoto(btn) {
  const a = state.agro;
  if (!a.photo || a.busy) return;
  a.busy = true;
  a.error = null;
  renderAgro(true);
  try {
    const res = await api('/agro/diagnose', { method: 'POST', body: { image: a.photo, thumb: a.thumb, mode: a.mode } });
    a.result = res;
    a.photo = null;
    a.thumb = '';
    a.manual = { open: false, query: '', loading: false, crop: null };
    try { await loadAgroTab(); } catch (e2) { /* журнал догрузится при следующем открытии */ }
  } catch (e) {
    if (e && e.status === 401) { a.busy = false; return; }
    a.error = (e && e.message) || 'Не удалось выполнить диагностику. Попробуйте ещё раз.';
  } finally {
    a.busy = false;
  }
  renderAgro(true);
  const anchor = $('#agro-result-anchor');
  if (anchor && a.result) anchor.scrollIntoView({ behavior: 'smooth', block: 'start' });
}

async function refreshAgroPlan(btn) {
  const a = state.agro;
  const r = a.result;
  if (!r || a.planBusy) return;
  a.planBusy = true;
  renderAgro(true);
  try {
    const res = await api('/agro/plan', { method: 'POST', body: { label: r.label, mode: a.mode, id: r.id } });
    if (res && res.plan) {
      r.plan = res.plan;
      r.mode = res.mode || a.mode;
    }
    toast('План обновлён по погоде', 'ok');
  } catch (e) {
    if (e.status !== 401) toast(e.message || 'Не удалось обновить план', 'err');
  } finally {
    a.planBusy = false;
  }
  renderAgro(true);
}

async function agroSetMode(mode) {
  const a = state.agro;
  const next = mode === 'indoor' ? 'indoor' : 'outdoor';
  if (a.busy || a.planBusy || a.mode === next) return;
  a.mode = next;
  agroStoreMode(next);
  renderAgro(true);
  if (a.result) await refreshAgroPlan();
}

async function openAgroHistory(id) {
  const a = state.agro;
  if (!Number.isFinite(id)) return;
  try {
    const rec = await api('/agro/history/' + encodeURIComponent(String(id)));
    a.result = rec;
    a.photo = null;
    a.thumb = '';
    a.error = null;
    a.manual = { open: false, query: '', loading: false, crop: null };
    const m = rec.mode || (rec.plan && rec.plan.mode);
    a.mode = m === 'indoor' ? 'indoor' : 'outdoor';
    agroStoreMode(a.mode);
    renderAgro(false);
    const anchor = $('#agro-result-anchor');
    if (anchor) anchor.scrollIntoView({ behavior: 'smooth', block: 'start' });
  } catch (e) {
    if (e.status === 401) return;
    if (e.status === 404) {
      toast('Запись не найдена', 'err');
      try { await loadAgroTab(); } catch (e2) { /* ignore */ }
      renderAgro();
      return;
    }
    toast(e.message || 'Не удалось открыть запись', 'err');
  }
}

/* ============================================================
   13. ЗАПУСК
   ============================================================ */
function registerSw() {
  // В Android-приложении интерфейс отдаётся локальным сервером с телефона — service worker не нужен.
  if (/SadokAndroid/.test(navigator.userAgent)) return;
  if ('serviceWorker' in navigator && location.protocol !== 'file:') {
    navigator.serviceWorker.register('/sw.js', { scope: '/' }).catch(() => { /* офлайн-режим не критичен */ });
  }
}

async function boot() {
  try {
    const res = await fetch('/api/auth/status', { credentials: 'same-origin', cache: 'no-store' });
    state.auth = await res.json();
  } catch (e) {
    $('#app').innerHTML = `<div class="login-screen"><div class="login-card"><img class="logo-mark" src="/static/icons/icon-192.png" alt="Садок"><h1>Садок</h1><p>Сервер недоступен. Проверьте, что он запущен, и обновите страницу.</p><button class="btn btn-primary btn-block" onclick="location.reload()">Обновить</button></div></div>`;
    return;
  }
  registerSw();
  if (state.auth.password_set && !state.auth.authenticated) { showLogin(); return; }
  renderShell();
  await handleHash();
}

document.addEventListener('DOMContentLoaded', boot);
