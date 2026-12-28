package com.redmesastudios.simpletv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class TeenModeTest {
    private val on = TeenState(on = true)
    private fun at(text: String) = LocalDateTime.parse(text)
    private fun status(state: TeenState, time: String, minutes: Int = 0) = teenStatus(state, at(time), minutes, ZoneOffset.UTC)
    private fun millis(text: String) = at(text).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun savedAndReadBackTheSame() {
        val state = TeenState(true, hours = BedtimeHours(1300, 1430), dailyLimit = 120, known = setOf("a", "b"), blocked = setOf("b"), paused = true, extraUntil = 5, parentUntil = 6, wrongPins = 2, pinWaitUntil = 7).withPin("2468")
        assertEquals(state, teenStateFrom(state.toJson()))
        assertFalse("2468" in state.toJson().toString())
    }

    @Test
    fun pinOpensAndGuessingWaits() {
        var state = on.withPin("2468")
        assertTrue(state.tryPin("2468", 0).first)
        repeat(5) { state = state.tryPin("0000", 0).second }
        // Even the right one waits now, then works and clears the count.
        assertFalse(state.tryPin("2468", 60_000).first)
        val (opened, after) = state.tryPin("2468", 5 * 60_000)
        assertTrue(opened)
        assertEquals(0, after.wrongPins)
        // One more wrong one after the wait starts a new wait.
        assertFalse(state.tryPin("1111", 5 * 60_000).second.tryPin("2468", 6 * 60_000).first)
        assertFalse(TeenState().tryPin("", 0).first)
    }

    @Test
    fun lockedByPauseBedtimeAndLimit() {
        assertEquals(TeenStatus.Open, status(on.copy(on = false), "2027-01-04T23:00"))
        assertEquals(TeenStatus.Locked(LockReason.Bedtime, at("2027-01-05T06:00")), status(on, "2027-01-04T23:00"))
        assertEquals(TeenStatus.Locked(LockReason.Paused, null), status(on.copy(paused = true), "2027-01-04T15:00"))
        val limited = on.copy(dailyLimit = 120)
        assertEquals(TeenStatus.Open, status(limited, "2027-01-04T15:00", 100))
        assertEquals(TeenStatus.ClosingSoon(at("2027-01-04T15:05")), status(limited, "2027-01-04T15:00", 115))
        assertEquals(TeenStatus.Locked(LockReason.DailyLimit, at("2027-01-05T06:00")), status(limited, "2027-01-04T15:00", 120))
        assertEquals(TeenStatus.Open, status(limited.copy(extraUntil = millis("2027-01-04T15:30")), "2027-01-04T15:00", 120))
    }

    @Test
    fun newAppsNeedAParent() {
        val state = on.copy(known = setOf("a"))
        assertEquals(setOf("b"), state.meet(setOf("a", "b"), 10).blocked)
        assertEquals(emptySet<String>(), state.copy(parentUntil = 20).meet(setOf("a", "b"), 10).blocked)
    }

    @Test
    fun shutsTheRightApps() {
        val installed = setOf("a", "b", BuildConfig.APPLICATION_ID, TailscalePackage) + ParentPackages
        val state = on.copy(known = installed, blocked = setOf("b"))
        val locked = TeenStatus.Locked(LockReason.Paused, null)
        assertEquals(setOf("b"), shutPackages(state, TeenStatus.Open, installed))
        assertEquals(setOf("a", "b"), shutPackages(state, locked, installed))
        assertEquals(emptySet<String>(), shutPackages(state.copy(on = false), locked, installed))
    }
}
