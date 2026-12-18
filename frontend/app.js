/*
 * Генератор расписания колледжа — фронтенд по контракту API v2.
 *
 * Поток: пользователь выбирает .xlsx -> POST /api/schedule/generate (multipart/form-data, поле file)
 * -> ответ { status, errors[], schedule[] } -> индексация -> отрисовка с фильтрами.
 *
 * Производительность: занятия заранее индексируются по группам и преподавателям,
 * на экран выводится только выбранная группа/педагог за одну неделю, ошибки — постранично.
 */
(() => {
  'use strict';

  const API_PATH = '/api/schedule/generate';
  const REQUEST_TIMEOUT_MS = 75_000;
  const ERROR_PAGE_SIZE = 20;
  const UNASSIGNED = '__unassigned__';
  const STORAGE_KEY = 'schedule-frontend-settings';
  const DAY_NAMES = {
    1: 'Понедельник', 2: 'Вторник', 3: 'Среда', 4: 'Четверг',
    5: 'Пятница', 6: 'Суббота', 7: 'Воскресенье',
  };
  const SEVERITIES = ['ERROR', 'WARNING', 'INFO'];

  const $ = (id) => document.getElementById(id);

  const state = {
    selectedFile: null,
    apiBase: 'http://localhost:8080',
    processing: false,
    data: null,
    weeks: [],
    groups: [],
    teachers: [],
    hasUnassigned: false,
    index: { group: new Map(), teacher: new Map() },
    slotTimes: new Map(),
    counts: { ERROR: 0, WARNING: 0, INFO: 0, total: 0 },
    activeTab: 'groups',
    errorSeverity: 'ALL',
    errorQuery: '',
    errorPage: 1,
  };

  // =====================================================================
  //  Утилиты
  // =====================================================================

  const ESC_MAP = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };

  function esc(value) {
    return String(value ?? '').replace(/[&<>"']/g, (c) => ESC_MAP[c]);
  }

  function cmpRu(a, b) {
    return String(a).localeCompare(String(b), 'ru', { numeric: true, sensitivity: 'base' });
  }

  function numOrNull(value) {
    return typeof value === 'number' && Number.isFinite(value) ? value : null;
  }

  function formatSize(bytes) {
    if (!Number.isFinite(bytes)) return '';
    if (bytes < 1024) return bytes + ' Б';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1).replace('.', ',') + ' КБ';
    return (bytes / (1024 * 1024)).toFixed(1).replace('.', ',') + ' МБ';
  }

  function normalizeApiBase(value) {
    return String(value ?? '').trim().replace(/\/+$/, '');
  }

  // =====================================================================
  //  Настройки (адрес сервера) в localStorage
  // =====================================================================

  function loadSettings() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return;
      const saved = JSON.parse(raw);
      if (saved && typeof saved.apiBase === 'string') {
        const base = normalizeApiBase(saved.apiBase);
        if (base) state.apiBase = base;
      }
    } catch (_) { /* localStorage может быть недоступен — не критично */ }
  }

  function saveSettings() {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify({ apiBase: state.apiBase }));
    } catch (_) { /* игнорируем */ }
  }

  // =====================================================================
  //  Статусная строка
  // =====================================================================

  function setStatus(text, kind) {
    const node = $('status');
    node.className = 'status-line' + (kind ? ' is-' + kind : '');
    node.textContent = text || '';
  }

  function setProcessingStatus(seconds) {
    const node = $('status');
    node.className = 'status-line';
    node.textContent = '';
    const spinner = document.createElement('span');
    spinner.className = 'spinner';
    spinner.setAttribute('aria-hidden', 'true');
    const text = document.createElement('span');
    text.textContent = 'Обработка файла… ' + seconds + ' с';
    node.append(spinner, text);
  }

  // =====================================================================
  //  Загрузка файла
  // =====================================================================

  function handleFile(file) {
    if (!file || state.processing) return;

    if (!/\.xlsx$/i.test(file.name)) {
      state.selectedFile = null;
      $('fileChip').hidden = true;
      $('dropzone').classList.remove('has-file');
      $('generateBtn').disabled = true;
      setStatus('Нужен файл формата .xlsx — выбран «' + file.name + '»', 'error');
      return;
    }

    state.selectedFile = file;
    $('fileName').textContent = file.name;
    $('fileName').title = file.name;
    $('fileMeta').textContent = formatSize(file.size);
    $('fileChip').hidden = false;
    $('dropzone').classList.add('has-file');
    $('generateBtn').disabled = false;

    if (file.size > 20 * 1024 * 1024) {
      setStatus('Файл больше 20 МБ — сервер может отклонить его (лимит 20 МБ).', 'warn');
    } else {
      setStatus('', '');
    }
  }

  function bindUploadEvents() {
    const dropzone = $('dropzone');
    const fileInput = $('fileInput');

    dropzone.addEventListener('click', () => {
      if (!state.processing) fileInput.click();
    });

    dropzone.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter' || ev.key === ' ') {
        ev.preventDefault();
        if (!state.processing) fileInput.click();
      }
    });

    ['dragenter', 'dragover'].forEach((type) => {
      dropzone.addEventListener(type, (ev) => {
        ev.preventDefault();
        ev.stopPropagation();
        if (!state.processing) dropzone.classList.add('is-dragover');
      });
    });

    dropzone.addEventListener('dragleave', (ev) => {
      ev.preventDefault();
      dropzone.classList.remove('is-dragover');
    });

    dropzone.addEventListener('drop', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      dropzone.classList.remove('is-dragover');
      const files = ev.dataTransfer && ev.dataTransfer.files;
      if (files && files.length) handleFile(files[0]);
    });

    // Чтобы случайное перетаскивание файла мимо зоны не открывало его в браузере
    window.addEventListener('dragover', (ev) => ev.preventDefault());
    window.addEventListener('drop', (ev) => ev.preventDefault());

    fileInput.addEventListener('change', () => {
      const file = fileInput.files && fileInput.files[0];
      fileInput.value = '';
      if (file) handleFile(file);
    });
  }

  // =====================================================================
  //  Запрос к серверу
  // =====================================================================

  async function requestSchedule(file) {
    const base = normalizeApiBase($('apiBase').value);
    state.apiBase = base;
    saveSettings();
    if (!base && location.protocol === 'file:') {
      throw new Error('Укажите адрес сервера, например http://localhost:8080');
    }
    const url = base + API_PATH;

    const form = new FormData();
    form.append('file', file, file.name);

    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
    let resp;
    try {
      resp = await fetch(url, { method: 'POST', body: form, signal: controller.signal });
    } catch (err) {
      if (err && err.name === 'AbortError') {
        throw new Error('Сервер не ответил за ' + Math.round(REQUEST_TIMEOUT_MS / 1000) + ' с. Попробуйте ещё раз или уменьшите объём данных.');
      }
      throw new Error('Не удалось связаться с сервером ' + url + '. Проверьте, что он запущен, и адрес в поле «Адрес сервера».');
    } finally {
      clearTimeout(timeoutId);
    }

    const raw = await resp.text();
    let data = null;
    if (raw) {
      try { data = JSON.parse(raw); } catch (_) { data = null; }
    }
    if (!data || typeof data !== 'object') {
      throw new Error('Сервер ответил HTTP ' + resp.status + ', но тело ответа не является JSON по контракту.');
    }
    if (!Array.isArray(data.errors) || !Array.isArray(data.schedule)) {
      throw new Error('Ответ сервера (HTTP ' + resp.status + ') не соответствует контракту: нет полей status / errors[] / schedule[].');
    }
    return { data, httpStatus: resp.status };
  }

  // =====================================================================
  //  Нормализация и индексация ответа
  // =====================================================================

  function normalizeResponse(raw) {
    if (!raw || typeof raw !== 'object' || !Array.isArray(raw.errors) || !Array.isArray(raw.schedule)) {
      return null;
    }

    const errors = raw.errors
      .filter((e) => e && typeof e === 'object')
      .map((e) => {
        const sevRaw = typeof e.severity === 'string' ? e.severity.toUpperCase() : '';
        const severity = SEVERITIES.includes(sevRaw) ? sevRaw : 'INFO';
        const item = {
          severity,
          code: e.code != null ? String(e.code) : '',
          message: e.message != null && String(e.message) !== '' ? String(e.message) : 'Без описания',
          teacher: e.teacher != null && String(e.teacher) !== '' ? String(e.teacher) : null,
          group: e.group != null && String(e.group) !== '' ? String(e.group) : null,
          subject: e.subject != null && String(e.subject) !== '' ? String(e.subject) : null,
          room: e.room != null && String(e.room) !== '' ? String(e.room) : null,
          week: numOrNull(e.week),
          day: numOrNull(e.day),
          slot: numOrNull(e.slot),
          sheet: e.sheet != null && String(e.sheet) !== '' ? String(e.sheet) : null,
          row: numOrNull(e.row),
        };
        item.search = [
          item.severity, item.code, item.message, item.teacher, item.group,
          item.subject, item.room, item.sheet, item.row, item.week,
        ].filter((v) => v != null).join(' ').toLowerCase();
        return item;
      });

    const schedule = raw.schedule
      .filter((l) => l && typeof l === 'object')
      .map((l) => {
        const day = numOrNull(l.day);
        const groups = Array.isArray(l.groups)
          ? l.groups.filter((g) => g != null && String(g) !== '').map(String)
          : (l.group != null && String(l.group) !== '' ? [String(l.group)] : []);
        return {
          id: l.id != null ? String(l.id) : '',
          week: numOrNull(l.week) ?? 1,
          date: l.date != null && String(l.date) !== '' ? String(l.date) : null,
          day,
          dayName: l.dayName || (day != null ? DAY_NAMES[day] : '') || (day != null ? 'День ' + day : ''),
          slot: numOrNull(l.slot) ?? 0,
          start: l.start != null ? String(l.start) : '',
          end: l.end != null ? String(l.end) : '',
          groups,
          subgroup: l.subgroup != null && String(l.subgroup) !== '' ? String(l.subgroup) : null,
          subject: l.subject != null ? String(l.subject) : '',
          teacher: l.teacher != null && String(l.teacher) !== '' ? String(l.teacher) : null,
          room: l.room != null ? String(l.room) : '',
          students: numOrNull(l.students),
        };
      });

    const status = typeof raw.status === 'string' ? raw.status.toUpperCase() : 'UNKNOWN';
    return { status, errors, schedule };
  }

  function addToIndex(map, key, week, lesson) {
    let byWeek = map.get(key);
    if (!byWeek) {
      byWeek = new Map();
      map.set(key, byWeek);
    }
    let bucket = byWeek.get(week);
    if (!bucket) {
      bucket = [];
      byWeek.set(week, bucket);
    }
    bucket.push(lesson);
  }

  function sortLessons(bucket) {
    bucket.sort((a, b) =>
      (a.day ?? 0) - (b.day ?? 0) ||
      a.slot - b.slot ||
      (a.subgroup ?? '').localeCompare(b.subgroup ?? '', 'ru', { numeric: true }) ||
      a.subject.localeCompare(b.subject, 'ru'));
  }

  function buildDataModel(normalized) {
    const weeks = new Set();
    const groups = new Set();
    const teachers = new Set();
    const groupIndex = new Map();
    const teacherIndex = new Map();
    const slotTimes = new Map();
    let hasUnassigned = false;

    for (const lesson of normalized.schedule) {
      weeks.add(lesson.week);
      if (!slotTimes.has(lesson.slot) && (lesson.start || lesson.end)) {
        slotTimes.set(lesson.slot, { start: lesson.start, end: lesson.end });
      }
      for (const group of lesson.groups) {
        groups.add(group);
        addToIndex(groupIndex, group, lesson.week, lesson);
      }
      if (lesson.teacher) {
        teachers.add(lesson.teacher);
        addToIndex(teacherIndex, lesson.teacher, lesson.week, lesson);
      } else {
        hasUnassigned = true;
        addToIndex(teacherIndex, UNASSIGNED, lesson.week, lesson);
      }
    }

    for (const byWeek of [...groupIndex.values(), ...teacherIndex.values()]) {
      for (const bucket of byWeek.values()) sortLessons(bucket);
    }

    const counts = { ERROR: 0, WARNING: 0, INFO: 0, total: normalized.errors.length };
    for (const e of normalized.errors) counts[e.severity] += 1;

    state.data = normalized;
    state.weeks = [...weeks].sort((a, b) => a - b);
    state.groups = [...groups].sort(cmpRu);
    state.teachers = [...teachers].sort(cmpRu);
    state.hasUnassigned = hasUnassigned;
    state.index = { group: groupIndex, teacher: teacherIndex };
    state.slotTimes = slotTimes;
    state.counts = counts;
  }

  // =====================================================================
  //  Вкладки
  // =====================================================================

  function switchTab(name) {
    state.activeTab = name;
    document.querySelectorAll('.tab').forEach((tab) => {
      const active = tab.dataset.tab === name;
      tab.classList.toggle('is-active', active);
      tab.setAttribute('aria-selected', String(active));
    });
    ['groups', 'teachers', 'errors'].forEach((n) => {
      $('tab-' + n).hidden = n !== name;
    });
  }

  function bindTabs() {
    document.querySelectorAll('.tab').forEach((tab) => {
      tab.addEventListener('click', () => switchTab(tab.dataset.tab));
    });
  }

  // =====================================================================
  //  Баннер статуса и статистика
  // =====================================================================

  const ICONS = {
    success: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"></circle><path d="M8.5 12.5l2.5 2.5 4.5-5.5"></path></svg>',
    warning: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M10.3 3.9L2.5 17.4A2 2 0 0 0 4.2 20.4h15.6a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z"></path><path d="M12 9v4M12 16.5h.01"></path></svg>',
    error: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"></circle><path d="M9 9l6 6M15 9l-6 6"></path></svg>',
    info: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"></circle><path d="M12 11v5M12 7.5h.01"></path></svg>',
  };

  function renderBanner() {
    const { status, errors, schedule } = state.data;
    const c = state.counts;
    let cls = 'banner-info';
    let icon = ICONS.info;
    let text;

    if (status === 'SUCCESS') {
      cls = 'banner-success';
      icon = ICONS.success;
      text = c.total
        ? 'Расписание построено без ошибок. Есть информационные сообщения: ' + c.total + '.'
        : 'Расписание построено без ошибок и предупреждений.';
    } else if (status === 'PARTIAL') {
      cls = 'banner-partial';
      icon = ICONS.warning;
      text = 'Расписание построено, но есть ошибки (' + c.ERROR + '). Проверьте вкладку «Ошибки».';
    } else if (status === 'ERROR') {
      cls = 'banner-error';
      icon = ICONS.error;
      text = schedule.length
        ? 'При генерации возникли ошибки (' + c.ERROR + '). Расписание неполное — подробности во вкладке «Ошибки».'
        : 'Расписание не построено. Причин в errors[]: ' + errors.length + '. Подробности во вкладке «Ошибки».';
    } else {
      text = 'Ответ получен. Статус: ' + status + '.';
    }

    const banner = $('resultBanner');
    banner.className = 'banner ' + cls;
    banner.innerHTML =
      '<span class="banner-icon" aria-hidden="true">' + icon + '</span>' +
      '<div><span class="banner-title">' + esc(status) + '</span>' +
      '<span class="banner-text">' + esc(text) + '</span></div>';
  }

  function statCard(label, value, mods, isText) {
    const cls = 'stat' + (mods ? ' ' + mods : '');
    return '<div class="' + cls + '"><div class="stat-label">' + esc(label) + '</div>' +
      '<div class="stat-value' + (isText ? ' is-text' : '') + '">' + esc(value) + '</div></div>';
  }

  function renderStats() {
    const c = state.counts;
    $('stats').innerHTML = [
      statCard('Занятий', state.data.schedule.length),
      statCard('Недель', state.weeks.length),
      statCard('Групп', state.groups.length),
      statCard('Педагогов', state.teachers.length),
      statCard('Ошибки', c.ERROR, 'is-error'),
      statCard('Предупреждения', c.WARNING, 'is-warning'),
      statCard('Инфо', c.INFO, 'is-info'),
    ].join('');
  }

  // =====================================================================
  //  Фильтры и сетка расписания
  // =====================================================================

  function fillSelect(select, options) {
    select.innerHTML = options
      .map((o) => '<option value="' + esc(o.value) + '">' + esc(o.label) + '</option>')
      .join('');
    select.disabled = options.length === 0;
    if (options.length) select.value = String(options[0].value);
  }

  function setupSelects() {
    fillSelect($('groupSelect'), state.groups.map((g) => ({ value: g, label: g })));
    fillSelect($('weekSelect'), state.weeks.map((w) => ({ value: w, label: 'Неделя ' + w })));

    const teacherOptions = state.teachers.map((t) => ({ value: t, label: t }));
    if (state.hasUnassigned) teacherOptions.push({ value: UNASSIGNED, label: '— без преподавателя —' });
    fillSelect($('teacherSelect'), teacherOptions);
    fillSelect($('teacherWeekSelect'), state.weeks.map((w) => ({ value: w, label: 'Неделя ' + w })));
  }

  function lessonCard(lesson, kind, currentKey) {
    const badges = [];
    let teacherLine;

    if (kind === 'group') {
      if (lesson.subgroup) badges.push('<span class="badge badge-subgroup">подгр. ' + esc(lesson.subgroup) + '</span>');
      if (lesson.groups.length > 1) {
        const others = lesson.groups.filter((g) => g !== currentKey);
        if (others.length) badges.push('<span class="badge badge-merged">совместно: ' + esc(others.join(', ')) + '</span>');
      }
      teacherLine = lesson.teacher
        ? '<div class="lesson-meta">' + esc(lesson.teacher) + '</div>'
        : '<div class="lesson-meta is-missing">Преподаватель не назначен</div>';
    } else {
      if (lesson.groups.length) badges.push('<span class="badge badge-group">' + esc(lesson.groups.join(', ')) + '</span>');
      if (lesson.subgroup) badges.push('<span class="badge badge-subgroup">подгр. ' + esc(lesson.subgroup) + '</span>');
      teacherLine = lesson.teacher
        ? ''
        : '<div class="lesson-meta is-missing">Преподаватель не назначен</div>';
    }

    const metaParts = ['ауд. ' + (lesson.room || '—')];
    if (lesson.students != null) metaParts.push(lesson.students + ' чел.');

    return '<div class="lesson">' +
      '<div class="lesson-subject">' + esc(lesson.subject) + '</div>' +
      teacherLine +
      '<div class="lesson-meta">' + esc(metaParts.join(' · ')) + '</div>' +
      (badges.length ? '<div class="lesson-badges">' + badges.join('') + '</div>' : '') +
      '</div>';
  }

  function renderGrid(lessons, kind, currentKey) {
    if (!lessons.length) {
      return '<div class="empty-state"><strong>Занятий нет</strong>' +
        'На выбранной неделе для этого фильтра расписание пустое.</div>';
    }

    const slots = [...new Set(lessons.map((l) => l.slot))].sort((a, b) => a - b);
    const presentDays = new Set(lessons.map((l) => l.day).filter((d) => d != null));
    const days = [1, 2, 3, 4, 5];
    if (presentDays.has(6)) days.push(6);
    if (presentDays.has(7)) days.push(7);

    const cells = new Map();
    for (const lesson of lessons) {
      const key = lesson.day + '|' + lesson.slot;
      let list = cells.get(key);
      if (!list) { list = []; cells.set(key, list); }
      list.push(lesson);
    }

    let head = '<tr><th class="corner-head">День</th>';
    for (const slot of slots) {
      const times = state.slotTimes.get(slot);
      const timeText = times && times.start && times.end ? times.start + '–' + times.end : '';
      head += '<th scope="col"><span class="slot-head"><span class="slot-head-num">' + esc(slot) + ' пара</span>' +
        (timeText ? '<span class="slot-head-time">' + esc(timeText) + '</span>' : '') +
        '</span></th>';
    }
    head += '</tr>';

    let body = '';
    for (const day of days) {
      body += '<tr><th scope="row">' + esc(DAY_NAMES[day] || 'День ' + day) + '</th>';
      for (const slot of slots) {
        const list = cells.get(day + '|' + slot);
        body += '<td>' + (list
          ? list.map((lesson) => lessonCard(lesson, kind, currentKey)).join('')
          : '<span class="cell-empty">—</span>') + '</td>';
      }
      body += '</tr>';
    }

    return '<div class="schedule-wrap"><table class="schedule">' +
      '<thead>' + head + '</thead><tbody>' + body + '</tbody></table></div>';
  }

  function renderGroupSchedule() {
    const group = $('groupSelect').value;
    const week = Number($('weekSelect').value);
    const bucket = (state.index.group.get(group) && state.index.group.get(group).get(week)) || [];

    $('groupInfo').textContent = group
      ? (bucket.length ? 'Занятий за неделю: ' + bucket.length : 'На этой неделе занятий нет')
      : '';
    $('groupSchedule').innerHTML = state.weeks.length
      ? renderGrid(bucket, 'group', group)
      : '<div class="empty-state"><strong>Расписание пустое</strong>В ответе сервера нет ни одного занятия.</div>';
  }

  function renderTeacherSchedule() {
    const teacher = $('teacherSelect').value;
    const week = Number($('teacherWeekSelect').value);
    const byWeek = state.index.teacher.get(teacher);
    const bucket = (byWeek && byWeek.get(week)) || [];

    $('teacherInfo').textContent = teacher
      ? (bucket.length ? 'Занятий за неделю: ' + bucket.length : 'На этой неделе занятий нет')
      : '';
    $('teacherSchedule').innerHTML = state.weeks.length
      ? renderGrid(bucket, 'teacher', teacher)
      : '<div class="empty-state"><strong>Расписание пустое</strong>В ответе сервера нет ни одного занятия.</div>';
  }

  // =====================================================================
  //  Вкладка «Ошибки»
  // =====================================================================

  function updateErrorCounters() {
    const c = state.counts;
    $('countAll').textContent = c.total;
    $('countError').textContent = c.ERROR;
    $('countWarning').textContent = c.WARNING;
    $('countInfo').textContent = c.INFO;
    const badge = $('errorsCount');
    badge.textContent = c.total;
    badge.classList.toggle('has-errors', c.ERROR > 0);
  }

  function updateChipStates() {
    document.querySelectorAll('#severityChips .chip').forEach((chip) => {
      chip.classList.toggle('is-active', chip.dataset.sev === state.errorSeverity);
    });
  }

  function getFilteredErrors() {
    const query = state.errorQuery.trim().toLowerCase();
    return state.data.errors.filter((e) => {
      if (state.errorSeverity !== 'ALL' && e.severity !== state.errorSeverity) return false;
      if (!query) return true;
      return e.search.includes(query);
    });
  }

  function errorMetaHtml(e) {
    const parts = [];
    if (e.teacher) parts.push(['Педагог', e.teacher]);
    if (e.group) parts.push(['Группа', e.group]);
    if (e.subject) parts.push(['Предмет', e.subject]);
    if (e.room) parts.push(['Аудитория', e.room]);
    if (e.week != null) parts.push(['Неделя', e.week]);
    if (e.day != null) parts.push(['День', (DAY_NAMES[e.day] || '') + ' (' + e.day + ')']);
    if (e.slot != null) parts.push(['Пара', e.slot]);
    if (e.sheet) parts.push(['Лист', '«' + e.sheet + '»']);
    if (e.row != null) parts.push(['Строка', e.row]);

    return parts
      .map(([k, v]) => '<span class="kv"><b>' + esc(k) + ':</b> ' + esc(v) + '</span>')
      .join('');
  }

  function errorCardHtml(e) {
    const actions = [];
    if (e.group && state.index.group.has(e.group)) {
      actions.push('<button type="button" class="jump-btn" data-jump-group="' + esc(e.group) + '" data-jump-week="' + esc(e.week ?? '') + '">Открыть группу</button>');
    }
    if (e.teacher && state.index.teacher.has(e.teacher)) {
      actions.push('<button type="button" class="jump-btn" data-jump-teacher="' + esc(e.teacher) + '" data-jump-week="' + esc(e.week ?? '') + '">Открыть педагога</button>');
    }
    const meta = errorMetaHtml(e);
    return '<article class="error-card is-' + esc(e.severity.toLowerCase()) + '">' +
      '<div class="error-head">' +
        '<span class="sev-badge sev-' + esc(e.severity) + '">' + esc(e.severity) + '</span>' +
        (e.code ? '<span class="code-chip">' + esc(e.code) + '</span>' : '') +
      '</div>' +
      '<div class="error-message">' + esc(e.message) + '</div>' +
      (meta ? '<div class="error-meta">' + meta + '</div>' : '') +
      (actions.length ? '<div class="error-actions">' + actions.join('') + '</div>' : '') +
      '</article>';
  }

  function renderErrors() {
    const listEl = $('errorsList');
    const pager = $('errorsPager');
    const total = state.data.errors.length;

    if (!total) {
      listEl.innerHTML = '<div class="empty-state"><strong>Ошибок и предупреждений нет</strong>' +
        'Сервер не вернул ни одного сообщения в errors[].</div>';
      pager.hidden = true;
      pager.innerHTML = '';
      return;
    }

    const filtered = getFilteredErrors();
    if (!filtered.length) {
      listEl.innerHTML = '<div class="empty-state"><strong>Ничего не найдено</strong>' +
        'Сбросьте фильтр важности или измените поисковый запрос.</div>';
      pager.hidden = true;
      pager.innerHTML = '';
      return;
    }

    const pages = Math.max(1, Math.ceil(filtered.length / ERROR_PAGE_SIZE));
    state.errorPage = Math.min(Math.max(1, state.errorPage), pages);
    const from = (state.errorPage - 1) * ERROR_PAGE_SIZE;
    const slice = filtered.slice(from, from + ERROR_PAGE_SIZE);

    listEl.innerHTML = slice.map(errorCardHtml).join('');

    if (pages <= 1) {
      pager.hidden = true;
      pager.innerHTML = '';
      return;
    }

    pager.hidden = false;
    pager.innerHTML =
      '<button type="button" class="btn btn-ghost" data-page="prev"' + (state.errorPage <= 1 ? ' disabled' : '') + '>← Назад</button>' +
      '<span class="pager-info">Страница ' + state.errorPage + ' из ' + pages + ' · ' +
      'показано ' + (from + 1) + '–' + (from + slice.length) + ' из ' + filtered.length + '</span>' +
      '<button type="button" class="btn btn-ghost" data-page="next"' + (state.errorPage >= pages ? ' disabled' : '') + '>Вперёд →</button>';
  }

  function jumpToGroup(group, week) {
    if (!group || !state.index.group.has(group)) return;
    $('groupSelect').value = group;
    if (week != null && state.weeks.includes(week)) $('weekSelect').value = String(week);
    switchTab('groups');
    renderGroupSchedule();
    scrollResultsIntoView();
  }

  function jumpToTeacher(teacher, week) {
    if (!teacher || !state.index.teacher.has(teacher)) return;
    $('teacherSelect').value = teacher;
    if (week != null && state.weeks.includes(week)) $('teacherWeekSelect').value = String(week);
    switchTab('teachers');
    renderTeacherSchedule();
    scrollResultsIntoView();
  }

  function scrollResultsIntoView() {
    const results = $('results');
    if (!results.hidden && results.scrollIntoView) {
      results.scrollIntoView({ block: 'start' });
    }
  }

  function bindResultsEvents() {
    $('groupSelect').addEventListener('change', renderGroupSchedule);
    $('weekSelect').addEventListener('change', renderGroupSchedule);
    $('teacherSelect').addEventListener('change', renderTeacherSchedule);
    $('teacherWeekSelect').addEventListener('change', renderTeacherSchedule);

    $('severityChips').addEventListener('click', (ev) => {
      const chip = ev.target.closest('.chip');
      if (!chip) return;
      state.errorSeverity = chip.dataset.sev;
      state.errorPage = 1;
      updateChipStates();
      renderErrors();
    });

    $('errorSearch').addEventListener('input', () => {
      state.errorQuery = $('errorSearch').value;
      state.errorPage = 1;
      renderErrors();
    });

    $('errorsList').addEventListener('click', (ev) => {
      const btn = ev.target.closest('.jump-btn');
      if (!btn) return;
      const weekRaw = btn.dataset.jumpWeek;
      const week = weekRaw !== '' && weekRaw != null ? Number(weekRaw) : null;
      if (btn.dataset.jumpGroup) jumpToGroup(btn.dataset.jumpGroup, week);
      else if (btn.dataset.jumpTeacher) jumpToTeacher(btn.dataset.jumpTeacher, week);
    });

    $('errorsPager').addEventListener('click', (ev) => {
      const btn = ev.target.closest('button[data-page]');
      if (!btn || btn.disabled) return;
      state.errorPage += btn.dataset.page === 'next' ? 1 : -1;
      renderErrors();
      const panel = $('tab-errors');
      if (panel.scrollIntoView) panel.scrollIntoView({ block: 'start' });
    });
  }

  // =====================================================================
  //  Применение результата
  // =====================================================================

  function applyResult(normalized) {
    buildDataModel(normalized);

    state.errorSeverity = 'ALL';
    state.errorQuery = '';
    state.errorPage = 1;
    $('errorSearch').value = '';
    updateChipStates();

    renderBanner();
    renderStats();
    setupSelects();
    updateErrorCounters();
    renderErrors();
    renderGroupSchedule();
    renderTeacherSchedule();

    $('results').hidden = false;
    switchTab(state.data.schedule.length ? 'groups' : 'errors');
    scrollResultsIntoView();
  }

  // =====================================================================
  //  Кнопка «Сгенерировать»
  // =====================================================================

  async function onGenerate() {
    if (!state.selectedFile || state.processing) return;

    state.processing = true;
    $('generateBtn').disabled = true;

    const started = performance.now();
    setProcessingStatus(0);
    const timer = setInterval(() => {
      setProcessingStatus(Math.floor((performance.now() - started) / 1000));
    }, 250);

    try {
      const { data, httpStatus } = await requestSchedule(state.selectedFile);
      const normalized = normalizeResponse(data);
      if (!normalized) {
        throw new Error('Ответ сервера не соответствует контракту: ожидаются поля status, errors[], schedule[].');
      }
      applyResult(normalized);
      const secs = ((performance.now() - started) / 1000).toFixed(1).replace('.', ',');
      setStatus('Готово · HTTP ' + httpStatus + ' · ' + secs + ' с', 'ok');
    } catch (err) {
      console.error(err);
      setStatus(err && err.message ? err.message : 'Неизвестная ошибка', 'error');
    } finally {
      clearInterval(timer);
      state.processing = false;
      $('generateBtn').disabled = !state.selectedFile;
    }
  }

  // =====================================================================
  //  Инициализация
  // =====================================================================

  function init() {
    loadSettings();
    $('apiBase').value = state.apiBase;

    bindUploadEvents();
    bindTabs();
    bindResultsEvents();

    $('apiBase').addEventListener('change', () => {
      state.apiBase = normalizeApiBase($('apiBase').value);
      $('apiBase').value = state.apiBase;
      saveSettings();
    });

    $('generateBtn').addEventListener('click', onGenerate);
  }

  init();
})();
