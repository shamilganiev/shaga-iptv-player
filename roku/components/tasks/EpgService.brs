' ShaGa IPTV Player — free player for your own M3U/M3U8 playlists
' ShaGa IPTV Player — бесплатный плеер для собственных плейлистов M3U/M3U8
'
' EpgService: long-running Task with its own message port.
'  - cmd "load": show the saved copy (cachefs:) at once if it is younger than 24 h;
'    if it is older than the refresh period (12 h), download a fresh file in the
'    background while the old programme stays on screen.
'  - first load without a copy: the programme is published every 20 MB while parsing.
'  - requests from the scene (detailKey, listKey) are answered between chunks too.
'  - every 30 s: publish nowMap (programme on air per channel) when the minute changes.
' EpgService: долгоживущая задача со своим портом сообщений.
'  - "load": сохранённая копия (cachefs:) моложе 24 ч показывается сразу; если она старше
'    срока обновления (12 ч) — свежий файл качается в фоне, старая программа остаётся.
'  - первая загрузка без копии: программа публикуется каждые 20 МБ по ходу разбора.
'  - запросы сцены (detailKey, listKey) обслуживаются и между кусками файла.
'  - раз в 30 с: при смене минуты публикуем nowMap.
'
' gzip without Content-Encoding is NOT supported on Roku (no unpacking in BrightScript).
' gzip без Content-Encoding на Roku НЕ поддерживается (в BrightScript нет распаковки).

sub init()
    m.top.functionName = "epgLoop"
end sub

sub epgLoop()
    m.port = CreateObject("roMessagePort")
    m.top.observeField("cmd", m.port)
    m.top.observeField("detailKey", m.port)
    m.top.observeField("listReq", m.port)
    m.top.observeField("findStop", m.port)
    m.top.observeField("nextReq", m.port)
    m.top.observeField("descReq", m.port)
    m.top.observeField("findReq", m.port)
    m.top.observeField("atReq", m.port)
    m.rangesOk = false      ' the server gives byte ranges / сервер отдаёт куски файла
    m.chanPos = {}          ' order of channels in the file / порядок каналов в файле
    m.fileSize = 0
    m.url = ""
    m.keys = {}
    m.shift = {}            ' 1.6.0: channel key -> guide shift, seconds / сдвиг программы канала
    m.depth = {}            ' 1.5.0: channel key -> archive days / глубина архива канала
    m.loadedBack = 0        ' seconds back kept by the last parse / сколько секунд назад сохранил разбор
    m.scanning = false      ' description search reads the file / поиск в описаниях читает файл
    m.findCancel = false
    m.descTried = {}        ' "fid|s" -> true: full description already asked / уже запрошено
    m.progText = ""         ' "60/190" MB while downloading / МБ по ходу загрузки
    m.progs = {}
    m.keyToFile = {}
    m.loadedAt = 0
    m.nextLoad = 0          ' when to download again (0 = not planned) / когда качать снова
    m.loading = false
    m.hadOld = false        ' a refresh with the old programme on screen / обновление поверх старой
    m.pendingCmd = invalid  ' cmd that came during a download / cmd, пришедший во время загрузки
    m.curUrl = ""
    m.fileIdList = []
    m.fileNames = {}
    m.lastMinute = -1
    m.cfg = getAppConfig()
    setStatus("none", "")
    while true
        msg = wait(30000, m.port)
        if type(msg) = "roSGNodeEvent" then handleEvent(msg)
        if m.pendingCmd <> invalid then
            c = m.pendingCmd
            m.pendingCmd = invalid
            handleCmd(c)
        end if
        now = CreateObject("roDateTime").AsSeconds()
        if m.nextLoad > 0 and now >= m.nextLoad then
            dbg("EPG", "refresh of the TV guide in the background")
            loadFromNetwork()
        else if m.loadedAt > 0 and now \ 60 <> m.lastMinute then
            publishNow()
        end if
    end while
end sub

sub handleEvent(msg as object)
    f = msg.getField()
    if f = "cmd" then
        ' 1.6.0: a new shift map is applied at once, even during a download
        ' 1.6.0: новая карта сдвигов применяется сразу, даже во время загрузки
        c = msg.getData()
        if c <> invalid and c.action = "shift" then
            setShift(c.shift)
            if m.loadedAt > 0 then publishNow()
            return
        end if
        if m.loading then
            c = msg.getData()
            ' Manual refresh of the same link while it is already downloading: nothing to do
            ' Ручное обновление той же ссылки, пока она уже качается, — ничего не делаем
            if c <> invalid and c.url = m.url and c.force = true then return
            m.pendingCmd = c
        else
            handleCmd(msg.getData())
        end if
    else if f = "detailKey" then
        answerDetail(msg.getData())
    else if f = "listReq" then
        answerList(msg.getData())
    else if f = "findStop" then
        m.findCancel = true
    else if f = "nextReq" then
        answerNext(msg.getData())
    else if f = "descReq" then
        answerDesc(msg.getData())
    else if f = "findReq" then
        if m.scanning then return      ' one search at a time / один поиск за раз
        answerFind(msg.getData())
    else if f = "atReq" then
        answerAt(msg.getData())
    end if
end sub

' 1.6.0: guide shift of channels. All times given to the scene are shifted (real broadcast
' time); times coming from the scene are turned back to the file's time.
' 1.6.0: сдвиг программы каналов. Все времена для сцены — со сдвигом (настоящее время эфира);
' времена от сцены переводятся обратно во время файла.
sub setShift(map as dynamic)
    m.shift = {}
    if map <> invalid then m.shift = map
end sub

function shOf(key as string) as integer
    v = m.shift[key]
    if v = invalid then return 0
    return v
end function

' 1.6.0: the programme on air at time t (full-screen seek): { key, t, id } -> { key, t, id, item }
' 1.6.0: передача в момент t (перемотка на полном экране)
sub answerAt(q as dynamic)
    if q = invalid or q.key = invalid then return
    ans = { key: q.key, t: q.t, id: q.id, item: invalid }
    fid = m.keyToFile[q.key]
    if fid <> invalid then
        pr = m.progs[fid]
        sh = shOf(q.key)
        tr = q.t - sh
        if pr <> invalid then
            for k = 0 to pr.s.Count() - 1
                if pr.s[k] <= tr and tr < pr.e[k] then
                    ans.item = { s: pr.s[k] + sh, e: pr.e[k] + sh, t: pr.t[k] }
                    exit for
                end if
            end for
        end if
    end if
    m.top.atAns = ans
end sub

' Between chunks: answer the scene without waiting for the whole file
' Между кусками: отвечаем сцене, не дожидаясь всего файла
sub serviceRequests()
    while true
        msg = m.port.GetMessage()
        if msg = invalid then return
        if type(msg) = "roSGNodeEvent" then handleEvent(msg)
    end while
end sub

sub handleCmd(c as dynamic)
    if c = invalid or c.action <> "load" then return
    m.keys = c.keys
    if m.keys = invalid then m.keys = {}
    setShift(c.shift)
    m.depth = c.depth
    if m.depth = invalid then m.depth = {}
    m.url = c.url
    if m.url = invalid then m.url = ""
    if m.url = "" then
        dbg("EPG", "no TV guide link in the playlist")
        clearData()
        m.curUrl = ""
        setStatus("nourl", "")
        return
    end if
    ' Another link: the old programme does not belong to it / Другая ссылка — старая программа не подходит
    if m.url <> m.curUrl then clearData()
    m.curUrl = m.url
    if c.force <> true and m.loadedAt > 0 then
        ' Same link, programme already in memory (the playlist was refreshed): only re-map
        ' Та же ссылка, программа уже в памяти (обновился плейлист): только пересопоставить
        remap()
        dbg("EPG", "re-mapped with the playlist; channels with guide " + countWithGuide().ToStr() + " of " + m.keys.Count().ToStr())
        m.lastMinute = -1
        publishNow()
        setStatus("ready", "")
        checkBack()
        return
    end if
    if c.force <> true and loadFromCache() then
        checkBack()
        return
    end if
    loadFromNetwork()
end sub

' 1.5.0: a deeper archive than the programme in memory (setting changed): download again in the background
' 1.5.0: архив глубже, чем программа в памяти (поменяли настройку): скачать заново в фоне
sub checkBack()
    need = epgMaxBack(m.depth)
    if m.loadedAt > 0 and need > m.loadedBack then
        dbg("EPG", "archive depth " + Int(need / 86400).ToStr() + " days, the programme keeps " + Int(m.loadedBack / 86400).ToStr() + ": download again")
        m.nextLoad = CreateObject("roDateTime").AsSeconds() + 5
    end if
end sub

' Playlist keys -> file channels using the ids/names kept from the last load
' Ключи плейлиста -> каналы файла по id/названиям, сохранённым от последней загрузки
sub remap()
    epgParseBegin(m.keys, m.depth)
    for each fid in m.fileIdList
        m.ep.fileIds[fid] = true
    end for
    m.ep.fileNames = m.fileNames
    epgBuildKeyMap()
    m.keyToFile = m.ep.keyToFile
    m.ep = invalid
end sub

' A command for another playlist came during the download: stop it
' Во время загрузки пришла команда для другого плейлиста — прекращаем
function loadAborted() as boolean
    c = m.pendingCmd
    if c = invalid or c.url = m.url then return false
    dbg("EPG", "download stopped: another playlist")
    m.loading = false
    if CreateObject("roFileSystem").Exists("cachefs:/epg_download.xml") then DeleteFile("cachefs:/epg_download.xml")
    return true
end function

sub clearData()
    m.progs = {}
    m.keyToFile = {}
    m.loadedAt = 0
    m.nextLoad = 0
    m.top.nowMap = {}
end sub

sub setStatus(state as string, err as string)
    upd = ""
    if m.loadedAt > 0 then
        dt = CreateObject("roDateTime")
        dt.FromSeconds(m.loadedAt)
        dt.ToLocalTime()
        upd = epgPad(dt.GetHours()) + ":" + epgPad(dt.GetMinutes())
    end if
    m.top.status = { state: state, channels: countWithGuide(), updated: upd, error: err, loadedAt: m.loadedAt, refreshing: (m.loading and m.hadOld), prog: m.progText }
end sub

function countWithGuide() as integer
    n = 0
    for each key in m.keyToFile
        if m.progs.DoesExist(m.keyToFile[key]) then n = n + 1
    end for
    return n
end function

' ---------- saved copy / сохранённая копия ----------

function cacheFile() as string
    return "cachefs:/epg.json"
end function

' FormatJson with &h0001: Cyrillic is written as is; by default every letter became \uXXXX
' (6 bytes instead of 2), the 1.3.1 copy was about 3 times bigger than needed.
' FormatJson с &h0001: кириллица как есть; по умолчанию каждая буква становилась \uXXXX.
' Compact copy (v2): times are offsets from "base" (start = s - base, length = e - s),
' descriptions are kept only for programmes around now (−3 h … +12 h). The old copy is
' deleted before writing: in 1.3.1 a full copy did not fit into cachefs: and Roku cleared
' the whole cachefs: of the app (the playlist copy too).
' Компактная копия (v2): время — смещения от base (начало = s − base, длина = e − s),
' описания — только у передач около «сейчас» (−3 ч … +12 ч). Старая копия удаляется перед
' записью: в 1.3.1 полная копия не помещалась в cachefs:, и Roku очищал весь cachefs:
' приложения (вместе с копией плейлиста).
' 1.3.3: the copy is split into parts of ~25 000 programmes (3–4 MB each): ReadAsciiFile
' refused the single 20 MB file ("file is too big"). epg.json is a small index.
' 1.3.3: копия разбита на части по ~25 000 передач (3–4 МБ): ReadAsciiFile не читал
' один файл в 20 МБ («file is too big»). epg.json — маленький оглавление.
function partFile(i as integer) as string
    return "cachefs:/epg_" + i.ToStr() + ".json"
end function

sub deleteCopy()
    fs = CreateObject("roFileSystem")
    if fs.Exists(cacheFile()) then DeleteFile(cacheFile())
    for i = 0 to 39
        if fs.Exists(partFile(i)) then DeleteFile(partFile(i))
    end for
end sub

function loadFromCache() as boolean
    t0 = CreateObject("roTimespan")
    fs = CreateObject("roFileSystem")
    if not fs.Exists(cacheFile()) then return false
    idx = ParseJson(ReadAsciiFile(cacheFile()))
    ' v4 (1.5.0): older days of archive channels, descriptions only for now + next
    ' v4 (1.5.0): старые дни у каналов с архивом, описания — только у текущей и следующей
    if idx = invalid or idx.url <> m.url or idx.v <> 4 or idx.parts = invalid then return false
    now = CreateObject("roDateTime").AsSeconds()
    age = now - idx.loadedAt
    if age >= m.cfg.epgMaxAgeSec then
        dbg("EPG", "saved copy is older than " + Int(m.cfg.epgMaxAgeSec / 3600).ToStr() + " h, not used")
        return false
    end if
    ' Expand offsets back to seconds / Смещения обратно в секунды
    base = idx.base
    progs = {}
    for p = 0 to idx.parts - 1
        if not fs.Exists(partFile(p)) then
            dbg("EPG", "saved copy part " + p.ToStr() + " is missing")
            return false
        end if
        part = ParseJson(ReadAsciiFile(partFile(p)))
        if part = invalid then
            dbg("EPG", "saved copy part " + p.ToStr() + " is not readable")
            return false
        end if
        for each fid in part
            c = part[fid]
            pr = { s: [], e: [], t: c.t, d: c.d, o: c.o }
        if pr.o = invalid then pr.o = []
            n = c.s.Count()
            for i = 0 to n - 1
                st = base + c.s[i]
                pr.s.push(st)
                pr.e.push(st + c.l[i])
            end for
            progs[fid] = pr
        end for
        part = invalid
    end for
    m.progs = progs
    m.loadedAt = idx.loadedAt
    m.fileIdList = idx.ids
    m.fileNames = idx.names
    m.rangesOk = (idx.ranges = true)
    m.chanPos = idx.chanPos
    if m.chanPos = invalid then m.chanPos = {}
    m.loadedBack = 86400
    if idx.back <> invalid then m.loadedBack = idx.back
    m.descTried = {}
    m.fileSize = 0
    if idx.size <> invalid then m.fileSize = idx.size
    ' Older than the refresh period: shown now, fresh file in the background (next loop pass)
    ' Старше срока обновления: показываем сейчас, свежий файл — в фоне (следующий проход цикла)
    m.nextLoad = m.loadedAt + m.cfg.epgRefreshSec
    if m.nextLoad <= now then m.nextLoad = now + 5
    dbg("EPG", "saved copy is " + Int(age / 60).ToStr() + " min old; next download in " + Int((m.nextLoad - now) / 60).ToStr() + " min")
    ' Re-map with the current playlist / Пересопоставляем с текущим плейлистом
    remap()
    dbg("EPG", "saved copy read (" + idx.parts.ToStr() + " parts) in " + t0.TotalMilliseconds().ToStr() + " ms; channels with guide " + countWithGuide().ToStr() + " of " + m.keys.Count().ToStr())
    m.lastMinute = -1
    publishNow()
    setStatus("ready", "")
    return true
end function

sub saveCache(ids as object, names as object)
    t0 = CreateObject("roTimespan")
    fs = CreateObject("roFileSystem")
    ' Free the space of the old copy first / Сначала освобождаем место старой копии
    deleteCopy()
    idList = []
    for each fid in ids
        idList.push(fid)
    end for
    now = CreateObject("roDateTime").AsSeconds()
    base = now - 26 * 3600
    dLo = now - 3 * 3600
    dHi = now + 12 * 3600
    parts = 0
    total = 0
    ok = true
    part = {}
    inPart = 0
    for each fid in m.progs
        pr = m.progs[fid]
        c = { s: [], l: [], t: pr.t, d: [], o: pr.o }
        n = pr.s.Count()
        for i = 0 to n - 1
            c.s.push(pr.s[i] - base)
            c.l.push(pr.e[i] - pr.s[i])
            if pr.e[i] > dLo and pr.s[i] < dHi then c.d.push(pr.d[i]) else c.d.push("")
        end for
        part[fid] = c
        inPart = inPart + n
        if inPart >= 25000 then
            ok = ok and writePart(parts, part, fs)
            parts = parts + 1
            part = {}
            inPart = 0
        end if
    end for
    if inPart > 0 and ok then
        ok = writePart(parts, part, fs)
        parts = parts + 1
    end if
    if ok then
        ok = WriteAsciiFile(cacheFile(), FormatJson({ v: 4, back: m.loadedBack, url: m.url, loadedAt: m.loadedAt, base: base, parts: parts, ids: idList, names: names, ranges: m.rangesOk, chanPos: m.chanPos, size: m.fileSize }, &h0001))
    end if
    for p = 0 to parts - 1
        st = fs.Stat(partFile(p))
        if st <> invalid and st.size <> invalid then total = total + st.size
    end for
    if not ok then deleteCopy()
    dbg("EPG", "saved copy written=" + ok.ToStr() + ", " + parts.ToStr() + " parts, " + Int(total / 1024).ToStr() + " KB on disk, in " + t0.TotalMilliseconds().ToStr() + " ms")
end sub

function writePart(i as integer, part as object, fs as object) as boolean
    ok = WriteAsciiFile(partFile(i), FormatJson(part, &h0001))
    if not ok then dbg("ERR", "saved copy part " + i.ToStr() + " not written")
    return ok
end function

' ---------- download + parse / загрузка и разбор ----------

sub loadFromNetwork()
    ' The old programme stays on screen until the new one is ready
    ' Старая программа остаётся на экране, пока не готова новая
    m.hadOld = m.loadedAt > 0
    m.nextLoad = 0
    if not m.hadOld then
        clearData()
        setStatus("loading", "")
    end if
    m.loading = true
    m.partialAt = 0
    t0 = CreateObject("roTimespan")
    dt = CreateObject("roDateTime")
    dt.ToLocalTime()
    nTvg = 0
    for each key in m.keys
        if key.Left(2) <> "n:" then nTvg = nTvg + 1
    end for
    dbg("EPG", "TV time " + dt.ToISOString() + "; playlist channels " + m.keys.Count().ToStr() + ", with tvg-id " + nTvg.ToStr())
    dbg("EPG", "loading " + maskUrl(m.url))

    head = headRequest(m.url)
    dbg("EPG", "answer HTTP " + head.code.ToStr() + "; type " + head.ctype + ", size " + head.size.ToStr() + ", encoding " + head.enc + ", ranges " + head.ranges)
    m.rangesOk = (head.ranges = "bytes")
    newSize = head.size
    if head.code < 200 or head.code >= 400 then
        failLoad("http " + head.code.ToStr())
        return
    end if
    low = LCase(m.url)
    qp = low.Instr("?")
    if qp >= 0 then low = low.Left(qp)
    if low.EndsWith(".gz") or head.ctype.Instr("gzip") >= 0 then
        ' Roku cannot unpack a gzip file / Roku не умеет распаковать gzip-файл
        failLoad("gzip")
        return
    end if

    epgParseBegin(m.keys, m.depth)
    m.progText = ""
    chunkSize = m.cfg.epgChunkBytes
    ok = true
    if head.ranges = "bytes" and head.size > 0 then
        ok = readByRanges(head.size, chunkSize, t0)
    else
        ok = readViaFile(head.size, chunkSize, t0)
    end if
    if not ok then
        m.ep = invalid
        m.loading = false
        return
    end if
    epgParseFinish()

    ep = m.ep
    m.progs = ep.progs
    m.keyToFile = ep.keyToFile
    m.loadedAt = CreateObject("roDateTime").AsSeconds()
    m.loadedBack = epgMaxBack(m.depth)
    m.descTried = {}
    m.progText = ""
    dbg("EPG", Int(head.size / 1048576).ToStr() + " MB in " + t0.TotalMilliseconds().ToStr() + " ms; file channels " + ep.fileIds.Count().ToStr() + ", matched by id " + ep.byId.ToStr() + ", by name " + ep.byName.ToStr() + "; programmes " + ep.total.ToStr() + ", kept " + ep.kept.ToStr() + "; channels with guide " + countWithGuide().ToStr() + " of " + m.keys.Count().ToStr())
    dbg("EPG", "dropped: channel not in playlist " + ep.dropChan.ToStr() + ", outside the window " + ep.dropWindow.ToStr() + ", bad time " + ep.dropTime.ToStr())
    dbg("EPG", "file programmes " + ep.minDate + " .. " + ep.maxDate + " (window " + epgStamp(ep.winLo) + " .. " + epgStamp(ep.winHi) + " UTC)")
    if m.keys.Count() > 0 and (ep.byId + ep.byName) * 2 < m.keys.Count() then
        logIdSamples(ep)
    end if
    ids = ep.fileIds
    names = ep.fileNames
    m.chanPos = ep.chanPos
    m.fileSize = newSize
    m.ep = invalid
    m.fileIdList = []
    for each fid in ids
        m.fileIdList.push(fid)
    end for
    m.fileNames = names
    saveCache(ids, names)
    logMemory()
    m.loading = false
    m.nextLoad = m.loadedAt + m.cfg.epgRefreshSec
    m.lastMinute = -1
    publishNow()
    setStatus("ready", "")
end sub

' First load (no old programme): publish what is parsed so far, every 20 MB
' Первая загрузка (старой программы нет): публикуем уже разобранное каждые 20 МБ
sub publishPartial()
    if m.hadOld or m.ep = invalid or not m.ep.channelsDone then return
    m.progs = m.ep.progs
    m.keyToFile = m.ep.keyToFile
    m.lastMinute = -1
    publishNow()
    setStatus("loading", "")
end sub

' App memory use after the guide is loaded / Память приложения после загрузки программы
sub logMemory()
    mon = CreateObject("roAppMemoryMonitor")
    if mon <> invalid and FindMemberFunction(mon, "GetMemoryLimitPercent") <> invalid then
        dbg("MEM", "app memory used " + mon.GetMemoryLimitPercent().ToStr() + "% of the limit")
    end if
end sub

sub failLoad(why as string)
    m.loading = false
    if m.hadOld then
        ' Keep the old programme, try again in 30 minutes / Оставляем старую, повтор через 30 минут
        dbg("ERR", "EPG refresh failed: " + why + "; the old programme stays, retry in 30 min")
        m.nextLoad = CreateObject("roDateTime").AsSeconds() + 1800
        setStatus("ready", "")
        return
    end if
    dbg("ERR", "EPG not loaded: " + why)
    clearData()
    setStatus("error", why)
end sub

' Less than half matched: show examples to compare / Совпало меньше половины: примеры для сравнения
sub logIdSamples(ep as object)
    a = []
    for each fid in ep.fileIds
        a.push(fid)
        if a.Count() >= 5 then exit for
    end for
    b = []
    for each key in m.keys
        b.push(key)
        if b.Count() >= 5 then exit for
    end for
    dbg("EPG", "ids in file: " + a.Join(", ") + " | in playlist: " + b.Join(", "))
end sub

function newRequest(url as string) as object
    req = CreateObject("roUrlTransfer")
    req.SetUrl(url)
    req.SetCertificatesFile("common:/certs/ca-bundle.crt")
    req.EnableEncodings(true)
    req.AddHeader("Cache-Control", "no-cache")
    return req
end function

function headRequest(url as string) as object
    res = { code: 0, ctype: "", size: 0, enc: "-", ranges: "" }
    port = CreateObject("roMessagePort")
    req = newRequest(url)
    req.SetMessagePort(port)
    if not req.AsyncHead() then return res
    msg = wait(30000, port)
    if type(msg) <> "roUrlEvent" then
        req.AsyncCancel()
        return res
    end if
    res.code = msg.GetResponseCode()
    h = msg.GetResponseHeaders()
    if h <> invalid then
        if h["content-type"] <> invalid then res.ctype = LCase(h["content-type"])
        if h["content-length"] <> invalid then res.size = h["content-length"].ToInt()
        if h["content-encoding"] <> invalid then res.enc = h["content-encoding"]
        if h["accept-ranges"] <> invalid then res.ranges = LCase(h["accept-ranges"])
    end if
    return res
end function

' Server supports Range: read the file from the network piece by piece
' Сервер умеет Range: читаем файл из сети кусками
function readByRanges(size as integer, chunkSize as integer, t0 as object) as boolean
    port = CreateObject("roMessagePort")
    offset = 0
    nextLog = 20 * 1048576
    first = true
    while offset < size
        if t0.TotalSeconds() > m.cfg.epgTimeoutSec then
            failLoad("timeout")
            return false
        end if
        last = offset + chunkSize - 1
        if last >= size - 1 then last = size - 1
        ' 1.5.1: a piece that did not come is asked again (up to 3 times); in 1.5.0 one slow piece
        ' threw away a 6-minute download
        ' 1.5.1: кусок, который не пришёл, просим снова (до 3 раз); в 1.5.0 один медленный кусок
        ' выбрасывал всю 6-минутную загрузку
        tries = 0
        while true
            tries = tries + 1
            why = ""
            req = newRequest(m.url)
            req.SetMessagePort(port)
            req.AddHeader("Range", "bytes=" + offset.ToStr() + "-" + last.ToStr())
            msg = invalid
            if req.AsyncGetToString() then msg = wait(60000, port)
            if type(msg) <> "roUrlEvent" then
                req.AsyncCancel()
                why = "timeout"
            else
                code = msg.GetResponseCode()
                if code = 206 or (code = 200 and offset = 0 and last = size - 1) then exit while
                why = "range http " + code.ToStr()
            end if
            if tries >= 3 then
                failLoad(why)
                return false
            end if
            dbg("EPG", "piece at " + Int(offset / 1048576).ToStr() + " MB: " + why + ", asking again (" + tries.ToStr() + "/2)")
            serviceRequests()
        end while
        text = msg.GetString()
        if first then
            logFileStart(text)
            first = false
        end if
        offset = last + 1
        epgParseChunk(text, offset >= size)
        text = ""
        if offset >= nextLog then
            logProgress(offset, t0)
            publishPartial()
            nextLog = nextLog + 20 * 1048576
        end if
        showProgress(offset, size)
        serviceRequests()
        if loadAborted() then return false
    end while
    return true
end function

' 1.5.0: "60/190" MB for the Settings row (every 10 MB) / МБ для строки Настроек (каждые 10 МБ)
sub showProgress(offset as integer, size as integer)
    t = Int(offset / 1048576).ToStr() + "/" + Int(size / 1048576).ToStr()
    if Int(offset / 10485760) = Int((offset - 1) / 10485760) and m.progText <> "" then return
    m.progText = t
    if m.hadOld then setStatus("ready", "") else setStatus("loading", "")
end sub

' No Range: save the file to cachefs: and read it from there piece by piece
' Нет Range: сохраняем файл в cachefs: и читаем оттуда кусками
function readViaFile(size as integer, chunkSize as integer, t0 as object) as boolean
    path = "cachefs:/epg_download.xml"
    port = CreateObject("roMessagePort")
    req = newRequest(m.url)
    req.SetMessagePort(port)
    if not req.AsyncGetToFile(path) then
        failLoad("file")
        return false
    end if
    msg = wait(m.cfg.epgTimeoutSec * 1000, port)
    if type(msg) <> "roUrlEvent" then
        req.AsyncCancel()
        DeleteFile(path)
        failLoad("timeout")
        return false
    end if
    if msg.GetResponseCode() <> 200 then
        DeleteFile(path)
        failLoad("http " + msg.GetResponseCode().ToStr())
        return false
    end if
    fs = CreateObject("roFileSystem")
    st = fs.Stat(path)
    if st = invalid or st.size = invalid then
        failLoad("file too large for the device")
        return false
    end if
    size = st.size
    dbg("EPG", "downloaded to file " + Int(size / 1048576).ToStr() + " MB in " + t0.TotalMilliseconds().ToStr() + " ms")
    ba = CreateObject("roByteArray")
    offset = 0
    nextLog = 20 * 1048576
    while offset < size
        n = chunkSize
        if offset + n > size then n = size - offset
        ba.ReadFile(path, offset, n)
        text = ba.ToAsciiString()
        if offset = 0 then logFileStart(text)
        offset = offset + n
        epgParseChunk(text, offset >= size)
        text = ""
        if offset >= nextLog then
            logProgress(offset, t0)
            publishPartial()
            nextLog = nextLog + 20 * 1048576
        end if
        showProgress(offset, size)
        serviceRequests()
        if loadAborted() then return false
    end while
    DeleteFile(path)
    return true
end function

sub logFileStart(text as string)
    s = text.Left(200).Replace(Chr(10), " ").Replace(Chr(13), " ")
    dbg("EPG", "file start: " + s)
end sub

sub logProgress(offset as integer, t0 as object)
    ep = m.ep
    dbg("EPG", "... " + Int(offset / 1048576).ToStr() + " MB in " + t0.TotalMilliseconds().ToStr() + " ms; programmes " + ep.total.ToStr() + ", kept " + ep.kept.ToStr())
end sub

' ---------- answers to the scene / ответы сцене ----------

' Index of the programme on air, or of the next one if none / Передача в эфире или следующая
function currentIndex(pr as object, now as integer) as integer
    n = pr.s.Count()
    for i = 0 to n - 1
        if pr.e[i] > now then
            return i
        end if
    end for
    return -1
end function

sub publishNow()
    now = CreateObject("roDateTime").AsSeconds()
    m.lastMinute = now \ 60
    map = {}
    for each key in m.keyToFile
        pr = m.progs[m.keyToFile[key]]
        if pr <> invalid then
            sh = shOf(key)
            i = currentIndex(pr, now - sh)
            if i >= 0 and pr.s[i] <= now - sh then
                map[key] = (pr.s[i] + sh).ToStr() + "|" + (pr.e[i] + sh).ToStr() + "|" + pr.t[i]
            end if
        end if
    end for
    m.top.nowMap = map
end sub

' Programmes of one channel that end after "from" (0 = the last 24 h) up to tomorrow.
' more = older programmes are kept too (the "Load more" row of the list, 1.5.0).
' Передачи канала, закончившиеся после from (0 — последние сутки), до завтра.
' more — есть и более старые (строка «Загрузить ещё», 1.5.0).
sub answerList(q as dynamic)
    if q = invalid or q.key = invalid or q.key = "" then return
    key = q.key
    from = 0
    if q.from <> invalid then from = q.from
    if from <= 0 then from = CreateObject("roDateTime").AsSeconds() - 86400
    items = []
    more = false
    sh = shOf(key)
    fid = m.keyToFile[key]
    if fid <> invalid then
        pr = m.progs[fid]
        if pr <> invalid then
            for k = 0 to pr.s.Count() - 1
                if pr.e[k] + sh <= from then
                    more = true
                else
                    items.push({ s: pr.s[k] + sh, e: pr.e[k] + sh, t: pr.t[k], d: pr.d[k] })
                end if
            end for
        end if
    end if
    m.top.list = { key: key, from: from, more: more, items: items }
end sub

' 1.5.0: the programme that starts when the archive programme ends / передача после архивной
sub answerNext(q as dynamic)
    if q = invalid or q.key = invalid then return
    ans = { key: q.key, s: q.s, item: invalid }
    sh = shOf(q.key)
    fid = m.keyToFile[q.key]
    if fid <> invalid then
        pr = m.progs[fid]
        if pr <> invalid then
            for k = 0 to pr.s.Count() - 1
                if pr.s[k] + sh >= q.s - 60 then
                    ans.item = { s: pr.s[k] + sh, e: pr.e[k] + sh, t: pr.t[k] }
                    exit for
                end if
            end for
        end if
    end if
    m.top.nextAns = ans
end sub

sub answerDetail(key as dynamic)
    if key = invalid or key = "" then return
    items = []
    fid = m.keyToFile[key]
    if fid <> invalid then
        pr = m.progs[fid]
        if pr <> invalid then
            sh = shOf(key)
            now = CreateObject("roDateTime").AsSeconds()
            i = currentIndex(pr, now - sh)
            if i >= 0 then
                last = i + 8
                if last > pr.s.Count() - 1 then last = pr.s.Count() - 1
                for k = i to last
                    items.push({ s: pr.s[k] + sh, e: pr.e[k] + sh, t: pr.t[k], d: pr.d[k] })
                end for
            end if
        end if
    end if
    m.top.detail = { key: key, items: items, known: (fid <> invalid) }
end sub

' ---------- full description on request (1.3.4) / полное описание по запросу ----------
' The place of the programme in the file is known from parsing: ask the server for ~16 KB
' around it (HTTP Range), check that it is the same programme (start time and title)
' and take the whole <desc>. Otherwise: the short text from memory.
' Место передачи в файле известно с разбора: просим у сервера ~16 КБ вокруг (HTTP Range),
' проверяем, что это та же передача (время начала и название), берём весь <desc>.
' Иначе — короткий текст из памяти.
sub answerDesc(q as dynamic)
    if q = invalid or q.key = invalid then return
    ans = { key: q.key, s: q.s, d: "", src: "memory", why: "" }
    fid = m.keyToFile[q.key]
    pr = invalid
    if fid <> invalid then pr = m.progs[fid]
    rs = q.s - shOf(q.key)      ' 1.6.0: time in the file / время в файле
    k = -1
    if pr <> invalid then
        for i = 0 to pr.s.Count() - 1
            if pr.s[i] = rs then
                k = i
                exit for
            end if
        end for
    end if
    if k < 0 then
        ans.why = "programme not found"
        m.top.descAns = ans
        return
    end if
    ans.d = pr.d[k]
    ' 1.5.0: the column under the video asks by itself; a failed programme is not asked again
    ' 1.5.0: колонка под видео спрашивает сама; неудачную передачу больше не спрашиваем
    tk = fid + "|" + rs.ToStr()
    if q.DoesExist("auto") and (ans.d <> "" or m.descTried.DoesExist(tk)) then
        m.top.descAns = ans
        return
    end if
    m.descTried[tk] = true
    o = -1
    if pr.o <> invalid and k < pr.o.Count() then o = pr.o[k]
    if not m.rangesOk then
        ans.why = "server gives no byte ranges"
    else if o < 0 then
        ans.why = "no place in the file"
    else
        full = fetchDesc(o, rs, pr.t[k], fid)
        if full.ok then
            ans.d = full.d
            ans.src = "network"
            ' Keep the short text in memory: the column and the rows get it next time
            ' Краткий текст остаётся в памяти: в следующий раз колонка получит его сразу
            sd = full.d
            if sd.Len() > 200 then sd = sd.Left(197) + "..."
            pr.d[k] = sd
        else
            ans.why = full.why
        end if
    end if
    m.top.descAns = ans
end sub

' 1.3.7: the provider rebuilds the file every few hours and programmes move. If the programme
' is not at its place, it is searched for: every chunk shows programmes whose old places are
' known (the shift is taken from them) and tells whether the target is before or after
' (channels keep their order in the file, programmes go by time). Up to 10 requests / 6 s.
' 1.3.7: провайдер пересобирает файл каждые несколько часов, передачи сдвигаются. Если передачи
' нет на месте — ищем: в каждом куске видны передачи, чьи старые места известны (по ним берём
' сдвиг), и понятно, раньше цель или позже (порядок каналов в файле сохраняется, передачи идут
' по времени). До 10 запросов / 6 с.
function fetchDesc(o as integer, s as integer, title as string, fid as string) as object
    t0 = CreateObject("roTimespan")
    lo = 0
    hi = -1
    if m.fileSize > 0 then hi = m.fileSize + m.fileSize \ 3 + 1048576
    guess = o
    rankT = m.chanPos[fid]
    tries = 0
    while tries < 10 and t0.TotalMilliseconds() < 6000
        tries = tries + 1
        a = guess - 2048
        if a < lo then a = lo
        if a < 0 then a = 0
        b = a + 18431
        r = rangeGet(a, b)
        if r.total > 0 and (hi < 0 or hi > r.total) then hi = r.total
        if r.code = 416 then
            ' Beyond the end of the (now shorter) file / За концом файла (он стал короче)
            if hi < 0 or hi > a then hi = a
            guess = lo + (hi - lo) \ 2
        else if r.code <> 206 then
            return { ok: false, why: r.why }
        else
            text = r.text
            from = 0
            delta = invalid
            before = false
            after = false
            n = 0
            sMin = 0
            sMax = 0
            sN = 0
            nearPs = 0
            nearAt = 0
            while true
                p = text.Instr(from, "<programme")
                if p < 0 then exit while
                e = text.Instr(p, "</programme>")
                if e < 0 then exit while
                piece = text.Mid(p, e - p)
                from = e + 12
                te = piece.Instr(">")
                if te > 0 then
                    head = piece.Left(te)
                    cid = epgAttr(head, "channel")
                    st = epgAttr(head, "start")
                    ps = -1
                    if st.Len() >= 14 then ps = epgToEpoch(st.Left(14), st.Mid(14).Trim())
                    n = n + 1
                    if cid = fid and ps = s and epgTag(piece, "title", te) = title then
                        d = epgTag(piece, "desc", te)
                        dbg("EPG", "full description from the file in " + t0.TotalMilliseconds().ToStr() + " ms, " + tries.ToStr() + " request(s), " + d.Len().ToStr() + " chars")
                        return { ok: true, d: d }
                    end if
                    if cid = fid then
                        if ps < s then before = true else after = true
                        ' Same channel: remember the spread and the nearest one / Тот же канал: разброс и ближайшая
                        sN = sN + 1
                        if sMin = 0 or ps < sMin then sMin = ps
                        if ps > sMax then sMax = ps
                        if nearPs = 0 or Abs(ps - s) < Abs(nearPs - s) then
                            nearPs = ps
                            nearAt = a + Int(p / text.Len() * 18432)
                        end if
                    else if rankT <> invalid and m.chanPos[cid] <> invalid then
                        if m.chanPos[cid] < rankT then before = true else after = true
                    end if
                    if delta = invalid then
                        kp = m.progs[cid]
                        if kp <> invalid and kp.o <> invalid then
                            for i = 0 to kp.s.Count() - 1
                                if kp.s[i] = ps then
                                    if i < kp.o.Count() then delta = a + descBytes(text.Left(p)) - kp.o[i]
                                    exit for
                                end if
                            end for
                        end if
                    end if
                end if
            end while
            if before and after then return { ok: false, why: "programme is not in the file any more" }
            if n = 0 and a < 2097152 then
                before = true      ' still the <channel> section / ещё раздел каналов
            else if n = 0 then
                after = true       ' empty chunk: beyond the data / пустой кусок — за концом данных
            end if
            if before then lo = b - 4096
            if after and (hi < 0 or hi > a + 4096) then hi = a + 4096
            g = -1
            if delta <> invalid then g = o + delta
            ' Same channel but no neighbours with a known place: estimate by time
            ' Тот же канал, но соседей с известным местом нет: прикидываем по времени
            if g < 0 and sN >= 2 and sMax > sMin then
                g = Int(nearAt + (s - nearPs) / ((sMax - sMin) / (sN - 1)) * (18432 / n))
            end if
            if g >= 0 and (g < a or g > b) and g >= lo and (hi < 0 or g < hi) then
                guess = g
            else if hi >= 0 then
                if hi - lo < 4096 then return { ok: false, why: "programme not found in the file" }
                guess = lo + (hi - lo) \ 2
            else
                return { ok: false, why: "file changed (no way to search)" }
            end if
        end if
    end while
    return { ok: false, why: "not found in " + tries.ToStr() + " requests" }
end function

function descBytes(t as string) as integer
    ba = CreateObject("roByteArray")
    ba.FromAsciiString(t)
    return ba.Count()
end function

' One piece of the file / Один кусок файла: { code, text, total, why }
function rangeGet(a as integer, b as integer, waitMs = 4000 as integer) as object
    res = { code: 0, text: "", total: 0, why: "network" }
    port = CreateObject("roMessagePort")
    req = newRequest(m.url)
    req.SetMessagePort(port)
    req.AddHeader("Range", "bytes=" + a.ToStr() + "-" + b.ToStr())
    if not req.AsyncGetToString() then return res
    msg = wait(waitMs, port)
    if type(msg) <> "roUrlEvent" then
        req.AsyncCancel()
        res.why = "no answer in " + Int(waitMs / 1000).ToStr() + " s"
        return res
    end if
    res.code = msg.GetResponseCode()
    res.why = "http " + res.code.ToStr()
    res.text = msg.GetString()
    h = msg.GetResponseHeaders()
    if h <> invalid and h["content-range"] <> invalid then
        cr = h["content-range"]
        sl = cr.Instr("/")
        if sl >= 0 then res.total = cr.Mid(sl + 1).ToInt()
    end if
    return res
end function

' ---------- programme search (1.4.0) / поиск передач ----------
' Titles of the allowed channels are checked with the regex from buildFindRegex.
' 1.5.0: keys = { channelKey: days back } (1 day, 3 days or the archive depth of the channel);
' descriptions are searched in the whole file over the network (scanDesc), with a stop.
' Up to 300 results: the nearest to "now" are kept, then sorted:
' past (by time), on air, future (by time).
' Названия разрешённых каналов проверяются шаблоном из buildFindRegex.
' 1.5.0: keys — сколько дней назад искать у канала; описания ищутся по всему файлу через сеть
' (scanDesc), с остановкой. До 300 результатов: остаются ближайшие к «сейчас», затем порядок:
' прошедшие (по времени), в эфире, будущие (по времени).
sub answerFind(q as dynamic)
    if q = invalid or q.q = invalid then return
    if q.kind = "relink" then
        answerRelink(q)
        return
    end if
    t0 = CreateObject("roTimespan")
    ans = { q: q.q, kind: q.kind, total: 0, items: [], err: "", stopped: false }
    rx = buildFindRegex(q.q)
    if rx = invalid or q.keys = invalid then
        m.top.findAns = ans
        return
    end if
    now = CreateObject("roDateTime").AsSeconds()
    ' File channel -> the earliest end to look at and the playlist key / канал файла -> граница и ключ
    lo = {}
    fkey = {}
    for each key in q.keys
        fid = m.keyToFile[key]
        if fid <> invalid then
            d = q.keys[key]
            if type(d) = "roBoolean" or type(d) = "Boolean" or d = invalid or d < 1 then d = 1
            b = now - d * 86400
            if lo[fid] = invalid or b < lo[fid] then
                lo[fid] = b
                fkey[fid] = key
            end if
        end if
    end for
    found = []
    total = 0
    checked = 0
    if q.kind = "desc" then
        r = scanDesc(rx, lo, fkey, now, found)
        total = r.total
        checked = r.checked
        ans.err = r.err
        ans.stopped = r.stopped
    else
        for each fid in lo
            pr = m.progs[fid]
            if pr <> invalid then
                b = lo[fid]
                for i = 0 to pr.t.Count() - 1
                    if pr.e[i] > b then
                        checked = checked + 1
                        if rx.IsMatch(pr.t[i]) then
                            total = total + 1
                            if found.Count() < 5000 then found.push(findItem(fkey[fid], pr.s[i], pr.e[i], pr.t[i], pr.d[i], now))
                        end if
                    end if
                end for
            end if
        end for
    end if
    if found.Count() > 300 then
        found.SortBy("dist")
        keep = []
        for i = 0 to 299
            keep.push(found[i])
        end for
        found = keep
    end if
    found.SortBy("ord")
    ans.total = total
    ans.items = found
    dbg("EPG", "search " + q.kind + ": " + total.ToStr() + " found of " + checked.ToStr() + " in " + t0.TotalMilliseconds().ToStr() + " ms" + iifs(ans.err <> "", ", error " + ans.err, "") + iifs(ans.stopped, ", stopped", ""))
    m.top.findAns = ans
end sub

' 1.6.0: description results after a refresh of the guide or a shift change: find every result
' in the guide by its time in the file and title -> { s, e, ok } with the current shift
' 1.6.0: результаты поиска в описаниях после обновления программы или смены сдвига: каждую
' передачу ищем в программе по времени в файле и названию -> { s, e, ok } с текущим сдвигом
sub answerRelink(q as object)
    out = []
    found = 0
    for each it in q.items
        sh = shOf(it.key)
        n = { s: it.r + sh, e: it.r + sh + 1800, ok: false }
        fid = m.keyToFile[it.key]
        pr = invalid
        if fid <> invalid then pr = m.progs[fid]
        if pr <> invalid then
            for k = 0 to pr.s.Count() - 1
                if pr.s[k] = it.r and pr.t[k] = it.t then
                    n = { s: pr.s[k] + sh, e: pr.e[k] + sh, ok: true }
                    found = found + 1
                    exit for
                end if
            end for
        end if
        out.push(n)
    end for
    dbg("EPG", "relink: " + found.ToStr() + " of " + out.Count().ToStr() + " still in the guide")
    m.top.findAns = { q: q.q, kind: "relink", total: out.Count(), items: out, err: "", stopped: false }
end sub

function iifs(c as boolean, a as string, b as string) as string
    if c then return a
    return b
end function

function findItem(key as string, s as integer, e as integer, t as string, d as string, now as integer) as object
    r = s               ' 1.6.0: time in the file / время в файле
    sh = shOf(key)
    s = s + sh
    e = e + sh
    cat = 2
    if e <= now then
        cat = 0
    else if s <= now then
        cat = 1
    end if
    dist = s - now
    if dist < 0 then dist = -dist
    if cat = 1 then dist = 0
    return { key: key, s: s, e: e, r: r, t: t, d: d, cat: cat, dist: dist, ord: cat * 10000000 + (s - now + 4000000) }
end function

' 1.5.0: descriptions are not kept in memory, so the file is read again over the network in
' 4 MB pieces. A piece without any match is skipped at once; otherwise its programmes of the
' allowed channels are checked. Progress goes to findProg; findStop stops the reading.
' 1.5.0: описаний в памяти нет, поэтому файл читается заново через сеть кусками по 4 МБ.
' Кусок без совпадений пропускается сразу; иначе проверяются его передачи разрешённых каналов.
' Ход — в findProg; findStop останавливает чтение.
function scanDesc(rx as object, lo as object, fkey as object, now as integer, found as object) as object
    r = { total: 0, checked: 0, err: "", stopped: false }
    if m.loading then
        r.err = "busy"
        return r
    end if
    if m.url = "" or not m.rangesOk then
        r.err = "noranges"
        return r
    end if
    head = headRequest(m.url)
    size = head.size
    if head.code < 200 or head.code >= 400 or size <= 0 then
        r.err = "network"
        return r
    end if
    m.scanning = true
    m.findCancel = false
    hi = now + 86400
    chunk = m.cfg.epgChunkBytes
    offset = 0
    carry = ""
    m.top.findProg = { mb: 0, total: Int(size / 1048576) }
    while offset < size
        serviceRequests()
        if m.findCancel then
            r.stopped = true
            exit while
        end if
        last = offset + chunk - 1
        if last >= size - 1 then last = size - 1
        g = rangeGet(offset, last, 60000)
        if g.code <> 206 and not (g.code = 200 and offset = 0) then
            r.err = "network"
            exit while
        end if
        text = carry + g.text
        g = invalid
        offset = last + 1
        isLast = (offset >= size)
        carry = ""
        if rx.IsMatch(text) then
            pieces = text.Split("</programme>")
            n = pieces.Count()
            upto = n - 1
            if isLast then upto = n
            for i = 0 to upto - 1
                piece = pieces[i]
                if rx.IsMatch(piece) then
                    p = piece.Instr("<programme")
                    te = -1
                    if p >= 0 then te = piece.Instr(p, ">")
                    if te > 0 then
                        hd = piece.Mid(p, te - p)
                        cid = epgAttr(hd, "channel")
                        b = lo[cid]
                        if b <> invalid then
                            r.checked = r.checked + 1
                            d = epgTag(piece, "desc", te)
                            if d <> "" and rx.IsMatch(d) then
                                st = epgAttr(hd, "start")
                                sp = epgAttr(hd, "stop")
                                if st.Len() >= 14 then
                                    offs = st.Mid(14).Trim()
                                    s = epgToEpoch(st.Left(14), offs)
                                    e = s + 1800
                                    if sp.Len() >= 14 then e = epgToEpoch(sp.Left(14), epgStopOffset(sp, offs))
                                    if s > 0 and e > b and s < hi then
                                        r.total = r.total + 1
                                        if d.Len() > 200 then d = d.Left(197) + "..."
                                        if found.Count() < 5000 then found.push(findItem(fkey[cid], s, e, epgTag(piece, "title", te), d, now))
                                    end if
                                end if
                            end if
                        end if
                    end if
                end if
            end for
            if not isLast then carry = pieces[n - 1]
            pieces = invalid
        else if not isLast then
            k = lastProgEnd(text)
            if k >= 0 then carry = text.Mid(k + 12) else carry = text.Right(65536)
        end if
        text = ""
        m.top.findProg = { mb: Int(offset / 1048576), total: Int(size / 1048576) }
    end while
    m.scanning = false
    return r
end function

' Position of the last "</programme>" (searched in the last 64 KB) / Место последнего «</programme>»
function lastProgEnd(text as string) as integer
    from = text.Len() - 65536
    if from < 0 then from = 0
    at = -1
    while true
        q = text.Instr(from, "</programme>")
        if q < 0 then exit while
        at = q
        from = q + 1
    end while
    return at
end function
