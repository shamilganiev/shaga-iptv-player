// ShaGa IPTV Player for LG webOS — browser.js
// Main screen: groups, channels, info column with the programme list.
// Главный экран: группы, каналы, третья колонка с программой канала.
var Browser = {
  el: null,
  groups: null,      // VList групп
  chans: null,       // VList каналов
  progs: null,       // VList программы канала (третья колонка)
  panel: 'groups',   // groups | channels | prog
  groupItems: [],
  gid: '__all',
  memory: {},        // gid -> на каком канале стояли в этой группе
  progCh: null,      // канал, чья программа открыта в третьей колонке
  progFrom: 0,       // 1.5.0: начало списка передач (мс) / start of the programme list
  descTimer: null,
  acceptsDigits: true,

  init: function () {
    var self = this;
    this.el = $('browser');

    this.groups = new VList($('groupList'), {
      rowH: 70,
      render: this.renderGroup,
      onMove: function (i) { self.openGroup(i); },
      onActivate: function (i) { self.openGroup(i); self.enterGroup(); },
      onPointer: function () { self.focusPanel('groups'); }
    });

    this.chans = new VList($('chanList'), {
      rowH: 98,
      render: this.renderChannel,
      onMove: function (i) {
        self.memory[self.gid] = i;
        if (self.gid === '__find') self.peekGuide(i); else self.scheduleInfo();
      },
      onActivate: function (i) {
        if (self.gid === '__find') self.actOnFound(i); else App.playFrom(self.chans.items, i, self.gid);
      },
      onPointer: function () { if (self.panel === 'prog') self.closeGuide(); self.focusPanel('channels'); }
    });

    this.progs = new VList($('progList'), {
      rowH: 62,
      render: this.renderProg,
      onMove: function () { self.drawProgDesc(); },
      onActivate: function (i) { self.actOnProgramme(self.progs.items[i]); },
      onPointer: function () { self.focusPanel('prog'); }
    });
  },

  // ---------- Отрисовка строк ----------
  renderGroup: function (row, g) {
    if (!row._g) {
      row.classList.add('g-row');
      row.innerHTML = '<span class="g-name"></span><span class="ico lock">' + ICON_LOCK +
        '</span><span class="g-count"></span>';
      row._g = { name: row.children[0], lock: row.children[1], count: row.children[2] };
    }
    row._g.name.textContent = g.name;
    row._g.lock.style.display = g.locked ? '' : 'none';
    // Группа «По PIN»: без счётчика (как в Roku — «[PIN]» вместо числа)
    row._g.count.textContent = g.svc ? '' : g.locked ? '[PIN]' : g.count;
    row.classList.toggle('svc', !!g.svc);
    // 1.4.1: группа, из которой запущено то, что играет
    row.classList.toggle('playing', g.id !== undefined && !g.svc && Browser.isPlaying() && g.id === Player.gid);
  },

  // index — позиция в списке: в результатах поиска передач (gid «__find») по ней берётся передача
  renderChannel: function (row, ch, index) {
    if (!row._c) {
      row.classList.add('c-row');
      row.innerHTML = '<span class="c-num"></span><span class="c-logo"><img alt=""></span>' +
        '<span class="c-text"><span class="c-name"></span><span class="c-prog"></span>' +
        '<span class="c-bar"><i></i></span><span class="c-find"></span></span>' +
        '<span class="ico lock">' + ICON_LOCK + '</span>' +
        '<span class="ico star">' + ICON_STAR + '</span>';
      var logo = row.children[1], img = logo.firstChild;
      img.onerror = function () { logo.classList.add('noimg'); };
      var text = row.children[2];
      row._c = { num: row.children[0], logo: logo, img: img, name: text.children[0], prog: text.children[1],
                 bar: text.children[2], fill: text.children[2].firstChild, find: text.children[3],
                 lock: row.children[3], star: row.children[4], src: null };
    }
    var c = row._c;
    c.num.textContent = ch.n;
    c.name.textContent = ch.name;
    // 1.4.0: результат поиска передач — канал, найденная передача, «Вчера: 11/14/2026 в 13:45»
    // цветом по времени (прошла / в эфире / будет); без полоски прогресса
    var fp = Browser.gid === '__find' && App.find ? App.find.progs[index] : null;
    row.classList.toggle('find', !!fp);
    var p = fp || EPG.now(ch);
    // Выделенная строка — длинное название передачи бежит (1.3.6)
    marquee(c.prog, p ? p.t : '', row.classList.contains('focus'));
    c.bar.classList.toggle('off', !p || !!fp);
    if (p && !fp) c.fill.style.width = Math.round(EPG.progress(p) * 100) + '%';
    if (fp) {
      var now = Date.now();
      c.find.textContent = Browser.findDateLine(fp.s);
      c.find.className = 'c-find ' + (fp.e <= now ? 'past' : fp.s <= now ? 'now' : 'future');
    }
    c.logo.setAttribute('data-l', (ch.name.charAt(0) || '?').toUpperCase());   // буква вместо логотипа — всегда по каналу строки
    if (c.src !== ch.logo) {
      c.src = ch.logo;
      if (ch.logo) { c.logo.classList.remove('noimg'); c.img.src = ch.logo; }
      else { c.logo.classList.add('noimg'); c.img.removeAttribute('src'); }
    }
    c.lock.style.display = App.isLocked(ch.group) ? '' : 'none';
    c.star.style.display = App.isFav(ch) ? '' : 'none';
    // 1.4.1: в результатах поиска отмечается именно играющая передача, а не все строки канала
    row.classList.toggle('playing', Browser.isPlaying() && Player.isCurrent(ch) && (!fp || Browser.isPlayingProg(fp)));
  },

  // ---------- 1.4.1: «где играет» ----------
  fullFrom: 'channels',   // из какой колонки открыли полный экран: channels | prog

  isPlaying: function () { return !!Player.ch && Player.state !== 'idle'; },

  // Эта передача сейчас играет (архив — то же начало; эфир — идёт сейчас)
  isPlayingProg: function (p) {
    if (!p) return false;
    if (Player.arch) return Player.arch.s === Math.floor(p.s / 1000);
    var now = Date.now();
    return p.s <= now && now < p.e;
  },

  // Играющая строка колонки каналов; -1 — её нет в списке
  playingRow: function () {
    if (!this.isPlaying()) return -1;
    var items = this.chans.items;
    for (var i = 0; i < items.length; i++) {
      if (!Player.isCurrent(items[i])) continue;
      if (this.gid !== '__find') return i;
      if (this.isPlayingProg(App.find && App.find.progs[i])) return i;
    }
    return -1;
  },

  // Уходим из колонки каналов влево: курсор возвращается на играющую строку
  returnToPlaying: function () {
    var i = this.playingRow();
    if (i < 0 || i === this.chans.index) return;
    this.chans.setIndex(i);
    this.memory[this.gid] = i;
    if (this.gid === '__find') this.peekGuide(i); else this.scheduleInfo();
    Log.info('UI список каналов вернулся к играющей строке');
  },

  // Строка программы: «> » у текущей, «вчера »/«завтра » у другого дня
  renderProg: function (row, p) {
    if (!row._p) {
      row.classList.add('p-row');
      row.innerHTML = '<span class="p-time"></span><span class="p-title"></span>';
      row._p = { time: row.children[0], title: row.children[1] };
    }
    // 1.5.0: строка «Загрузить ещё сутки» / the "Load one more day" row
    row.classList.toggle('more', !!p.more);
    row.classList.toggle('head', !!p.head);
    if (p.more || p.head) {
      row._p.time.textContent = '';
      marquee(row._p.title, p.t, row.classList.contains('focus'));
      row.classList.remove('past', 'cur', 'playing');
      return;
    }
    var now = Date.now(), cur = p.s <= now && now < p.e;
    row._p.time.textContent = (cur ? '> ' : '') + Browser.dayPrefix(p.s) + EPG.hm(p.s);
    marquee(row._p.title, p.t, row.classList.contains('focus'));
    row.classList.toggle('past', p.e <= now);
    row.classList.toggle('cur', cur);
    row.classList.toggle('playing', Browser.isPlaying() && Player.isCurrent(Browser.progCh) && Browser.isPlayingProg(p));
  },

  // «вчера » / «завтра » / ''; 1.5.0: более старые дни — «пт 11/13 »
  dayPrefix: function (ms) {
    var a = new Date(ms), b = new Date(), y = new Date(Date.now() - 86400000);
    var dn = function (d) { return d.getFullYear() * 400 + d.getMonth() * 32 + d.getDate(); };
    var da = dn(a), db = dn(b), p2 = function (n) { return (n < 10 ? '0' : '') + n; };
    if (da === db) return '';
    if (da > db) return t('tomorrow') + ' ';
    if (da === dn(y)) return t('yesterday') + ' ';
    return (t('wdays').split(',')[a.getDay()] || '') + ' ' + p2(a.getMonth() + 1) + '/' + p2(a.getDate()) + ' ';
  },

  // ---------- Заголовки ----------
  // Верхняя строка — «Вы смотрите: канал» (эфир или архив).
  // Над каналами — канал под курсором. Над третьей колонкой — передача играющего канала
  // («Архив: …» для архива), иначе — канала под курсором.
  drawHeads: function () {
    var g = this.groupItems[this.groups.index];
    $('gHead').textContent = this.subMenu ? t('svcSearch') : g ? g.name : '';

    var cur = this.chans.items.length ? this.chans.current() : null;
    var playing = Player.ch && Player.state !== 'idle' ? Player.ch : null;
    var top = $('topNow');
    top.innerHTML = '';
    if (playing) {
      var pre = document.createElement('span');
      pre.className = 'h-pre';
      pre.textContent = t('watching');
      top.appendChild(pre);
      top.appendChild(document.createTextNode(playing.name));
    }
    $('cHead').textContent = cur ? cur.name : '';

    if ((this.panel === 'prog' || this.peek) && this.progCh) { marquee($('iHead'), this.progCh.name, true); return; }
    if (playing && Player.arch) { marquee($('iHead'), t('archLabel') + ': ' + Player.arch.t, true); return; }
    var src = playing || cur, p = src ? EPG.now(src) : null;
    marquee($('iHead'), p ? p.t : (src ? src.name : ''), true);
  },

  // ---------- Третья колонка: программа канала под курсором ----------
  infoTimer: null,

  // При быстром листании не перерисовываем на каждом шаге
  scheduleInfo: function () {
    var self = this;
    clearTimeout(this.infoTimer);
    this.infoTimer = setTimeout(function () { self.drawInfo(); }, 120);
  },

  drawInfo: function () {
    if (this.panel === 'prog' || this.peek) { this.drawHeads(); return; }   // открыт список передач
    var ch = this.chans.items.length ? this.chans.current() : null;
    var panel = $('infoPanel');
    panel.style.visibility = ch ? '' : 'hidden';
    if (!ch) { this.drawHeads(); return; }
    $('iCh').textContent = ch.n + '  ' + ch.name;
    this.drawHeads();

    var p = EPG.now(ch), msg = '';
    if (!p) {
      EPG.diagnose(ch);
      msg = EPG.state === 'nourl' ? t('epgNoSource')
        : EPG.state === 'error' ? t('epgError')
        : EPG.state === 'ready' ? t('epgNone')
        : t('epgLoading');
    }
    $('iMsg').textContent = msg;
    $('iMsg').style.display = msg ? '' : 'none';
    $('iNowBox').style.display = p ? '' : 'none';
    if (!p) return;

    $('iTitle').textContent = p.t;
    $('iTime').textContent = EPG.hm(p.s) + ' – ' + EPG.hm(p.e);
    $('iLeft').textContent = t('epgLeft', { m: Math.max(1, Math.round((p.e - Date.now()) / 60000)) });
    $('iBar').style.width = Math.round(EPG.progress(p) * 100) + '%';
    $('iDesc').textContent = p.d || '';
    $('iDesc').style.display = p.d ? '' : 'none';
    // 1.5.0: описания в памяти нет — скачиваем из файла, когда курсор остановился
    var self = this;
    clearTimeout(this.descTimer);
    if (!p.d && !p.dTried && p.o != null && EPG.ranges) {
      this.descTimer = setTimeout(function () {
        p.dTried = true;
        EPG.fullDesc(p).then(function () {
          var c = self.chans.items.length ? self.chans.current() : null;
          if (p.d && c === ch && self.panel !== 'prog' && !self.peek) self.drawInfo();
        });
      }, 700);
    }

    var next = EPG.next(ch, p.d ? 4 : 8), box = $('iNext');
    box.innerHTML = '';
    next.forEach(function (n) {
      var row = document.createElement('div');
      row.className = 'i-next-row';
      var b = document.createElement('b'); b.textContent = EPG.hm(n.s);
      var s = document.createElement('span'); s.textContent = n.t;
      row.appendChild(b); row.appendChild(s);
      box.appendChild(row);
    });
    $('iNextLabel').style.display = next.length ? '' : 'none';
  },

  // Программа загрузилась или прошла минута — обновить строки и колонку
  refreshEpg: function () {
    if (App.screen !== this) return;
    this.chans.render();
    if (this.progCh) this.progs.render();
    this.drawInfo();
  },

  // ---------- Программа канала (вправо из списка каналов) ----------
  // want — передача, на которую поставить курсор (иначе — та, что в эфире).
  // 1.5.0: from — начало списка (0 — последние сутки); keepS — «Загрузить ещё»: курсор над этой передачей
  openGuide: function (ch, want, from, keepS) {
    if (!EPG.all(ch).length) {
      Log.info('Программа канала пуста: EPG ' + EPG.state);
      var why = EPG.state === 'ready' ? t('epgNone') : EPG.state === 'nourl' ? t('epgNoSource')
        : EPG.state === 'error' ? t('epgError') : t('epgLoading');
      Confirm.open(ch.name, [{ label: t('ok') }], null, why);
      return;
    }
    this.progCh = ch;
    var list = this.guideList(ch, from), now = Date.now(), at = (list[0].more || list[0].head) ? 1 : 0;
    for (var i = at; i < list.length; i++) { if (list[i].s <= now) at = i; else break; }
    if (want) for (var k = 0; k < list.length; k++) if (!list[k].more && !list[k].head && want(list[k])) { at = k; break; }
    if (keepS) {
      for (var j = 0; j < list.length; j++) if (list[j].s === keepS) { at = j - 1; break; }
      if (at < 0 || list[at].more || list[at].head) at = Math.min(list.length - 1, at + 1);
    }
    this.peek = false;
    this.showGuideNodes(true);
    this.progs.setItems(list, at);
    this.focusPanel('prog');
    this.drawProgDesc();
    this.drawHeads();
  },

  // 1.5.0: список передач с from; если есть более старые — первая строка «Загрузить ещё сутки»
  guideList: function (ch, from) {
    var r = EPG.range(ch, from);
    this.progFrom = r.from;
    var list = r.list;
    if (r.more) list = [{ more: true, t: t('loadMore') }].concat(list);
    else if (list.length) {
      // 1.5.1: старых дней нет — первая строка говорит, где начинается архив канала
      var pl = Playlists.byId(App.plId), info = Catchup.info(ch, pl && pl.arch);
      // 1.5.2: программа кончается раньше глубины архива (провайдер не прислал) — так и пишем
      if (info) {
        var gap = list[0].s > Date.now() - info.d * EPG.DAY + 12 * 3600000;
        list = [{ head: true, gap: gap, t: t(gap ? 'archGap' : 'archStart', { n: info.d }) }].concat(list);
      }
    }
    if (!list.length) list = EPG.all(ch);
    return list;
  },

  // 1.5.0: ещё сутки назад; курсор встаёт над прежней первой передачей
  loadMore: function () {
    var first = this.progs.items[1];
    if (!this.progCh || !first) return;
    Log.info('UI программа: ещё сутки назад');
    this.openGuide(this.progCh, null, this.progFrom - EPG.DAY, first.s);
  },

  closeGuide: function () {
    if (this.panel !== 'prog' && !this.progCh) return;
    // В результатах поиска программа канала остаётся под рукой, фокус возвращается к результатам
    if (this.gid === '__find') { this.focusPanel('channels'); this.peekGuide(this.chans.index); return; }
    this.progCh = null;
    this.showGuideNodes(false);
    this.focusPanel('channels');
    this.drawInfo();
  },

  showGuideNodes: function (on) {
    $('progBox').style.display = on ? '' : 'none';
    $('iCh').style.display = on ? 'none' : '';
    $('iNowBox').style.display = on ? 'none' : '';
    $('iMsg').style.display = on ? 'none' : $('iMsg').style.display;
    $('infoPanel').style.visibility = '';
  },

  drawProgDesc: function () {
    var p = this.progs.current();
    if (p && (p.more || p.head)) { $('progDesc').textContent = t(p.more ? 'loadMoreHint' : p.gap ? 'archGapHint' : 'archStartHint'); return; }
    $('progDesc').textContent = p ? (EPG.hm(p.s) + ' – ' + EPG.hm(p.e) + (p.d ? '   ' + p.d : '')) : '';
  },

  // OK на передаче: идёт сейчас — эфир; прошла — архив (если есть); будущая — описание.
  // Из списка передач видео включается позади списка; повторный OK на том, что уже
  // играет, — полный экран (как в Roku, 1.3.2).
  actOnProgramme: function (p) {
    var ch = this.progCh;
    if (!p || !ch) return;
    if (p.more) { this.loadMore(); return; }
    if (p.head) return;     // строка «начало архива» ничего не делает
    var now = Date.now(), cur = p.s <= now && now < p.e;
    if (Player.isCurrent(ch) && Player.state !== 'error' && Player.state !== 'idle') {
      var same = Player.arch ? Player.arch.s === Math.floor(p.s / 1000) : cur;
      if (same) {
        Log.info('Передача уже играет — полный экран');
        this.fullFrom = this.panel === 'prog' ? 'prog' : 'channels';
        App.show('player');
        return;
      }
    }
    if (cur) { this.playLive(ch); return; }
    if (p.e <= now) { this.playFromArchive(ch, p); return; }
    this.showDescription(p);
  },

  // Канал в текущем списке (для CH+/CH−); если его там нет — во «Всех каналах»
  listWith: function (ch) {
    var items = this.chans.items, i = items.indexOf(ch);
    if (i >= 0) return { list: items, idx: i, gid: this.gid };
    var all = App.listFor('__all');
    return { list: all, idx: all.indexOf(ch), gid: '__all' };
  },

  // Эфир из списка передач: видео позади списка, список остаётся
  playLive: function (ch) {
    var self = this, w = this.listWith(ch);
    if (w.idx < 0) return;
    // 1.5.0: первый OK сразу открывает полный экран; OK там сворачивает на эту же строку
    var from = this.panel === 'prog' ? 'prog' : 'channels';
    App.guardPlay(ch, function () { Player.play(w.list, w.idx, w.gid); self.afterPlay(); self.fullFrom = from; App.show('player'); });
  },

  afterPlay: function () {
    this.groups.render();
    this.chans.render();
    this.progs.render();
    this.drawHeads();
  },

  playFromArchive: function (ch, p) {
    var self = this, pl = Playlists.byId(App.plId), info = Catchup.info(ch, pl && pl.arch);
    var now = Math.floor(Date.now() / 1000);
    if (!info) {
      // В плейлисте нет атрибутов архива, а в настройке «Из плейлиста»
      Log.info('Архив: для плейлиста не настроен');
      Confirm.open(p.t, [{ label: t('ok') }], null, t('archNotSet'));
      return;
    }
    if (!Catchup.covers(info, Math.floor(p.s / 1000), now)) {
      Log.info('Архив: передача старше глубины ' + info.d + ' дн.');
      Confirm.open(p.t, [{ label: t('ok') }], null, t('archUnavailable'));
      return;
    }
    var w = this.listWith(ch);
    if (w.idx < 0) return;
    var from = this.panel === 'prog' ? 'prog' : 'channels';
    App.guardPlay(ch, function () {
      if (Player.playArchive(w.list, w.idx, w.gid, p, 0)) { self.afterPlay(); self.fullFrom = from; App.show('player'); }
    });
  },

  // 1.3.4: широкое окно; сразу — короткий текст, полный приходит из файла и заменяет его
  showDescription: function (p) {
    var time = this.dayPrefix(p.s) + EPG.hm(p.s) + ' – ' + EPG.hm(p.e);
    Confirm.open(p.t, [{ label: t('ok') }], null, time + '\n\n' + (p.d ? p.d + '\n\n' : '') + t('descLoading'));
    this.descFit();
    var self = this;
    EPG.fullDesc(p).then(function (r) {
      var d = r.d || '';
      Log.info('UI описание «' + p.t + '» ' + EPG.hm(p.s) + ': ' + (r.src === 'network' ? 'из файла' : 'из памяти') + ', ' +
        d.length + ' симв.' + (r.why ? ' (' + r.why + ')' : '') + ': ' + (d ? d.slice(0, 60) : '(нет описания)'));
      if (!Confirm.isOpen || $('cfTitle').textContent !== p.t) return;
      $('cfMsg').textContent = time + '\n\n' + (d || t('noDesc'));
      self.descFit();
    });
  },

  // Окно описания пошире, шрифт меньше для длинного текста
  descFit: function () {
    var box = $('confirm').querySelector('.box'), n = $('cfMsg').textContent.length;
    box.classList.add('desc-box');
    $('cfMsg').style.fontSize = n > 1400 ? '20px' : n > 1000 ? '22px' : n > 700 ? '24px' : '26px';
  },

  // ---------- Контекстное меню (красная кнопка; на Roku — «*») ----------
  openContextMenu: function () {
    var self = this, items = [], now = Date.now();
    if (this.panel === 'prog') {
      var p = this.progs.current();
      if (!p || p.more || p.head) return;
      items.push({ label: t('ctxDesc'), action: function () { self.showDescription(p); } });
      if (p.s <= now) items.push({ label: t('ctxWatch'), action: function () { self.actOnProgramme(p); } });
      items.push({ label: t('cancel') });
      Menu.open(p.t, '', items);
      return;
    }
    if (this.panel === 'channels') {
      if (!this.chans.items.length) return;
      var ch = this.chans.current(), cur = EPG.now(ch);
      // 1.4.1: результат поиска — меню относится к НАЙДЕННОЙ передаче, а не к той, что в эфире
      var fi = this.chans.index, fp = this.gid === '__find' && App.find ? App.find.progs[fi] : null;
      if (fp) {
        items.push({ label: t('ctxDesc'), action: function () { self.showDescription(fp); } });
        if (fp.s <= now) items.push({ label: t('ctxWatch'), action: function () { self.actOnFound(fi); } });
        if (!App.isAdultGroup(ch.group)) items.push({ label: t(App.isFav(ch) ? 'ctxFavRemove' : 'ctxFavAdd'),
                     action: function () { App.toggleFav(ch); self.refreshCounts(); } });
        items.push({ label: t('ctxGoGroup'), action: function () { self.goToChannelGroup(ch); } });
        items.push({ label: t('cancel') });
        Menu.open(fp.t, '', items);
        return;
      }
      // 1.6.0: «Описание» — первым, «В избранное» — вторым
      items.push({ label: t('ctxDesc'), action: function () {
        if (cur) self.showDescription(cur);
        else Confirm.open(ch.name, [{ label: t('ok') }], null, t('noDesc'));
      } });
      // 1.5.0: каналы групп 18+ в Избранное не попадают
      if (!App.isAdultGroup(ch.group)) items.push({ label: t(App.isFav(ch) ? 'ctxFavRemove' : 'ctxFavAdd'),
                   action: function () { App.toggleFav(ch); self.refreshCounts(); } });
      items.push({ label: t('ctxGuide'), action: function () { self.openGuide(ch); } });
      var pl = Playlists.byId(App.plId);
      if (cur && Catchup.covers(Catchup.info(ch, pl && pl.arch), Math.floor(cur.s / 1000), Math.floor(now / 1000))) {
        items.push({ label: t('ctxFromStart'), action: function () { self.playFromArchive(ch, cur); } });
      }
      var sh = EPG.shiftOf(ch);
      items.push({ label: t('ctxShift') + (sh ? ': ' + this.fmtShift(sh) : ''), action: function () { self.openShiftMenu(ch, 0); } });
      if (!App.groupMap[this.gid]) {
        items.push({ label: t('ctxGoGroup'), action: function () { self.goToChannelGroup(ch); } });
      }
      items.push({ label: t('cancel') });
      Menu.open(ch.name, '', items);
      return;
    }
    // 1.6.0: строка истории поиска — удалить её / очистить историю
    if (this.subMenu) {
      var hi = this.subMenu[this.groups.index];
      if (!hi || !hi.hist) return;
      Menu.open(hi.name, '', [
        { label: t('histDel'), action: function () { App.histDel(hi.hist.k, hi.hist.q); self.openSearchMenu(self.groups.index); } },
        { label: t('histClear'), action: function () { App.histClear(); self.openSearchMenu(0); } },
        { label: t('cancel') }
      ]);
      return;
    }
    // Группа: «Закрыть PIN-кодом» (если показана) и «Скрыть» — усиление защиты, PIN не нужен
    var g = this.groupItems[this.groups.index];
    if (!g || g.svc || !App.groupMap[g.id]) return;
    if (Settings.groupState(g.id) === 'visible') {
      items.push({ label: t('ctxLock'), action: function () { Settings.setGroupState(g.id, 'locked'); } });
    }
    items.push({ label: t('ctxHide'), action: function () { Settings.setGroupState(g.id, 'hidden'); } });
    items.push({ label: t('cancel') });
    Menu.open(g.name, '', items);
  },

  // ---------- 1.6.0: сдвиг программы канала ----------
  fmtShift: function (h) { return (h > 0 ? '+' : '') + h + ' ' + t('hourShort'); },

  // Своё окно: +1 / −1 час / без сдвига / как в плейлисте. Каждый шаг применяется сразу,
  // окно открывается снова (курсор на той же строке) — видно, какая передача теперь «сейчас».
  openShiftMenu: function (ch, focus) {
    var self = this, h = EPG.shiftOf(ch), own = Config.d.shifts[ch.name] != null, p = EPG.now(ch);
    var msg = t('shiftMsg') + '\n\n' + (p ? t('shiftNow', { p: EPG.hm(p.s) + ' – ' + EPG.hm(p.e) + '  ' + p.t }) : t('shiftNoProg'));
    var set = function (v, f) { return function () { self.setShift(ch, v); self.openShiftMenu(ch, f); }; };
    var items = [
      { label: t('shiftPlus'), action: set(Math.min(12, h + 1), 0) },
      { label: t('shiftMinus'), action: set(Math.max(-12, h - 1), 1) },
      { label: t('shiftZero'), action: set(0, 2) }
    ];
    if (ch.tvgShift && own) items.push({ label: t('shiftPl', { v: this.fmtShift(ch.tvgShift) }), action: set(null, 3) });
    items.push({ label: t('shiftDone') });
    Menu.open(ch.name + ' · ' + t('ctxShift') + ': ' + this.fmtShift(h), msg, items, { focus: focus || 0 });
  },

  // v — часы; null — как в плейлисте. Равный tvg-shift (или 0 без него) — свой сдвиг не хранится.
  setShift: function (ch, v) {
    if (v == null || v === (ch.tvgShift || 0)) delete Config.d.shifts[ch.name];
    else Config.d.shifts[ch.name] = v;
    Config.save();
    Log.info('Сдвиг программы «' + ch.name + '»: ' + this.fmtShift(EPG.shiftOf(ch)));
    this.chans.render();
    if (this.progCh === ch && this.panel === 'prog') this.openGuide(ch);
    this.drawInfo();
    App.refreshFind(true);
  },

  goToChannelGroup: function (ch) {
    var gi = this.indexOfGroup(ch.group);
    if (gi < 0) return;
    var self = this;
    var go = function () {
      self.groups.setIndex(gi);
      self.openGroup(gi);
      var i = self.chans.items.indexOf(ch);
      if (i >= 0) { self.chans.setIndex(i); self.memory[self.gid] = i; }
      self.focusPanel('channels');
      self.scheduleInfo();
    };
    if (App.isOpen(ch.group)) go();
    else App.askPin(function () { App.unlockGroup(ch.group); go(); });
  },

  // ---------- Данные ----------
  // Вверху — служебные строки, как в Roku: «> Поиск», «> Плейлисты», «> Язык», «> Настройки».
  // Затем «Поиск: …» (если был поиск), «Избранное», «Все каналы», группы.
  // Название плейлиста — в Настройках (строка «Плейлист»).
  buildGroups: function () {
    var items = [
      { id: '__svc_search', svc: true, name: '> ' + t('svcSearch'), action: function () { Browser.openSearchMenu(); } },
      { id: '__svc_playlists', svc: true, name: '> ' + t('svcPlaylists'), action: function () { App.openPlaylists(); } },
      { id: '__svc_lang', svc: true, name: '> ' + t('svcLanguage'), action: function () { App.openLanguage(); } },
      { id: '__svc_settings', svc: true, name: '> ' + t('svcSettings'), action: function () { App.show('settings'); } }
    ];
    if (App.search) {
      items.push({ id: '__search', name: t('searchPrefix') + ' ' + App.search.q, count: App.listFor('__search').length });
    }
    if (App.find) {
      var fn = App.find.total > App.find.chans.length ? t('findFirst', { n: App.find.chans.length }) : App.find.chans.length;
      items.push({ id: '__find', name: t(App.find.kind === 'desc' ? 'findDescPrefix' : 'findTitlePrefix') + ' ' + App.find.q, count: fn });
    }
    if (!App.channels.length) { this.groupItems = items; return; }
    items.push(
      { id: '__fav', name: t('favorites'), count: App.listFor('__fav').length },
      { id: '__all', name: t('allChannels'), count: App.listFor('__all').length }
    );
    App.groupOrder.forEach(function (g) {
      if (App.isHidden(g)) return;
      var locked = App.isLocked(g);
      items.push({ id: g, name: g || t('noGroup'), count: App.groupMap[g].length,
                   locked: locked, closed: locked && !App.isOpen(g) });
    });
    this.groupItems = items;
  },

  indexOfGroup: function (gid) {
    for (var i = 0; i < this.groupItems.length; i++) if (this.groupItems[i].id === gid) return i;
    return -1;
  },

  // Курсор на группе. Уход курсора из открытой PIN-кодом группы — ещё не «уход»:
  // флаг сбрасывается только при старте канала из другой группы (Player.start).
  openGroup: function (i) {
    if (this.subMenu) { this.drawHeads(); return; }   // меню поиска — список каналов не меняем
    var g = this.groupItems[i];
    if (!g) return;
    if (g.svc) { this.drawHeads(); return; }   // служебная строка — список каналов не меняем
    if (this.panel === 'prog' || this.peek) { this.peek = false; this.progCh = null; this.showGuideNodes(false); }
    this.chans.setRowH(g.id === '__find' ? 132 : 98);   // строки результатов поиска выше
    g.closed = g.locked && !App.isOpen(g.id);
    this.groups.render();
    this.gid = g.id;
    var items = App.listFor(g.id);    // для закрытой группы — пусто
    this.chans.setItems(items, this.memory[g.id] || 0);
    this.drawHeads();
    var empty = $('chanEmpty');
    // Закрытая группа — колонка каналов пустая, без текста (как в Roku)
    empty.textContent = g.closed ? '' : g.id === '__fav' ? t('emptyFav') : t('emptyGroup');
    empty.classList.toggle('on', items.length === 0 && !g.closed);
    if (g.id === '__find') this.peekGuide(this.chans.index); else this.scheduleInfo();
  },

  // OK / вправо на группе: закрытая — спросить PIN, потом перейти к каналам
  enterGroup: function () {
    if (this.subMenu) { var it = this.subMenu[this.groups.index]; if (it) it.action(); return; }
    var self = this, g = this.groupItems[this.groups.index];
    if (g && g.svc) { g.action(); return; }
    if (g && g.closed) {
      App.askPin(function () {
        App.unlockGroup(g.id);
        self.openGroup(self.groups.index);
        self.focusPanel('channels');
      });
      return;
    }
    this.focusPanel('channels');
  },

  focusPanel: function (p) {
    if (p === 'channels' && !this.chans.items.length) p = 'groups';
    if (p === 'prog' && !this.progCh) p = 'channels';
    this.panel = p;
    this.groups.setActive(p === 'groups');
    this.chans.setActive(p === 'channels');
    this.progs.setActive(p === 'prog');
    this.drawHints();
  },

  drawHints: function () {
    $('hintPanels').textContent = t(this.panel === 'prog' ? 'hintBackList' : 'hintPanels');
  },

  // opts.fromPlayer — встать на играющий канал; opts.keep — сохранить текущее место
  enter: function (opts) {
    opts = opts || {};
    this.subMenu = null;
    this.buildGroups();
    // 1.4.1: полный экран открыли из списка передач — возвращаемся туда же, на играющую передачу,
    // чтобы повторный OK снова открыл полный экран, а не запустил что-то заново
    var backProg = opts.fromPlayer && this.fullFrom === 'prog' && this.progCh && this.isPlaying() &&
      Player.isCurrent(this.progCh) ? this.progCh : null;
    if (this.progCh) { this.peek = false; this.progCh = null; this.showGuideNodes(false); }

    var gid = this.gid, chIdx = null, panel = this.panel === 'prog' ? 'channels' : this.panel;
    if (opts.fromPlayer && Player.ch) {
      gid = Player.gid;
      panel = 'channels';
    }
    var gi = this.indexOfGroup(gid);
    if (gi < 0) {
      // Группа исчезла или скрыта; по умолчанию — Избранное, если оно не пустое
      gi = this.indexOfGroup(App.listFor('__fav').length ? '__fav' : '__all');
      panel = 'groups';
    }
    var noChannels = gi < 0;
    if (noChannels) {
      // Каналов нет: при запуске нет ни кэша, ни сети — текст ошибки; иначе подсказка
      gi = this.indexOfGroup('__svc_playlists');
      this.gid = null;
    }
    this.groups.setItems(this.groupItems, gi);
    this.openGroup(gi);
    if (noChannels) {
      this.chans.setItems([], 0);
      $('chanEmpty').textContent = App.loadErr || t('noPlaylistMsg');
      $('chanEmpty').classList.add('on');
    }

    if (opts.fromPlayer && Player.ch) {
      var pr = this.playingRow();
      if (pr >= 0) chIdx = pr;
      if (chIdx !== null) {
        this.chans.setIndex(chIdx);
        this.memory[this.gid] = chIdx;
        if (this.gid === '__find') this.peekGuide(chIdx);
      }
    }
    this.panel = null;
    this.focusPanel(panel);
    if (backProg && this.chans.items.length && Player.isCurrent(this.chans.current())) {
      var self = this, as = Player.arch ? Player.arch.s * 1000 : 0;
      this.openGuide(backProg, function (p) { return self.isPlayingProg(p); },
        as && as < Date.now() - EPG.DAY + 3 * 3600000 ? as - 3 * 3600000 : 0);
    }
    this.drawHeads();
  },

  onKey: function (code) {
    if (this.panel === 'prog') return this.onProgKey(code);
    var list = this.panel === 'groups' ? this.groups : this.chans;
    switch (code) {
      case K.UP: list.move(-1); return true;
      case K.DOWN: list.move(1); return true;
      case K.CHUP: list.page(-1); return true;
      case K.CHDN: list.page(1); return true;
      case K.LEFT:
        if (this.panel === 'channels') this.returnToPlaying();
        this.focusPanel('groups');
        return true;
      case K.RIGHT:
        if (this.panel === 'groups') { if (!this.subMenu) this.enterGroup(); }
        else if (this.gid === '__find' && this.progCh) this.focusPanel('prog');   // в программу канала, на найденную передачу
        else if (this.chans.items.length) this.openGuide(this.chans.current());
        return true;
      case K.OK:
        if (this.panel === 'groups') this.enterGroup();
        else if (this.gid === '__find') this.actOnFound(this.chans.index);
        else if (this.chans.items.length) {
          var ch = this.chans.current();
          if (Player.isCurrent(ch) && Player.state !== 'error') { this.fullFrom = 'channels'; App.show('player'); }
          else App.playFrom(this.chans.items, this.chans.index, this.gid);
        }
        return true;
      case K.RED: this.openContextMenu(); return true;
      case K.YELLOW:
        if (this.panel === 'channels' && this.chans.items.length) {
          App.toggleFav(this.chans.current());
          this.refreshCounts();
        }
        return true;
      case K.BLUE: App.show('settings'); return true;
      // Back отматывает по шагу: каналы → группы → остановить видео → предложить закрыть
      case K.BACK:
        if (this.panel === 'groups' && this.subMenu) { this.closeSearchMenu(); return true; }
        if (this.panel === 'channels') { this.returnToPlaying(); this.focusPanel('groups'); }
        else if (Player.ch) { Player.stop(); this.groups.render(); this.chans.render(); if (this.progCh) this.progs.render(); this.drawHeads(); }
        else App.confirmExit();
        return true;
    }
    return false;
  },

  onProgKey: function (code) {
    switch (code) {
      // 1.5.1: список передач не зациклен — вверх останавливается на «Загрузить ещё сутки»
      case K.UP: this.progs.move(-1, false); return true;
      case K.DOWN: this.progs.move(1, false); return true;
      case K.CHUP: this.progs.page(-1); this.drawProgDesc(); return true;
      case K.CHDN: this.progs.page(1); this.drawProgDesc(); return true;
      case K.OK: this.actOnProgramme(this.progs.current()); return true;
      case K.RED: this.openContextMenu(); return true;
      case K.LEFT: case K.BACK: this.closeGuide(); return true;
      case K.BLUE: App.show('settings'); return true;
      case K.RIGHT: return true;
    }
    return false;
  },

  // Результаты поиска: категория «Поиск: …», фокус на каналах
  // ---------- 1.4.0: поиск ----------
  // «> Поиск» превращает левую колонку в три вида поиска; «Назад» возвращает группы
  subMenu: null,
  peek: false,       // программа канала показана под результатами поиска, фокус не в ней

  // 1.6.0: под тремя видами — история (до 10 запросов каждого вида): OK повторяет поиск
  // того же вида и глубины; красная кнопка — удалить строку / очистить историю
  openSearchMenu: function (at) {
    var self = this;
    this.subMenu = [
      { svc: true, name: t('findChan'), action: function () { App.openSearch('chan'); } },
      { svc: true, name: t('findTitle'), action: function () { App.openSearch('title'); } },
      { svc: true, name: t('findDesc'), action: function () { App.openSearch('desc'); } }
    ];
    var hist = Config.d.findHist || {}, dl = { 1: t('depth1'), 3: t('depth3'), 0: t('depthMax') };
    [['chan', 'histChan'], ['title', 'histTitle'], ['desc', 'histDesc']].forEach(function (kk) {
      (hist[kk[0]] || []).forEach(function (h) {
        self.subMenu.push({ hist: { k: kk[0], q: h.q, d: h.d || 0 }, count: '',
          name: t(kk[1]) + ': ' + h.q + (kk[0] === 'chan' ? '' : ' · ' + dl[h.d || 0]),
          action: function () {
            Log.info('UI история поиска: ' + kk[0]);
            if (kk[0] === 'chan') App.runSearch(h.q); else App.runFind(kk[0], h.q, h.d || 0);
          } });
      });
    });
    this.subMenu.push({ svc: true, name: t('findBack'), action: function () { self.closeSearchMenu(); } });
    this.groups.setItems(this.subMenu, Math.max(0, Math.min(at || 0, this.subMenu.length - 1)));
    this.focusPanel('groups');
    this.drawHeads();
    Log.info('UI меню поиска');
  },

  closeSearchMenu: function () {
    if (!this.subMenu) return;
    this.subMenu = null;
    this.groups.setItems(this.groupItems, Math.max(0, this.indexOfGroup('__svc_search')));
    this.drawHeads();
  },

  // «Вчера: 11/14/2026 в 13:45»
  findDateLine: function (ms) {
    var a = new Date(ms), b = new Date(), p2 = function (n) { return (n < 10 ? '0' : '') + n; };
    var da = a.getFullYear() * 400 + a.getMonth() * 32 + a.getDate();
    var db = b.getFullYear() * 400 + b.getMonth() * 32 + b.getDate();
    var w = t(da < db ? 'dayYesterday' : da > db ? 'dayTomorrow' : 'dayToday');
    return w + ': ' + p2(a.getMonth() + 1) + '/' + p2(a.getDate()) + '/' + a.getFullYear() + ' ' + t('atWord') + ' ' + EPG.hm(ms);
  },

  showFind: function () {
    this.memory.__find = 0;
    this.gid = '__find';
    this.enter({});
    var gi = this.indexOfGroup('__find');
    this.groups.setIndex(gi);
    this.openGroup(gi);
    this.focusPanel('channels');
  },

  // Программа канала выделенного результата в третьей колонке, найденная передача посередине
  peekGuide: function (i) {
    var ch = this.chans.items[i], p = App.find && App.find.progs[i];
    if (!ch || !p) return;
    // 1.5.0: передача старше суток — список начинается чуть раньше неё
    var list = this.guideList(ch, p.s < Date.now() - EPG.DAY + 3 * 3600000 ? p.s - 3 * 3600000 : 0), at = list.indexOf(p);
    if (at < 0) for (var k = 0; k < list.length; k++) if (list[k].s === p.s) { at = k; break; }
    this.progCh = ch;
    this.peek = true;
    this.showGuideNodes(true);
    this.progs.setItems(list, Math.max(0, at));
    this.drawProgDesc();
    if (p.gone) $('progDesc').textContent = t('findGone');           // 1.6.0
    else if (App.find.old) $('progDesc').textContent = t('findOld') + '   ' + $('progDesc').textContent;
    this.drawHeads();
  },

  // 1.6.0: результаты поиска пересчитаны (новая программа, сдвиг) — курсор на ту же передачу
  findChanged: function (keep) {
    var gi = this.indexOfGroup('__find');
    if (App.screen !== this || gi < 0) return;
    this.buildGroups();
    var at = 0, f = App.find;
    if (keep) for (var i = 0; i < f.progs.length; i++) {
      if (f.chans[i].name === keep.n && (f.progs[i].raw || f.progs[i]).s === keep.s) { at = i; break; }
    }
    if (this.subMenu) return;
    this.groups.setItems(this.groupItems, this.groups.index);
    if (this.gid !== '__find') return;
    this.memory.__find = at;
    this.chans.setItems(f.chans, at);
    if (this.panel === 'prog') this.focusPanel('channels');
    this.peekGuide(at);
  },

  // 1.5.1: вверх/вниз на полном экране после запуска из результатов поиска — соседний результат,
  // который можно смотреть сейчас (в эфире — эфир, прошедший — архив, если он есть); будущие пропускаются
  stepFound: function (d) {
    var f = App.find, n = f ? f.progs.length : 0;
    if (!n) return;
    var p = this.playingRow();
    if (p < 0) p = this.chans.index;
    var now = Date.now(), pl = Playlists.byId(App.plId), arch = pl && pl.arch;
    for (var k = 1; k <= n; k++) {
      var q = ((p + d * k) % n + n) % n, it = f.progs[q], ch = f.chans[q];
      var live = it.s <= now && now < it.e;
      if (!live && !(it.e <= now && Catchup.covers(Catchup.info(ch, arch), Math.floor(it.s / 1000), Math.floor(now / 1000)))) continue;
      Log.info('Переключение на результат ' + (q + 1) + (live ? ' (эфир)' : ' (архив)'));
      this.chans.setIndex(q);
      this.memory.__find = q;
      this.progCh = ch;
      if (live) Player.play(f.chans, q, '__find');
      else Player.playArchive(f.chans, q, '__find', it, 0);
      return;
    }
  },

  // OK на результате: эфир / архив / описание — как в программе канала
  actOnFound: function (i) {
    var ch = this.chans.items[i], p = App.find && App.find.progs[i];
    if (!ch || !p) return;
    this.progCh = ch;
    Log.info('KEY OK результат ' + (i + 1));
    this.actOnProgramme(p);
  },

  showSearch: function () {
    this.memory.__search = 0;
    this.gid = '__search';
    this.enter({});
    var gi = this.indexOfGroup('__search');
    this.groups.setIndex(gi);
    this.openGroup(gi);
    this.focusPanel('channels');
  },

  // После изменения избранного: обновить счётчик и, если мы в Избранном, сам список
  refreshCounts: function () {
    var favIdx = this.indexOfGroup('__fav');
    if (favIdx < 0) return;
    this.groupItems[favIdx].count = App.listFor('__fav').length;
    this.groups.render();
    if (this.gid === '__fav') {
      var keep = this.chans.index;
      this.memory.__fav = keep;
      this.openGroup(favIdx);
      this.focusPanel(this.chans.items.length ? 'channels' : 'groups');
    } else {
      this.chans.render();
    }
  }
};
