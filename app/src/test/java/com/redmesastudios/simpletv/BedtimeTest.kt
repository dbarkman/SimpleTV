package com.redmesastudios.simpletv

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

// 2027-01-03 is a Sunday.
class BedtimeTest {
    private fun at(text: String) = LocalDateTime.parse(text)
    private fun hours(text: String, extra: String? = null) = tvHours(at(text), BedtimeHours(), extra?.let(::at))

    @Test
    fun schoolNightsLockAtTen() {
        for (day in 3..7) {
            val night = "2027-01-0$day"
            val morning = "2027-01-0${day + 1}T06:00"
            assertEquals(TvHours.Open, hours("${night}T21:49"))
            assertEquals(TvHours.ClosingSoon(at("${night}T22:00")), hours("${night}T21:50"))
            assertEquals(TvHours.Locked(at(morning)), hours("${night}T22:00"))
            assertEquals(TvHours.Locked(at(morning)), hours("2027-01-0${day + 1}T05:59"))
            assertEquals(TvHours.Open, hours(morning))
        }
    }

    @Test
    fun fridayAndSaturdayNightsLockAtMidnight() {
        assertEquals(TvHours.Open, hours("2027-01-08T22:30"))
        assertEquals(TvHours.ClosingSoon(at("2027-01-09T00:00")), hours("2027-01-08T23:50"))
        assertEquals(TvHours.Locked(at("2027-01-09T06:00")), hours("2027-01-09T00:00"))
        assertEquals(TvHours.Open, hours("2027-01-09T22:30"))
        assertEquals(TvHours.Locked(at("2027-01-10T06:00")), hours("2027-01-10T00:00"))
        // Sunday evening is a school night again.
        assertEquals(TvHours.Locked(at("2027-01-11T06:00")), hours("2027-01-10T22:00"))
    }

    @Test
    fun extraTimeHoldsBedtimeOff() {
        val extra = "2027-01-03T22:30"
        assertEquals(TvHours.Open, hours("2027-01-03T22:05", extra))
        assertEquals(TvHours.ClosingSoon(at(extra)), hours("2027-01-03T22:20", extra))
        assertEquals(TvHours.Locked(at("2027-01-04T06:00")), hours("2027-01-03T22:30", extra))
        // Last night's extra time doesn't carry over.
        assertEquals(TvHours.Locked(at("2027-01-05T06:00")), hours("2027-01-04T22:00", extra))
    }
}
