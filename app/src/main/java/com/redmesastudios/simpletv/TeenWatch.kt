package com.redmesastudios.simpletv

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

// How long each app has been on screen, from Android's own usage log, for Teenager Mode's
// daily limit and the week on its phone page.

enum class UseKind { Shown, Hidden, ScreenOff }

data class UseEvent(val at: Long, val packageName: String, val kind: UseKind, val screen: String = "")

// Milliseconds on screen per app. One app shows at a time; it stops counting when it's
// hidden, when another takes over, or when the screen goes off. An app moves between screens
// of its own (YouTube opens through a start-up one), so only the screen in front counts as
// hiding it.
fun watchedByApp(events: List<UseEvent>, end: Long): Map<String, Long> {
    val total = mutableMapOf<String, Long>()
    var showing: UseEvent? = null
    var screen = ""
    fun close(at: Long) {
        showing?.let { total.merge(it.packageName, at - it.at, Long::plus) }
        showing = null
    }
    events.sortedBy { it.at }.forEach { event ->
        when (event.kind) {
            UseKind.Shown -> {
                if (showing?.packageName != event.packageName) { close(event.at); showing = event }
                screen = event.screen
            }
            UseKind.Hidden -> if (showing?.packageName == event.packageName && screen == event.screen) close(event.at)
            UseKind.ScreenOff -> close(event.at)
        }
    }
    close(end)
    return total
}

object TeenWatch {
    private var cached: Pair<Long, Int>? = null

    // The TV apps' time on screen over one TV day, which runs between wake-up times.
    fun day(context: Context, day: LocalDate, wake: LocalTime): Map<String, Long> {
        val zone = ZoneId.systemDefault()
        val start = day.atTime(wake).atZone(zone).toInstant().toEpochMilli()
        val end = minOf(day.plusDays(1).atTime(wake).atZone(zone).toInstant().toEpochMilli(), System.currentTimeMillis())
        if (end <= start) return emptyMap()
        val log = context.getSystemService(UsageStatsManager::class.java).queryEvents(start, end)
        val events = buildList {
            val event = UsageEvents.Event()
            while (log.getNextEvent(event)) {
                val kind = when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> UseKind.Shown
                    UsageEvents.Event.ACTIVITY_STOPPED -> UseKind.Hidden
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> UseKind.ScreenOff
                    else -> null
                } ?: continue
                add(UseEvent(event.timeStamp, event.packageName.orEmpty(), kind, event.className.orEmpty()))
            }
        }
        val apps = context.installedTvApps().keys - NoTile
        return watchedByApp(events, end).filterKeys { it in apps }
    }

    // Today's minutes, worked out again at most every 20 seconds.
    @Synchronized
    fun minutesToday(context: Context, wake: LocalTime): Int {
        val now = System.currentTimeMillis()
        cached?.takeIf { now - it.first in 0..20_000 }?.let { return it.second }
        val minutes = (day(context, tvDay(LocalDateTime.now(), wake), wake).values.sum() / 60_000).toInt()
        cached = now to minutes
        return minutes
    }
}
