package app.smartdisplay.calendar

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Google Calendar API の予定をキャッシュして読む。
 * 起動直後と毎時0/15/30/45分・画面の更新ボタンで [refresh] する。
 * メニュー表示はキャッシュだけを使う。
 */
class CalendarRepository(
    context: Context,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val appContext = context.applicationContext
    private val cacheFile = appContext.filesDir.resolve(CacheFileName)
    private val lock = Any()
    private var cachedCalendars: List<DeviceCalendar> = emptyList()
    private var cachedEvents: List<CalendarEvent> = emptyList()

    init {
        loadCache()
    }

    fun isLinked(): Boolean = GoogleCalendarAuth.isLinked(appContext)

    /** メニュー向け。API から取ってキャッシュする。 */
    fun refresh(
        accessToken: String,
        disabledCalendarIds: Set<String> = emptySet(),
    ) {
        val now = LocalDateTime.now(zoneId)
        val rangeStart = now.toLocalDate().atStartOfDay()
        val rangeEnd = now.toLocalDate().plusDays(8).atStartOfDay()
        val snapshot = GoogleCalendarApi.fetchSnapshot(
            accessToken = accessToken,
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            zoneId = zoneId,
            disabledCalendarIds = disabledCalendarIds,
        )
        synchronized(lock) {
            cachedCalendars = snapshot.calendars
            cachedEvents = snapshot.events
            saveCacheLocked()
        }
    }

    fun loadCalendars(): List<DeviceCalendar> = synchronized(lock) {
        cachedCalendars
    }

    fun loadEvents(
        calendarIds: Set<String>,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
    ): List<CalendarEvent> {
        if (calendarIds.isEmpty()) {
            return emptyList()
        }
        val events = synchronized(lock) { cachedEvents }
        return events.asSequence()
            .filter { it.calendarId in calendarIds }
            .filter { overlapsRange(it, rangeStart, rangeEnd) }
            .sortedWith(eventComparator())
            .distinctBy { "${it.id}-${it.start}-${it.end}" }
            .toList()
    }

    fun loadMenuSections(
        calendarIds: Set<String>,
        now: LocalDateTime = LocalDateTime.now(zoneId),
    ): CalendarDaySections {
        val today = now.toLocalDate()
        val tomorrow = today.plusDays(1)
        val weekFrom = today.plusDays(2)
        val weekTo = today.plusDays(6)
        val weekEnd = weekTo.plusDays(1).atStartOfDay()
        val events = loadEvents(
            calendarIds = calendarIds,
            rangeStart = today.atStartOfDay(),
            rangeEnd = weekEnd,
        )
        val upcomingToday = events.filter { event ->
            overlapsDay(event, today) && (event.allDay || !event.end.isBefore(now))
        }.sortedWith(eventComparator())
        val tomorrowEvents = events.filter { event ->
            overlapsDay(event, tomorrow)
        }.sortedWith(eventComparator())
        val weekAhead = events.filter { event ->
            overlapsDateRange(event, weekFrom, weekTo)
        }.sortedWith(eventComparator())
        return CalendarDaySections(
            upcomingToday = upcomingToday,
            tomorrow = tomorrowEvents,
            weekAhead = weekAhead,
        )
    }

    private fun overlapsRange(
        event: CalendarEvent,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
    ): Boolean {
        return event.start.isBefore(rangeEnd) && event.end.isAfter(rangeStart)
    }

    private fun overlapsDay(event: CalendarEvent, day: LocalDate): Boolean {
        if (event.allDay) {
            val startDay = event.start.toLocalDate()
            val endDayExclusive = event.end.toLocalDate()
            return !day.isBefore(startDay) && day.isBefore(endDayExclusive)
        }
        val startDay = event.start.toLocalDate()
        val endDay = if (event.end.toLocalTime() == LocalTime.MIDNIGHT && event.end.isAfter(event.start)) {
            event.end.toLocalDate().minusDays(1)
        } else {
            event.end.toLocalDate()
        }
        return !day.isBefore(startDay) && !day.isAfter(endDay)
    }

    private fun overlapsDateRange(
        event: CalendarEvent,
        from: LocalDate,
        toInclusive: LocalDate,
    ): Boolean {
        var day = from
        while (!day.isAfter(toInclusive)) {
            if (overlapsDay(event, day)) {
                return true
            }
            day = day.plusDays(1)
        }
        return false
    }

    private fun eventComparator(): Comparator<CalendarEvent> {
        return compareBy<CalendarEvent> { !it.allDay }
            .thenBy { it.start }
            .thenBy { it.displayTitle() }
    }

    private fun loadCache() {
        synchronized(lock) {
            val text = runCatching { cacheFile.readText() }.getOrNull() ?: return
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return
            cachedCalendars = parseCalendars(root.optJSONArray("calendars"))
            cachedEvents = fillEventCalendarColors(
                events = parseEvents(root.optJSONArray("events")),
                calendars = cachedCalendars,
            )
        }
    }

    private fun fillEventCalendarColors(
        events: List<CalendarEvent>,
        calendars: List<DeviceCalendar>,
    ): List<CalendarEvent> {
        if (events.isEmpty() || calendars.isEmpty()) {
            return events
        }
        val colors = calendars.associate { it.id to it.color }
        return events.map { event ->
            if (event.calendarColor != null) {
                event
            } else {
                event.copy(calendarColor = colors[event.calendarId])
            }
        }
    }

    private fun saveCacheLocked() {
        val root = JSONObject()
            .put("savedAt", Instant.now().toString())
            .put("calendars", JSONArray().also { array ->
                cachedCalendars.forEach { calendar ->
                    array.put(
                        JSONObject()
                            .put("id", calendar.id)
                            .put("displayName", calendar.displayName)
                            .put("accountName", calendar.accountName)
                            .put("color", calendar.color),
                    )
                }
            })
            .put("events", JSONArray().also { array ->
                cachedEvents.forEach { event ->
                    array.put(
                        JSONObject()
                            .put("id", event.id)
                            .put("calendarId", event.calendarId)
                            .put("title", event.title)
                            .put("allDay", event.allDay)
                            .put("start", event.start.format(CacheDateTime))
                            .put("end", event.end.format(CacheDateTime))
                            .put("calendarName", event.calendarName)
                            .put("calendarColor", event.calendarColor),
                    )
                }
            })
        runCatching {
            cacheFile.writeText(root.toString())
        }
    }

    private fun parseCalendars(array: JSONArray?): List<DeviceCalendar> {
        if (array == null) {
            return emptyList()
        }
        val result = mutableListOf<DeviceCalendar>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            result += DeviceCalendar(
                id = id,
                displayName = item.optString("displayName").ifBlank { "カレンダー" },
                accountName = item.optString("accountName").takeIf { it.isNotBlank() },
                color = if (item.has("color") && !item.isNull("color")) item.optInt("color") else null,
                enabled = true,
            )
        }
        return result
    }

    private fun parseEvents(array: JSONArray?): List<CalendarEvent> {
        if (array == null) {
            return emptyList()
        }
        val result = mutableListOf<CalendarEvent>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val calendarId = item.optString("calendarId").takeIf { it.isNotBlank() } ?: continue
            val start = runCatching {
                LocalDateTime.parse(item.optString("start"), CacheDateTime)
            }.getOrNull() ?: continue
            val end = runCatching {
                LocalDateTime.parse(item.optString("end"), CacheDateTime)
            }.getOrNull() ?: start
            result += CalendarEvent(
                id = id,
                calendarId = calendarId,
                title = item.optString("title").orEmpty(),
                allDay = item.optBoolean("allDay", false),
                start = start,
                end = end,
                calendarName = item.optString("calendarName").takeIf { it.isNotBlank() },
                calendarColor = if (item.has("calendarColor") && !item.isNull("calendarColor")) {
                    item.optInt("calendarColor")
                } else {
                    null
                },
            )
        }
        return result
    }

    private companion object {
        const val CacheFileName = "google_calendar_cache.json"
        val CacheDateTime: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    }
}
