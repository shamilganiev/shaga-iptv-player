// ShaGa IPTV Player for Android — Epg.kt
// The TV guide (XMLTV), SPEC.md section 9: the file is read as a stream of bytes, only finished
// <channel> and <programme> elements are parsed, the tail waits for the next piece. Kept: the
// channels of the playlist, the window "-24 h ... +24 h", a short description (200 characters)
// and the byte place of each programme in the file (the full description is asked by HTTP Range).
// gzip (by ".gz" or the bytes 1F 8B) and the encoding from <?xml encoding="..."?> are supported.
// No Android code here.
// Программа передач (XMLTV), SPEC.md раздел 9: файл читается потоком байтов, разбираются только
// законченные <channel> и <programme>, хвост ждёт следующего куска. Хранится: каналы плейлиста,
// окно «−24 ч … +24 ч», короткое описание (200 символов) и байтовое место каждой передачи
// в файле (полное описание просим через HTTP Range). Поддержаны gzip (по «.gz» и байтам 1F 8B)
// и кодировка из <?xml encoding="..."?>. Кода Android здесь нет.
package com.shaga.player

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Calendar
import java.util.TimeZone
import java.util.zip.GZIPInputStream

// s, e = start and stop, ms UTC; d = short description; off = byte place in the file (-1 = none);
// cid = the channel id in the file.
// s, e = начало и конец, мс UTC; d = короткое описание; off = место в файле (-1 = нет);
// cid = id канала в файле.
// raw (1.6.0) = the same programme with the time of the file, when this one is shifted by the
// guide shift of the channel / та же передача со временем файла, если эта сдвинута
class Prog(val s: Long, val e: Long, val t: String, val d: String, val off: Long, val cid: String, val raw: Prog? = null) {
    fun file(): Prog = raw ?: this
}

class EpgStats {
    var bytes = 0L
    var epgChannels = 0
    var byId = 0
    var byName = 0
    var progs = 0
    var kept = 0
    var noChan = 0
    var badTime = 0
    var outWindow = 0
}

object EpgText {
    const val SHORT = 200

    // The key of a channel: tvg-id, without it the normalized name.
    // Ключ канала: tvg-id, а без него — нормализованное название.
    fun key(ch: Channel): String = if (ch.tvgId.isNotEmpty()) ch.tvgId else "n:" + norm(ch.name)

    private val NOT_KEY = Regex("[^a-zа-я0-9+]")

    fun norm(s: String): String = s.lowercase().replace('ё', 'е').replace(NOT_KEY, "")

    // The first real http(s) link of url-tvg; "only4;iptvx.one" and the like are not links.
    // Первая настоящая http(s)-ссылка из url-tvg; «only4;iptvx.one» и т. п. ссылками не считаются.
    fun pickUrl(raw: String): String {
        for (part in raw.split(Regex("[,;\\s]+"))) {
            val low = part.lowercase()
            if (low.startsWith("http://") || low.startsWith("https://")) return part
        }
        return ""
    }

    private val TIME = Regex("^(\\d{4})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})?\\s*([+-])?(\\d{2})?(\\d{2})?")

    // "20261107030000 +0300" -> ms UTC; 0 = not parsed / 0 = не разобрано
    fun parseTime(s: String): Long {
        val m = TIME.find(s.trim()) ?: return 0L
        val g = m.groupValues
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), if (g[6].isEmpty()) 0 else g[6].toInt())
        var ms = c.timeInMillis
        if (g[7].isNotEmpty() && g[8].isNotEmpty()) {
            val off = (g[8].toInt() * 60 + (if (g[9].isEmpty()) 0 else g[9].toInt())) * 60_000L
            ms -= if (g[7] == "-") -off else off
        }
        return ms
    }

    private val CDATA = Regex("<!\\[CDATA\\[([\\s\\S]*?)]]>")
    private val HEX = Regex("&#x([0-9a-fA-F]+);")
    private val DEC = Regex("&#(\\d+);")

    fun decode(s: String): String {
        var r = s
        if (r.contains("<![CDATA[")) r = r.replace(CDATA) { it.groupValues[1] }
        if (r.indexOf('&') >= 0) {
            r = r.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
            r = r.replace(HEX) { m -> m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value }
            r = r.replace(DEC) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value }
            r = r.replace("&amp;", "&")
        }
        return r.trim()
    }

    // An attribute of a start tag, in double or single quotes / Атрибут тега в двойных или одинарных кавычках
    fun attr(tag: String, name: String): String {
        var i = 0
        while (true) {
            i = tag.indexOf(name, i)
            if (i < 0) return ""
            val before = if (i == 0) ' ' else tag[i - 1]
            var j = i + name.length
            if (before.isWhitespace() || before == '<') {
                while (j < tag.length && tag[j].isWhitespace()) j++
                if (j < tag.length && tag[j] == '=') {
                    j++
                    while (j < tag.length && tag[j].isWhitespace()) j++
                    if (j < tag.length && (tag[j] == '"' || tag[j] == '\'')) {
                        val q = tag[j]
                        val end = tag.indexOf(q, j + 1)
                        if (end > j) return tag.substring(j + 1, end)
                    }
                }
            }
            i += name.length
        }
    }

    // The text of the first <name>...</name> / Текст первого <name>...</name>
    fun inner(body: String, name: String, from: Int = 0): String? {
        var i = body.indexOf("<$name", from)
        while (i >= 0) {
            val c = body.getOrNull(i + name.length + 1)
            if (c == '>' || c == ' ' || c == '\t' || c == '\n' || c == '\r') break
            i = body.indexOf("<$name", i + 1)
        }
        if (i < 0) return null
        val open = body.indexOf('>', i)
        if (open < 0) return null
        if (body[open - 1] == '/') return ""
        val close = body.indexOf("</$name>", open)
        if (close < 0) return null
        return body.substring(open + 1, close)
    }

    fun short(d: String): String = if (d.length > SHORT) d.substring(0, SHORT - 3) + "..." else d
}

// Splits a byte stream of XMLTV into finished <channel> and <programme> elements; the tail waits
// for the next piece. place = the byte place of the element in the file. The encoding is taken
// from <?xml encoding="..."?>.
// Делит поток байтов XMLTV на законченные элементы <channel> и <programme>; хвост ждёт
// следующего куска. place = байтовое место элемента в файле. Кодировка — из <?xml encoding?>.
class XmlSplitter(private val onElement: (isProg: Boolean, text: String, place: Long) -> Unit) {
    var charset: Charset = Charsets.UTF_8
        private set
    var bytes = 0L
        private set
    private var buf = ByteArray(1 shl 20)
    private var len = 0
    private var base = 0L                              // file place of buf[0] / место buf[0] в файле
    private var headerSeen = false

    fun feed(data: ByteArray, n: Int) {
        if (n <= 0) return
        if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
        System.arraycopy(data, 0, buf, len, n)
        len += n
        bytes += n
        if (!headerSeen && len >= 64) readHeader()
        process(false)
    }

    fun finish() {
        if (!headerSeen) readHeader()
        process(true)
    }

    // <?xml version="1.0" encoding="windows-1251"?>
    private fun readHeader() {
        headerSeen = true
        val head = String(buf, 0, minOf(len, 300), Charsets.ISO_8859_1)
        val m = Regex("encoding\\s*=\\s*[\"']([^\"']+)").find(head) ?: return
        try {
            charset = Charset.forName(m.groupValues[1].trim())
        } catch (e: Exception) {
            AppLog.w("EPG", "unknown encoding " + m.groupValues[1] + ", using UTF-8")
        }
    }

    private fun startsAt(i: Int, word: String): Boolean {
        if (i + word.length >= len) return false
        for (k in word.indices) if (buf[i + k] != word[k].code.toByte()) return false
        val c = buf[i + word.length].toInt()
        return c == ' '.code || c == '>'.code || c == '\t'.code || c == '\n'.code || c == '\r'.code || c == '/'.code
    }

    private fun indexOf(word: String, fromIndex: Int): Int {
        val first = word[0].code.toByte()
        var i = fromIndex
        val last = len - word.length
        while (i <= last) {
            if (buf[i] == first) {
                var k = 1
                while (k < word.length && buf[i + k] == word[k].code.toByte()) k++
                if (k == word.length) return i
            }
            i++
        }
        return -1
    }

    private fun process(final: Boolean) {
        var pos = 0
        val lt = '<'.code.toByte()
        while (pos < len) {
            var i = pos
            while (i < len && buf[i] != lt) i++
            if (i >= len) { pos = len; break }
            val isProg = startsAt(i + 1, "programme")
            val isChan = !isProg && startsAt(i + 1, "channel")
            if (!isProg && !isChan) {
                // Not enough bytes to tell what this tag is: wait for more
                // Байтов не хватает, чтобы понять, что это за тег: ждём ещё
                if (!final && len - i < 12) { pos = i; break }
                pos = i + 1
                continue
            }
            val closeTag = if (isProg) "</programme>" else "</channel>"
            var end = -1
            // <channel id="x"/> without children ends at its own ">", not at the next </channel>.
            // <channel id="x"/> без вложенных элементов кончается своим «>», а не следующим </channel>.
            val gt = indexOf(">", i)
            if (gt > 0 && buf[gt - 1] == '/'.code.toByte()) end = gt + 1
            if (end < 0 && gt > 0) {
                end = indexOf(closeTag, gt)
                if (end >= 0) end += closeTag.length
            }
            if (end < 0) {
                if (final) { pos = len; break }
                pos = i
                break
            }
            onElement(isProg, String(buf, i, end - i, charset), base + i)
            pos = end
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos)
            len -= pos
            base += pos
        }
    }
}

// The parser of one file. feed() takes the bytes as they come, finish() parses the tail.
// depth: channel key -> days of archive; such channels keep the programmes from that depth
// (up to 14 days) instead of 24 hours (SPEC 1.5.0). A short description is kept only for the
// programme on air and the next one of each channel; the others have only a title, time and
// the byte place.
// Разборщик одного файла. feed() принимает байты по мере поступления, finish() разбирает хвост.
// depth: ключ канала -> дни архива; у таких каналов хранятся передачи с этой глубины (до 14 дней)
// вместо суток (SPEC 1.5.0). Краткое описание — только у передачи в эфире и следующей у каждого
// канала; у остальных — только название, время и байтовое место.
class EpgParser(channels: List<Channel>, private val nowMs: Long, private val withPlaces: Boolean, depth: Map<String, Int> = emptyMap()) {
    private val from = nowMs - Epg.DAY
    private val to = nowMs + Epg.DAY
    private val descTo = nowMs + 6 * 3600_000L         // descriptions are read only near now / описания читаются только около «сейчас»
    private val fromByKey = HashMap<String, Long>()
    private val wantId = HashMap<String, String>()     // tvg-id -> key / ключ
    private val nameKey = HashMap<String, String>()    // norm(name) -> key / ключ
    private val alias = HashMap<String, String>()      // id in the file -> key / id в файле -> ключ
    private val cidPool = HashMap<String, String>()
    val byKey = HashMap<String, ArrayList<Prog>>()
    val stats = EpgStats()
    private val splitter = XmlSplitter { isProg, text, place -> if (isProg) handleProg(text, place) else handleChannel(text) }
    val charset: Charset get() = splitter.charset

    init {
        for (ch in channels) {
            val k = EpgText.key(ch)
            if (ch.tvgId.isNotEmpty()) wantId[ch.tvgId] = k
            // 1.5.0: tvg-name, when it is set, is the name for finding the channel in the guide.
            // 1.5.0: tvg-name, если задан, — имя для поиска канала в программе по названию.
            nameKey[EpgText.norm(ch.tvgName.ifEmpty { ch.name })] = k
        }
        for ((k, d) in depth) if (d > 1) fromByKey[k] = nowMs - minOf(d, 14) * Epg.DAY
    }

    fun feed(data: ByteArray, n: Int) {
        splitter.feed(data, n)
        stats.bytes = splitter.bytes
    }

    fun finish() {
        splitter.finish()
        stats.bytes = splitter.bytes
        for ((k, list) in byKey) {
            list.sortBy { it.s }
            byKey[k] = Epg.keepNowNextDesc(list, nowMs)
        }
    }

    // A copy of what is parsed so far, sorted (shown while the file is still loading).
    // Копия того, что уже разобрано, по порядку (показывается, пока файл ещё грузится).
    fun snapshot(): Map<String, List<Prog>> {
        val out = HashMap<String, List<Prog>>(byKey.size * 2)
        for ((k, v) in byKey) out[k] = v.sortedBy { it.s }
        return out
    }

    private fun handleChannel(text: String) {
        val gt = text.indexOf('>')
        val id = EpgText.attr(text.substring(0, maxOf(0, gt)), "id")
        if (id.isEmpty()) return
        stats.epgChannels++
        val k = wantId[id]
        if (k != null) {
            alias[id] = k
            stats.byId++
            return
        }
        var from = 0
        while (true) {
            val i = text.indexOf("<display-name", from)
            if (i < 0) return
            val open = text.indexOf('>', i)
            val close = text.indexOf("</display-name>", open)
            if (open < 0 || close < 0) return
            val nk = nameKey[EpgText.norm(EpgText.decode(text.substring(open + 1, close)))]
            if (nk != null) {
                alias[id] = nk
                stats.byName++
                return
            }
            from = close + 15
        }
    }

    private fun handleProg(text: String, place: Long) {
        stats.progs++
        val gt = text.indexOf('>')
        val tag = text.substring(0, maxOf(0, gt))
        val cid = EpgText.attr(tag, "channel")
        val k = alias[cid] ?: wantId[cid]
        if (k == null) {
            stats.noChan++
            return
        }
        val s = EpgText.parseTime(EpgText.attr(tag, "start"))
        val e = EpgText.parseTime(EpgText.attr(tag, "stop"))
        if (s == 0L || e == 0L) {
            if (stats.badTime++ == 0) AppLog.w("EPG", "time not parsed: start=\"" + EpgText.attr(tag, "start") + "\"")
            return
        }
        if (e <= (fromByKey[k] ?: from) || s >= to) {
            stats.outWindow++
            return
        }
        val body = text.substring(maxOf(0, gt))
        val title = EpgText.decode(EpgText.inner(body, "title") ?: "")
        val desc = if (e > nowMs && s < descTo) EpgText.short(EpgText.decode(EpgText.inner(body, "desc") ?: "")) else ""
        val c = cidPool.getOrPut(cid) { cid }
        byKey.getOrPut(k) { ArrayList() }.add(Prog(s, e, title, desc, if (withPlaces) place else -1L, c))
        stats.kept++
    }
}

class EpgResult(val byKey: Map<String, List<Prog>>, val stats: EpgStats, val gz: Boolean, val charset: String, val size: Long)

// The TV guide in memory, its copy on the device and the network.
// Программа передач в памяти, её копия на устройстве и сеть.
object Epg {
    const val DAY = 24 * 3600_000L
    const val REFRESH_MS = 12 * 3600_000L      // update in the background / обновление в фоне
    const val MAX_AGE_MS = 24 * 3600_000L      // an older copy is not shown / старше не показывается
    private const val TIMEOUT_MS = 30 * 60_000L
    private const val PART_BYTES = 20L * 1024 * 1024
    private const val COPY_VERSION = 2

    @Volatile var byKey: Map<String, List<Prog>> = emptyMap()
    var url = ""
    var loadedAt = 0L
    var gz = false
    var charset = "UTF-8"
    var ranges = true                         // the server gives pieces of the file / сервер отдаёт куски файла
    var channelsWith = 0
    var fileSize = 0L                          // bytes of the file, for "N of M MB" / размер файла

    // Full descriptions already read from the file: "cid|start" -> text.
    // Полные описания, уже прочитанные из файла: "cid|начало" -> текст.
    private val descCache = HashMap<String, String>()

    // 1.6.0: the guide shift of a channel, ms (own shift or tvg-shift; set by the app).
    // 1.6.0: сдвиг программы канала, мс (свой или tvg-shift; задаёт приложение).
    @Volatile var shiftOf: (Channel) -> Long = { 0L }
    private class Shifted(val src: List<Prog>, val ms: Long, val out: List<Prog>)
    private val shCache = HashMap<String, Shifted>()

    // 0.7.1: the system asks for memory: drop what can be read again / система просит память
    fun dropCaches() {
        synchronized(descCache) { descCache.clear() }
        synchronized(shCache) { shCache.clear() }
        knownSrc = null
        known = emptyMap()
    }

    fun shifted(p: Prog, ms: Long): Prog = if (ms == 0L) p else Prog(p.s + ms, p.e + ms, p.t, p.d, p.off, p.cid, p.file())

    private fun dk(p: Prog): String = p.cid + "|" + p.file().s

    fun clear() {
        byKey = emptyMap(); url = ""; loadedAt = 0L; gz = false; charset = "UTF-8"; ranges = true; channelsWith = 0; fileSize = 0L
        synchronized(descCache) { descCache.clear() }
        synchronized(shCache) { shCache.clear() }
    }

    // The description of a programme: what was read from the file, else the short one in memory.
    // Описание передачи: прочитанное из файла, иначе краткое из памяти.
    fun descOf(p: Prog): String = synchronized(descCache) { descCache[dk(p)] } ?: p.d

    fun hasDesc(p: Prog): Boolean = p.d.isNotEmpty() || synchronized(descCache) { descCache.containsKey(dk(p)) }

    fun putDesc(p: Prog, d: String) {
        synchronized(descCache) {
            if (descCache.size > 2000) descCache.clear()
            descCache[dk(p)] = d
        }
    }

    // Only the programme on air and the next one keep the short description (memory of the TV).
    // Краткое описание остаётся только у передачи в эфире и следующей (память ТВ).
    fun keepNowNextDesc(list: List<Prog>, now: Long): ArrayList<Prog> {
        var i = nowIndex(list, now)
        if (i < 0) i = list.indexOfFirst { it.s > now }
        val out = ArrayList<Prog>(list.size)
        for ((j, p) in list.withIndex()) {
            out.add(if (p.d.isEmpty() || (i >= 0 && (j == i || j == i + 1))) p else Prog(p.s, p.e, p.t, "", p.off, p.cid))
        }
        return out
    }

    // 1.5.0: the programmes of a channel that end after "from"; more = there are older ones.
    // 1.5.0: передачи канала, которые кончаются после «from»; more = есть более старые.
    class Range(val list: List<Prog>, val more: Boolean)

    fun range(ch: Channel, from: Long): Range {
        val all = list(ch)
        val out = all.filter { it.e > from }
        return Range(out, out.size < all.size)
    }

    // A channel of the file -> the key of a playlist channel (by the stored programmes).
    // Канал файла -> ключ канала плейлиста (по сохранённым передачам).
    fun cidKeys(): Map<String, String> {
        val out = HashMap<String, String>()
        for ((k, l) in byKey) { val c = l.firstOrNull()?.cid; if (c != null && c.isNotEmpty()) out.putIfAbsent(c, k) }
        return out
    }

    // 1.6.0: with the guide shift of the channel (copies with raw = the programme of the file)
    // 1.6.0: со сдвигом программы канала (копии, raw — передача из файла)
    fun list(ch: Channel): List<Prog> {
        val base = byKey[EpgText.key(ch)] ?: return emptyList()
        val ms = shiftOf(ch)
        if (ms == 0L || base.isEmpty()) return base
        synchronized(shCache) {
            val c = shCache[ch.name]
            if (c != null && c.src === base && c.ms == ms) return c.out
            val out = base.map { Prog(it.s + ms, it.e + ms, it.t, it.d, it.off, it.cid, it) }
            shCache[ch.name] = Shifted(base, ms, out)
            return out
        }
    }

    // The index of the programme on air, or -1 / Номер передачи в эфире или -1
    fun nowIndex(list: List<Prog>, now: Long): Int {
        var lo = 0
        var hi = list.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val p = list[mid]
            when {
                now < p.s -> hi = mid - 1
                now >= p.e -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    // The programme on air or the nearest one to now / Передача в эфире или ближайшая к «сейчас»
    fun nearIndex(list: List<Prog>, now: Long): Int {
        if (list.isEmpty()) return -1
        val i = nowIndex(list, now)
        if (i >= 0) return i
        val next = list.indexOfFirst { it.s > now }
        return if (next >= 0) next else list.size - 1
    }

    fun now(ch: Channel, nowMs: Long): Prog? {
        val list = list(ch)
        val i = nowIndex(list, nowMs)
        return if (i >= 0) list[i] else null
    }

    fun next(ch: Channel, n: Int, nowMs: Long): List<Prog> {
        val list = list(ch)
        val out = ArrayList<Prog>()
        for (p in list) {
            if (p.s >= nowMs) {
                out.add(p)
                if (out.size >= n) break
            }
        }
        return out
    }

    fun progress(p: Prog, nowMs: Long): Float =
        if (p.e <= p.s) 0f else ((nowMs - p.s).toFloat() / (p.e - p.s)).coerceIn(0f, 1f)

    fun set(r: EpgResult, from: String, at: Long) {
        fileSize = r.size
        byKey = r.byKey
        url = from
        loadedAt = at
        gz = r.gz
        charset = r.charset
        channelsWith = r.byKey.size
        ranges = !r.gz
    }

    // ---------- copy on the device / копия на устройстве ----------

    fun save(f: File) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        DataOutputStream(FileOutputStream(tmp).buffered(1 shl 16)).use { out ->
            out.writeInt(COPY_VERSION)
            out.writeUTF(url); out.writeLong(loadedAt); out.writeBoolean(gz); out.writeUTF(charset)
            val map = byKey
            out.writeLong(fileSize)
            out.writeInt(map.size)
            for ((k, list) in map) {
                out.writeUTF(k)
                out.writeInt(list.size)
                for (p in list) {
                    out.writeLong(p.s); out.writeLong(p.e)
                    out.writeUTF(p.t.take(4000)); out.writeUTF(p.d)
                    out.writeLong(p.off); out.writeUTF(p.cid)
                }
            }
        }
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
    }

    // The copy, if it is for this link / Копия, если она для этой ссылки
    fun load(f: File, wantUrl: String): Boolean {
        if (!f.exists()) return false
        DataInputStream(FileInputStream(f).buffered(1 shl 16)).use { inp ->
            if (inp.readInt() != COPY_VERSION) return false
            val u = inp.readUTF()
            if (u != wantUrl) return false
            val at = inp.readLong(); val z = inp.readBoolean(); val cs = inp.readUTF()
            val size = inp.readLong()
            val n = inp.readInt()
            val map = HashMap<String, List<Prog>>(n * 2)
            val pool = HashMap<String, String>()
            repeat(n) {
                val k = inp.readUTF()
                val m = inp.readInt()
                val list = ArrayList<Prog>(m)
                repeat(m) {
                    val s = inp.readLong(); val e = inp.readLong()
                    val t = inp.readUTF(); val d = inp.readUTF()
                    val off = inp.readLong(); val cid = inp.readUTF()
                    list.add(Prog(s, e, t, d, off, pool.getOrPut(cid) { cid }))
                }
                map[k] = list
            }
            byKey = map; url = u; loadedAt = at; gz = z; charset = cs; channelsWith = map.size; ranges = !z
            fileSize = size
        }
        return true
    }

    // ---------- network / сеть ----------

    private fun open(startUrl: String, range: String?): HttpURLConnection {
        var u = URL(startUrl)
        for (step in 0 until 6) {
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 30_000
            c.readTimeout = 60_000
            c.useCaches = false
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", Config.PLAYLIST_UA)
            // Byte places must be places in the file itself / Места в байтах — места в самом файле
            c.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) c.setRequestProperty("Range", range)
            val code = c.responseCode
            if (code in 301..308 && code != 304) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc == null) throw LoadError("http", code)
                u = URL(u, loc)
                continue
            }
            return c
        }
        throw LoadError("network")
    }

    // Blocking: run it off the main thread. onPart gets what is parsed every 20 MB.
    // Блокирующий вызов: не в главном потоке. onPart получает разобранное каждые 20 МБ.
    // depth: channel key -> archive days (SPEC 1.5.0) / ключ канала -> дни архива
    fun download(
        link: String, channels: List<Channel>, depth: Map<String, Int>,
        onPart: (Map<String, List<Prog>>, Long, Long) -> Unit, stop: () -> Boolean
    ): EpgResult {
        val t0 = System.currentTimeMillis()
        val c = open(link, null)
        try {
            val code = c.responseCode
            AppLog.i("EPG", "server: HTTP " + code + ", type " + (c.contentType ?: "-") + ", size " +
                (c.getHeaderField("Content-Length") ?: "-") + ", encoding " + (c.contentEncoding ?: "-"))
            if (code !in 200..299) throw LoadError("http", code)
            val raw = BufferedInputStream(c.inputStream, 1 shl 16)
            raw.mark(4)
            val b1 = raw.read()
            val b2 = raw.read()
            raw.reset()
            val gzip = link.substringBefore('?').lowercase().endsWith(".gz") || (b1 == 0x1f && b2 == 0x8b)
            val input: InputStream = if (gzip) GZIPInputStream(raw, 1 shl 16) else raw
            val total = c.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
            val parser = EpgParser(channels, System.currentTimeMillis(), withPlaces = !gzip, depth = depth)
            val chunk = ByteArray(1 shl 18)
            var nextPart = PART_BYTES
            var first = true
            input.use {
                while (true) {
                    if (stop()) throw LoadError("stopped")
                    if (System.currentTimeMillis() - t0 > TIMEOUT_MS) throw LoadError("timeout")
                    val n = it.read(chunk)
                    if (n < 0) break
                    if (first && n > 0) {
                        first = false
                        AppLog.i("EPG", "file starts with: " + String(chunk, 0, minOf(n, 200), Charsets.ISO_8859_1)
                            .replace(Regex("\\s+"), " "))
                    }
                    parser.feed(chunk, n)
                    if (parser.stats.bytes >= nextPart) {
                        nextPart += PART_BYTES
                        AppLog.i("EPG", "loading: " + (parser.stats.bytes shr 20) + " MB, " +
                            (System.currentTimeMillis() - t0) / 1000 + " s, kept " + parser.stats.kept)
                        onPart(parser.snapshot(), parser.stats.bytes, if (gzip) 0L else total)
                    }
                }
            }
            parser.finish()
            val st = parser.stats
            AppLog.i("EPG", "done: " + (st.bytes shr 20) + " MB in " + (System.currentTimeMillis() - t0) + " ms" +
                (if (gzip) " (gzip)" else "") + ", " + parser.charset.name() + "; channels in file " + st.epgChannels +
                ", matched by id " + st.byId + " / by name " + st.byName + "; programmes " + st.progs + ", kept " + st.kept +
                "; dropped: no channel " + st.noChan + ", out of window " + st.outWindow + ", bad time " + st.badTime +
                "; channels with guide " + parser.byKey.size)
            return EpgResult(parser.byKey, st, gzip, parser.charset.name(), st.bytes)
        } finally {
            c.disconnect()
        }
    }

    class ScanResult(val found: List<Pair<String, Prog>>, val total: Int, val stopped: Boolean, val error: String)

    // 1.5.0: search in descriptions. Descriptions are not kept in memory, so the whole file is read
    // again over the network. A piece with no match is skipped at once. lo: channel key -> the
    // earliest end of a programme, ms. onProgress(MB read, MB total). stop() = stop now.
    // 1.5.0: поиск в описаниях. Описаний в памяти нет, поэтому весь файл читается заново через
    // сеть. Кусок без совпадений пропускается сразу. lo: ключ канала -> самое раннее окончание
    // передачи, мс. onProgress(прочитано МБ, всего МБ). stop() = остановить.
    fun scanDesc(rx: Regex, lo: Map<String, Long>, onProgress: (Long, Long) -> Unit, stop: () -> Boolean): ScanResult {
        val cid = cidKeys()
        val hi = System.currentTimeMillis() + DAY
        val found = ArrayList<Pair<String, Prog>>()
        var total = 0
        var stopped = false
        val splitter = XmlSplitter { isProg, text, place ->
            if (isProg && rx.containsMatchIn(text)) {
                val gt = text.indexOf('>')
                val tag = text.substring(0, maxOf(0, gt))
                val key = cid[EpgText.attr(tag, "channel")]
                val from = if (key != null) lo[key] else null
                if (key != null && from != null) {
                    val body = text.substring(maxOf(0, gt))
                    val d = EpgText.decode(EpgText.inner(body, "desc") ?: "")
                    if (d.isNotEmpty() && rx.containsMatchIn(d)) {
                        val st = EpgText.parseTime(EpgText.attr(tag, "start"))
                        var en = EpgText.parseTime(EpgText.attr(tag, "stop"))
                        if (en == 0L) en = st + 1800_000L
                        if (st != 0L && en > from && st < hi) {
                            total++
                            if (found.size < 5000) {
                                found.add(key to Prog(st, en, EpgText.decode(EpgText.inner(body, "title") ?: ""), EpgText.short(d), place, EpgText.attr(tag, "channel")))
                            }
                        }
                    }
                }
            }
        }
        var error = ""
        try {
            val c = open(url, null)
            try {
                if (c.responseCode !in 200..299) throw LoadError("http", c.responseCode)
                val size = c.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                val raw = BufferedInputStream(c.inputStream, 1 shl 16)
                val input: InputStream = if (gz) GZIPInputStream(raw, 1 shl 16) else raw
                val chunk = ByteArray(1 shl 18)
                var lastMb = -1L
                input.use {
                    while (true) {
                        if (stop()) { stopped = true; break }
                        val n = it.read(chunk)
                        if (n < 0) break
                        splitter.feed(chunk, n)
                        val mb = splitter.bytes shr 20
                        if (mb != lastMb) { lastMb = mb; onProgress(mb, if (gz) 0L else size shr 20) }
                    }
                }
                if (!stopped) splitter.finish()
            } finally {
                c.disconnect()
            }
        } catch (e: LoadError) {
            error = e.code + if (e.status > 0) " " + e.status else ""
        } catch (e: Exception) {
            error = e.javaClass.simpleName + ": " + (e.message ?: "")
        }
        return ScanResult(found, total, stopped, error)
    }

    // The full description: ~18 KB around the place of the programme by HTTP Range; the start,
    // the channel and the title are checked. null = could not (the short one stays).
    // Полное описание: ~18 КБ вокруг места передачи через HTTP Range; проверяются начало, канал
    // и название. null = не вышло (остаётся короткое).
    // 0.7.1: the provider rebuilds the file every few hours and programmes move (as Roku/LG 1.3.7):
    // a piece with programmes whose old places are known tells the shift; up to 5 requests.
    // 0.7.1: провайдер пересобирает файл каждые несколько часов, передачи сдвигаются (как в Roku/LG
    // 1.3.7): по передачам куска с известным старым местом берётся сдвиг; до 5 запросов.
    fun fullDesc(p: Prog): String? {
        p.raw?.let { return fullDesc(it) }     // 1.6.0: the file knows the time without the shift
        if (gz || !ranges || p.off < 0 || url.isEmpty()) return null
        var off = p.off
        val tried = HashSet<Long>()
        var probe = 0
        for (n in 1..6) {
            if (!tried.add(off)) break
            val r = readPiece(p, off) ?: return null
            if (r.desc != null) {
                if (n > 1) AppLog.i("EPG", "description: found after $n requests, moved by " + (off - p.off) + " bytes")
                return r.desc
            }
            val sh = r.shift
            off = if (sh != null) {
                p.off + sh                        // the known programmes moved by sh / известные сдвинулись на sh
            } else {
                // No known programme in the piece: look 16 KB forward, then back, then further
                // В куске нет известных передач: смотрим на 16 КБ вперёд, потом назад, потом дальше
                probe++
                p.off + (if (probe % 2 == 1) 1 else -1) * ((probe + 1) / 2) * 16384L
            }
            if (off < 0) break
        }
        AppLog.w("EPG", "description: the programme is not at its place (the file has changed)")
        return null
    }

    private class Piece(val desc: String?, val shift: Long?)

    // Old places of the stored programmes: "cid|start" -> byte / Старые места: "cid|начало" -> байт
    @Volatile private var known: Map<String, Long> = emptyMap()
    @Volatile private var knownSrc: Map<String, List<Prog>>? = null

    private fun knownPlaces(): Map<String, Long> {
        val src = byKey
        if (knownSrc === src) return known
        val m = HashMap<String, Long>()
        for (l in src.values) for (q in l) if (q.off >= 0) m[q.cid + "|" + q.s] = q.off
        known = m
        knownSrc = src
        return m
    }

    // ~18 KB around "off". desc = found; shift = how far the known programmes moved; null = stop.
    // ~18 КБ вокруг «off». desc — нашли; shift — насколько сдвинулись известные передачи; null — стоп.
    private fun readPiece(p: Prog, off: Long): Piece? {
        val a = maxOf(0L, off - 2048)
        val b = a + 18431
        val c = open(url, "bytes=$a-$b")
        try {
            val code = c.responseCode
            if (code != 206) {
                if (code == 200) ranges = false
                // 0.7.1: details for the log / подробности для журнала
                AppLog.w("EPG", "description: HTTP $code for bytes=$a-$b, file " + fileSize + " bytes, Content-Range " +
                    (c.getHeaderField("Content-Range") ?: "-") + (if (code == 200) ", the server does not give pieces" else ""))
                return null
            }
            val bytes = c.inputStream.use { it.readBytes() }
            val cs = try { Charset.forName(charset) } catch (e: Exception) { Charsets.UTF_8 }
            val txt = String(bytes, cs)
            val places = knownPlaces()
            var shift: Long? = null
            var i = txt.indexOf("<programme")
            while (i >= 0) {
                val end = txt.indexOf("</programme>", i)
                if (end < 0) break
                val el = txt.substring(i, end)
                val gt = el.indexOf('>')
                if (gt > 0) {
                    val tag = el.substring(0, gt)
                    val st = EpgText.parseTime(EpgText.attr(tag, "start"))
                    val cid = EpgText.attr(tag, "channel")
                    if (st == p.s && cid == p.cid) {
                        val body = el.substring(gt)
                        if (EpgText.decode(EpgText.inner(body, "title") ?: "") == p.t) {
                            return Piece(EpgText.decode(EpgText.inner(body, "desc") ?: ""), null)
                        }
                    }
                    if (shift == null) {
                        val old = places["$cid|$st"]
                        if (old != null) shift = a + txt.substring(0, i).toByteArray(cs).size - old
                    }
                }
                i = txt.indexOf("<programme", end)
            }
            return Piece(null, shift)
        } finally {
            c.disconnect()
        }
    }
}
