// ShaGa IPTV Player for LG webOS — app.js
// App core: screens, playlists, PIN, remote keys / Ядро: экраны, плейлисты, PIN, пульт.
// LG remote key codes. Desktop test: Esc = Back, PageUp/PageDown = CH+/CH-,
// R = red (menu), Y = yellow, B = blue.
// Коды кнопок пульта LG. Для проверки на компьютере: Esc = Back, R = красная (меню), Y = жёлтая, B = синяя.
var K = {
  LEFT: 37, UP: 38, RIGHT: 39, DOWN: 40, OK: 13, BACK: 461,
  CHUP: 33, CHDN: 34,
  RED: 403, GREEN: 404, YELLOW: 405, BLUE: 406,
  PLAY: 415, PAUSE: 19, STOP: 413, REW: 412, FF: 417
};

function digitOf(code) {
  if (code >= 48 && code <= 57) return code - 48;
  if (code >= 96 && code <= 105) return code - 96;
  return -1;
}

function isInput(el) {
  return !!el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA');
}

var App = {
  version: '1.6.0',
  PRIVACY_URL: 'https://shamilganiev.github.io/shaga-iptv-player/privacy.html',
  SUPPORT_URL: 'https://github.com/shamilganiev/shaga-iptv-player/issues',
  MAX_FAV: 200,
  channels: [],
  groupOrder: [],    // группы в порядке появления в плейлисте
  groupMap: {},      // группа -> [каналы]
  byNum: {},         // номер -> канал
  meta: {},
  favSet: {},
  plId: null,        // плейлист, который сейчас показан
  plStale: false,    // показана сохранённая копия, обновить не удалось
  plFreshAt: 0,      // 1.5.0: когда свежий список пришёл из сети (0 — показана копия)
  loadErr: '',       // при запуске нет ни кэша, ни сети — текст ошибки в колонке каналов
  search: null,      // { q, list } — результаты поиска каналов
  find: null,        // { q, kind, total, chans[], progs[] } — результаты поиска передач (1.4.0)
  screens: {},
  screen: null,
  prev: null,
  // PIN flag: one group, for which the PIN was entered. The group mode itself never changes.
  // Флаг PIN: одна группа, для которой введён PIN. Сам режим группы не меняется.
  // Сбрасывается: старт канала из ДРУГОЙ группы; 10 мин ничего не играет; запуск/сворачивание.
  openLocked: null,
  lockTouch: {},     // группа -> с какого момента считать 10 минут (стоп или ввод PIN)
  LOCK_IDLE_MS: 10 * 60 * 1000,

  init: function () {
    Config.load();
    Lang.set(Lang.resolve(Config.d.lang));
    this.applyI18n();

    PinPad.init();
    Prompt.init();
    Player.init();
    Browser.init();
    Settings.init();
    Setup.init();
    this.screens = { setup: Setup, browser: Browser, player: Player, settings: Settings };
    this.rebuildFavSet();

    document.addEventListener('keydown', function (e) { App.onKey(e); }, true);
    document.addEventListener('visibilitychange', function () {
      var visible = !document.hidden;
      if (!visible && App.openLocked !== null) { Log.info('PIN: флаг группы сброшен (сворачивание)'); App.openLocked = null; }
      Player.onVisibility(visible);
      if (visible) App.refreshScreen();
    });
    setInterval(function () { App.checkLocks(); }, 30000);
    // Программа передач: перерисовка после загрузки и раз в минуту (сменилась передача, сдвинулся прогресс)
    EPG.onUpdate = function () { App.refreshFind(false); Browser.refreshEpg(); if (Settings.mode === 'main' && App.screen === Settings) Settings.draw(); };
    // 1.5.0: ход загрузки программы — в строке Настроек
    EPG.onProgress = function () { if (Settings.mode === 'main' && App.screen === Settings) Settings.draw(); };
    setInterval(function () {
      Browser.refreshEpg();
      if (App.screen === Player && $('banner').classList.contains('on')) Player.drawBanner();
    }, 60000);

    this.start();
  },

  start: function () {
    var self = this, d = Config.d;
    Log.info('===== ShaGa IPTV Player ' + this.version + ' =====');
    Log.info('Версия ' + this.version + ', язык ' + Lang.cur + (d.lang ? '' : ' (авто)') + ', движок ' + d.engine +
      ', hls.js ' + (window.Hls ? Hls.version + (Hls.isSupported() ? '' : ' (не поддерж.)') : 'нет') +
      ', плейлистов ' + d.playlists.length);
    var pl = Playlists.byId(d.lastOkId) || d.playlists[0];
    if (!pl) { this.show('setup'); return; }

    // Переход с 0.3.x: старый кэш из localStorage переносим в IndexedDB
    var old = d.migratedFrom03 ? Store.get('playlist', null) : null;
    var ready = old && old.url === pl.url ? Cache.set(pl.id, old) : Promise.resolve();
    if (d.migratedFrom03) { delete d.migratedFrom03; Store.del('playlist'); Config.save(); }
    ready.then(function () { self.openPlaylist(pl, { startup: true }); });
  },

  // ---------- Плейлисты ----------
  // Сначала кэш (сразу на экран), потом сеть. opts.startup — включить последний канал.
  openPlaylist: function (pl, opts) {
    var self = this;
    opts = opts || {};
    Log.info('Плейлист «' + pl.name + '» (id ' + pl.id + ')' + (opts.startup ? ' при запуске' : ''));
    Cache.get(pl.id).then(function (cache) {
      if (cache && cache.url === pl.url && cache.channels && cache.channels.length) {
        Log.info('Список из кэша: ' + cache.channels.length + ' каналов');
        self.applyPlaylist(pl, cache, false);
        if (opts.startup) self.autoplayLast();
        // Свежий плейлист — в фоне, когда канал уже пошёл (разбор на ТВ занимает около секунды)
        Player.onceStarted(function () { self.refreshPlaylist(pl, true).catch(function () {}); });
        return;
      }
      Busy.show(t('loading'));
      Source.load({ type: 'url', url: pl.url }).then(function (res) {
        Busy.hide();
        self.applyPlaylist(pl, res, true);
        if (opts.startup) self.autoplayLast();
      }).catch(function (err) {
        Busy.hide();
        Log.error('Плейлист «' + pl.name + '» не загрузился, кэша нет');
        // При запуске (как в Roku) — текст ошибки в колонке каналов, без окна
        if (opts.startup && self.plId === null) {
          self.loadErr = self.errText(err) + ' ' + t('errHint');
          self.show('browser');
          return;
        }
        if (self.plId === null) self.show('browser');
        self.showLoadError(err);
      });
    });
  },

  // Обновить текущий плейлист из сети. background — тихо, при ошибке пометить «копия».
  refreshPlaylist: function (pl, background) {
    var self = this;
    return Source.load({ type: 'url', url: pl.url }).then(function (res) {
      if (self.plId !== pl.id) return res;
      self.setChannels(res);
      self.saveCache(pl, res);
      self.plStale = false;
      self.plFreshAt = Date.now();
      Config.d.lastOkId = pl.id;
      Config.save();
      if (self.screen === Browser) Browser.enter({});
      return res;
    }).catch(function (err) {
      if (self.plId !== pl.id) throw err;
      if (background) {
        self.plStale = true;
        Toast.show(pl.name + ' — ' + t('staleNote'), 5000);
        if (self.screen === Browser) Browser.enter({});
      }
      throw err;
    });
  },

  applyPlaylist: function (pl, res, fresh) {
    if (this.plId !== pl.id && Player.ch) Player.stop();
    this.plId = pl.id;
    this.plStale = false;
    this.plFreshAt = fresh ? Date.now() : 0;
    this.loadErr = '';
    this.search = null;
    this.openLocked = null;
    this.hideAdultGroups(res.channels);
    this.setChannels(res);
    if (fresh) {
      this.saveCache(pl, res);
      Config.d.lastOkId = pl.id;
      Config.save();
    }
    this.show('browser');
  },

  saveCache: function (pl, res) {
    Cache.set(pl.id, { url: pl.url, at: Date.now(), meta: res.meta || {}, channels: res.channels });
  },

  showLoadError: function (err) {
    Confirm.open(t('errTitle'), [{ label: t('ok') }], null, this.errText(err) + ' ' + t('errHint'));
  },

  // Группы для взрослых, которые встретились впервые, скрываются (как в Roku)
  hideAdultGroups: function (channels) {
    var d = Config.d, seen = d.seenGroups || (d.seenGroups = {}), changed = false;
    channels.forEach(function (ch) {
      var g = ch.group;
      if (seen[g]) return;
      seen[g] = 1;
      changed = true;
      if (Text.isAdult(g) && d.hidden.indexOf(g) < 0 && d.locked.indexOf(g) < 0) {
        d.hidden.push(g);
        Log.info('Группа «' + g + '» скрыта: для взрослых');
      }
    });
    if (changed) Config.save();
  },

  // Окно «Плейлисты»: сохранённые (текущий «*»), «+ Добавить плейлист», «Закрыть»
  openPlaylists: function () {
    var self = this, items = [];
    Playlists.all().forEach(function (pl) {
      var cur = pl.id === self.plId;
      items.push({ label: pl.name + (cur && self.plStale ? ' — ' + t('staleNote') : ''), mark: cur,
                   action: function () { self.playlistActions(pl); } });
    });
    items.push({ label: t('addPlaylist'), action: function () { self.addPlaylist(); } });
    items.push({ label: t('close') });
    var focus = 0;
    Playlists.all().forEach(function (pl, i) { if (pl.id === self.plId) focus = i; });
    Menu.open(t('playlistsTitle'), t('playlistsMsg'), items, { focus: focus });
  },

  playlistActions: function (pl) {
    var self = this;
    Menu.open(pl.name, '', [
      { label: t('open'), action: function () { self.openPlaylist(pl); } },
      { label: t('editLink'), action: function () { self.editPlaylist(pl); } },
      { label: t('del'), action: function () { self.deletePlaylist(pl); } },
      { label: t('cancel'), action: function () { self.openPlaylists(); } }
    ], { onCancel: function () { self.openPlaylists(); } });
  },

  // Проверить ссылку из окна ввода. Возвращает нормализованную ссылку или null (ошибка показана).
  checkUrl: function (raw, prompt) {
    var url = Text.normalizeUrl(raw);
    if (url.length > Text.MAX_URL) { prompt.error(t('tooLong', { n: Text.MAX_URL })); return null; }
    if (!Text.isValidUrl(url)) { prompt.error(t('invalidUrl')); return null; }
    return url;
  },

  addPlaylist: function () {
    var self = this;
    if (Playlists.all().length >= Playlists.MAX) {
      Confirm.open(t('playlistsTitle'), [{ label: t('ok') }], null, t('limitReached', { n: Playlists.MAX }));
      return;
    }
    Prompt.open({
      title: t('urlTitle'), msg: t('urlMsg'), placeholder: t('urlPlaceholder'),
      onSubmit: function (raw, prompt) {
        var url = self.checkUrl(raw, prompt);
        if (!url) return;
        var dup = Playlists.byUrl(url);
        if (dup) { prompt.close(); Toast.show(t('dupOpened')); self.openPlaylist(dup); return; }
        // Сохраняем только после успешной загрузки
        Busy.show(t('loading'));
        Source.load({ type: 'url', url: url }).then(function (res) {
          Busy.hide();
          prompt.close();
          var pl = Playlists.add(url);
          Log.info('Добавлен плейлист «' + pl.name + '»');
          self.applyPlaylist(pl, res, true);
        }).catch(function (err) {
          Busy.hide();
          prompt.error(self.errText(err));
        });
      }
    });
  },

  editPlaylist: function (pl) {
    var self = this;
    Prompt.open({
      title: t('editTitle'), msg: t('urlMsg'), value: pl.url, placeholder: t('urlPlaceholder'),
      onCancel: function () { self.playlistActions(pl); },
      onSubmit: function (raw, prompt) {
        var url = self.checkUrl(raw, prompt);
        if (!url) return;
        var dup = Playlists.byUrl(url);
        if (dup && dup.id !== pl.id) { prompt.close(); Toast.show(t('dupOpened')); self.openPlaylist(dup); return; }
        Busy.show(t('loading'));
        Source.load({ type: 'url', url: url }).then(function (res) {
          Busy.hide();
          prompt.close();
          Playlists.setUrl(pl, url);
          Log.info('Ссылка плейлиста id ' + pl.id + ' изменена: ' + pl.name);
          self.plId = null;            // чтобы applyPlaylist пересобрал всё заново
          self.applyPlaylist(pl, res, true);
        }).catch(function (err) {
          Busy.hide();
          prompt.error(self.errText(err));
        });
      }
    });
  },

  deletePlaylist: function (pl) {
    var self = this;
    Confirm.open(t('deleteTitle'), [
      { label: t('del'), action: function () {
          Playlists.remove(pl.id);
          Cache.del(pl.id);
          Log.info('Удалён плейлист «' + pl.name + '»');
          if (self.plId !== pl.id) { self.openPlaylists(); return; }
          // Удалили текущий: открываем другой или возвращаемся к приветствию
          Player.stop();
          self.plId = null;
          self.setChannels({ channels: [], meta: {} });
          var next = Playlists.byId(Config.d.lastOkId) || Playlists.all()[0];
          if (next) self.openPlaylist(next); else self.show('setup');
        } },
      { label: t('cancel'), action: function () { self.playlistActions(pl); } }
    ], function () { self.playlistActions(pl); }, pl.name + '. ' + t('deleteMsg'));
  },

  // ---------- Поиск (как в Roku: латиница находит кириллицу, акценты не важны) ----------
  // kind: chan — каналы, title — передачи по названию, desc — по началу описания (1.4.0)
  openSearch: function (kind) {
    var self = this;
    kind = kind || 'chan';
    Prompt.open({
      title: t(kind === 'chan' ? 'findChan' : kind === 'title' ? 'findTitle' : 'findDesc'), msg: t('findMaskHint'),
      value: kind === 'chan' ? (this.search ? this.search.q : '') : (this.find ? this.find.q : ''),
      okLabel: kind === 'chan' ? '' : t('findNext'),
      onSubmit: function (q, prompt) {
        q = String(q).trim();
        if (!q) { prompt.close(); return; }
        prompt.close();
        if (kind === 'chan') self.runSearch(q); else self.openFindDepth(kind, q);
      }
    });
  },

  // 1.5.0: «1 день / 3 дня / Максимум»; курсор на «1 день» — второй OK сразу ищет
  openFindDepth: function (kind, q) {
    var self = this;
    if (!Text.findRegex(q)) return;
    var msg = (kind === 'desc' ? t('findScanWarn') + '\n\n' : '') + t('findDepthMsg');
    var go = function (days) { return function () { self.runFind(kind, q, days); }; };
    Menu.open(t(kind === 'desc' ? 'findDesc' : 'findTitle') + ': ' + q, msg, [
      { label: t('depth1'), action: go(1) },
      { label: t('depth3'), action: go(3) },
      { label: t('depthMax'), action: go(0) },
      { label: t('cancel') }
    ], { focus: 0 });
  },

  // Можно ли искать канал: группа показана и без отметки 18+ (строго — ни в одном поиске)
  searchable: function (ch) { return !this.isRestricted(ch.group) && !this.isAdultGroup(ch.group); },

  // 1.4.0: поиск передач. До 300 результатов: остаются ближайшие к «сейчас», порядок —
  // прошедшие (по времени), в эфире, будущие (по времени).
  // days: 1, 3 или 0 — глубина архива каждого канала (сутки у каналов без архива).
  // 1.5.0: описаний в памяти нет — поиск в описаниях читает весь файл через сеть (EPG.scanDesc).
  // silent (1.6.0) — пересчёт после обновления программы: без окон, курсор остаётся на месте
  runFind: function (kind, q, days, silent) {
    var self = this, rx = Text.findRegex(q);
    if (!rx) return;
    if (!silent) this.histAdd(kind, q, days || 0);
    if (EPG.state !== 'ready' && EPG.state !== 'loading') {
      Confirm.open(t('findTitle'), [{ label: t('ok') }], null,
        t(EPG.state === 'nourl' ? 'epgNoSource' : EPG.state === 'error' ? 'epgError' : 'epgLoading'));
      return;
    }
    var t0 = Date.now(), now = Date.now(), seen = {}, found = [], total = 0, lo = {}, chOf = {};
    var pl = Playlists.byId(App.plId), arch = pl && pl.arch;
    days = days || 0;
    this.channels.forEach(function (ch) {
      if (!self.searchable(ch)) return;
      var key = EPG.key(ch);
      if (seen[key]) return;
      seen[key] = 1;
      // Глубже суток — только с архивом / Deeper than a day only with an archive
      var info = Catchup.info(ch, arch), dep = info ? info.d : 0;
      var d = days === 1 ? 1 : days === 3 ? Math.min(3, dep) : dep;
      lo[key] = now - Math.max(1, Math.min(d, 14)) * EPG.DAY;
      chOf[key] = ch;
    });
    var add = function (ch, p) {
      total++;
      if (found.length >= 5000) return;
      var cat = p.e <= now ? 0 : p.s <= now ? 1 : 2;
      found.push({ ch: ch, p: p, cat: cat, dist: cat === 1 ? 0 : Math.abs(p.s - now) });
    };
    if (kind === 'desc') {
      if (EPG.loading && EPG.state !== 'ready') {
        Confirm.open(t('findDesc'), [{ label: t('ok') }], null, t('findErrBusy'));
        return;
      }
      var ctrl = {}, stop = function () { Log.info('Поиск в описаниях: остановлен'); ctrl.stop(); };
      Confirm.open(t('findDesc') + ': ' + q, [{ label: t('stopWord'), action: stop }], stop, t('findScanMsg', { a: 0, b: '…' }));
      Log.info('Поиск desc «' + Text.norm(q) + '», дней ' + days + ': чтение файла программы');
      EPG.scanDesc(rx, lo, function (a, b) {
        if (Confirm.isOpen && $('cfTitle').textContent === t('findDesc') + ': ' + q) $('cfMsg').textContent = t('findScanMsg', { a: a, b: b || '…' });
      }, ctrl).then(function (r) {
        if (Confirm.isOpen && $('cfTitle').textContent === t('findDesc') + ': ' + q) Confirm.close();
        Log.info('Поиск desc: найдено ' + r.total + ' за ' + (Date.now() - t0) + ' мс' + (r.err ? ', ошибка ' + r.err : '') + (r.stopped ? ', остановлен' : ''));
        if (r.err) { Confirm.open(t('findDesc'), [{ label: t('ok') }], null, t('findErrNet')); return; }
        // Передача из памяти (с местом в файле), если она там есть / the stored programme if it is there
        // 1.6.0: время в файле — без сдвига, у передачи в памяти — со сдвигом программы канала
        r.found.forEach(function (f) {
          var ch = chOf[f.key], mem = null;
          EPG.all(ch).forEach(function (p) { if ((p.raw || p).s === f.p.s) mem = p; });
          if (mem && !mem.d) mem.d = f.p.d;
          add(ch, mem || EPG.shifted(f.p, EPG.shiftMs(ch)));
        });
        total = r.total;
        if (r.stopped && !found.length) { Confirm.open(t('findDesc'), [{ label: t('ok') }], null, t('findStopped')); return; }
        self.showFound(kind, q, found, total, days);
      });
      return;
    }
    Object.keys(lo).forEach(function (key) {
      EPG.all(chOf[key]).forEach(function (p) {
        if (p.e > lo[key] && rx.test(p.t)) add(chOf[key], p);
      });
    });
    Log.info('Поиск ' + kind + ' «' + Text.norm(q) + '», дней ' + days + ': найдено ' + total + ' за ' + (Date.now() - t0) + ' мс' + (silent ? ' (пересчёт)' : ''));
    this.showFound(kind, q, found, total, days, silent);
  },

  showFound: function (kind, q, found, total, days, silent) {
    if (found.length > 300) { found.sort(function (a, b) { return a.dist - b.dist; }); found = found.slice(0, 300); }
    found.sort(function (a, b) { return a.cat - b.cat || a.p.s - b.p.s; });
    if (silent) {
      if (!found.length) { this.find.progs.forEach(function (p) { p.gone = true; }); this.find.src = EPG.byKey; return; }
      this.find = { q: q, kind: kind, total: total, days: days, src: EPG.byKey,
                    chans: found.map(function (f) { return f.ch; }), progs: found.map(function (f) { return f.p; }) };
      return;
    }
    if (!found.length) {
      Confirm.open(t('findTitle'), [{ label: t('ok') }], null,
        t('noResults', { q: q }) + (EPG.state === 'loading' ? ' ' + t('epgLoading') : ''));
      return;
    }
    this.find = { q: q, kind: kind, total: total, days: days || 0, src: EPG.byKey,
                  chans: found.map(function (f) { return f.ch; }), progs: found.map(function (f) { return f.p; }) };
    if (this.screen !== Browser) this.show('browser');
    Browser.showFind();
  },

  // 1.6.0: результаты поиска передач после обновления программы (или смены сдвига):
  // по названиям — молча ищем заново; в описаниях (файл через сеть заново не читаем) — передачи
  // связываются с новой программой, исчезнувшие помечаются, сверху — «Результаты от прежней программы»
  refreshFind: function (force) {
    var f = this.find;
    if (!f || EPG.state !== 'ready' || (!force && f.src === EPG.byKey)) return;
    var bi = Browser.gid === '__find' ? Browser.chans.index : -1;
    var keep = bi >= 0 && f.chans[bi] ? { n: f.chans[bi].name, s: (f.progs[bi].raw || f.progs[bi]).s } : null;
    if (f.kind === 'title') this.runFind('title', f.q, f.days, true);
    else {
      var changed = f.src !== EPG.byKey;
      f.progs = f.progs.map(function (p, i) {
        var ch = f.chans[i], raw = p.raw || p, hit = null;
        EPG.all(ch).forEach(function (q) { var r = q.raw || q; if (r.s === raw.s && r.t === raw.t) hit = q; });
        if (hit) { if (!hit.d && raw.d) hit.d = raw.d; return hit; }
        var g = EPG.shifted(p.raw ? p.raw : p, EPG.shiftMs(ch));
        if (changed) { g = Object.create(g); g.gone = true; }
        return g;
      });
      if (changed) f.old = true;
      f.src = EPG.byKey;
      Log.info('Поиск desc: результаты связаны с ' + (changed ? 'новой программой' : 'новым сдвигом'));
    }
    Browser.findChanged(keep);
  },

  // ---------- 1.6.0: история поиска (до 10 запросов каждого вида) ----------
  histAdd: function (kind, q, days) {
    var h = Config.d.findHist || (Config.d.findHist = {}), l = h[kind] || (h[kind] = []), n = Text.norm(q);
    l = l.filter(function (x) { return Text.norm(x.q) !== n; });
    l.unshift(kind === 'chan' ? { q: q } : { q: q, d: days || 0 });
    h[kind] = l.slice(0, 10);
    Config.save();
  },
  histDel: function (kind, q) {
    var h = Config.d.findHist || {};
    h[kind] = (h[kind] || []).filter(function (x) { return x.q !== q; });
    Config.save();
  },
  histClear: function () {
    Config.d.findHist = { chan: [], title: [], desc: [] };
    Config.save();
    Log.info('История поиска очищена');
  },

  runSearch: function (q) {
    // 1.4.0: маски * и ?, транслит; скрытые, закрытые и группы 18+ не ищутся
    var self = this, rx = Text.findRegex(q);
    if (!rx) return;
    this.histAdd('chan', q);
    var res = this.channels.filter(function (ch) { return self.searchable(ch) && rx.test(ch.name); });
    Log.info('Поиск каналов «' + Text.norm(q) + '» → ' + res.length);
    if (!res.length) {
      Confirm.open(t('searchTitle'), [{ label: t('ok') }], null, t('noResults', { q: q }));
      return;
    }
    this.search = { q: q, list: res };
    if (this.screen !== Browser) this.show('browser');
    Browser.showSearch();
  },

  // ---------- Язык ----------
  openLanguage: function () {
    var self = this, pref = Config.d.lang;
    var items = [{ code: null, label: t('langAuto') }].concat(Lang.list.map(function (c) {
      return { code: c, label: I18N[c]._name };
    }));
    var focus = 0;
    Menu.open(t('langTitle'), '', items.map(function (it, i) {
      if (it.code === pref) focus = i;
      return { label: it.label, mark: it.code === pref, action: function () {
        Config.d.lang = it.code;
        Config.save();
        Lang.set(Lang.resolve(it.code));
        Log.info('Язык: ' + (it.code || 'авто') + ' → ' + Lang.cur);
        self.applyI18n();
        self.refreshScreen();
      } };
    }), { focus: focus });
  },

  // ---------- Данные ----------
  setChannels: function (res) {
    this.channels = res.channels;
    this.meta = res.meta || {};
    var order = [], map = {}, byNum = {};
    this.channels.forEach(function (ch) {
      if (!map[ch.group]) { map[ch.group] = []; order.push(ch.group); }
      map[ch.group].push(ch);
      byNum[ch.n] = ch;
    });
    this.groupOrder = order;
    this.groupMap = map;
    this.byNum = byNum;
    this.find = null;          // результаты поиска передач привязаны к старому списку каналов
    if (this.search) {
      // результаты поиска пересчитываются на новом списке
      var q = this.search.q;
      this.search = null;
      if (this.channels.length) {
        var self = this, rx = Text.findRegex(q);
        var list = rx ? this.channels.filter(function (ch) { return self.searchable(ch) && rx.test(ch.name); }) : [];
        if (list.length) this.search = { q: q, list: list };
      }
    }
    if (this.channels.length) {
      // Сохранённая программа — сразу после старта картинки: чтение копии (4 с на ТВ)
      // в 1.3.1 шло одновременно с запуском канала и тормозило его (7 с вместо 3)
      // 1.5.1: setTimeout 0 — при запуске канал ещё не включён (onceStarted сработал бы сразу),
      // и копия (в 1.5.0 до 30 с) читалась одновременно со стартом канала
      var meta = this.meta;
      setTimeout(function () { Player.onceStarted(function () { EPG.loadCached(meta); }); }, 0);
      this.scheduleEpg();
    }
  },

  // EPG качается после старта видео (как и обновление плейлиста), чтобы не тормозить канал
  scheduleEpg: function (force) {
    var self = this;
    // setTimeout 0: при запуске сначала стартует последний канал, и только потом мы ждём его картинку
    setTimeout(function () {
      if (Player.ch && Player.state === 'loading') Log.info('EPG: загрузка начнётся после старта видео');
      Player.onceStarted(function () {
        setTimeout(function () { EPG.load(self.meta, self.channels, force); }, 1500);
      });
    }, 0);
  },

  isHidden: function (g) { return Config.d.hidden.indexOf(g) >= 0; },
  // 1.3.6: отметка «Группа 18+» от пользователя; по умолчанию — по названию группы
  isAdultGroup: function (g) {
    var a = Config.d.adult || {};
    return g in a ? !!a[g] : Text.isAdult(g);
  },
  setAdultGroup: function (g, on) {
    (Config.d.adult || (Config.d.adult = {}))[g] = on;
    Config.save();
    Log.info('Группа «' + g + '»: 18+ = ' + on);
  },
  // Без PIN-кода замок не действует
  isLocked: function (g) { return !!Config.d.pin && Config.d.locked.indexOf(g) >= 0; },
  // Канал недоступен без PIN: группа скрыта или закрыта
  isRestricted: function (g) { return this.isHidden(g) || this.isLocked(g); },
  isOpen: function (g) { return !this.isLocked(g) || this.openLocked === g; },

  listFor: function (gid) {
    var self = this;
    // 1.5.0: каналы групп 18+ — только в своей группе (не во «Все каналы» / «Избранное»)
    if (gid === '__fav') {
      return this.channels.filter(function (c) { return self.favSet[c.name] && !self.isRestricted(c.group) && !self.isAdultGroup(c.group); });
    }
    if (gid === '__find') return this.find ? this.find.chans : [];
    if (gid === '__search') {
      return this.search ? this.search.list.filter(function (c) { return !self.isRestricted(c.group); }) : [];
    }
    if (gid === '__all') {
      return this.channels.filter(function (c) { return !self.isRestricted(c.group) && !self.isAdultGroup(c.group); });
    }
    // Закрытая группа отдаёт каналы только после PIN-кода
    if (this.isHidden(gid) || !this.isOpen(gid) || !this.groupMap[gid]) return [];
    return this.groupMap[gid];
  },

  rebuildFavSet: function () {
    var s = {};
    Config.d.favorites.forEach(function (n) { s[n] = true; });
    this.favSet = s;
  },

  isFav: function (ch) { return !!this.favSet[ch.name]; },

  toggleFav: function (ch) {
    var f = Config.d.favorites, i = f.indexOf(ch.name);
    if (i < 0 && this.isAdultGroup(ch.group)) { Toast.show(t('favNoAdult'), 4000); return; }
    if (i >= 0) { f.splice(i, 1); Toast.show(t('favRemoved', { name: ch.name })); }
    else if (f.length >= this.MAX_FAV) { Toast.show(t('favLimit', { n: this.MAX_FAV }), 4000); return; }
    else { f.push(ch.name); Toast.show(t('favAdded', { name: ch.name })); }
    Config.save();
    this.rebuildFavSet();
  },

  // ---------- Воспроизведение ----------
  guardPlay: function (ch, cb) {
    var self = this, g = ch.group;
    if (this.isHidden(g)) return;
    if (this.isOpen(g)) { cb(); return; }
    this.askPin(function () { self.unlockGroup(g); cb(); });
  },

  playFrom: function (list, idx, gid) {
    var self = this;
    this.guardPlay(list[idx], function () {
      Browser.fullFrom = 'channels';
      Player.play(list, idx, gid);
      self.show('player');
    });
  },

  playNumber: function (n) {
    var ch = this.byNum[n];
    // 1.5.0: каналы групп 18+ по номеру не включаются — только из своей группы
    if (!ch || this.isRestricted(ch.group) || this.isAdultGroup(ch.group)) { Toast.show(t('noChannel', { n: n })); return; }
    var list = this.listFor('__all');
    this.playFrom(list, list.indexOf(ch), '__all');
  },

  autoplayLast: function () {
    var last = Config.d.last;
    if (!last) return;
    var gid = last.gid || '__all';
    var list = this.listFor(gid);
    var idx = -1;
    for (var i = 0; i < list.length; i++) if (list[i].name === last.name) { idx = i; break; }
    if (idx < 0) {
      gid = '__all';
      list = this.listFor(gid);
      for (var j = 0; j < list.length; j++) if (list[j].name === last.name) { idx = j; break; }
    }
    // Каналы под PIN-кодом автоматически не включаем
    if (idx < 0 || this.isRestricted(list[idx].group)) return;
    // 1.3.6: группа 18+ — не включаем и не выделяем; остаются «Все каналы», канал 1
    if (this.isAdultGroup(list[idx].group)) { Log.info('Последний канал из группы 18+ — без автозапуска'); return; }
    Player.play(list, idx, gid);
    this.show('player');
  },

  // ---------- PIN-код ----------
  // Спрашивает PIN каждый раз (запоминание — забота вызывающего). Без PIN — сразу cb.
  // Настоящий PIN важнее мастер-кода; мастер-код только предлагает сбросить PIN.
  askPin: function (cb) {
    var self = this;
    if (!Config.d.pin) { cb(); return; }
    PinPad.open({
      title: t('pinEnter'),
      hint: t('pinEnterHint'),
      onDone: function (p, pad) {
        if (hashPin(p) === Config.d.pin) {
          pad.close();
          cb();
        } else if (isMasterPin(p)) {
          pad.close();
          Log.info('PIN: введён мастер-код');
          self.confirmResetPin();
        } else {
          pad.reset(t('pinEnter'), t('pinWrong'));
        }
      }
    });
  },

  confirmResetPin: function () {
    var self = this;
    Confirm.open(t('pinResetTitle'), [
      { label: t('pinReset'), action: function () { self.removePin('сброс мастер-кодом'); } },
      { label: t('cancel') }
    ], null, t('pinResetMsg'));
  },

  // Удаление и сброс PIN: группы «По PIN» становятся скрытыми
  removePin: function (why) {
    this.hideAllLocked(why);
    Config.d.pin = null;
    Config.save();
    Log.info('PIN удалён: ' + why);
    Toast.show(t('pinRemoved'), 4000);
    this.refreshScreen();
  },

  // hint — пояснение в окне (например, «чтобы ослабить защиту, сначала придумайте PIN»)
  setNewPin: function (cb, hint) {
    var self = this, first = null;
    PinPad.open({
      title: t('pinNew'),
      hint: hint || '',
      onDone: function (p, pad) {
        if (first === null) { first = p; pad.reset(t('pinRepeat')); return; }
        if (p === first) {
          Config.d.pin = hashPin(p);
          Config.save();
          pad.close();
          Toast.show(t('pinSaved'));
          if (cb) cb();
        } else {
          first = null;
          pad.reset(t('pinNew'), t('pinMismatch'));
        }
      }
    });
  },

  // ---------- Замки групп ----------
  unlockGroup: function (g) {
    this.openLocked = g;
    this.lockTouch[g] = Date.now();
    Log.info('PIN: открыта группа «' + g + '»');
  },

  // Группу «смотрят»: её канал играет (пауза — тоже просмотр)
  isLockActive: function (g) {
    return this.openLocked === g && !!Player.ch && Player.ch.group === g && Player.state !== 'idle';
  },

  // Канал остановили — 10 минут считаются с этого момента
  touchLock: function () {
    if (this.openLocked !== null) this.lockTouch[this.openLocked] = Date.now();
  },

  hideGroup: function (g, why) {
    var d = Config.d;
    d.locked = d.locked.filter(function (x) { return x !== g; });
    if (d.hidden.indexOf(g) < 0) d.hidden.push(g);
    if (this.openLocked === g) this.openLocked = null;
    delete this.lockTouch[g];
    Config.save();
    Log.info('Группа «' + g + '» скрыта: ' + why);
  },

  hideAllLocked: function (why) {
    var self = this;
    Config.d.locked.slice().forEach(function (g) { self.hideGroup(g, why); });
  },

  // Раз в 30 с: если 10 минут ничего не играет — флаг PIN сбрасывается (режим «По PIN» остаётся)
  checkLocks: function () {
    var g = this.openLocked, now = Date.now();
    if (g === null) return;
    if (this.isLockActive(g)) { this.lockTouch[g] = now; return; }
    if (!this.lockTouch[g]) this.lockTouch[g] = now;
    if (now - this.lockTouch[g] < this.LOCK_IDLE_MS) return;
    this.openLocked = null;
    Log.info('PIN: флаг группы «' + g + '» сброшен (10 минут без просмотра)');
    this.refreshScreen();
  },

  // Перерисовать текущий экран после смены замков
  refreshScreen: function () {
    if (Player.ch && (this.isHidden(Player.ch.group) || !this.isOpen(Player.ch.group))) {
      Player.stop();
      if (this.screen === Player) this.show('browser');
    }
    if (this.screen === Browser) Browser.enter({});
    else if (this.screen === Settings) Settings.draw();
  },

  // ---------- Экраны ----------
  show: function (name, opts) {
    var s = this.screens[name];
    if (this.screen && this.screen !== s) {
      this.screen.el.classList.remove('active');
      if (this.screen.leave) this.screen.leave();
    }
    if (this.screen !== s) this.prev = this.screen;
    this.screen = s;
    s.el.classList.add('active');
    if (s.enter) s.enter(opts || {});
  },

  confirmExit: function () {
    Confirm.open(t('exitTitle'), [
      { label: t('exit'), action: function () { window.close(); } },
      { label: t('cancel') }
    ]);
  },

  errText: function (err) {
    err = err || {};
    if (err.code === 'http') return t('errHttp', { code: err.status });
    if (err.code === 'timeout') return t('errTimeout');
    if (err.code === 'empty') return t('errEmpty');
    return t('errNetwork');
  },

  applyI18n: function () {
    var els = document.querySelectorAll('[data-i18n]');
    for (var i = 0; i < els.length; i++) els[i].textContent = t(els[i].getAttribute('data-i18n'));
    document.title = t('appName');
  },

  // ---------- Пульт ----------
  // Журнал нажатий, как в Roku: «KEY right browser/channels». Цифры не пишем (PIN-код).
  KEY_NAMES: { 37: 'left', 38: 'up', 39: 'right', 40: 'down', 13: 'OK', 461: 'back', 33: 'chup', 34: 'chdn',
               403: 'red', 404: 'green', 405: 'yellow', 406: 'blue', 415: 'play', 19: 'pause', 413: 'stop',
               412: 'rew', 417: 'ff' },
  logKey: function (code, inInput) {
    var name = this.KEY_NAMES[code];
    if (!name || inInput) return;
    var where = PinPad.isOpen ? 'pin' : Confirm.isOpen ? 'confirm' : Menu.isOpen ? 'menu' : Prompt.isOpen ? 'prompt'
      : this.screen === Browser ? 'browser/' + Browser.panel
      : this.screen === Settings ? 'settings/' + Settings.mode
      : this.screen === Player ? 'player' + (Player.arch ? '/archive' : '') : 'setup';
    Log.info('KEY ' + name + ' ' + where);
  },

  onKey: function (e) {
    var code = e.keyCode;
    var inInput = isInput(e.target);
    if (code === 27 || (code === 8 && !inInput)) code = K.BACK;
    if (!inInput) {
      if (code === 82) code = K.RED;
      else if (code === 89) code = K.YELLOW;
      else if (code === 66) code = K.BLUE;
    }

    this.logKey(code, inInput);
    if (PinPad.isOpen) { if (PinPad.onKey(code)) e.preventDefault(); return; }
    if (Confirm.isOpen) { if (Confirm.onKey(code)) e.preventDefault(); return; }
    if (Menu.isOpen) { if (Menu.onKey(code)) e.preventDefault(); return; }
    if (Prompt.isOpen) { if (Prompt.onKey(code)) e.preventDefault(); return; }

    if (!inInput && this.screen && this.screen.acceptsDigits) {
      var d = digitOf(code);
      if (d >= 0) { Num.press(d); e.preventDefault(); return; }
      if (Num.buf && code === K.OK) { Num.commit(); e.preventDefault(); return; }
    }

    if (this.screen && this.screen.onKey(code, e)) e.preventDefault();
  }
};

window.addEventListener('load', function () { App.init(); });

// Мастер-код только для сброса PIN: текущее местное время ЧЧММ (24 ч) задом наперёд.
// 13:45 → «1345» → «5431». Подходит и предыдущая минута. Как в Roku-версии.
function isMasterPin(pin) {
  var now = Date.now();
  for (var off = 0; off <= 60000; off += 60000) {
    var d = new Date(now - off);
    var hhmm = (d.getHours() < 10 ? '0' : '') + d.getHours() + (d.getMinutes() < 10 ? '0' : '') + d.getMinutes();
    if (pin === hhmm.split('').reverse().join('')) return true;
  }
  return false;
}
