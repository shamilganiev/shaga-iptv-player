// ShaGa IPTV Player for Android — TimeText.kt
// Times and days for the screens, in the local time zone. No Android code here.
// Время и дни для экранов, в местном часовом поясе. Кода Android здесь нет.
package com.shaga.player

// Times in the local time zone / Время в местном часовом поясе
object TimeText {
    private val HM = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
    private val MDY = java.text.SimpleDateFormat("MM/dd/yyyy", java.util.Locale.US)

    fun hm(ms: Long): String = synchronized(HM) { HM.format(java.util.Date(ms)) }

    // The local day number (days since 1970 in the local time zone) / Номер местного дня
    private fun dayIndex(ms: Long): Long {
        val off = java.util.TimeZone.getDefault().getOffset(ms)
        return Math.floorDiv(ms + off, 86_400_000L)
    }

    // Days from today: -1 yesterday, 0 today, 1 tomorrow, -3 three days ago...
    // Дни от сегодня: -1 вчера, 0 сегодня, 1 завтра, -3 три дня назад...
    fun day(ms: Long, now: Long): Int = (dayIndex(ms) - dayIndex(now)).toInt()

    // The day of the week and the date: "Fri 11/13" (1.5.0) / День недели и дата: «пт 11/13»
    fun weekday(ms: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = ms
        val names = S.t("wdays").split(',')
        val w = names.getOrNull(c.get(java.util.Calendar.DAY_OF_WEEK) - 1) ?: ""
        return w + " " + String.format(java.util.Locale.US, "%02d/%02d", c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    // "yesterday " / "tomorrow " / "" / "Fri 11/13 " in the guide (older than yesterday — the day
    // of the week and the date, 1.5.0).
    // «вчера » / «завтра » / "" / «пт 11/13 » в программе канала (старше вчера — день недели и дата).
    fun dayPrefix(ms: Long, now: Long): String {
        val d = day(ms, now)
        return when {
            d == -1 -> S.t("yesterday") + " "
            d == 1 -> S.t("tomorrow") + " "
            d == 0 -> ""
            else -> weekday(ms) + " "
        }
    }

    // "Yesterday: 11/14/2026 at 13:45" for search results / для результатов поиска
    fun when_(ms: Long, now: Long): String {
        val d = day(ms, now)
        if (d < -1) return weekday(ms) + "/" + java.util.Calendar.getInstance().apply { timeInMillis = ms }.get(java.util.Calendar.YEAR) +
            " " + S.t("atWord") + " " + hm(ms)
        val w = S.t(when { d < 0 -> "dayYesterday"; d > 0 -> "dayTomorrow"; else -> "dayToday" })
        return w + ": " + synchronized(MDY) { MDY.format(java.util.Date(ms)) } + " " + S.t("atWord") + " " + hm(ms)
    }

    // 1:05:07 or 5:07 / 1:05:07 или 5:07
    fun clock(ms: Long): String {
        val t = maxOf(0L, ms / 1000)
        val h = t / 3600
        val m = (t % 3600) / 60
        val sec = t % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(java.util.Locale.US, "%d:%02d", m, sec)
    }
}
