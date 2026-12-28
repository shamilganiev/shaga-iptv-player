' ShaGa IPTV Player — free player for your own M3U/M3U8 playlists
' ShaGa IPTV Player — бесплатный плеер для собственных плейлистов M3U/M3U8
'
' 1.4.0: search. "> Search" turns the left column into three kinds of search:
' channels, programmes (by title), descriptions (first 200 characters).
' Masks: * — any number of characters, ? — one character (see buildFindRegex in textutil.brs).
' Programme results are shown in the channel column with taller rows: channel, programme
' title, "Yesterday: 11/14/2026 at 13:45" coloured by time (past / on air / future).
' Column 3 shows the TV guide of the focused result with the found programme in the middle.
' Channels of groups marked 18+ are never searched.
' 1.4.0: поиск. «> Поиск» превращает левую колонку в три вида поиска: каналы, передачи
' (по названию), описания (первые 200 символов). Маски: * — любое число символов, ? — один.
' Результаты поиска передач — в колонке каналов, строки выше: канал, название передачи,
' «Вчера: 11/14/2026 в 13:45» цветом по времени. В колонке 3 — программа канала с найденной
' передачей посередине. Каналы групп с отметкой 18+ не ищутся никогда.

sub findInit()
    m.catSub = ""            ' "search" while the left column shows the search menu / меню поиска в левой колонке
    m.subCats = []
    m.findKind = "chan"      ' chan | title | desc — what the keyboard searches / что ищет клавиатура
    m.findItems = invalid    ' results of the programme search / результаты поиска передач
    m.findIdx = []           ' channel index of every result / номер канала для каждого результата
    m.findQuery = ""
    m.findResKind = ""
    m.findTotal = 0
    m.findShown = false      ' the channel column shows programme results / в колонке каналов — результаты
    m.findWant = 0           ' start time of the programme to put in the middle of the guide
    m.findPeek = false       ' guide is shown without taking the focus / программа показана без фокуса
    m.centerTo = -1
    m.findBusy = false
    m.findDays = 1           ' 1.6.0: depth of the shown results (for the recount) / глубина показанных результатов
    m.findSilent = false     ' 1.6.0: the answer is a recount, no windows / ответ — пересчёт, без окон
    m.findLoadedAt = 0       ' 1.6.0: the guide the results come from / программа, по которой найдено
    m.findOld = false        ' 1.6.0: results from the previous guide / результаты от прежней программы
    m.findChanged = false
    m.findNote = ""
    m.epgSvc.observeField("findAns", "onFindAns")
    m.epgSvc.observeField("findProg", "onFindProg")
    m.centerTimer = m.top.findNode("centerTimer")
    m.centerTimer.observeField("fire", "onCenterTimer")
end sub

' ---------- search menu in the left column / меню поиска в левой колонке ----------

' 1.6.0: under the three kinds — the history (up to 10 queries of each kind): OK repeats
' the search of the same kind and depth; * — remove the row / clear the history
' 1.6.0: под тремя видами — история (до 10 запросов каждого вида): OK повторяет поиск
' того же вида и глубины; * — удалить строку / очистить историю
sub openSearchMenu(at = 0 as integer)
    if m.channels = invalid then return
    m.catSub = "search"
    m.subCats = [
        { action: "findChan", label: m.S.findChan }
        { action: "findTitle", label: m.S.findTitle }
        { action: "findDesc", label: m.S.findDesc }
    ]
    dl = [m.S.depthMax, m.S.depth1, "", m.S.depth3]
    kinds = [["chan", m.S.histChan], ["title", m.S.histTitle], ["desc", m.S.histDesc]]
    for each kk in kinds
        l = m.data.findHist[kk[0]]
        if l <> invalid then
            for each h in l
                d = 0
                if h.d <> invalid then d = h.d
                lb = kk[1] + ": " + h.q
                if kk[0] <> "chan" and d >= 0 and d <= 3 then lb = lb + " · " + dl[d]
                m.subCats.push({ action: "hist", k: kk[0], q: h.q, d: d, label: lb })
            end for
        end if
    end for
    m.subCats.push({ action: "back", label: m.S.findBack })
    renderSearchMenu()
    if at > m.subCats.Count() - 1 then at = m.subCats.Count() - 1
    if at < 0 then at = 0
    m.catList.jumpToItem = at
    dbg("UI", "search menu opened")
end sub

' 1.6.0: search history / история поиска
sub histAdd(kind as string, q as string, days as integer)
    l = m.data.findHist[kind]
    if l = invalid then l = []
    n = normText(q)
    out = [{ q: q, d: days }]
    for each h in l
        if normText(h.q) <> n and out.Count() < 10 then out.push(h)
    end for
    m.data.findHist[kind] = out
    storageSave(m.data)
end sub

sub histDel(kind as string, q as string)
    l = m.data.findHist[kind]
    if l = invalid then return
    out = []
    for each h in l
        if h.q <> q then out.push(h)
    end for
    m.data.findHist[kind] = out
    storageSave(m.data)
end sub

sub histClear()
    m.data.findHist = { chan: [], title: [], desc: [] }
    storageSave(m.data)
    dbg("UI", "search history cleared")
end sub

' * on a history row / * на строке истории
sub openHistMenu()
    i = m.catList.itemFocused
    if i < 0 or i >= m.subCats.Count() then return
    c = m.subCats[i]
    if c.action <> "hist" then return
    showContext(c.label, [{ a: "histDel", t: m.S.histDel }, { a: "histClear", t: m.S.histClear }], { hist: c, row: i })
end sub

sub renderSearchMenu()
    items = []
    for each c in m.subCats
        items.push({ title: c.label, playing: false })
    end for
    root = CreateObject("roSGNode", "ContentNode")
    root.Update({ children: items }, true)
    m.catList.content = root
    m.catHeader.text = m.S.menuSearch
end sub

' focusKind: category kind to put the cursor on ("" = the "> Search" row)
' focusKind: на какую категорию поставить курсор ("" — строка «> Поиск»)
sub closeSearchMenu(focusKind as string)
    if m.catSub = "" then return
    m.catSub = ""
    i = 0
    buildCategories(-1)
    if focusKind <> "" then i = catIndexByKind(focusKind)
    if i < 0 then i = 0
    m.catList.jumpToItem = i
    dbg("UI", "search menu closed")
end sub

sub onSearchMenuSelected(i as integer)
    if i < 0 or i >= m.subCats.Count() then return
    a = m.subCats[i].action
    dbg("KEY", "search menu " + a)
    if a = "back" then
        closeSearchMenu("")
    else if a = "hist" then
        c = m.subCats[i]
        dbg("UI", "search history: " + c.k)
        if c.k = "chan" then runSearch(c.q) else runFind(c.k, c.q, c.d)
    else if a = "findChan" then
        openFindKeyboard("chan")
    else if a = "findTitle" then
        openFindKeyboard("title")
    else if a = "findDesc" then
        openFindKeyboard("desc")
    end if
end sub

sub openFindKeyboard(kind as string)
    m.findKind = kind
    dlg = CreateObject("roSGNode", "StandardKeyboardDialog")
    if kind = "chan" then
        dlg.title = m.S.findChan
        dlg.text = m.searchQuery
    else
        if kind = "title" then dlg.title = m.S.findTitle else dlg.title = m.S.findDesc
        dlg.text = m.findQuery
    end if
    dlg.message = [m.S.findMaskHint]
    ' 1.5.0: programmes: "Next" opens the choice of how far back to search
    ' 1.5.0: передачи: «Далее» открывает выбор, насколько далеко назад искать
    if kind = "chan" then dlg.buttons = [m.S.ok, m.S.cancel] else dlg.buttons = [m.S.findNext, m.S.cancel]
    showDialog(dlg, "search", invalid)
end sub

' Called with the text of the keyboard / Вызывается с текстом клавиатуры
sub runFindText(txt as string)
    if m.findKind = "chan" then
        runSearch(txt)
    else
        openFindDepth(m.findKind, txt)
    end if
end sub

' 1 day / 3 days / Maximum; "1 day" has the focus, so a second OK searches at once
' 1 день / 3 дня / Максимум; фокус на «1 день» — второй OK сразу ищет
sub openFindDepth(kind as string, txt as string)
    if buildFindRegex(txt) = invalid then return
    msg = [m.S.findDepthMsg]
    if kind = "desc" then msg = [m.S.findScanWarn, m.S.findDepthMsg]
    title = m.S.findTitle
    if kind = "desc" then title = m.S.findDesc
    dlg = newMessageDialog(title + ": " + txt, msg, [m.S.depth1, m.S.depth3, m.S.depthMax, m.S.cancel])
    focusButton(dlg, 0)
    showDialog(dlg, "findDepth", { kind: kind, q: txt })
end sub

sub onFindDepthButton(b as integer, ctx as object)
    closeDialog()
    if b < 0 or b > 2 then return
    days = [1, 3, 0]
    runFind(ctx.kind, ctx.q, days[b])
end sub

' Description search reads the file: a window with the progress and "Stop"
' Поиск в описаниях читает файл: окно с ходом и кнопкой «Остановить»
sub onFindProg()
    p = m.epgSvc.findProg
    if p = invalid or m.dlgKind <> "findScan" or m.dlgNode = invalid then return
    m.dlgNode.message = [m.S.findScanMsg.Replace("{a}", p.mb.ToStr()).Replace("{b}", p.total.ToStr())]
end sub

sub stopFindScan()
    if not m.findBusy then return
    dbg("UI", "search in descriptions: stop")
    m.epgSvc.findStop = true
end sub

' Is the group of this channel marked 18+? Cached per group / Отметка 18+ у группы канала
function adultGroupFlags() as object
    flags = []
    for each g in m.groups
        flags.push(groupIsAdult(m.data, g.name))
    end for
    return flags
end function

' days: 1, 3 or 0 = the archive depth of every channel (1 day for channels without an archive)
' days: 1, 3 или 0 — глубина архива каждого канала (сутки у каналов без архива)
' silent (1.6.0): recount after the guide was refreshed — no windows, the cursor stays
' silent (1.6.0): пересчёт после обновления программы — без окон, курсор остаётся
sub runFind(kind as string, query as string, days as integer, silent = false as boolean)
    if buildFindRegex(query) = invalid or m.channels = invalid then return
    if not silent then histAdd(kind, query, days)
    st = m.epgStatus.state
    if st <> "ready" and st <> "loading" then
        if not silent then showInfoDialog(m.S.findTitle, [epgStatusText()])
        return
    end if
    ' Allowed channels: shown groups without the 18+ mark / Разрешённые каналы: показанные группы без отметки 18+
    adult = adultGroupFlags()
    arch = currentArchive()
    keys = {}
    m.findKeyIx = {}
    for each k in m.allIdx
        ch = m.channels[k]
        if not adult[ch.gi] then
            key = epgKeyOf(ch)
            if not keys.DoesExist(key) then
                ' Days back for this channel: deeper than 1 day only with an archive
                ' Сколько дней назад у этого канала: глубже суток — только с архивом
                dep = 0
                info = archiveInfo(ch, arch)
                if info <> invalid then dep = info.d
                d = 1
                if days = 3 then
                    d = dep
                    if d > 3 then d = 3
                else if days = 0 then
                    d = dep
                end if
                if d < 1 then d = 1
                keys[key] = d
                m.findKeyIx[key] = k
            end if
        end if
    end for
    m.findBusy = true
    m.findSilent = silent
    m.findDays = days
    if not silent then m.chanHeader.text = m.S.searching     ' 1.4.1: the search takes a few seconds / поиск идёт несколько секунд
    dbg("UI", "search " + kind + " '" + normText(query) + "' in " + keys.Count().ToStr() + " channels, days " + days.ToStr())
    m.epgSvc.findReq = { kind: kind, q: query, keys: keys }
    if kind = "desc" and not silent then
        dlg = newMessageDialog(m.S.findDesc + ": " + query, [m.S.findScanMsg.Replace("{a}", "0").Replace("{b}", "…")], [m.S.stopWord])
        showDialog(dlg, "findScan", invalid)
    end if
end sub

sub onFindAns()
    a = m.epgSvc.findAns
    if a = invalid or not m.findBusy then return
    m.findBusy = false
    if m.findSilent then
        findRecounted(a)
        return
    end if
    updateChanHeader()
    if m.dlgKind = "findScan" then closeDialog()
    ' 1.5.0: description search could not read the file / поиск в описаниях не смог прочитать файл
    if a.err <> invalid and a.err <> "" then
        msg = m.S.findErrNet
        if a.err = "busy" then msg = m.S.findErrBusy
        if a.err = "noranges" then msg = m.S.findErrRanges
        showInfoDialog(m.S.findDesc, [msg])
        return
    end if
    if a.stopped = true and a.items.Count() = 0 then
        showInfoDialog(m.S.findDesc, [m.S.findStopped])
        return
    end if
    items = []
    idx = []
    for each it in a.items
        k = m.findKeyIx[it.key]
        if k <> invalid then
            items.push(it)
            idx.push(k)
        end if
    end for
    dbg("UI", "search result: " + items.Count().ToStr() + " shown of " + a.total.ToStr())
    if items.Count() = 0 then
        msg = m.S.noResults + " «" + a.q + "»."
        if m.epgStatus.state = "loading" then msg = msg + " " + m.S.epgLoading
        showInfoDialog(m.S.findTitle, [msg])
        return
    end if
    if m.view <> "channels" then leaveSettings(false)
    m.findItems = items
    m.findIdx = idx
    m.findQuery = a.q
    m.findResKind = a.kind
    m.findTotal = a.total
    m.findLoadedAt = m.epgStatus.loadedAt
    m.findOld = false
    m.catSub = ""
    buildCategories(-1)
    i = catIndexByKind("find")
    m.catList.jumpToItem = i
    showCategory(i)
    ' Fresh results: the cursor on the first one / Свежие результаты: курсор на первом
    if m.chanList.itemFocused <> 0 then m.chanList.jumpToItem = 0
    focusArea("chan")
end sub

' 1.6.0: results after the guide was refreshed (or a guide shift changed): programme titles are
' searched again silently; description results (the file is not read again over the network) are
' linked to the new guide, the vanished ones are marked, above — "Results from the previous guide"
' 1.6.0: результаты после обновления программы (или смены сдвига): по названиям — молча ищем
' заново; в описаниях (файл через сеть заново не читаем) — передачи связываются с новой программой,
' исчезнувшие помечаются, сверху — «Результаты от прежней программы»
sub refreshFind(force as boolean)
    if m.findItems = invalid or m.findBusy or m.epgStatus.state <> "ready" then return
    la = m.epgStatus.loadedAt
    if la = invalid then la = 0
    if not force and la = m.findLoadedAt then return
    m.findChanged = (la <> m.findLoadedAt)
    m.findLoadedAt = la
    if m.findResKind = "title" then
        runFind("title", m.findQuery, m.findDays, true)
        return
    end if
    items = []
    for each it in m.findItems
        r = it.s
        if it.r <> invalid then r = it.r
        items.push({ key: it.key, r: r, t: it.t })
    end for
    m.findBusy = true
    m.findSilent = true
    m.epgSvc.findReq = { kind: "relink", q: m.findQuery, items: items }
end sub

sub findRecounted(a as object)
    m.findSilent = false
    ' The focused result (channel + time in the file) keeps the cursor / курсор — на той же передаче
    keepIx = -1
    keepR = -1
    if m.findShown and m.view = "channels" then
        p = m.chanList.itemFocused
        if p >= 0 and p < m.findItems.Count() then
            keepIx = m.findIdx[p]
            keepR = m.findItems[p].r
        end if
    end if
    if a.kind = "relink" then
        for i = 0 to m.findItems.Count() - 1
            if i < a.items.Count() then
                n = a.items[i]
                it = m.findItems[i]
                it.s = n.s
                it.e = n.e
                if not n.ok and m.findChanged then it.gone = true
            end if
        end for
        if m.findChanged then m.findOld = true
        dbg("UI", "search desc: results linked to the new guide / shift")
    else
        items = []
        idx = []
        for each it in a.items
            k = m.findKeyIx[it.key]
            if k <> invalid then
                items.push(it)
                idx.push(k)
            end if
        end for
        dbg("UI", "search recount: " + items.Count().ToStr())
        if items.Count() = 0 then
            for each it in m.findItems
                it.gone = true
            end for
        else
            m.findItems = items
            m.findIdx = idx
            m.findTotal = a.total
        end if
    end if
    if m.catSub = "" and m.focusArea <> "prog" then
        i = catIndexByKind("find")
        if i >= 0 and m.curCat = i then
            buildCategories(-1)
            m.catList.jumpToItem = i
        end if
    end if
    if not m.findShown or m.view <> "channels" or m.focusArea = "prog" then return
    showFindCategory()
    at = 0
    for p = 0 to m.findItems.Count() - 1
        if m.findIdx[p] = keepIx and m.findItems[p].r <> invalid and m.findItems[p].r = keepR then
            at = p
            exit for
        end if
    end for
    m.chanList.jumpToItem = at
    peekFound(at)
end sub

function findCatLabel() as string
    p = m.S.findTitlePrefix
    if m.findResKind = "desc" then p = m.S.findDescPrefix
    n = m.findItems.Count().ToStr()
    if m.findTotal > m.findItems.Count() then n = m.S.findFirst.Replace("{n}", n)
    return p + " " + m.findQuery + "  (" + n + ")"
end function

' ---------- results in the channel column / результаты в колонке каналов ----------

' Taller rows for results, normal rows otherwise / Высокие строки для результатов
sub setFindLayout(on as boolean)
    if on = m.findShown then return
    m.findShown = on
    if on then
        m.chanList.itemSize = [620, 124]
        m.chanList.numRows = 6
    else
        m.chanList.itemSize = [620, 84]
        m.chanList.numRows = 9
        if m.findPeek then
            m.findPeek = false
            m.progIx = -1
            m.progItems = []
            showGuideNodes(false)
        end if
    end if
end sub

' "Yesterday: 11/14/2026 at 13:45" / «Вчера: 11/14/2026 в 13:45»
function findDateLine(secs as integer) as string
    a = CreateObject("roDateTime")
    a.FromSeconds(secs)
    a.ToLocalTime()
    b = CreateObject("roDateTime")
    b.ToLocalTime()
    da = a.GetYear() * 400 + a.GetMonth() * 32 + a.GetDayOfMonth()
    db = b.GetYear() * 400 + b.GetMonth() * 32 + b.GetDayOfMonth()
    w = m.S.dayToday
    if da < db then w = m.S.dayYesterday
    if da > db then w = m.S.dayTomorrow
    d = epg2(a.GetMonth()) + "/" + epg2(a.GetDayOfMonth()) + "/" + a.GetYear().ToStr()
    return w + ": " + d + " " + m.S.atWord + " " + epg2(a.GetHours()) + ":" + epg2(a.GetMinutes())
end function

function epg2(n as integer) as string
    if n < 10 then return "0" + n.ToStr()
    return n.ToStr()
end function

sub showFindCategory()
    setFindLayout(true)
    showMessage("", false)
    m.curIdx = m.findIdx
    now = CreateObject("roDateTime").AsSeconds()
    items = []
    for p = 0 to m.findItems.Count() - 1
        it = m.findItems[p]
        ch = m.channels[m.findIdx[p]]
        cat = 2
        if it.e <= now then
            cat = 0
        else if it.s <= now then
            cat = 1
        end if
        fl = findDateLine(it.s)
        if it.DoesExist("gone") then fl = m.S.findGone      ' 1.6.0
        items.push({ title: ch.t, HDPosterUrl: ch.l, shortDescriptionLine1: (m.findIdx[p] + 1).ToStr(), shortDescriptionLine2: it.t, epgS: 0, epgE: 0, epgT: 0, findLine: fl, findCat: cat, playing: false })
    end for
    root = CreateObject("roSGNode", "ContentNode")
    root.Update({ children: items }, true)
    m.chanList.content = root
    ' 1.4.1: the cursor starts on the result that plays, else on the first one
    ' 1.4.1: курсор встаёт на результат, который играет, иначе на первый
    p0 = playingRow()
    if p0 < 0 then p0 = 0
    m.chanList.jumpToItem = p0
    showPreviewInfo(m.findIdx[p0])
    updateChanHeader()
    markPlaying()
    peekFound(p0)
end sub

' Guide of the result's channel in column 3, found programme in the middle, focus stays here
' Программа канала результата в колонке 3, найденная передача посередине, фокус остаётся
sub peekFound(p as integer)
    if not m.findShown or m.findItems = invalid then return
    if p < 0 or p >= m.findItems.Count() then return
    m.findWant = m.findItems[p].s
    m.findPeek = true
    ' 1.6.0: a note under the guide / пометка под программой
    m.findNote = ""
    if m.findItems[p].DoesExist("gone") then
        m.findNote = m.S.findGone
    else if m.findOld then
        m.findNote = m.S.findOld
    end if
    ' 1.5.0: a programme older than a day: the list starts a bit before it
    ' 1.5.0: передача старше суток — список начинается чуть раньше неё
    now = CreateObject("roDateTime").AsSeconds()
    if m.findWant < now - 86400 + 3 * 3600 then m.guideFrom = m.findWant - 3 * 3600
    openGuide(m.findIdx[p])
end sub

' OK on a result: live / archive / description, like in the TV guide
' OK на результате: эфир / архив / описание — как в программе канала
sub actOnFound(p as integer)
    if m.findItems = invalid or p < 0 or p >= m.findItems.Count() then return
    m.progIx = m.findIdx[p]
    dbg("KEY", "result OK #" + (p + 1).ToStr())
    actOnProgramme(m.findItems[p])
end sub

' Put item "cur" into the middle of the 6-row programme list: jump below it first,
' then to it (the list scrolls only as much as needed).
' Ставим передачу cur в середину списка из 6 строк: сначала прыжок ниже, потом на неё.
sub centerProgramme(cur as integer, n as integer)
    first = cur + 3
    if first > n - 1 then first = n - 1
    m.progList.jumpToItem = first
    m.centerTo = cur
    m.centerTimer.control = "stop"
    m.centerTimer.control = "start"
end sub

sub onCenterTimer()
    if m.centerTo < 0 then return
    m.progList.jumpToItem = m.centerTo
    m.centerTo = -1
    onProgFocused()
end sub
