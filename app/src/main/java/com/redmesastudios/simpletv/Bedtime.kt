package com.redmesastudios.simpletv

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

// Teenager Mode's overnight hours. A night belongs to the evening it starts on: Friday's
// night runs into Saturday morning, even when it starts at midnight.

// When the TV goes off, in minutes after that evening's midnight-to-be: 22:00 is 1320, and
// midnight itself is 1440, which keeps a midnight start on the evening it belongs to.
data class BedtimeHours(val schoolNight: Int = 22 * 60, val weekendNight: Int = 24 * 60, val wake: LocalTime = LocalTime.of(6, 0)) {
    fun startOf(evening: LocalDate): LocalDateTime {
        val minutes = if (evening.dayOfWeek in WeekendNights) weekendNight else schoolNight
        return evening.atStartOfDay().plusMinutes(minutes.toLong())
    }

    fun endOf(evening: LocalDate): LocalDateTime = evening.plusDays(1).atTime(wake)
}

private val WeekendNights = setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY)

// How long before the TV locks the warning shows.
val BedtimeWarning: Duration = Duration.ofMinutes(10)

sealed interface TvHours {
    data object Open : TvHours
    // The TV locks at this time, within the next few minutes.
    data class ClosingSoon(val at: LocalDateTime) : TvHours
    data class Locked(val until: LocalDateTime) : TvHours
}

// Whether the TV is open at a moment. A parent's extra time holds bedtime off until it ends,
// with the same warning before it does.
fun tvHours(now: LocalDateTime, hours: BedtimeHours, extraUntil: LocalDateTime? = null): TvHours {
    val evening = listOf(now.toLocalDate().minusDays(1), now.toLocalDate())
        .firstOrNull { now < hours.endOf(it) && now >= hours.startOf(it) - BedtimeWarning }
        ?: return TvHours.Open
    val end = hours.endOf(evening)
    val start = maxOf(hours.startOf(evening), extraUntil ?: LocalDateTime.MIN)
    return when {
        start >= end -> TvHours.Open
        now >= start -> TvHours.Locked(end)
        now >= start - BedtimeWarning -> TvHours.ClosingSoon(start)
        else -> TvHours.Open
    }
}
