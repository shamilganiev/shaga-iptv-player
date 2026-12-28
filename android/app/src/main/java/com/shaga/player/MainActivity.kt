// ShaGa IPTV Player for Android — MainActivity.kt
// The only window of the app: start, remote keys (short and long OK, digits), Back, our windows
// (menu, PIN pad, Settings), text input (link, search), playlists and their copies, group
// protection, favourites, the player.
// Единственное окно приложения: запуск, кнопки пульта (короткое и долгое OK, цифры), Back, свои
// окна (меню, клавиатура PIN, Настройки), ввод текста (ссылка, поиск), плейлисты и их копии,
// защита групп, избранное, плеер.
package com.shaga.player

import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity(), NavHost {
    private val ui = UiState()
    private lateinit var nav: Nav
    private lateinit var engine: PlayerEngine
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())

    private var input: AlertDialog? = null          // the system text input window / системное окно ввода текста
    private var inputShownAt = 0L
    private var barsHidden = false

    private var playlist: Playlist? = null          // the channels on the screen / каналы на экране
    private var currentId = 0                       // its id in Storage / его id в Storage
    private var loadSeq = 0                         // the latest load; older answers are ignored
                                                    // последняя загрузка; устаревшие ответы игнорируются
    // The last search: kind (0 channels, 1 programmes, 2 descriptions), text and the result.
    // Последний поиск: вид (0 каналы, 1 передачи, 2 описания), текст и результат.
    private var searchKind = 0
    private var searchQuery = ""
    private var searchCat: Category? = null
    private var searchDays = 1
    private var findSrc: Map<String, List<Prog>>? = null   // 1.6.0: the guide the results come from / программа результатов

    // The archive being played: channel, programme, link rules, own clock (SPEC: the position of
    // shift streams goes by the clock, so it is counted here).
    // Играющий архив: канал, передача, правила ссылки, свои часы (SPEC: позиция shift-потоков
    // идёт по часам, поэтому считается здесь).
    private class ArchSession(val ch: Channel, var prog: Prog, val info: ArchInfo) {
        var startSec = 0L               // the moment the stream starts from / момент, с которого идёт поток
        var since = 0L                  // when the picture appeared, ms (0 = not yet) / когда пошла картинка
        var played = false              // the picture has appeared at least once / картинка появлялась
    }
    private var arch: ArchSession? = null
    private var seekBack = -1L           // 1.6.0: seek target, s back from now (0 = live); -1 = none / цель перемотки
    private var seekFrom = 0L            // 0.7.1: where the show was at the first press, s back / где был показ при первом нажатии
    private val seekIdle = Runnable { seekCancel("15 s without presses") }

    // 1.5.0 / 1.5.1: looking after the stream: restart on an error, on the end of a live stream or
    // after 25 s of buffering, up to 3 times in a row; the count is reset after 2 minutes of
    // normal play. Only a stream that has shown the picture is restarted.
    // 1.5.0 / 1.5.1: присмотр за потоком: перезапуск при ошибке, конце эфира или буферизации
    // дольше 25 с, до 3 раз подряд; счёт сбрасывается после 2 минут нормального показа.
    // Перезапускается только поток, который уже показывал картинку.
    private var restarts = 0
    private var lastRestart = 0L
    private var okSince = 0L             // normal play since / нормальный показ с
    private var bufSince = 0L            // buffering since / буферизация с
    private var livePlayed = false       // this live channel has shown the picture / этот канал показывал картинку
    private var liveIsFile = false       // the stream is a file (VOD): no restarts / поток — файл (VOD): без перезапусков
    private val descWanted = HashSet<String>()   // descriptions being read / описания, которые читаются

    // The TV guide: the link, the load in progress / Программа передач: ссылка, текущая загрузка
    private var epgLink = ""
    private var epgSeq = 0
    private var epgWanted = false        // load after the video starts / загрузить после старта видео
    private var epgLoading = false       // a download is going on / идёт загрузка
    private var epgTotalMb = 0L
    private var plFreshAt = 0L           // the playlist was loaded from the network at / плейлист загружен из сети в
    private val epgNow = Runnable { loadEpg() }
    private val minuteTick = object : Runnable {
        override fun run() {
            ui.minute = System.currentTimeMillis()
            handler.postDelayed(this, 30_000L)
        }
    }
    private val posTick = object : Runnable {
        override fun run() {
            watchTick()
            updatePosition()
            handler.postDelayed(this, 1_000L)
        }
    }

    private var okDown = false       // OK is being held (pressed in our window) / OK удерживается (нажат в нашем окне)
    private var okLong = false       // the long press has already worked / долгое нажатие уже сработало
    private var winOkDown = false    // OK was pressed in our window / OK нажат в нашем окне
    private var winOkLong = false    // 0.7.1: the long press in our window has worked / долгое OK в окне сработало
    private var settingsPinOk = false // the PIN was entered once in this visit of Settings / PIN введён в этот заход в Настройки

    // Background update of the playlist after the start of the video.
    // Фоновое обновление плейлиста после старта видео.
    private var refreshWanted = 0                    // id of the playlist to update / id плейлиста для обновления
    private val numberCommit = Runnable { commitNumber() }
    private val refreshNow = Runnable { backgroundRefresh() }
    private val lockCheck = object : Runnable {
        override fun run() {
            checkLock()
            handler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Dark system bars with light icons; the app draws edge to edge (required on Android 15+).
        // Тёмные системные панели со светлыми значками; приложение рисует «от края до края»
        // (обязательно на Android 15+).
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))

        ui.isTv = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        Storage.load(this)
        // 1.6.0: the guide shift of a channel: own (hours, by name) or tvg-shift of the playlist
        // 1.6.0: сдвиг программы канала: свой (часы, по названию) или tvg-shift плейлиста
        Epg.shiftOf = { ch -> Storage.shifts[ch.name]?.let { Math.round(it * 3600_000.0) } ?: ch.tvgShift }
        S.init(Storage.lang, Locale.getDefault().language)
        ui.lang = S.lang

        // The first line of the log is the name and the version.
        // Первая строка журнала — название и версия.
        AppLog.start(BuildConfig.VERSION_NAME)
        val dm = resources.displayMetrics
        AppLog.i("APP", "device " + Build.MANUFACTURER + " " + Build.MODEL +
            ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " +
            (if (ui.isTv) "TV" else "touch") + ", screen " + dm.widthPixels + "x" + dm.heightPixels +
            " density " + dm.density + ", language " + Locale.getDefault().language + " -> " + S.lang +
            ", playlists " + Storage.playlists.size + ", PIN " + (if (Protection.hasPin()) "set" else "none"))

        nav = Nav(this, startInKeyMode = ui.isTv)
        nav.zapInvert = Storage.zapInvert
        engine = PlayerEngine(this) { state -> onPlayState(state) }

        // Back (remote key or gesture) goes by steps; our windows close first.
        // Back (кнопка пульта или жест) идёт по шагам; сначала закрываются наши окна.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                AppLog.i("KEY", "BACK " + where())
                onBack()
            }
        })

        val saved = Storage.current()
        if (saved == null) {
            AppLog.i("APP", "no playlists: welcome screen")
            ui.screen = Screen.WELCOME
        } else {
            openSaved(saved, startup = true)
        }

        // 1.5.0: the description of the programme on air, if it is not in memory, is read from the
        // file when the cursor has stood 0.7 s (the screen asks), and stays in memory.
        // 1.5.0: описание передачи в эфире, если его нет в памяти, читается из файла, когда курсор
        // постоял 0,7 с (просит экран), и остаётся в памяти.
        ui.needDesc = { p -> readDesc(p) }

        setContent {
            AppRoot(
                ui, nav, engine.exo,
                UiActions(
                    onWelcome = { addPlaylistDialog() },
                    onPopupTap = { i -> ui.popup?.let { p -> p.select(i); pickPopup(p) } },
                    onPopupOutside = { closePopup(true) },
                    onPinTap = { i -> ui.pin?.let { p -> p.press(i); refresh() } },
                    onPinOutside = { closePin(true) },
                    onSettingsTap = { i -> ui.settings?.let { p -> p.select(i); settingsOk(p) } },
                    onSettingsBack = { settingsBack() }
                )
            )
        }
        handler.postDelayed(lockCheck, 30_000L)
        ui.minute = System.currentTimeMillis()
        handler.postDelayed(minuteTick, 30_000L)
        handler.postDelayed(posTick, 1_000L)
    }

    private fun refresh() {
        ui.tick++
    }

    private fun where(): String = when {
        ui.pin != null -> "pin"
        ui.popup != null -> "popup"
        ui.settings != null -> "settings"
        ui.screen == Screen.MAIN -> nav.place()
        else -> ui.screen.name.lowercase()
    }

    // ---------- keys / кнопки ----------

    private fun navKey(code: Int): NavKey? = when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> NavKey.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> NavKey.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> NavKey.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> NavKey.RIGHT
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> NavKey.OK
        KeyEvent.KEYCODE_PAGE_UP -> NavKey.PAGE_UP
        KeyEvent.KEYCODE_PAGE_DOWN -> NavKey.PAGE_DOWN
        KeyEvent.KEYCODE_CHANNEL_UP -> NavKey.CH_UP
        KeyEvent.KEYCODE_CHANNEL_DOWN -> NavKey.CH_DOWN
        else -> null
    }

    private fun digitOf(code: Int): Int = when (code) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
        else -> -1
    }

    // Every key press goes to the log with its Android name and the place of the cursor. Digits
    // are not written (a PIN code is typed with them). Text typed in the input window does not
    // come here at all. Back goes to onBack() through the system.
    // Каждое нажатие пишется в журнал с именем кнопки Android и местом курсора. Цифры не
    // пишутся (ими вводится PIN-код). Текст из окна ввода сюда вообще не попадает. Back идёт
    // в onBack() через систему.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP
        val first = down && event.repeatCount == 0
        val digit = digitOf(code)
        if (first && code != KeyEvent.KEYCODE_BACK) {
            val name = if (digit >= 0) "DIGIT" else KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
            AppLog.i("KEY", name + " " + where())
        }
        val k = navKey(code)

        // Our windows: arrows and digits work when pressed, OK when it is released. Otherwise the
        // release of OK would go to the next window: after "Close the app" — to the TV home screen,
        // which started the app again.
        // Наши окна: стрелки и цифры срабатывают при нажатии, OK — при отпускании. Иначе
        // отпускание OK доставалось бы следующему окну: после «Закрыть приложение» — главному
        // экрану ТВ, и тот снова запускал приложение.
        val pin = ui.pin
        val popup = ui.popup
        val settings = ui.settings
        if (pin != null || popup != null || settings != null) {
            if (digit < 0 && k == null) return super.dispatchKeyEvent(event)
            okDown = false
            if (k == NavKey.OK) {
                val long = popup?.onLong
                if (first) {
                    winOkDown = true
                    winOkLong = false
                } else if (down && winOkDown && !winOkLong && long != null && event.eventTime - event.downTime >= Config.LONG_PRESS_MS) {
                    // 0.7.1: long OK on an item of our window / долгое OK на пункте нашего окна
                    winOkLong = true
                    popup?.let { long(it.sel) }
                } else if (up && winOkDown && winOkLong) {
                    winOkDown = false
                    winOkLong = false
                } else if (up && winOkDown) {
                    winOkDown = false
                    when {
                        pin != null -> { pin.press(pin.sel); refresh() }
                        popup != null -> pickPopup(popup)
                        settings != null -> settingsOk(settings)
                    }
                }
                return true
            }
            if (!down) return true
            when {
                pin != null -> pinKey(pin, k, digit, first)
                popup != null -> if (k != null) popupKey(popup, k)
                settings != null -> if (k != null) settingsKey(settings, k, event.repeatCount > 0, first)
            }
            return true
        }

        // INFO and MENU keys of a remote open the context menu, like a long OK.
        // Кнопки INFO и MENU пульта открывают контекстное меню, как долгое OK.
        if ((code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_MENU) && ui.screen == Screen.MAIN) {
            if (first) longOk()
            return true
        }

        // 0.7.1: colour keys, as on LG: red — the menu, green — the start of the programme (full
        // screen), yellow — favourites, blue — Settings.
        // 0.7.1: цветные кнопки, как на LG: красная — меню, зелёная — начало передачи (полный экран),
        // жёлтая — избранное, синяя — Настройки.
        if (ui.screen == Screen.MAIN && colorKey(code, first)) return true

        // Media keys: rewind and pause for the archive and files.
        // Медиакнопки: перемотка и пауза для архива и файлов.
        if (ui.screen == Screen.MAIN && mediaKey(code, first)) return true

        // Digits: the channel number / Цифры: номер канала
        if (digit >= 0 && ui.screen == Screen.MAIN) {
            if (first) pressDigit(digit)
            return true
        }
        if (k == null) return super.dispatchKeyEvent(event)

        // OK: a short press works when the key is released; held for LONG_PRESS_MS it is a long
        // press (context menu) and the release does nothing. A release without our own press
        // (the press was made in a window that has just closed) is ignored.
        // OK: короткое нажатие срабатывает при отпускании; удержание LONG_PRESS_MS — долгое
        // нажатие (контекстное меню), и отпускание уже ничего не делает. Отпускание без нашего
        // нажатия (нажали в окне, которое только что закрылось) игнорируется.
        if (k == NavKey.OK) {
            val held = event.eventTime - event.downTime
            if (down) {
                if (event.repeatCount == 0) {
                    okDown = true
                    okLong = false
                } else if (okDown && !okLong && held >= Config.LONG_PRESS_MS) {
                    okLong = true
                    longOk()
                }
            } else if (up && okDown) {
                okDown = false
                if (!okLong) {
                    if (held >= Config.LONG_PRESS_MS) longOk() else shortOk()
                }
            }
            return true
        }

        if (down && ui.screen == Screen.MAIN) {
            clearNumber()
            nav.key(k, event.repeatCount > 0)
        }
        return true
    }

    private fun shortOk() {
        when (ui.screen) {
            Screen.WELCOME -> addPlaylistDialog()
            Screen.MAIN -> when {
                ui.numBuf.isNotEmpty() -> commitNumber()
                nav.fullscreen && ui.playState == PlayState.ENDED -> replay()
                else -> nav.key(NavKey.OK, false)
            }
            Screen.LOADING -> {}
        }
    }

    private fun colorKey(code: Int, first: Boolean): Boolean {
        when (code) {
            KeyEvent.KEYCODE_PROG_RED -> { if (first && !nav.fullscreen) longOk() }
            KeyEvent.KEYCODE_PROG_GREEN -> { if (first && nav.fullscreen) { seekProgStart(); nav.showInfo() } }
            KeyEvent.KEYCODE_PROG_YELLOW -> if (first) {
                val ch = if (nav.fullscreen) nav.playing
                    else if (nav.column == Pane.CHANNELS) nav.shown?.channels?.getOrNull(nav.chanSel) else null
                if (ch != null) {
                    if (ch.name in Storage.favorites || Protection.general(ch.group)) toggleFavorite(ch)
                    else toast(S.t("favNoAdult"))
                }
            }
            KeyEvent.KEYCODE_PROG_BLUE -> { if (first) openSettings() }
            else -> return false
        }
        return true
    }

    private fun longOk() {
        if (ui.screen != Screen.MAIN) return
        clearNumber()
        AppLog.i("KEY", "long OK " + nav.place())
        nav.longOk()
    }

    private fun onBack() {
        when {
            ui.pin != null -> closePin(true)
            ui.popup != null -> closePopup(true)
            ui.settings != null -> settingsBack()
            ui.numBuf.isNotEmpty() -> clearNumber()
            ui.screen == Screen.MAIN -> nav.back()
            else -> finish()              // welcome or loading: Back leaves / приветствие или загрузка: выход
        }
    }

    // ---------- our windows / наши окна ----------

    private fun showPopup(p: Popup) {
        AppLog.i("UI", "window open: " + p.what)
        ui.popup = p
        refresh()
    }

    private fun closePopup(cancelled: Boolean) {
        val p = ui.popup ?: return
        ui.popup = null
        refresh()
        if (cancelled) {
            AppLog.i("UI", "window close: " + p.what)
            p.onCancel()
        }
    }

    private fun pickPopup(p: Popup) {
        AppLog.i("UI", "window " + p.what + ": item " + (p.sel + 1))
        ui.popup = null
        refresh()
        p.onPick(p.sel)
    }

    private fun popupKey(p: Popup, k: NavKey) {
        when (k) {
            NavKey.UP -> p.move(-1)
            NavKey.DOWN -> p.move(1)
            else -> {}
        }
        refresh()
    }

    // A message with one button / Сообщение с одной кнопкой
    private fun showMessage(what: String, title: String, text: String) {
        showPopup(Popup(what, title, text, listOf(PopItem(S.t("ok"))), 0, {}))
    }

    // A question: OK = yes (the cursor is on it), Cancel / Вопрос: OK = да (курсор на нём), Отмена
    private fun ask(what: String, title: String, text: String, yes: String, onYes: () -> Unit) {
        showPopup(Popup(what, title, text, listOf(PopItem(yes), PopItem(S.t("cancel"))), 0, { if (it == 0) onYes() }))
    }

    private fun closePin(cancelled: Boolean) {
        val p = ui.pin ?: return
        ui.pin = null
        refresh()
        if (cancelled) {
            AppLog.i("UI", "window close: " + p.what)
            p.onCancel()
        }
    }

    private fun pinKey(p: PinPad, k: NavKey?, digit: Int, first: Boolean) {
        if (digit >= 0) {
            if (first) p.digit(digit)
        } else {
            when (k) {
                NavKey.UP -> p.move(0, -1)
                NavKey.DOWN -> p.move(0, 1)
                NavKey.LEFT -> p.move(-1, 0)
                NavKey.RIGHT -> p.move(1, 0)
                else -> {}
            }
        }
        refresh()
    }

    // ---------- PIN code / PIN-код ----------

    // Asks the existing PIN. The master code leads to "Reset PIN?". onOk gets the PIN entered.
    // Спрашивает заданный PIN. Мастер-код ведёт к «Сбросить PIN-код?».
    private fun askPin(what: String, onOk: () -> Unit, onCancel: () -> Unit = {}) {
        AppLog.i("UI", "window open: pin $what")
        ui.pin = PinPad("pin $what", S.t("pinTitle"), S.t("pinEnter"), S.t("pinEnterHint"), { code ->
            val pad = ui.pin
            when {
                Protection.checkPin(code) -> {
                    AppLog.i("UI", "pin: correct")
                    closePin(false)
                    onOk()
                }
                Protection.isMaster(code) -> {
                    AppLog.i("UI", "pin: master code")
                    closePin(false)
                    ask("reset pin", S.t("pinResetTitle"), S.t("pinResetMsg"), S.t("pinReset")) { removePin("master code") }
                }
                else -> {
                    AppLog.i("UI", "pin: wrong")
                    pad?.reset(S.t("pinWrong"), true)
                    refresh()
                }
            }
        }, onCancel)
        refresh()
    }

    // Creates a new PIN: 4 digits, then the same 4 again. message = why it is needed.
    // Создаёт новый PIN: 4 цифры, затем те же 4 ещё раз. message = зачем он нужен.
    private fun createPin(message: String, onDone: () -> Unit) {
        var firstCode = ""
        AppLog.i("UI", "window open: pin new")
        val start = if (message.isEmpty()) S.t("pinNew") else message
        ui.pin = PinPad("pin new", S.t("pinNew"), start, "", { code ->
            val pad = ui.pin
            if (firstCode.isEmpty()) {
                firstCode = code
                pad?.reset(S.t("pinRepeat"), false)
            } else if (code == firstCode) {
                Protection.setPin(code)
                Storage.save(this)
                AppLog.i("UI", "pin: saved")
                closePin(false)
                toast(S.t("pinSaved"))
                onDone()
                updateSettingsPage()
            } else {
                AppLog.i("UI", "pin: repeat does not match")
                firstCode = ""
                pad?.reset(S.t("pinMismatch"), true)
            }
            refresh()
        }, {})
        refresh()
    }

    // Deleting or resetting the PIN: groups "Locked with PIN" become hidden.
    // Удаление или сброс PIN: группы «По PIN-коду» становятся скрытыми.
    private fun removePin(why: String) {
        Protection.removePin()
        Storage.save(this)
        AppLog.i("UI", "pin: removed ($why)")
        toast(S.t("pinRemoved"))
        afterProtectionChange()
    }

    // ---------- group protection / защита групп ----------

    private fun modeText(m: GroupMode): String = S.t(
        when (m) {
            GroupMode.SHOWN -> "gsVisible"
            GroupMode.PIN -> "gsLocked"
            GroupMode.HIDDEN -> "gsHidden"
        }
    )

    // Weaker protection (Hidden -> anything, Locked -> Shown) needs the PIN once per visit of
    // Settings; without a PIN it must be created first. "Locked" without a PIN also creates one.
    // Ослабление защиты (Скрыта -> любое, По PIN -> Показана) требует PIN один раз за заход в
    // Настройки; без PIN его сначала надо создать. «По PIN» без PIN тоже сначала создаёт его.
    private fun setGroupMode(g: String, next: GroupMode, after: () -> Unit = {}) {
        val cur = Protection.mode(g)
        if (next == cur) {
            after()
            return
        }
        val weaker = cur == GroupMode.HIDDEN || (cur == GroupMode.PIN && next == GroupMode.SHOWN)
        val apply = {
            Protection.modes[g] = next
            if (Protection.openGroup == g) Protection.close()
            Storage.save(this)
            AppLog.i("UI", "group mode: " + cur.code + " -> " + next.code)
            afterProtectionChange()
            after()
        }
        guardWeaker(weaker, next == GroupMode.PIN, apply)
    }

    private fun guardWeaker(weaker: Boolean, needsPin: Boolean, apply: () -> Unit) {
        when {
            !Protection.hasPin() && (weaker || needsPin) ->
                createPin(if (weaker) S.t("pinCreateFirst") else "") { settingsPinOk = true; apply() }
            weaker && !settingsPinOk -> askPin("weaker", { settingsPinOk = true; apply() })
            else -> apply()
        }
    }

    // The "18+ group" mark: putting it on needs nothing, taking it off is like weaker protection.
    // Отметка «Группа 18+»: поставить можно без PIN, снять — как ослабление защиты.
    private fun setAdult(g: String, on: Boolean, after: () -> Unit = {}) {
        val apply = {
            Protection.adult[g] = on
            Storage.save(this)
            AppLog.i("UI", "group 18+ mark: $on")
            afterProtectionChange()
            after()
        }
        if (on) apply() else guardWeaker(true, false, apply)
    }

    // After any change of protection: the rows rebuilt, a channel that
    // can no longer be watched stops, the Settings page is redrawn.
    // После любого изменения защиты: строки пересобираются, канал, который
    // больше нельзя смотреть, останавливается, страница Настроек перерисовывается.
    private fun afterProtectionChange() {
        // 1.5.0: channels of 18+ groups stay in the saved favourites but are not shown (Catalog).
        // 1.5.0: каналы групп 18+ остаются в сохранённом избранном, но не показываются (Catalog).
        val p = nav.playing
        if (p != null && !Protection.viewable(p.group)) {
            AppLog.i("PLAY", "stopped: the group is closed now")
            nav.stopPlayback()
        }
        rebuildRows(reset = false)
        updateSettingsPage()
    }

    override fun openLockedGroup(cat: Category) {
        val g = cat.group ?: return
        askPin("group", {
            Protection.open(g, System.currentTimeMillis())
            AppLog.i("UI", "pin: group opened")
            rebuildRows(reset = false)
            nav.openCategory(cat.id, null)
        })
    }

    // The flag "PIN entered" is dropped after 10 minutes with nothing of its group playing.
    // Флажок «PIN введён» сбрасывается через 10 минут, если ничего из его группы не играет.
    private fun checkLock() {
        val p = nav.playing
        val playingGroup = if (p != null && ui.playState != PlayState.IDLE) p.group else null
        if (Protection.tick(System.currentTimeMillis(), playingGroup)) {
            AppLog.i("UI", "pin: group closed after 10 minutes")
            rebuildRows(reset = false)
        }
    }

    // Long OK on a group: lock it with the PIN or hide it (stronger protection, no PIN needed).
    // Долгое OK на группе: закрыть PIN-кодом или скрыть (усиление, PIN не нужен).
    override fun openGroupMenu(cat: Category) {
        val g = cat.group ?: return
        val acts = ArrayList<Pair<String, () -> Unit>>()
        if (Protection.mode(g) == GroupMode.SHOWN) acts.add(S.t("ctxLock") to { setGroupMode(g, GroupMode.PIN) })
        acts.add(S.t("ctxHide") to { setGroupMode(g, GroupMode.HIDDEN) })
        acts.add(S.t("cancel") to {})
        showPopup(Popup("group menu", cat.title, "", acts.map { PopItem(it.first) }, 0, { acts[it].second() }))
    }

    // ---------- channel number / номер канала ----------

    private fun pressDigit(d: Int) {
        if (playlist == null) return
        var buf = ui.numBuf
        if (buf.length >= 4) buf = ""
        ui.numBuf = buf + d
        handler.removeCallbacks(numberCommit)
        handler.postDelayed(numberCommit, Config.NUMBER_COMMIT_MS)
    }

    private fun clearNumber() {
        handler.removeCallbacks(numberCommit)
        if (ui.numBuf.isNotEmpty()) ui.numBuf = ""
    }

    private fun commitNumber() {
        val n = ui.numBuf.toIntOrNull() ?: 0
        clearNumber()
        if (n <= 0 || ui.screen != Screen.MAIN) return
        if (nav.playNumber(n)) {
            AppLog.i("UI", "channel number: found")
        } else {
            AppLog.i("UI", "channel number: no such channel")
            toast(S.t("noChannel").replace("{n}", n.toString()))
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // ---------- NavHost: what the navigation asks for / что просит навигация ----------

    override fun navChanged() {
        refresh()
        // Full screen on a phone: the system bars are hidden (a swipe from the edge shows them).
        // Полный экран на телефоне: системные панели скрыты (жест от края показывает их).
        val hide = nav.fullscreen
        if (hide != barsHidden) {
            barsHidden = hide
            val bars = WindowCompat.getInsetsController(window, window.decorView)
            if (hide) {
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // A channel starts. The flag "PIN entered" is dropped when the channel is not from its
    // group; the last channel is remembered.
    // Канал включается. Флажок «PIN введён» сбрасывается, если канал не из его группы;
    // последний канал запоминается.
    override fun startChannel(ch: Channel) {
        endArchive()
        resetWatch()
        engine.play(ch)
        val open = Protection.openGroup
        if (open != null && ch.group != open) {
            Protection.close()
            AppLog.i("UI", "pin: group closed, a channel of another group started")
            // After Nav has finished its step / После того как Nav закончит свой шаг
            handler.post { rebuildRows(reset = false) }
        }
        Storage.lastName = ch.name
        Storage.lastGroup = ch.group
        Storage.lastCat = nav.playCat?.id ?: Catalog.ALL
        Storage.save(this)
    }

    override fun stopChannel() {
        endArchive()
        resetWatch()
        engine.stop()
        Protection.touch(System.currentTimeMillis())
    }

    private fun resetWatch() {
        restarts = 0; lastRestart = 0L; okSince = 0L; bufSince = 0L
        livePlayed = false; liveIsFile = false
        ui.playMsg = ""
    }

    private fun onPlayState(state: PlayState) {
        val now = System.currentTimeMillis()
        when (state) {
            PlayState.PLAYING -> {
                bufSince = 0L
                if (okSince == 0L) okSince = now
                ui.playMsg = ""
                val a = arch
                if (a != null) {
                    a.played = true
                } else {
                    livePlayed = true
                    liveIsFile = engine.isFile()
                }
            }
            PlayState.BUFFERING -> {
                if (bufSince == 0L) bufSince = now
                okSince = 0L
            }
            PlayState.STARTING -> { bufSince = 0L; okSince = 0L }
            PlayState.ERROR -> {
                bufSince = 0L; okSince = 0L
                if (streamTrouble("error")) return
            }
            PlayState.ENDED -> {
                bufSince = 0L; okSince = 0L
                if (arch != null) {
                    archiveEnded()
                    return
                }
            }
            PlayState.IDLE -> { bufSince = 0L; okSince = 0L }
        }
        ui.playState = state
        nav.playFailed = state == PlayState.ERROR
        // The playlist is updated in the background once the picture has appeared.
        // Плейлист обновляется в фоне, когда появилась картинка.
        if (state == PlayState.PLAYING && refreshWanted != 0) {
            handler.removeCallbacks(refreshNow)
            handler.postDelayed(refreshNow, 1_500L)
        }
        // The TV guide too, so that the start of the channel is not slowed down.
        // Программа передач — тоже, чтобы не тормозить старт канала.
        if (state == PlayState.PLAYING && epgWanted) {
            handler.removeCallbacks(epgNow)
            handler.postDelayed(epgNow, 1_500L)
        }
        val a = arch
        if (a != null && state == PlayState.PLAYING && a.since == 0L) a.since = System.currentTimeMillis()
    }

    override fun nowMs(): Long = System.currentTimeMillis()

    // ---------- 0.7.1: memory, as the Roku memory monitor / память, как монитор памяти Roku ----------
    private fun memLine(): String {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        return "app memory used " + (used * 100 / rt.maxMemory()) + "% of " + (rt.maxMemory() shr 20) + " MB"
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLog.w("MEM", "the system asks for memory, level $level; " + memLine())
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Epg.dropCaches()
            AppLog.i("MEM", "description cache dropped; " + memLine())
        }
    }


    // ---------- the TV guide / программа передач ----------

    // After a playlist is shown: the copy for its link at once (younger than 24 h), the network
    // after the video starts (no copy, or the copy is older than 12 h).
    // После показа плейлиста: копия для его ссылки сразу (моложе 24 ч), сеть — после старта
    // видео (нет копии или копия старше 12 ч).
    private fun startEpg(pl: Playlist) {
        val link = EpgText.pickUrl(pl.epgUrl)
        if (link.isEmpty()) {
            AppLog.i("EPG", "no link in the playlist" + if (pl.epgUrl.isNotEmpty()) " (\"" + pl.epgUrl.take(40) + "\" is not a link)" else "")
            epgLink = ""
            epgSeq++
            epgWanted = false
            Epg.clear()
            ui.epgState = "nolink"
            epgChanged()
            return
        }
        // The same link: the guide is here or is loading / Та же ссылка: программа есть или грузится
        if (link == epgLink && (Epg.byKey.isNotEmpty() || ui.epgState == "loading")) return
        epgLink = link
        val seq = ++epgSeq
        Epg.clear()
        ui.epgState = "loading"
        ui.epgMb = 0
        epgChanged()
        scope.launch {
            var ok = false
            withContext(Dispatchers.IO) {
                try {
                    ok = Epg.load(Storage.epgFile(this@MainActivity), link)
                } catch (e: Exception) {
                    AppLog.w("EPG", "copy not read: " + e.javaClass.simpleName)
                }
            }
            if (seq != epgSeq || isFinishing) return@launch
            val age = System.currentTimeMillis() - Epg.loadedAt
            if (ok && age < Epg.MAX_AGE_MS) {
                AppLog.i("EPG", "copy: " + Epg.channelsWith + " channels, " + age / 60_000 + " min old")
                ui.epgState = "ready"
                epgChanged()
                if (age > Epg.REFRESH_MS) wantEpg() else scheduleEpgRefresh(Epg.REFRESH_MS - age)
            } else {
                if (ok) Epg.clear()
                wantEpg()
            }
        }
    }

    // Load from the network 1.5 s after the picture appears, or soon if nothing is playing.
    // Загрузка из сети через 1,5 с после появления картинки или скоро, если ничего не играет.
    private fun wantEpg() {
        epgWanted = true
        handler.removeCallbacks(epgNow)
        handler.postDelayed(epgNow, if (nav.playing != null && ui.playState != PlayState.PLAYING) 20_000L else 1_500L)
    }

    private fun scheduleEpgRefresh(ms: Long) {
        handler.removeCallbacks(epgNow)
        handler.postDelayed({ wantEpg() }, maxOf(60_000L, ms))
    }

    private fun loadEpg() {
        epgWanted = false
        val link = epgLink
        val pl = playlist ?: return
        if (link.isEmpty()) return
        val seq = ++epgSeq
        val hadOld = Epg.byKey.isNotEmpty()
        if (!hadOld) ui.epgState = "loading"
        AppLog.i("EPG", "load " + Mask.url(link) + (if (hadOld) " (update, the old guide stays)" else ""))
        val channels = pl.channels
        // 1.5.0: channels with an archive keep the guide as deep as their archive (up to 14 days).
        // 1.5.0: каналы с архивом хранят программу на глубину своего архива (до 14 дней).
        val depth = HashMap<String, Int>()
        for (ch in channels) {
            val info = archInfo(ch) ?: continue
            val k = EpgText.key(ch)
            if ((depth[k] ?: 0) < info.d) depth[k] = info.d
        }
        epgLoading = true
        epgTotalMb = 0L
        scope.launch {
            var result: EpgResult? = null
            var error = ""
            withContext(Dispatchers.IO) {
                // 0.7.1: the guide is parsed with a low priority, so that the screen and the search
                // do not wait for it (it took 200% of the processor)
                // 0.7.1: программа разбирается с низким приоритетом, чтобы экран и поиск её не ждали
                val tid = android.os.Process.myTid()
                val oldPri = android.os.Process.getThreadPriority(tid)
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                try {
                    result = Epg.download(link, channels, depth, { part, bytes, total ->
                        // The first load shows what is parsed every 20 MB / Первая загрузка показывает разобранное каждые 20 МБ
                        if (!hadOld) handler.post {
                            if (seq == epgSeq) {
                                Epg.byKey = part
                                ui.epgMb = bytes shr 20
                                epgTotalMb = total shr 20
                                epgChanged()
                            }
                        } else handler.post {
                            if (seq == epgSeq) {
                                ui.epgMb = bytes shr 20
                                epgTotalMb = total shr 20
                                updateSettingsPage()
                            }
                        }
                    }, { seq != epgSeq || isFinishing })
                } catch (e: LoadError) {
                    error = e.code + if (e.status > 0) " " + e.status else ""
                } catch (e: Exception) {
                    error = e.javaClass.simpleName + ": " + (e.message ?: "")
                } finally {
                    android.os.Process.setThreadPriority(oldPri)
                }
                val r = result
                if (r != null && seq == epgSeq) {
                    Epg.set(r, link, System.currentTimeMillis())
                    try {
                        Epg.save(Storage.epgFile(this@MainActivity))
                    } catch (e: Exception) {
                        AppLog.w("EPG", "copy not saved: " + e.javaClass.simpleName)
                    }
                }
            }
            if (seq != epgSeq || isFinishing) return@launch
            epgLoading = false
            if (result != null) {
                ui.epgState = "ready"
                AppLog.i("EPG", "ready: " + Epg.channelsWith + " channels with a guide out of " + channels.size)
                AppLog.i("MEM", memLine())
                scheduleEpgRefresh(Epg.REFRESH_MS)
            } else {
                AppLog.e("EPG", "not loaded: " + error)
                ui.epgState = if (Epg.byKey.isNotEmpty() && hadOld) "ready" else "error"
                if (!hadOld) Epg.byKey = emptyMap()
                // Again in 30 minutes / Ещё раз через 30 минут
                scheduleEpgRefresh(30 * 60_000L)
            }
            ui.epgMb = 0
            epgChanged()
        }
    }

    private fun epgChanged() {
        refreshFind(false)       // 1.6.0: a new guide — recount the programme results / пересчёт результатов
        ui.epgTick++
        nav.refreshGuide()
        updateSettingsPage()
        refresh()
    }

    // ---------- programmes, archive / передачи, архив ----------

    // OK on a programme: on air -> live (a second OK -> full screen), past -> archive,
    // future -> description.
    // OK на передаче: идёт сейчас -> эфир (второй OK -> полный экран), прошла -> архив,
    // будущая -> описание.
    // Every second: 25 s of buffering is trouble; after 2 minutes of normal play the count of
    // restarts is reset; the labels of a shift archive follow the programmes.
    // Каждую секунду: 25 с буферизации — неполадка; после 2 минут нормального показа счёт
    // перезапусков сбрасывается; подписи shift-архива идут за передачами.
    private fun watchTick() {
        val now = System.currentTimeMillis()
        if (bufSince > 0 && now - bufSince > 25_000L) {
            bufSince = 0L
            streamTrouble("buffering 25 s")
        }
        if (okSince > 0 && now - okSince > 120_000L && restarts > 0) {
            AppLog.i("PLAY", "watch: 2 minutes of normal play, restarts reset")
            restarts = 0
        }
        val a = arch
        if (a != null && a.played && archPos(a) * 1000 >= a.prog.e + 15_000L) {
            // The stream goes on by itself (shift): only the labels change.
            // Поток идёт сам (shift): меняются только подписи.
            val next = nextProg(a)
            if (next != null) {
                a.prog = next
                ui.archive = next
                AppLog.i("PLAY", "archive: the next programme " + TimeText.hm(next.s) + " (the stream goes on)")
            }
        }
    }

    // Restart the stream if it may be restarted. true = handled (the state is not shown).
    // Перезапустить поток, если можно. true = обработано (состояние не показывается).
    private fun streamTrouble(why: String): Boolean {
        val now = System.currentTimeMillis()
        // An error and the end of the stream come in a pair: the second restart within 3 s is not made.
        // Ошибка и конец потока приходят парой: второй перезапуск в течение 3 с не делается.
        if (lastRestart > 0 && now - lastRestart < 3_000L) return true
        val a = arch
        if (a != null) {
            if (!a.played) {
                AppLog.w("PLAY", "archive: never started ($why)")
                engine.stop()
                ui.playMsg = S.t("archNoStart")
                showState(PlayState.ERROR)
                return true
            }
            if (archPos(a) * 1000 >= a.prog.e) {
                archiveEnded()
                return true
            }
            if (restarts < 3) {
                restarts++
                lastRestart = now
                AppLog.w("PLAY", "watch: archive $why, restart $restarts of 3 from " + TimeText.hm(archPos(a) * 1000))
                playArchiveAt(a, archPos(a))
                return true
            }
            AppLog.e("PLAY", "watch: archive broke off after 3 restarts")
            engine.stop()
            ui.playMsg = S.t("archBroken")
            showState(PlayState.ERROR)
            return true
        }
        val ch = nav.playing ?: return false
        if (!livePlayed || liveIsFile || restarts >= 3) {
            if (restarts >= 3) AppLog.e("PLAY", "watch: the channel broke off after 3 restarts")
            return false
        }
        restarts++
        lastRestart = now
        AppLog.w("PLAY", "watch: live $why, restart $restarts of 3")
        engine.play(ch)
        return true
    }

    private fun showState(state: PlayState) {
        ui.playState = state
        nav.playFailed = state == PlayState.ERROR
    }

    // The programme after the archive one / Передача после архивной
    private fun nextProg(a: ArchSession): Prog? =
        Epg.list(a.ch).firstOrNull { it.s >= a.prog.e - 1000L && it.s > a.prog.s }

    // 1.5.0: the archive programme has ended: the next one from the archive, or live if it is on
    // air now; nothing after it — "The end".
    // 1.5.0: передача архива закончилась: следующая из архива или эфир, если она идёт сейчас;
    // после неё ничего — «Конец».
    private fun archiveEnded() {
        val a = arch ?: return
        val now = System.currentTimeMillis()
        val next = nextProg(a)
        when {
            next == null || next.s > now -> {
                AppLog.i("PLAY", "archive: ended")
                showState(PlayState.ENDED)
            }
            next.e > now -> {
                AppLog.i("PLAY", "archive: ended, the next programme is on air — live")
                endArchive()
                resetWatch()
                engine.play(a.ch)
            }
            else -> {
                AppLog.i("PLAY", "archive: ended, the next programme " + TimeText.hm(next.s))
                a.prog = next
                a.played = false
                ui.archive = next
                playArchiveAt(a, next.s / 1000)
            }
        }
        nav.showInfo()
    }

    // OK on a programme: on air -> live, past -> archive (both full screen at once, 1.5.0),
    // future -> description.
    // OK на передаче: в эфире -> эфир, прошла -> архив (оба сразу на весь экран, 1.5.0),
    // будущая -> описание.
    override fun programmeOk(ch: Channel, p: Prog) {
        val now = System.currentTimeMillis()
        when {
            p.s > now -> showDescription(ch, p)
            p.e > now -> {
                if (arch == null && sameChannel(nav.playing, ch) && !nav.playFailed) nav.markPlaying(full = true)
                else nav.startSelected(full = true)
            }
            else -> startArchive(ch, p)
        }
    }

    // On air or in the archive / В эфире или в архиве
    override fun canWatch(ch: Channel, p: Prog): Boolean {
        val now = System.currentTimeMillis()
        if (p.s > now) return false
        if (p.e > now) return true
        return Catchup.covers(archInfo(ch), p.s / 1000, now / 1000)
    }

    // The guide of a channel from "from" (SPEC 1.5.0 / 1.5.1): "+ Load one more day" while the
    // archive of the channel goes deeper, then "— start of the channel archive —".
    // Программа канала с «from» (SPEC 1.5.0 / 1.5.1): «+ Загрузить ещё сутки», пока архив канала
    // глубже, затем «— начало архива канала —».
    override fun guideRows(ch: Channel, from: Long): List<Prog> {
        val r = Epg.range(ch, from)
        if (r.list.isEmpty()) return Epg.list(ch)
        val info = archInfo(ch) ?: return r.list
        val depthFrom = System.currentTimeMillis() - minOf(info.d, 14) * Epg.DAY
        return if (r.more && from > depthFrom + 60_000L) {
            listOf(Prog(Nav.MORE, Nav.MORE, S.t("loadMore"), "", -1L, "")) + r.list
        } else if (r.list[0].s > depthFrom + 12 * 3600_000L) {
            // 1.5.2: the provider sent no earlier days (more than 12 h short of the archive depth)
            // 1.5.2: провайдер не прислал более ранних дней (не хватает больше 12 ч до глубины архива)
            listOf(Prog(Nav.GAP, Nav.GAP, S.t("archGap").replace("{n}", info.d.toString()), "", -1L, "")) + r.list
        } else {
            listOf(Prog(Nav.HEAD, Nav.HEAD, S.t("archStart").replace("{n}", info.d.toString()), "", -1L, "")) + r.list
        }
    }

    private fun archInfo(ch: Channel): ArchInfo? {
        val sp = Storage.byId(currentId) ?: return null
        return Catchup.info(ch, sp.archT, sp.archD)
    }

    // A programme from the archive, from its start. A second OK on the same one -> full screen.
    // Передача из архива с начала. Второй OK на той же -> полный экран.
    private fun startArchive(ch: Channel, p: Prog) {
        val now = System.currentTimeMillis()
        val info = archInfo(ch)
        if (info == null) {
            AppLog.i("PLAY", "archive: not set up for this playlist")
            showMessage("archive", S.t("archLabel"), S.t("archNotSet"))
            return
        }
        if (!Catchup.covers(info, p.s / 1000, now / 1000)) {
            AppLog.i("PLAY", "archive: older than " + info.d + " days")
            showMessage("archive", S.t("archLabel"), S.t("archUnavailable"))
            return
        }
        val a = arch
        if (a != null && a.prog.s == p.s && sameChannel(a.ch, ch) && sameChannel(nav.playing, ch)) {
            nav.markPlaying(full = true)
            return
        }
        // A channel of another group drops the "PIN entered" flag, as for the live stream.
        // Канал другой группы сбрасывает флажок «PIN введён», как и для эфира.
        val open = Protection.openGroup
        if (open != null && ch.group != open) {
            Protection.close()
            handler.post { rebuildRows(reset = false) }
        }
        resetWatch()
        val s = ArchSession(ch, p, info)
        arch = s
        ui.archive = p
        AppLog.i("PLAY", "archive: type " + info.t + ", programme " + TimeText.hm(p.s) + "-" + TimeText.hm(p.e))
        playArchiveAt(s, p.s / 1000)
        // The archive is not remembered as the last channel / Архив последним каналом не запоминается
        nav.markPlaying(full = true)
    }

    private fun playArchiveAt(s: ArchSession, startSec: Long) {
        handler.removeCallbacks(seekIdle)
        seekBack = -1L
        s.startSec = startSec
        s.since = 0L
        val url = Catchup.url(s.ch.url, s.info, startSec, s.prog.e / 1000, System.currentTimeMillis() / 1000)
        engine.play(s.ch, url)
    }

    private fun endArchive() {
        handler.removeCallbacks(seekIdle)
        seekBack = -1L
        if (arch != null) {
            arch = null
            ui.archive = null
        }
    }

    private fun archPos(s: ArchSession): Long =
        s.startSec + if (s.since > 0) (System.currentTimeMillis() - s.since) / 1000 else 0L

    // ---------- 1.6.0: seek in full screen / перемотка на полном экране ----------
    // Presses only move the target (Left/Right ±1 min, rewind/fast forward ±10 min) and show it:
    // "Live" or "Archive: -0:45:34" (over a day: "-1 day 0:45:34"). Only OK starts the stream from
    // there: target "now" — live, else the archive from that time. Back or 15 s without presses
    // cancel the target. Live channels with an archive and the archive; files seek at once.
    // Нажатия только двигают цель (влево/вправо ±1 мин, перемотка ±10 мин) и показывают её:
    // «Эфир» или «Архив: -0:45:34» (больше суток — «-1 день и 0:45:34»). Поток с выбранного места
    // запускает только OK: цель «сейчас» — эфир, иначе — архив с этого времени. Назад или 15 с без
    // нажатий — цель отменяется. Эфир канала с архивом и архив; файлы перематываются сразу.
    override fun seek(d: Int) {
        seekBy(d, archStep = 60L, fileStep = 10_000L)
    }

    private fun playingInfo(): ArchInfo? = nav.playing?.let { archInfo(it) }

    // Where the show is: seconds back from now (live = 0) / Где показ: секунд назад от «сейчас»
    private fun curBack(): Long {
        val a = arch ?: return 0L
        return maxOf(0L, System.currentTimeMillis() / 1000 - archPos(a))
    }

    private fun seekBy(d: Int, archStep: Long, fileStep: Long) {
        if (arch == null && engine.isFile()) {
            engine.seekBy(d * fileStep)
            nav.showInfo()
            updatePosition()
            return
        }
        val info = playingInfo()
        if (info == null) {
            nav.showInfo()
            return
        }
        val base = if (seekBack >= 0) seekBack else curBack()
        if (seekBack < 0) seekFrom = base
        seekBack = (base - d * archStep).coerceIn(0L, info.d * 86400L)
        handler.removeCallbacks(seekIdle)
        handler.postDelayed(seekIdle, 15_000L)
        nav.showInfo()
        updatePosition()
    }

    // 0.7.1: target = the start of the programme the show (or the target) is in; once more —
    // the start of the previous one. Like any seek it waits for OK. Files: 15 s back.
    // 0.7.1: цель — начало передачи, в которой показ (или цель); ещё раз — начало предыдущей.
    // Как любая перемотка, ждёт OK. Файлы — 15 с назад.
    override fun seekProgStart() {
        val ch = nav.playing ?: return
        if (arch == null && engine.isFile()) {
            engine.seekBy(-15_000L)
            nav.showInfo()
            updatePosition()
            return
        }
        val info = playingInfo()
        if (info == null) {
            nav.showInfo()
            return
        }
        val nowS = System.currentTimeMillis() / 1000
        val cur = if (seekBack >= 0) seekBack else curBack()
        val at = nowS - cur
        var p = progAt(ch, at)
        if (p != null && at - p.s / 1000 < 5) p = progAt(ch, p.s / 1000 - 1) ?: p
        if (p == null) {
            AppLog.i("PLAY", "seek: no programme for the start")
            nav.showInfo()
            return
        }
        if (seekBack < 0) seekFrom = cur
        seekBack = (nowS - p.s / 1000).coerceIn(0L, info.d * 86400L)
        AppLog.i("PLAY", "seek: start of the programme " + TimeText.hm(p.s))
        handler.removeCallbacks(seekIdle)
        handler.postDelayed(seekIdle, 15_000L)
        nav.showInfo()
        updatePosition()
    }

    // "-0:12:00" / "+0:03:00" / "-1 day 0:12:00": the shift from the place that played
    // «-0:12:00» / «+0:03:00» / «-1 день и 0:12:00»: сдвиг от места, которое играло
    private fun shiftText(d: Long): String {
        val a = Math.abs(d)
        val days = a / 86400
        val r = a % 86400
        val hms = (r / 3600).toString() + ":" + "%02d".format(r / 60 % 60) + ":" + "%02d".format(r % 60)
        val sign = if (d > 0) "-" else if (d < 0) "+" else "±"
        if (days == 0L) return sign + hms
        val n = days.toInt()
        val m10 = n % 10
        val m100 = n % 100
        val w = S.t(if (m10 == 1 && m100 != 11) "dayOne" else if (m10 in 2..4 && (m100 < 12 || m100 > 14)) "dayFew" else "dayMany")
        return sign + n + " " + w + " " + hms
    }

    override fun seekPending(): Boolean = seekBack >= 0

    override fun seekCancel(why: String): Boolean {
        if (seekBack < 0) return false
        seekBack = -1L
        handler.removeCallbacks(seekIdle)
        AppLog.i("PLAY", "seek cancelled: $why")
        nav.showInfo()
        updatePosition()
        return true
    }

    override fun seekApply() {
        val b = seekBack
        seekBack = -1L
        handler.removeCallbacks(seekIdle)
        val ch = nav.playing ?: return
        if (b < 0) return
        AppLog.i("PLAY", "seek: OK at $b s back")
        if (b < 30) {
            startChannel(ch)                 // "now" — live / «сейчас» — эфир
        } else {
            val info = archInfo(ch) ?: return
            val at = System.currentTimeMillis() / 1000 - b
            // No guide: a one-hour slot from the chosen place / Программы нет — свой час от выбранного места
            val p = progAt(ch, at) ?: Prog(at * 1000, (at + 3600) * 1000, ch.name, "", -1L, "")
            resetWatch()
            val s = ArchSession(ch, p, info)
            arch = s
            ui.archive = p
            playArchiveAt(s, at)
        }
        nav.showInfo()
        updatePosition()
    }

    // The programme of a channel at the moment "at" (s), with the guide shift / Передача в момент at
    private fun progAt(ch: Channel, at: Long): Prog? =
        Epg.list(ch).firstOrNull { it.s / 1000 <= at && at < it.e / 1000 }

    // "Live" / "Archive: -0:45:34" / "Archive: -1 day 0:45:34"
    private fun seekLabel(back: Long): String {
        if (back <= 0) return S.t("seekLive")
        val d = back / 86400
        val r = back % 86400
        val hms = (r / 3600).toString() + ":" + "%02d".format(r / 60 % 60) + ":" + "%02d".format(r % 60)
        if (d == 0L) return S.t("seekArch").replace("{t}", hms)
        val n = d.toInt()
        val m10 = n % 10
        val m100 = n % 100
        val w = S.t(if (m10 == 1 && m100 != 11) "dayOne" else if (m10 in 2..4 && (m100 < 12 || m100 > 14)) "dayFew" else "dayMany")
        return S.t("seekArchDays").replace("{d}", n.toString()).replace("{w}", w).replace("{t}", hms)
    }

    // Fast forward / rewind: live with an archive and the archive ±10 min (1.6.0), file ±30 s;
    // Play/Pause for files.
    // Перемотка: эфир с архивом и архив ±10 мин (1.6.0), файл ±30 с; Play/Pause для файлов.
    private fun mediaKey(code: Int, first: Boolean): Boolean {
        val d = when (code) {
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> 1
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> -1
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> 0
            KeyEvent.KEYCODE_MEDIA_STOP -> 2
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 3      // 0.7.1: start of the programme / начало передачи
            else -> return false
        }
        if (!first || nav.playing == null) return true
        // 1.5.0: Stop restarts the stream (the archive from the same place).
        // 1.5.0: Stop перезапускает поток (архив — с того же места).
        if (d == 3) {
            if (nav.fullscreen) seekProgStart()
            return true
        }
        if (d == 2) {
            seekCancel("Stop")
            val a = arch
            AppLog.i("PLAY", "restart by the Stop key")
            restarts = 0
            if (a != null) playArchiveAt(a, archPos(a)) else nav.playing?.let { engine.play(it) }
            nav.showInfo()
            return true
        }
        if (d == 0) {
            if (engine.isFile() && arch == null) {
                engine.togglePause()
                nav.showInfo()
            }
        } else {
            seekBy(d, archStep = 600L, fileStep = 30_000L)
        }
        return true
    }

    // OK on "The end": the file again from the start, the archive programme again.
    // OK на «Конец»: файл снова с начала, передача архива снова.
    private fun replay() {
        val a = arch
        if (a != null) {
            playArchiveAt(a, a.prog.s / 1000)
        } else {
            val ch = nav.playing ?: return
            engine.play(ch)
        }
        nav.showInfo()
    }

    // The position line of the full screen: archive and files.
    // Строка позиции на полном экране: архив и файлы.
    private fun updatePosition() {
        if (!nav.fullscreen) {
            if (ui.posFrac >= 0f) ui.posFrac = -1f
            if (ui.seekText.isNotEmpty()) { ui.seekText = ""; ui.seekShift = "" }
            return
        }
        // 1.6.0: the seek target until OK, and where the show is ("Live" / "Archive: -0:45:34")
        // 1.6.0: цель перемотки до OK и где показ («Эфир» / «Архив: -0:45:34»)
        val pc = nav.playing
        if (seekBack >= 0 && pc != null) {
            val tp = if (seekBack >= 30) progAt(pc, System.currentTimeMillis() / 1000 - seekBack) else null
            ui.seekText = "→ " + seekLabel(seekBack) + (if (tp != null) "   ·   " + TimeText.hm(tp.s) + " " + tp.t else "") +
                "\n" + S.t("seekOk")
            ui.seekShift = S.t("seekShift").replace("{v}", shiftText(seekBack - seekFrom))
        } else if (ui.seekText.isNotEmpty()) {
            ui.seekText = ""
            ui.seekShift = ""
        }
        ui.whereText = if (pc != null && ui.playState == PlayState.PLAYING && playingInfo() != null) seekLabel(curBack()) else ""
        val a = arch
        if (a != null) {
            val pos = archPos(a)
            val s = a.prog.s / 1000
            val e = a.prog.e / 1000
            ui.posText = TimeText.hm(pos * 1000) + "  (" + TimeText.clock((pos - s) * 1000) + " / " + TimeText.clock((e - s) * 1000) + ")"
            ui.posFrac = if (e > s) ((pos - s).toFloat() / (e - s)).coerceIn(0f, 1f) else 0f
        } else if (engine.isFile()) {
            val d = engine.duration()
            ui.posText = TimeText.clock(engine.position()) + " / " + TimeText.clock(d) + if (engine.isPaused()) "  ||" else ""
            ui.posFrac = if (d > 0) (engine.position().toFloat() / d).coerceIn(0f, 1f) else 0f
        } else if (ui.posFrac >= 0f) {
            ui.posFrac = -1f
        }
    }

    // A description window: the short text at once, the full one from the file when it comes.
    // Окно описания: короткий текст сразу, полный — из файла, когда придёт.
    private fun showDescription(ch: Channel, p: Prog) {
        val now = System.currentTimeMillis()
        val head = TimeText.dayPrefix(p.s, now) + TimeText.hm(p.s) + " – " + TimeText.hm(p.e) + "  ·  " + ch.name + "\n\n"
        val items = ArrayList<PopItem>()
        items.add(PopItem(S.t("ok")))
        val canWatch = p.s <= now
        if (canWatch) items.add(PopItem(S.t("ctxWatch")))
        val known = Epg.descOf(p)
        val pop = Popup("description", p.t, head + known.ifEmpty { S.t("noDesc") }, items, 0, { i -> if (i == 1) programmeOk(ch, p) })
        showPopup(pop)
        if (p.off < 0) return
        val t0 = System.currentTimeMillis()
        scope.launch {
            var full: String? = null
            withContext(Dispatchers.IO) {
                try {
                    full = Epg.fullDesc(p)
                } catch (e: Exception) {
                    AppLog.w("EPG", "description: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
                }
            }
            val f = full
            AppLog.i("UI", "description: " + (if (f != null) "file, " + f.length + " characters" else "memory, " + p.d.length + " characters") +
                " in " + (System.currentTimeMillis() - t0) + " ms")
            if (f != null && f.isNotEmpty()) {
                Epg.putDesc(p, f)
                if (ui.popup === pop) {
                    pop.message = head + f
                    refresh()
                }
            }
        }
    }

    private fun readDesc(p: Prog) {
        if (Epg.hasDesc(p) || p.off < 0) return
        val k = p.cid + "|" + p.s
        if (!descWanted.add(k)) return
        scope.launch {
            var full: String? = null
            withContext(Dispatchers.IO) {
                try {
                    full = Epg.fullDesc(p)
                } catch (e: Exception) {
                    AppLog.w("EPG", "description: " + e.javaClass.simpleName)
                }
            }
            descWanted.remove(k)
            val f = full
            if (f != null) {
                Epg.putDesc(p, f)
                ui.epgTick++
            }
        }
    }

    // Long OK on a programme (in the guide or a search result).
    // Долгое OK на передаче (в программе канала или результате поиска).
    override fun openProgrammeMenu(ch: Channel, p: Prog, inResults: Boolean) {
        val now = System.currentTimeMillis()
        val acts = ArrayList<Pair<String, () -> Unit>>()
        acts.add(S.t("ctxDesc") to { showDescription(ch, p) })
        if (p.s <= now) acts.add(S.t("ctxWatch") to { programmeOk(ch, p) })
        if (inResults) {
            if (ch.name in Storage.favorites) acts.add(S.t("ctxFavRemove") to { toggleFavorite(ch) })
            else if (Protection.general(ch.group)) acts.add(S.t("ctxFavAdd") to { toggleFavorite(ch) })
            if (Protection.viewable(ch.group)) acts.add(S.t("ctxGoGroup") to { nav.openCategory(Catalog.groupId(ch.group), ch) })
        }
        acts.add(S.t("cancel") to {})
        showPopup(Popup("programme menu", p.t, "", acts.map { PopItem(it.first) }, 0, { acts[it].second() }))
    }

    // ---------- left column rows / строки левой колонки ----------

    // reset = true for a new playlist; false keeps the cursor (language, favourites, search, modes).
    // reset = true для нового плейлиста; false сохраняет курсор (язык, избранное, поиск, режимы).
    private fun rebuildRows(reset: Boolean) {
        nav.setRows(Catalog.rows(playlist, Storage.favorites, searchCat) { key -> S.t(key) }, reset)
    }

    // ---------- text input / ввод текста ----------

    // A system window with one text field: the remote and the on-screen keyboard work in it.
    // One press of OK / "Done" could work twice (in the closing window and in the one that opens
    // after it), so for a short time after opening the window ignores OK.
    // Системное окно с одним полем ввода: в нём работают пульт и экранная клавиатура. Одно нажатие
    // OK / «Готово» могло сработать дважды (в закрывающемся окне и в том, что открылось следом),
    // поэтому короткое время после открытия окно не принимает OK.
    private fun showInput(
        what: String, title: String, message: String, text: String, hint: String,
        isLink: Boolean, okText: String = S.t("ok"), onSubmit: (String) -> Unit
    ) {
        input?.dismiss()
        AppLog.i("UI", "input open: $what")
        val field = EditText(this)
        field.setSingleLine(true)
        field.inputType = if (isLink) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        else InputType.TYPE_CLASS_TEXT
        field.imeOptions = if (isLink) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_SEARCH
        field.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(if (isLink) TextUtil.MAX_URL else 100))
        field.hint = hint
        field.setText(text)
        field.setSelection(field.text.length)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this)
        box.setPadding(pad, 0, pad, 0)
        box.addView(field)

        val d = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(box)
            .setPositiveButton(okText, null)          // the click is set below / нажатие задаётся ниже
            .setNegativeButton(S.t("cancel")) { _, _ -> AppLog.i("UI", "input close: cancel") }
            .setOnCancelListener { AppLog.i("UI", "input close: back") }
            .create()
        val submit = {
            if (SystemClock.elapsedRealtime() - inputShownAt >= Config.DIALOG_GUARD_MS) {
                d.dismiss()
                onSubmit(field.text.toString())
            } else {
                AppLog.i("UI", "input: early OK ignored")
            }
        }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEARCH) {
                submit()
                true
            } else {
                false
            }
        }
        input = d
        inputShownAt = SystemClock.elapsedRealtime()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { submit() }
    }

    // editId = 0: a new playlist; else the link of that playlist is changed.
    // On an error the window opens again with the same text and the error.
    // editId = 0: новый плейлист; иначе меняется ссылка этого плейлиста.
    // При ошибке окно открывается снова с тем же текстом и ошибкой.
    private fun showUrlDialog(editId: Int, text: String, error: String) {
        var message = S.t("urlMsg")
        if (ui.isTv) message += "\n\n" + S.t("hintKeyboard")
        if (error.isNotEmpty()) message = error + "\n\n" + message
        showInput(
            what = (if (editId == 0) "new link" else "edit link") + (if (error.isNotEmpty()) " (with error)" else ""),
            title = S.t(if (editId == 0) "urlTitle" else "editTitle"),
            message = message, text = text, hint = S.t("urlPlaceholder"), isLink = true
        ) { raw -> submitUrl(editId, raw) }
    }

    private fun addPlaylistDialog() {
        if (Storage.playlists.size >= Storage.MAX_PLAYLISTS) {
            showMessage("limit", S.t("playlistsTitle"), S.t("limitReached").replace("{n}", Storage.MAX_PLAYLISTS.toString()))
            return
        }
        showUrlDialog(0, "", "")
    }

    private fun submitUrl(editId: Int, raw: String) {
        val url = TextUtil.normalizeUrl(raw)
        if (url.isEmpty()) {
            AppLog.i("UI", "input: empty")
            return
        }
        if (!TextUtil.isValidUrl(url)) {
            AppLog.i("UI", "input: not a web link")
            showUrlDialog(editId, raw, S.t("invalidUrl"))
            return
        }
        // A link that is already saved opens that playlist / Уже сохранённая ссылка открывает тот плейлист
        val dup = Storage.byUrl(url)
        if (dup != null && dup.id != editId) {
            AppLog.i("UI", "input: the playlist is already saved")
            toast(S.t("dupOpened"))
            openSaved(dup, startup = false)
            return
        }
        if (dup != null && dup.id == editId && dup.id == currentId) return
        loadFromInput(editId, url)
    }

    // A typed link: saved only after a successful load; on an error the window opens again and
    // the old channel list stays.
    // Введённая ссылка: сохраняется только после успешной загрузки; при ошибке окно открывается
    // снова, а прежний список каналов остаётся.
    private fun loadFromInput(editId: Int, url: String) {
        val seq = ++loadSeq
        ui.busy = S.t("loading")
        scope.launch {
            var result: Loaded? = null
            var error: LoadError? = null
            withContext(Dispatchers.IO) {
                try {
                    result = PlaylistLoader.load(url)
                } catch (e: LoadError) {
                    error = e
                } catch (e: Exception) {
                    AppLog.e("ERR", "playlist: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
                    error = LoadError("network")
                }
            }
            if (seq != loadSeq || isFinishing) return@launch
            ui.busy = ""
            val r = result
            if (r == null) {
                showUrlDialog(editId, url, errorText(error))
                return@launch
            }
            val p: SavedPlaylist
            val old = if (editId != 0) Storage.byId(editId) else null
            if (old != null) {
                old.url = url
                old.name = TextUtil.playlistName(url)
                p = old
                AppLog.i("UI", "playlist link changed")
            } else {
                p = Storage.add(url)
                AppLog.i("UI", "playlist added: " + Storage.playlists.size + " saved")
            }
            Storage.writeCache(this@MainActivity, p.id, r.text)
            showPlaylist(p, r.playlist, startup = false)
            ui.stale = false
            plFreshAt = System.currentTimeMillis()
        }
    }

    // ---------- playlists / плейлисты ----------

    // A saved playlist: the copy is shown at once and the list is updated in the background
    // after the video starts; without a copy it is loaded from the network.
    // Сохранённый плейлист: копия показывается сразу, а список обновляется в фоне после старта
    // видео; без копии он загружается из сети.
    private fun openSaved(p: SavedPlaylist, startup: Boolean) {
        val seq = ++loadSeq
        if (ui.screen == Screen.MAIN) nav.stopPlayback()
        if (ui.screen != Screen.MAIN) ui.screen = Screen.LOADING else ui.busy = S.t("loading")
        scope.launch {
            var copy: Playlist? = null
            withContext(Dispatchers.IO) {
                val text = Storage.readCache(this@MainActivity, p.id)
                if (text != null) copy = PlaylistLoader.parse(text, "copy")
            }
            if (seq != loadSeq || isFinishing) return@launch
            val c = copy
            if (c != null && c.channels.isNotEmpty()) {
                ui.busy = ""
                ui.stale = false
                plFreshAt = 0L
                showPlaylist(p, c, startup)
                // The fresh list is loaded after the video starts, or soon if nothing plays.
                // Свежий список грузится после старта видео или скоро, если ничего не играет.
                refreshWanted = p.id
                handler.removeCallbacks(refreshNow)
                handler.postDelayed(refreshNow, if (nav.playing != null) 15_000L else 1_500L)
                return@launch
            }

            var result: Loaded? = null
            var error: LoadError? = null
            withContext(Dispatchers.IO) {
                try {
                    result = PlaylistLoader.load(p.url)
                } catch (e: LoadError) {
                    error = e
                } catch (e: Exception) {
                    AppLog.e("ERR", "playlist: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
                    error = LoadError("network")
                }
            }
            if (seq != loadSeq || isFinishing) return@launch
            ui.busy = ""
            val r = result
            if (r != null) {
                Storage.writeCache(this@MainActivity, p.id, r.text)
                ui.stale = false
                plFreshAt = System.currentTimeMillis()
                showPlaylist(p, r.playlist, startup)
            } else if (startup || playlist == null) {
                // No copy and no network: the error text in the channel column, the cursor on
                // "> Playlists", no window.
                // Нет ни копии, ни сети: текст ошибки в колонке каналов, курсор на «> Плейлисты»,
                // без окна.
                currentId = p.id
                playlist = null
                searchQuery = ""
                searchCat = null
                ui.playlistName = p.name
                ui.listError = errorText(error)
                rebuildRows(reset = true)
                ui.screen = Screen.MAIN
            } else {
                showMessage("playlist error", S.t("errTitle"), errorText(error))
            }
        }
    }

    // A new channel list on the screen / Новый список каналов на экране
    private fun showPlaylist(p: SavedPlaylist, pl: Playlist, startup: Boolean) {
        val samePlaylist = p.id == currentId && playlist != null
        if (!samePlaylist) nav.stopPlayback()
        currentId = p.id
        Storage.lastOkId = p.id
        playlist = pl
        searchQuery = ""
        searchCat = null
        if (Protection.noteGroups(Catalog.groupsOf(pl).keys)) AppLog.i("UI", "new groups checked for 18+")
        Storage.save(this)
        ui.playlistName = p.name
        ui.listError = ""
        rebuildRows(reset = true)
        ui.screen = Screen.MAIN
        if (startup) autoStartLast()
        startEpg(pl)
    }

    // The last channel starts if its group is Shown and has no 18+ mark; otherwise the cursor
    // stays on "All channels", channel 1.
    // Последний канал включается, если его группа «Показана» и без отметки 18+; иначе курсор
    // остаётся на «Все каналы», канал 1.
    private fun autoStartLast() {
        if (Storage.lastName.isEmpty()) return
        if (!Protection.general(Storage.lastGroup)) {
            AppLog.i("APP", "last channel: not started (its group is hidden, locked or 18+)")
            return
        }
        if (nav.autoStart(Storage.lastCat, Storage.lastName, Storage.lastGroup)) {
            AppLog.i("APP", "last channel: started")
        } else {
            AppLog.i("APP", "last channel: not in this playlist")
        }
    }

    // The fresh copy of the current playlist; the cursor and the playing channel stay.
    // Свежая копия текущего плейлиста; курсор и играющий канал остаются.
    private fun backgroundRefresh() {
        val id = refreshWanted
        refreshWanted = 0
        val p = Storage.byId(id) ?: return
        if (id != currentId) return
        updatePlaylist(p, manual = false)
    }

    private fun updatePlaylist(p: SavedPlaylist, manual: Boolean) {
        AppLog.i("LOAD", "playlist: update" + if (manual) " (manual)" else " (background)")
        scope.launch {
            var result: Loaded? = null
            var error: LoadError? = null
            withContext(Dispatchers.IO) {
                try {
                    result = PlaylistLoader.load(p.url)
                } catch (e: LoadError) {
                    error = e
                } catch (e: Exception) {
                    error = LoadError("network")
                }
            }
            if (isFinishing || p.id != currentId) return@launch
            val r = result
            if (r == null) {
                ui.stale = true
                AppLog.w("LOAD", "playlist: update failed, the saved copy stays")
                toast(if (manual) S.t("refreshFail").replace("{error}", errorText(error)) else S.t("staleNote"))
                updateSettingsPage()
                return@launch
            }
            ui.stale = false
            plFreshAt = System.currentTimeMillis()
            val old = Storage.readCache(this@MainActivity, p.id)
            Storage.writeCache(this@MainActivity, p.id, r.text)
            if (old != r.text) {
                playlist = r.playlist
                if (Protection.noteGroups(Catalog.groupsOf(r.playlist).keys)) Storage.save(this@MainActivity)
                        // The search is made again on the new list / Поиск выполняется заново на новом списке
                if (searchCat != null) searchCat = makeSearch(searchKind, searchQuery)
                rebuildRows(reset = false)
                AppLog.i("LOAD", "playlist: updated, " + r.playlist.channels.size + " channels")
                startEpg(r.playlist)
            } else {
                AppLog.i("LOAD", "playlist: no changes")
            }
            if (manual) toast(S.t("sRefreshed").replace("{count}", r.playlist.channels.size.toString()))
            updateSettingsPage()
        }
    }

    override fun openPlaylists() {
        val list = Storage.playlists
        val items = ArrayList<PopItem>()
        for (p in list) items.add(PopItem(p.name, p.id == currentId))
        items.add(PopItem(S.t("addPlaylist")))
        items.add(PopItem(S.t("close")))
        val cur = maxOf(0, list.indexOfFirst { it.id == currentId })
        showPopup(Popup("playlists", S.t("playlistsTitle"), S.t("playlistsMsg"), items, cur, { i ->
            when {
                i < list.size -> playlistActions(list[i])
                i == list.size -> addPlaylistDialog()
                else -> {}
            }
        }))
    }

    // Open / Change link / Delete (with a question) / Открыть / Изменить ссылку / Удалить (с вопросом)
    private fun playlistActions(p: SavedPlaylist) {
        val items = listOf(PopItem(S.t("open")), PopItem(S.t("editLink")), PopItem(S.t("del")), PopItem(S.t("cancel")))
        showPopup(Popup("playlist", p.name, "", items, 0, { i ->
            when (i) {
                0 -> if (p.id != currentId || playlist == null) openSaved(p, startup = false)
                1 -> showUrlDialog(p.id, p.url, "")
                2 -> ask("delete playlist", S.t("deleteTitle"), p.name + "\n\n" + S.t("deleteMsg"), S.t("del")) { deletePlaylist(p) }
                else -> {}
            }
        }))
    }

    // Deleting the current playlist stops the video and opens the first of the others;
    // with no playlists left — the welcome screen.
    // Удаление текущего плейлиста останавливает видео и открывает первый из оставшихся;
    // если плейлистов не осталось — приветствие.
    private fun deletePlaylist(p: SavedPlaylist) {
        val wasCurrent = p.id == currentId
        Storage.remove(this, p.id)
        Storage.save(this)
        AppLog.i("UI", "playlist deleted: " + Storage.playlists.size + " left")
        if (!wasCurrent) return
        nav.stopPlayback()
        playlist = null
        currentId = 0
        val next = Storage.current()
        if (next != null) {
            openSaved(next, startup = false)
        } else {
            loadSeq++
            searchQuery = ""
            searchCat = null
            ui.playlistName = ""
            ui.listError = ""
            rebuildRows(reset = true)
            ui.screen = Screen.WELCOME
        }
    }

    private fun errorText(e: LoadError?): String = when (e?.code) {
        "timeout" -> S.t("errTimeout")
        "http" -> S.t("errHttp").replace("{code}", (e?.status ?: 0).toString())
        "empty" -> S.t("errEmpty")
        else -> S.t("errNetwork")
    }

    // ---------- search / поиск ----------

    // "> Search": channels, programmes, descriptions (the last two when there is a TV guide).
    // «> Поиск»: каналы, передачи, описания (последние два — когда есть программа передач).
    // 1.6.0: under the kinds — the history (up to 10 queries of each kind): OK repeats the search
    // of the same kind and depth; the last item clears the history.
    // 1.6.0: под видами поиска — история (до 10 запросов каждого вида): OK повторяет поиск того же
    // вида и глубины; последний пункт очищает историю.
    override fun openSearch() {
        if (playlist == null) return
        val epg = Epg.byKey.isNotEmpty()
        val acts = ArrayList<Pair<String, () -> Unit>>()
        acts.add(S.t("findChan") to { searchInput(0) })
        if (epg) {
            acts.add(S.t("findTitle") to { searchInput(1) })
            acts.add(S.t("findDesc") to { searchInput(2) })
        }
        val depth = mapOf(1 to S.t("depth1"), 3 to S.t("depth3"), 0 to S.t("depthMax"))
        val histAt = HashMap<Int, Pair<String, Storage.Hist>>()
        var any = false
        for ((kind, list) in Storage.findHist) {
            if (kind != "chan" && !epg) continue
            for (h in list) {
                any = true
                val k = when (kind) { "title" -> 1; "desc" -> 2; else -> 0 }
                val label = S.t(when (k) { 1 -> "histTitle"; 2 -> "histDesc"; else -> "histChan" }) + ": " + h.q +
                    if (k == 0) "" else " · " + (depth[h.d] ?: "")
                histAt[acts.size] = kind to h
                acts.add(label to {
                    AppLog.i("UI", "search history: $kind")
                    if (k == 0) runSearch(h.q) else runFind(k, h.q, h.d)
                })
            }
        }
        if (!any && !epg) {
            searchInput(0)
            return
        }
        if (any) acts.add(S.t("histClear") to {
            for (l in Storage.findHist.values) l.clear()
            Storage.save(this)
            AppLog.i("UI", "search history cleared")
        })
        acts.add(S.t("cancel") to {})
        // 0.7.1: long OK on a history row — remove it / долгое OK на строке истории — удалить её
        showPopup(Popup("search kind", S.t("svcSearch"), "", acts.map { PopItem(it.first) }, if (epg) searchKind else 0,
            { acts[it].second() }, {}, { i ->
                val h = histAt[i]
                if (h != null) {
                    showPopup(Popup("history row", acts[i].first, "", listOf(PopItem(S.t("histDel")), PopItem(S.t("cancel"))), 0, { j ->
                        if (j == 0) {
                            Storage.findHist[h.first]?.remove(h.second)
                            Storage.save(this)
                            AppLog.i("UI", "search history: row removed")
                        }
                        openSearch()
                    }, { openSearch() }))
                }
            }))
    }

    // 1.6.0: search history / история поиска
    private fun histAdd(kind: Int, q: String, days: Int) {
        val l = Storage.findHist[when (kind) { 1 -> "title"; 2 -> "desc"; else -> "chan" }] ?: return
        val n = TextUtil.norm(q)
        l.removeAll { TextUtil.norm(it.q) == n }
        l.add(0, Storage.Hist(q, if (kind == 0) 0 else days))
        while (l.size > 10) l.removeAt(l.size - 1)
        Storage.save(this)
    }

    // 1.6.0: programme results after the guide was refreshed (or a guide shift changed): titles are
    // searched again silently; description results (the file is not read again over the network)
    // are linked to the new guide, the vanished ones are marked; "Results from the previous guide".
    // 1.6.0: результаты поиска передач после обновления программы (или смены сдвига): по названиям —
    // молча ищем заново; в описаниях (файл через сеть заново не читаем) — передачи связываются
    // с новой программой, исчезнувшие помечаются; «Результаты от прежней программы».
    private fun refreshFind(force: Boolean) {
        val cat = searchCat ?: return
        val progs = cat.progs ?: return
        if (ui.epgState != "ready" || Epg.byKey.isEmpty()) return
        if (!force && findSrc === Epg.byKey) return
        val changed = findSrc !== Epg.byKey
        findSrc = Epg.byKey
        val viewing = nav.shown?.id == Catalog.SEARCH && nav.column == Pane.CHANNELS
        val keepCh = if (viewing) nav.shown?.channels?.getOrNull(nav.chanSel) else null
        val keepS = if (viewing) nav.shown?.progs?.getOrNull(nav.chanSel)?.file()?.s else null
        if (searchKind == 1) {
            // 0.7.1: in the background, as the search itself / в фоне, как и сам поиск
            val q = searchQuery
            val days = searchDays
            val src = Epg.byKey
            scope.launch {
                val n = withContext(Dispatchers.Default) { findTitles(q, days) }
                if (isFinishing || searchCat !== cat || src !== Epg.byKey) return@launch
                AppLog.i("UI", "search recount: " + (n?.channels?.size ?: 0))
                if (n != null) searchCat = n else ui.findGone = progs.toSet()
                findRebuild(keepCh, keepS)
            }
            return
        } else {
            val gone = HashSet<Prog>()
            val out = progs.mapIndexed { i, p ->
                val ch = cat.channels[i]
                val raw = p.file()
                Epg.list(ch).firstOrNull { it.file().s == raw.s && it.t == raw.t } ?: Epg.shifted(raw, Epg.shiftOf(ch)).also { if (changed) gone.add(it) }
            }
            searchCat = Category(cat.id, cat.title, cat.channels, progs = out, countText = cat.countText)
            if (changed) ui.findOld = true
            ui.findGone = gone
            AppLog.i("UI", "search desc: results linked to the new " + (if (changed) "guide" else "shift") + ", gone " + gone.size)
        }
        findRebuild(keepCh, keepS)
    }

    private fun findRebuild(keepCh: Channel?, keepS: Long?) {
        rebuildRows(reset = false)
        if (keepCh != null && nav.shown?.id == Catalog.SEARCH) {
            val sc = nav.shown
            val at = sc?.channels?.indices?.firstOrNull { sameChannel(sc.channels[it], keepCh) && sc.progs?.getOrNull(it)?.file()?.s == keepS }
            if (at != null) nav.setChanSel(at)
        }
        refresh()
    }

    // Programmes and descriptions: "Next" instead of OK, then the depth window (1.5.0).
    // Передачи и описания: «Далее» вместо OK, затем окно глубины (1.5.0).
    private fun searchInput(kind: Int) {
        val title = S.t(when (kind) { 1 -> "findTitle"; 2 -> "findDesc"; else -> "findChan" })
        showInput(
            what = "search $kind", title = title, message = S.t("findMaskHint"),
            text = if (kind == searchKind) searchQuery else "", hint = "", isLink = false,
            okText = if (kind == 0) S.t("ok") else S.t("findNext")
        ) { raw ->
            val q = raw.trim()
            if (kind == 0) runSearch(q) else findDepth(kind, q)
        }
    }

    // "1 day / 3 days / Maximum"; the cursor is on "1 day", so a second OK searches at once.
    // «1 день / 3 дня / Максимум»; курсор на «1 день» — второй OK сразу ищет.
    private fun findDepth(kind: Int, q: String) {
        if (TextUtil.findRegex(q) == null) return
        val msg = (if (kind == 2) S.t("findScanWarn") + "\n\n" else "") + S.t("findDepthMsg")
        val days = listOf(1, 3, 0)
        val items = listOf(PopItem(S.t("depth1")), PopItem(S.t("depth3")), PopItem(S.t("depthMax")), PopItem(S.t("cancel")))
        showPopup(Popup("search depth", S.t(if (kind == 2) "findDesc" else "findTitle") + ": " + q, msg, items, 0, { i ->
            if (i < 3) runFind(kind, q, days[i])
        }))
    }

    // Masks * and ?, transliteration; hidden, locked and 18+ groups are not searched.
    // Маски * и ?, транслит; скрытые, закрытые и группы 18+ не ищутся.
    private fun findChannels(q: String): List<Channel> {
        val pl = playlist ?: return emptyList()
        val rx = TextUtil.findRegex(q) ?: return emptyList()
        return pl.channels.filter { Protection.general(it.group) && rx.containsMatchIn(it.name) }
    }

    // How far back each channel is searched: 1 day; 3 days or the archive depth only for channels
    // with an archive (days: 1, 3, or 0 = maximum).
    // Насколько назад ищется каждый канал: сутки; 3 дня или глубина архива — только у каналов
    // с архивом (days: 1, 3 или 0 = максимум).
    private fun searchFrom(days: Int): Map<String, Pair<Channel, Long>> {
        val pl = playlist ?: return emptyMap()
        val now = System.currentTimeMillis()
        val out = HashMap<String, Pair<Channel, Long>>()
        for (ch in pl.channels) {
            if (!Protection.general(ch.group)) continue
            val key = EpgText.key(ch)
            if (out.containsKey(key)) continue
            val dep = archInfo(ch)?.d ?: 0
            val d = when (days) { 1 -> 1; 3 -> minOf(3, dep); else -> dep }
            out[key] = ch to now - maxOf(1, minOf(d, 14)) * Epg.DAY
        }
        return out
    }

    // Up to 300 nearest to now; past ones by time, then on air, then future ones by time.
    // До 300 ближайших к «сейчас»; прошедшие по времени, затем идущие, затем будущие по времени.
    private fun resultCategory(kind: Int, q: String, all: List<Pair<Channel, Prog>>, total: Int): Category? {
        if (all.isEmpty()) return null
        val now = System.currentTimeMillis()
        val near = if (all.size > 300) all.sortedBy { Math.abs(it.second.s - now) }.take(300) else all
        val ordered = near.filter { it.second.e <= now }.sortedBy { it.second.s } +
            near.filter { it.second.s <= now && now < it.second.e } +
            near.filter { it.second.s > now }.sortedBy { it.second.s }
        val prefix = S.t(if (kind == 1) "findTitlePrefix" else "findDescPrefix")
        return Category(
            Catalog.SEARCH, prefix + " " + q, ordered.map { it.first }, progs = ordered.map { it.second },
            countText = if (total > near.size) S.t("findFirst").replace("{n}", near.size.toString()) else null
        )
    }

    // Programme titles from memory / Названия передач из памяти
    private fun findTitles(q: String, days: Int): Category? {
        val rx = TextUtil.findRegex(q) ?: return null
        val now = System.currentTimeMillis()
        val all = ArrayList<Pair<Channel, Prog>>()
        for ((_, v) in searchFrom(days)) {
            val list = Epg.list(v.first)        // 1.6.0: with the guide shift / со сдвигом программы
            for (p in list) if (p.e > v.second && p.s < now + Epg.DAY && rx.containsMatchIn(p.t)) all.add(v.first to p)
        }
        return resultCategory(1, q, all, all.size)
    }

    private fun makeSearch(kind: Int, q: String): Category? {
        if (kind == 0) {
            val found = findChannels(q)
            return if (found.isEmpty()) null else Category(Catalog.SEARCH, S.t("searchPrefix") + " " + q, found)
        }
        // After an update of the playlist the programme results are made again from memory.
        // После обновления плейлиста результаты передач строятся заново из памяти.
        return findTitles(q, searchDays)
    }

    // Channels: the results become the category "Search: ..." with the cursor on its first row.
    // Nothing found = a window, the previous results stay.
    // Каналы: результаты становятся категорией «Поиск: ...» с курсором на первой строке.
    // Ничего не найдено = окно, прежние результаты остаются.
    private fun runSearch(q: String) {
        if (TextUtil.findRegex(q) == null) return
        histAdd(0, q, 0)
        val cat = makeSearch(0, q)
        AppLog.i("UI", "search channels: " + q.length + " characters -> " + (cat?.channels?.size ?: 0))
        showResults(0, q, 0, cat)
    }

    private fun showResults(kind: Int, q: String, days: Int, cat: Category?) {
        if (cat == null) {
            val more = if (kind != 0 && ui.epgState == "loading") " " + S.t("epgLoading") else ""
            showMessage("nothing found", S.t(if (kind == 0) "searchTitle" else "findTitle"), S.t("noResults").replace("{q}", q) + more)
            return
        }
        searchKind = kind
        searchQuery = q
        searchDays = days
        searchCat = cat
        findSrc = Epg.byKey
        ui.findOld = false
        ui.findGone = emptySet()
        rebuildRows(reset = false)
        nav.openCategory(Catalog.SEARCH, null)
    }

    // Programmes (from memory) or descriptions (the whole file again over the network, 1.5.0).
    // Передачи (из памяти) или описания (весь файл заново через сеть, 1.5.0).
    private fun runFind(kind: Int, q: String, days: Int) {
        histAdd(kind, q, days)
        if (ui.epgState != "ready" && ui.epgState != "loading") {
            showMessage("search", S.t("findTitle"), S.t(when (ui.epgState) { "nolink" -> "epgNoSource"; "error" -> "epgError"; else -> "epgLoading" }))
            return
        }
        val t0 = System.currentTimeMillis()
        if (kind == 1) {
            // 0.7.1: in the background: 4-6 s on the main thread made Android close the app
            // ("the app is not responding")
            // 0.7.1: в фоне: 4–6 с в главном потоке — и Android закрывал приложение («не отвечает»)
            ui.busy = S.t("searching")
            scope.launch {
                val cat = withContext(Dispatchers.Default) { findTitles(q, days) }
                ui.busy = ""
                if (isFinishing) return@launch
                AppLog.i("UI", "search programmes, days $days: " + q.length + " characters -> " + (cat?.channels?.size ?: 0) +
                    " in " + (System.currentTimeMillis() - t0) + " ms")
                showResults(1, q, days, cat)
            }
            return
        }
        if (ui.epgState != "ready" || Epg.url.isEmpty()) {
            showMessage("search", S.t("findDesc"), S.t("findErrBusy"))
            return
        }
        val rx = TextUtil.findRegex(q) ?: return
        val from = searchFrom(days)
        val lo = from.mapValues { it.value.second }
        var stopped = false
        val title = S.t("findDesc") + ": " + q
        val pop = Popup("description search", title, S.t("findScanMsg").replace("{a}", "0").replace("{b}", "…"),
            listOf(PopItem(S.t("stopWord"))), 0, { stopped = true }, { stopped = true })
        showPopup(pop)
        AppLog.i("UI", "search descriptions, days $days: reading the guide file")
        scope.launch {
            var r: Epg.ScanResult? = null
            withContext(Dispatchers.IO) {
                r = Epg.scanDesc(rx, lo, { a, b ->
                    handler.post {
                        if (ui.popup === pop) {
                            pop.message = S.t("findScanMsg").replace("{a}", a.toString()).replace("{b}", if (b > 0) b.toString() else "…")
                            refresh()
                        }
                    }
                }, { stopped || isFinishing })
            }
            if (isFinishing) return@launch
            if (ui.popup === pop) closePopup(false)
            val res = r ?: return@launch
            AppLog.i("UI", "search descriptions: found " + res.total + " in " + (System.currentTimeMillis() - t0) + " ms" +
                (if (res.error.isNotEmpty()) ", error " + res.error else "") + if (res.stopped) ", stopped" else "")
            if (res.error.isNotEmpty()) {
                showMessage("search", S.t("findDesc"), S.t("findErrNet"))
                return@launch
            }
            // The programme from memory (with its place in the file), if it is there.
            // Передача из памяти (с местом в файле), если она там есть.
            val all = ArrayList<Pair<Channel, Prog>>()
            for ((key, p) in res.found) {
                val ch = from[key]?.first ?: continue
                // 1.6.0: the file has times without the guide shift / в файле время без сдвига
                val mem = Epg.list(ch).firstOrNull { it.file().s == p.s }
                if (mem != null && !Epg.hasDesc(mem)) Epg.putDesc(mem, p.d)
                all.add(ch to (mem ?: Epg.shifted(p, Epg.shiftOf(ch))))
            }
            if (res.stopped && all.isEmpty()) {
                showMessage("search", S.t("findDesc"), S.t("findStopped"))
                return@launch
            }
            showResults(2, q, days, resultCategory(2, q, all, res.total))
        }
    }

    // ---------- language / язык ----------

    override fun openLanguage() {
        val codes = listOf("") + S.LANGS
        val items = codes.map { PopItem(if (it.isEmpty()) S.t("langAuto") else S.nameOf(it), it == Storage.lang) }
        showPopup(Popup("language", S.t("langTitle"), "", items, maxOf(0, codes.indexOf(Storage.lang)), { which ->
            Storage.lang = codes[which]
            Storage.save(this)
            S.init(Storage.lang, Locale.getDefault().language)
            AppLog.i("UI", "language: " + Storage.lang.ifEmpty { "auto" } + " -> " + S.lang)
            ui.lang = S.lang
            rebuildRows(reset = false)
        }))
    }

    // ---------- channel menu, favourites / меню канала, избранное ----------

    // Long OK (or touch and hold) on a channel. Channels of 18+ groups cannot be added to the
    // favourites; "Go to the group" only when its own list is not open and it can be viewed.
    // Долгое OK (или долгое нажатие) на канале. Каналы групп 18+ в избранное не добавляются;
    // «Перейти в группу» — только если открыт не её список и группу можно смотреть.
    override fun openChannelMenu(ch: Channel, ownGroup: Boolean) {
        val acts = ArrayList<Pair<String, () -> Unit>>()
        val now = System.currentTimeMillis()
        val cur = Epg.now(ch, now)
        // 1.6.0: "Description" first, "Add to Favorites" second / «Описание» — первым, «В избранное» — вторым
        acts.add(S.t("ctxDesc") to { if (cur != null) showDescription(ch, cur) else showMessage("description", ch.name, S.t("noDesc")) })
        if (ch.name in Storage.favorites) acts.add(S.t("ctxFavRemove") to { toggleFavorite(ch) })
        else if (Protection.general(ch.group)) acts.add(S.t("ctxFavAdd") to { toggleFavorite(ch) })
        if (Epg.list(ch).isNotEmpty()) acts.add(S.t("ctxGuide") to { nav.showGuide() })
        if (cur != null && Catchup.covers(archInfo(ch), cur.s / 1000, now / 1000)) {
            acts.add(S.t("ctxFromStart") to { startArchive(ch, cur) })
        }
        val sh = Epg.shiftOf(ch)
        acts.add(S.t("ctxShift") + (if (sh != 0L) ": " + fmtShift(sh) else "") to { shiftWindow(ch, 0) })
        if (!ownGroup && Protection.viewable(ch.group)) {
            acts.add(S.t("ctxGoGroup") to { nav.openCategory(Catalog.groupId(ch.group), ch) })
        }
        acts.add(S.t("cancel") to {})
        showPopup(Popup("channel menu", ch.name, "", acts.map { PopItem(it.first) }, 0, { acts[it].second() }))
    }

    // ---------- 1.6.0: guide shift of a channel / сдвиг программы канала ----------

    private fun fmtShift(ms: Long): String {
        val h = ms / 3600_000.0
        val t = if (ms % 3600_000L == 0L) (ms / 3600_000L).toString() else "%.1f".format(Locale.US, h)
        return (if (ms > 0) "+" else "") + t + " " + S.t("hourShort")
    }

    // Our window: +1 / -1 hour / no shift / as in the playlist. Every step works at once and the
    // window opens again (the cursor on the same item) — the programme "now" is seen at once.
    // Своё окно: +1 / -1 час / без сдвига / как в плейлисте. Каждый шаг применяется сразу, окно
    // открывается снова (курсор на том же пункте) — сразу видно, какая передача теперь «сейчас».
    private fun shiftWindow(ch: Channel, focus: Int) {
        val ms = Epg.shiftOf(ch)
        val p = Epg.now(ch, System.currentTimeMillis())
        val msg = S.t("shiftMsg") + "\n\n" + (if (p != null) S.t("shiftNow").replace("{p}", TimeText.hm(p.s) + " – " + TimeText.hm(p.e) + "  " + p.t) else S.t("shiftNoProg"))
        val acts = ArrayList<Pair<String, () -> Unit>>()
        acts.add(S.t("shiftPlus") to { setShift(ch, minOf(12 * 3600_000L, ms + 3600_000L)); shiftWindow(ch, 0) })
        acts.add(S.t("shiftMinus") to { setShift(ch, maxOf(-12 * 3600_000L, ms - 3600_000L)); shiftWindow(ch, 1) })
        acts.add(S.t("shiftZero") to { setShift(ch, 0L); shiftWindow(ch, 2) })
        if (ch.tvgShift != 0L && Storage.shifts.containsKey(ch.name)) {
            acts.add(S.t("shiftPl").replace("{v}", fmtShift(ch.tvgShift)) to { setShift(ch, null); shiftWindow(ch, 3) })
        }
        acts.add(S.t("shiftDone") to {})
        showPopup(Popup("guide shift", ch.name + " · " + S.t("ctxShift") + ": " + fmtShift(ms), msg, acts.map { PopItem(it.first) }, focus, { acts[it].second() }))
    }

    // ms null = as in the playlist. Equal to tvg-shift (or 0 without it) — no own shift is kept.
    // ms null — как в плейлисте. Равный tvg-shift (или 0 без него) — свой сдвиг не хранится.
    private fun setShift(ch: Channel, ms: Long?) {
        if (ms == null || ms == ch.tvgShift) Storage.shifts.remove(ch.name)
        else Storage.shifts[ch.name] = ms / 3600_000.0
        Storage.save(this)
        AppLog.i("UI", "guide shift #" + ch.n + ": " + fmtShift(Epg.shiftOf(ch)))
        refreshFind(true)
        epgChanged()
    }

    private fun toggleFavorite(ch: Channel) {
        val fav = Storage.favorites
        if (fav.remove(ch.name)) {
            toast(S.t("favRemoved").replace("{name}", ch.name))
        } else if (fav.size >= Config.MAX_FAVORITES) {
            toast(S.t("favLimit").replace("{n}", Config.MAX_FAVORITES.toString()))
            return
        } else {
            fav.add(ch.name)
            toast(S.t("favAdded").replace("{name}", ch.name))
        }
        Storage.save(this)
        AppLog.i("UI", "favourites: " + fav.size)
        rebuildRows(reset = false)
    }

    // ---------- Settings / Настройки ----------

    // Settings open over the main screen; the video goes on behind them.
    // Настройки открываются поверх главного экрана; видео идёт позади них.
    override fun openSettings() {
        settingsPinOk = false
        AppLog.i("UI", "settings open")
        ui.settings = SettingsPage(SetPage.MAIN, S.t("settings"), "", mainRows(), 0)
        refresh()
    }

    private fun mainRows(): List<SetRow> {
        val p = Storage.byId(currentId)
        var plValue = p?.name ?: ""
        val pl = playlist
        if (pl != null) plValue += " · " + playlistStatus()
        val groups = if (pl == null) 0 else Catalog.groupsOf(pl).size
        return listOf(
            SetRow("playlist", S.t("playlistRow") + " >", plValue),
            SetRow("epg", S.t("sEpg"), epgStatus()),
            SetRow("groups", S.t("sGroups") + " >", S.t("groupsValue").replace("{n}", groups.toString())),
            SetRow("pin", S.t("sPin"), S.t(if (Protection.hasPin()) "sPinOn" else "sPinOff")),
            SetRow("zap", S.t("sZap"), S.t(if (Storage.zapInvert) "zapList" else "zapClassic")),
            SetRow("log", S.t("sLog") + " >", S.t("sLogValue").replace("{n}", AppLog.size().toString())),
            SetRow("about", S.t("aboutRow"), "v" + BuildConfig.VERSION_NAME),
            SetRow("close", S.t("sClose"))
        )
    }

    // 1.5.0: is the guide up to date (fresh, updating, out of date) / актуальна ли программа
    private fun epgStatus(): String {
        val progress = if (ui.epgMb > 0) ui.epgMb.toString() + (if (epgTotalMb > 0) "/$epgTotalMb" else "") else ""
        if (ui.epgState == "loading") {
            return if (progress.isNotEmpty()) S.t("epgLoadingP").replace("{p}", progress) else S.t("epgLoadingShort")
        }
        if (ui.epgState == "ready") {
            val a = System.currentTimeMillis() - Epg.loadedAt
            val ago = if (a < 3600_000L) S.t("agoMin").replace("{n}", (a / 60_000L).toString())
            else S.t("agoHour").replace("{n}", (a / 3600_000L).toString())
            if (epgLoading && progress.isNotEmpty()) return S.t("epgRefreshing").replace("{p}", progress).replace("{ago}", ago)
            // A fresh copy is due after 12 h; 13 h and older — the update failed.
            // Свежая копия положена через 12 ч; 13 ч и старше — обновить не удалось.
            if (a > 13 * 3600_000L) return S.t("epgOld").replace("{ago}", ago)
            return S.t("epgFresh").replace("{ago}", ago).replace("{n}", S.count(Epg.channelsWith))
        }
        return when (ui.epgState) {
            "nolink" -> S.t("epgNoSourceShort")
            "error" -> S.t("epgErrorShort")
            else -> ""
        }
    }

    // 1.5.0: "updated at 15:16" / "saved copy, updating…" / "saved copy, could not update"
    private fun playlistStatus(): String = when {
        ui.stale -> S.t("staleNote")
        plFreshAt > 0 -> S.t("plUpdated").replace("{t}", TimeText.hm(plFreshAt))
        else -> S.t("plUpdating")
    }

    private fun archName(t: String): String = when (t) {
        "auto" -> S.t("archAuto")
        "off" -> S.t("archOff")
        else -> t
    }

    // Settings > Playlist: the playlists window, update, archive type and depth.
    // Настройки > Плейлист: окно плейлистов, обновление, тип и глубина архива.
    private fun playlistRows(): List<SetRow> {
        val p = Storage.byId(currentId)
        val rows = ArrayList<SetRow>()
        rows.add(SetRow("pls", S.t("playlistsRow") + " >", p?.name ?: ""))
        if (p != null) {
            rows.add(SetRow("refresh", S.t("sRefresh"), playlistStatus()))
            rows.add(SetRow("arch", S.t("archRow"), archName(p.archT)))
            rows.add(SetRow("archd", S.t("archDaysRow"), S.t("archDaysValue").replace("{n}", p.archD.toString())))
        }
        return rows
    }

    private fun groupRows(): List<SetRow> {
        val pl = playlist ?: return emptyList()
        return Catalog.groupsOf(pl).keys.map { g ->
            var value = modeText(Protection.mode(g))
            if (Protection.isAdult(g)) value += " · " + S.t("adultTag")
            SetRow("g:$g", g.ifEmpty { S.t("noGroup") }, value)
        }
    }

    private fun logRows(): List<SetRow> = AppLog.lines().mapIndexed { i, line -> SetRow(i.toString(), line) }

    private fun updateSettingsPage() {
        val page = ui.settings ?: return
        when (page.page) {
            SetPage.MAIN -> page.update(mainRows())
            SetPage.PLAYLIST -> page.update(playlistRows())
            SetPage.GROUPS -> page.update(groupRows())
            SetPage.LOG -> {}
        }
        refresh()
    }

    private fun settingsKey(page: SettingsPage, k: NavKey, repeat: Boolean, first: Boolean) {
        when (k) {
            NavKey.UP -> page.move(-1, repeat)
            NavKey.DOWN -> page.move(1, repeat)
            NavKey.PAGE_UP, NavKey.CH_UP -> page.page(-1)
            NavKey.PAGE_DOWN, NavKey.CH_DOWN -> page.page(1)
            NavKey.LEFT -> if (first) { settingsBack(); return }
            NavKey.OK, NavKey.RIGHT -> {}
        }
        refresh()
    }

    private fun settingsBack() {
        val page = ui.settings ?: return
        if (page.page == SetPage.MAIN) {
            AppLog.i("UI", "settings close")
            ui.settings = null
        } else {
            val from = when (page.page) {
                SetPage.GROUPS -> "groups"
                SetPage.PLAYLIST -> "playlist"
                else -> "log"
            }
            ui.settings = SettingsPage(SetPage.MAIN, S.t("settings"), "", mainRows(), mainRows().indexOfFirst { it.id == from })
        }
        refresh()
    }

    private fun settingsOk(page: SettingsPage) {
        val row = page.current() ?: return
        when (page.page) {
            SetPage.MAIN -> when (row.id) {
                "playlist" -> {
                    ui.settings = SettingsPage(SetPage.PLAYLIST, S.t("playlistRow"), "", playlistRows(), 0)
                    refresh()
                }
                "epg" -> if (epgLoading) {
                    toast(S.t("epgAlready"))
                } else if (epgLink.isNotEmpty()) {
                    AppLog.i("EPG", "manual update")
                    loadEpg()
                    updateSettingsPage()
                }
                "groups" -> {
                    ui.settings = SettingsPage(SetPage.GROUPS, S.t("sGroups"), S.t("sGroupsSub"), groupRows(), 0)
                    refresh()
                }
                "pin" -> pinSettings()
                "zap" -> zapChoice()
                "log" -> {
                    val rows = logRows()
                    ui.settings = SettingsPage(SetPage.LOG, S.t("sLog"), S.t("sLogSub"), rows, rows.size - 1)
                    refresh()
                }
                "about" -> showMessage(
                    "about", S.t("aboutRow"),
                    S.t("aboutText").replace("{v}", Config.APP_NAME + " v" + BuildConfig.VERSION_NAME) + "\n\n" +
                        S.t("privacyLabel") + " " + Config.PRIVACY_URL + "\n" +
                        S.t("supportLabel") + " " + Config.SUPPORT_URL
                )
                "close" -> openExitDialog()
            }
            SetPage.PLAYLIST -> when (row.id) {
                "pls" -> openPlaylists()
                "refresh" -> Storage.byId(currentId)?.let { updatePlaylist(it, manual = true) }
                "arch" -> archTypeWindow()
                "archd" -> archDaysWindow()
            }
            SetPage.GROUPS -> groupModeWindow(row.id.removePrefix("g:"))
            SetPage.LOG -> ask("clear log", S.t("sLog"), "", S.t("logClear")) {
                AppLog.clear()
                toast(S.t("logCleared"))
                ui.settings = SettingsPage(SetPage.LOG, S.t("sLog"), S.t("sLogSub"), logRows(), 0)
                refresh()
            }
        }
    }

    private fun archTypeWindow() {
        val p = Storage.byId(currentId) ?: return
        val items = Catchup.TYPES.map { PopItem(archName(it), it == p.archT) }
        showPopup(Popup("archive type", S.t("archRow"), S.t("archMsg"), items, maxOf(0, Catchup.TYPES.indexOf(p.archT)), { i ->
            p.archT = Catchup.TYPES[i]
            Storage.save(this)
            AppLog.i("UI", "archive type: " + p.archT)
            updateSettingsPage()
        }))
    }

    private fun archDaysWindow() {
        val p = Storage.byId(currentId) ?: return
        val items = (1..7).map { PopItem(S.t("archDaysValue").replace("{n}", it.toString()), it == p.archD) }
        showPopup(Popup("archive days", S.t("archDaysRow"), S.t("archDaysMsg"), items, p.archD - 1, { i ->
            p.archD = i + 1
            Storage.save(this)
            AppLog.i("UI", "archive days: " + p.archD)
            updateSettingsPage()
        }))
    }

    // OK on a group: three modes (the current one is marked), the 18+ switch, Close.
    // After a change the window opens again, so the new mark and [x] are seen at once.
    // OK на группе: три режима (текущий отмечен), переключатель 18+, Закрыть.
    // После изменения окно открывается снова, чтобы новая отметка и [x] были видны сразу.
    private fun groupModeWindow(g: String, start: Int = -1) {
        val cur = Protection.mode(g)
        val modes = listOf(GroupMode.SHOWN, GroupMode.PIN, GroupMode.HIDDEN)
        val items = modes.map { PopItem(modeText(it), it == cur) } +
            PopItem(S.t(if (Protection.isAdult(g)) "adultOn" else "adultOff")) + PopItem(S.t("close"))
        val first = if (start >= 0) start else modes.indexOf(cur)
        showPopup(Popup("group mode", g.ifEmpty { S.t("noGroup") }, S.t("groupModeMsg"), items, first, { i ->
            when (i) {
                in 0..2 -> setGroupMode(g, modes[i]) { groupModeWindow(g, i) }
                3 -> setAdult(g, !Protection.isAdult(g)) { groupModeWindow(g, 3) }
                else -> {}
            }
        }))
    }

    // No PIN: create one. A PIN: Change / Delete (both ask the current PIN or the master code).
    // PIN не задан: создать. Задан: Сменить / Удалить (оба спрашивают текущий PIN или мастер-код).
    private fun pinSettings() {
        if (!Protection.hasPin()) {
            createPin("") {}
            return
        }
        val items = listOf(PopItem(S.t("sPinChange")), PopItem(S.t("sPinRemove")), PopItem(S.t("cancel")))
        showPopup(Popup("pin settings", S.t("sPin"), "", items, 0, { i ->
            when (i) {
                0 -> askPin("change", { createPin("") {} })
                1 -> askPin("remove", { removePin("settings") })
                else -> {}
            }
        }))
    }

    // Channel switching in full screen / Переключение каналов на полном экране
    private fun zapChoice() {
        val items = listOf(PopItem(S.t("zapList"), Storage.zapInvert), PopItem(S.t("zapClassic"), !Storage.zapInvert))
        showPopup(Popup("channel switching", S.t("sZap"), "", items, if (Storage.zapInvert) 0 else 1, { which ->
            Storage.zapInvert = which == 0
            nav.zapInvert = Storage.zapInvert
            Storage.save(this)
            AppLog.i("UI", "setting zapInvert=" + Storage.zapInvert)
            updateSettingsPage()
        }))
    }

    // The cursor is on "Close" at once; Back in the window returns to where it was.
    // Курсор сразу на «Закрыть»; Back в окне возвращает туда, где был.
    override fun openExitDialog() {
        ask("exit", S.t("exitTitle"), "", S.t("exit")) {
            AppLog.i("APP", "exit")
            finishAndRemoveTask()
        }
    }

    // ---------- app life / жизнь приложения ----------

    // The app went to the background (Home button and so on): the stream stops, the group
    // opened with the PIN closes.
    // Приложение ушло в фон (кнопка Home и т. п.): поток останавливается, открытая PIN-кодом
    // группа закрывается.
    override fun onStop() {
        super.onStop()
        AppLog.i("APP", "to background")
        okDown = false
        clearNumber()
        nav.stopPlayback()
        if (Protection.openGroup != null) {
            Protection.close()
            if (playlist != null) rebuildRows(reset = false)
        }
    }

    override fun onStart() {
        super.onStart()
        AppLog.i("APP", "to foreground")
    }

    override fun onDestroy() {
        input?.dismiss()
        input = null
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        engine.release()
        super.onDestroy()
    }
}
