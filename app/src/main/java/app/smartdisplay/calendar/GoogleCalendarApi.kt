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

class UnauthorizedCalendarException(message: String) : IllegalStateException(message)

internal object GoogleCalendarApi {
    private const val CalendarListUrl =
        "https://www.googleapis.com/calendar/v3/users/me/calendarList"
    private val Rfc3339 = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    data class FetchedSnapshot(
        val calendars: List<DeviceCalendar>,
        val events: List<CalendarEvent>,
    )

    fun fetchSnapshot(
        accessToken: String,
        rangeStart: LocalDateTime,
        rangeEnd: LocalDateTime,
        zoneId: ZoneId,
    ): FetchedSnapshot {
        val calendars = fetchCalendars(accessToken)
        val events = calendars.flatMap { calendar ->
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
        return FetchedSnapshot(calendars = calendars, events = events)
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
                if (code == 401 || code == 403) {
                    throw UnauthorizedCalendarException("Google Calendar API HTTP $code: $text")
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Google Calendar API HTTP $code: $text")
                }
                JSONObject(text.ifBlank { "{}" })
            } finally {
                connection.disconnect()
            }
        }
    }
}
