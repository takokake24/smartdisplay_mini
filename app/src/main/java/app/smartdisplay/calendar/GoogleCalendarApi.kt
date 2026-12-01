package app.smartdisplay.calendar

import app.smartdisplay.util.NetworkLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class UnauthorizedCalendarException(message: String) : IllegalStateException(message)

/** Calendar API がプロジェクトで無効など、再ログインでは直らない 403。 */
class CalendarApiAccessException(message: String) : IllegalStateException(message)

internal object GoogleCalendarApi {
    private const val CalendarListFields =
        "items(id,summary,hidden,selected,backgroundColor,deleted)"
    private const val EventFields =
        "items(id,status,summary,start,end,attendees(self,responseStatus))"
    private const val CalendarListUrl =
        "https://www.googleapis.com/calendar/v3/users/me/calendarList" +
            "?fields=${URLEncoder.encode(CalendarListFields, StandardCharsets.UTF_8)}"
    private val Rfc3339 = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private const val MaxEventFetchParallelism = 8

    data class FetchedSnapshot(
        val calendars: List<DeviceCalendar>,
        val events: List<CalendarEvent>,
    )

    fun fetchSnapshot(
        accessToken: String,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
        zoneId: ZoneId,
        disabledCalendarIds: Set<String> = emptySet(),
    ): FetchedSnapshot {
        val calendars = fetchCalendars(accessToken)
        val targets = calendars.filter { it.id !in disabledCalendarIds }
        val events = fetchEventsParallel(
            accessToken = accessToken,
            calendars = targets,
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            zoneId = zoneId,
        )
        return FetchedSnapshot(calendars = calendars, events = events)
    }

    private fun fetchEventsParallel(
        accessToken: String,
        calendars: List<DeviceCalendar>,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
        zoneId: ZoneId,
    ): List<CalendarEvent> {
        if (calendars.isEmpty()) {
            return emptyList()
        }
        if (calendars.size == 1) {
            return runCatching {
                fetchEvents(
                    accessToken = accessToken,
                    calendar = calendars[0],
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    zoneId = zoneId,
                )
            }.getOrDefault(emptyList())
        }
        val poolSize = minOf(calendars.size, MaxEventFetchParallelism)
        val executor = Executors.newFixedThreadPool(poolSize)
        return try {
            val futures: List<Future<List<CalendarEvent>>> = calendars.map { calendar ->
                executor.submit<List<CalendarEvent>> {
                    runCatching {
                        fetchEvents(
                            accessToken = accessToken,
                            calendar = calendar,
                            rangeStart = rangeStart,
                            rangeEnd = rangeEnd,
                            zoneId = zoneId,
                        )
                    }.getOrDefault(emptyList())
                }
            }
            futures.flatMap { future ->
                runCatching { future.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun fetchCalendars(accessToken: String): List<DeviceCalendar> {
        val body = getJson(CalendarListUrl, accessToken)
        val items = body.optJSONArray("items") ?: JSONArray()
        val result = mutableListOf<DeviceCalendar>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optBoolean("deleted", false)) {
                continue
            }
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val summary = item.optString("summary").ifBlank { "カレンダー" }
            val hidden = item.optBoolean("hidden", false)
            val selected = item.optBoolean("selected", true)
            if (hidden || !selected) {
                continue
            }
            result += DeviceCalendar(
                id = id,
                displayName = summary,
                accountName = id.takeIf { it.contains("@") },
                color = parseColor(item.optString("backgroundColor")),
                enabled = true,
            )
        }
        return result.sortedBy { it.displayName }
    }

    private fun fetchEvents(
        accessToken: String,
        calendar: DeviceCalendar,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
        zoneId: ZoneId,
    ): List<CalendarEvent> {
        val encodedId = URLEncoder.encode(calendar.id, StandardCharsets.UTF_8)
        val timeMin = rangeStart.atZone(zoneId).toOffsetDateTime().format(Rfc3339)
        val timeMax = rangeEnd.atZone(zoneId).toOffsetDateTime().format(Rfc3339)
        // encodedId に % が含まれるので String.format は使わない
        val url = buildString {
            append("https://www.googleapis.com/calendar/v3/calendars/")
            append(encodedId)
            append("/events")
            append("?singleEvents=true")
            append("&orderBy=startTime")
            append("&showDeleted=false")
            append("&maxResults=250")
            append("&fields=").append(URLEncoder.encode(EventFields, StandardCharsets.UTF_8))
            append("&timeMin=").append(URLEncoder.encode(timeMin, StandardCharsets.UTF_8))
            append("&timeMax=").append(URLEncoder.encode(timeMax, StandardCharsets.UTF_8))
        }
        val body = getJson(url, accessToken)
        val items = body.optJSONArray("items") ?: JSONArray()
        val events = mutableListOf<CalendarEvent>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("status") == "cancelled") {
                continue
            }
            if (isDeclined(item)) {
                continue
            }
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val start = parseEventInstant(item.optJSONObject("start"), zoneId)
                ?: continue
            val end = parseEventInstant(item.optJSONObject("end"), zoneId)
                ?: start
            val allDay = item.optJSONObject("start")?.has("date") == true
            events += CalendarEvent(
                id = id,
                calendarId = calendar.id,
                title = item.optString("summary").orEmpty(),
                allDay = allDay,
                start = start,
                end = end,
                calendarName = calendar.displayName,
                calendarColor = calendar.color,
            )
        }
        return events
    }

    private fun isDeclined(item: JSONObject): Boolean {
        val attendees = item.optJSONArray("attendees") ?: return false
        for (i in 0 until attendees.length()) {
            val attendee = attendees.optJSONObject(i) ?: continue
            if (attendee.optBoolean("self", false) &&
                attendee.optString("responseStatus") == "declined"
            ) {
                return true
            }
        }
        return false
    }

    private fun parseEventInstant(
        node: JSONObject?,
        zoneId: ZoneId,
    ): LocalDateTime? {
        if (node == null) {
            return null
        }
        val date = node.optString("date").takeIf { it.isNotBlank() }
        if (date != null) {
            val day = LocalDate.parse(date)
            return day.atStartOfDay()
        }
        val dateTime = node.optString("dateTime").takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            Instant.from(DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(dateTime))
                .atZone(zoneId)
                .toLocalDateTime()
        }.recoverCatching {
            Instant.from(DateTimeFormatter.ISO_LOCAL_DATE_TIME.parse(dateTime))
                .atZone(ZoneOffset.UTC)
                .withZoneSameInstant(zoneId)
                .toLocalDateTime()
        }.getOrNull()
    }

    private fun parseColor(raw: String?): Int? {
        val hex = raw?.removePrefix("#")?.takeIf { it.length == 6 } ?: return null
        return runCatching { hex.toInt(16) or 0xFF000000.toInt() }.getOrNull()
    }

    private fun getJson(url: String, accessToken: String): JSONObject {
        return NetworkLog.trace(url) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) {
                    connection.inputStream
                } else {
                    connection.errorStream
                }
                val text = stream?.use { input ->
                    BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText()
                }.orEmpty()
                if (code !in 200..299) {
                    throw apiException(code, text)
                }
                JSONObject(text.ifBlank { "{}" })
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun apiException(code: Int, body: String): Exception {
        val summary = summarizeGoogleError(code, body)
        return when {
            code == 401 || isAuthScopeDenied(body) -> UnauthorizedCalendarException(summary)
            code == 403 -> CalendarApiAccessException(summary)
            else -> IllegalStateException(summary)
        }
    }

    private fun isAuthScopeDenied(body: String): Boolean {
        val lower = body.lowercase()
        return lower.contains("insufficient") && lower.contains("scope") ||
            lower.contains("access_token_scope_insufficient") ||
            lower.contains("autherror")
    }

    private fun summarizeGoogleError(code: Int, body: String): String {
        val parsed = runCatching { JSONObject(body) }.getOrNull()
        val error = parsed?.optJSONObject("error")
        val message = error?.optString("message")?.takeIf { it.isNotBlank() }
        val reason = error?.optJSONArray("errors")
            ?.optJSONObject(0)
            ?.optString("reason")
            ?.takeIf { it.isNotBlank() }
        val status = error?.optString("status")?.takeIf { it.isNotBlank() }
        val detail = buildString {
            append("HTTP ").append(code)
            if (reason != null) {
                append(' ').append(reason)
            } else if (status != null) {
                append(' ').append(status)
            }
            if (message != null) {
                append(": ").append(message.take(180))
            }
        }
        return if (detail == "HTTP $code") {
            "Google Calendar API HTTP $code: ${body.take(180)}"
        } else {
            "Google Calendar API $detail"
        }
    }
}
