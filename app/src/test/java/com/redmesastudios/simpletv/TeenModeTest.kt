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
        val state = TeenState(true, hours = BedtimeHours(1300, 1430), dailyLimit = 120, known = setOf("a", "b"), blocked = setOf("b"), paused = true, extraUntil = 5, parentUntil = 6, wrongPins = 2, pinWaitUntil = 7).withPin("246810").copy(phones = listOf("x"))
        assertEquals(state, teenStateFrom(state.toJson()))
        assertFalse("246810" in state.toJson().toString())
    }

    @Test
    fun pinOpensAndGuessingWaits() {
        var state = on.withPin("246810")
        assertTrue(state.tryPin("246810", 0).first)
        repeat(5) { state = state.tryPin("000000", 0).second }
        // Even the right one waits now, then works and clears the count.
        assertFalse(state.tryPin("246810", 60_000).first)
        val (opened, after) = state.tryPin("246810", 5 * 60_000)
        assertTrue(opened)
        assertEquals(0, after.wrongPins)
        // One more wrong one after the wait starts a new wait.
        assertFalse(state.tryPin("111111", 5 * 60_000).second.tryPin("246810", 6 * 60_000).first)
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

    @Test
    fun timeOnScreenCountsOneAppAtATime() {
        fun shown(at: Long, app: String) = UseEvent(at, app, UseKind.Shown)
        val events = listOf(
            shown(0, "a"), shown(5, "a"), shown(10, "b"), UseEvent(11, "a", UseKind.Hidden),
            UseEvent(30, "", UseKind.ScreenOff), shown(50, "a"),
        )
        assertEquals(mapOf("a" to 20L, "b" to 20L), watchedByApp(events, 60))
        // Moving from an app's start-up screen to its main one keeps counting.
        val opening = listOf(
            UseEvent(0, "a", UseKind.Shown, "start"), UseEvent(2, "a", UseKind.Shown, "main"),
            UseEvent(3, "a", UseKind.Hidden, "start"), UseEvent(40, "a", UseKind.Hidden, "main"),
        )
        assertEquals(mapOf("a" to 40L), watchedByApp(opening, 60))
    }

    @Test
    fun changesFromAPhone() {
        fun change(json: String, state: TeenState = on) = parentChange(state, org.json.JSONObject(json), 1_000)
        val hours = change("""{"do":"hours","schoolNight":"21:30","weekendNight":"00:30","wake":"07:00"}""")!!.hours
        assertEquals(BedtimeHours(21 * 60 + 30, 24 * 60 + 30, java.time.LocalTime.of(7, 0)), hours)
        assertEquals("00:30", eveningTime(hours.weekendNight).toString())
        assertEquals(1_000 + 30 * 60_000L, change("""{"do":"extra","minutes":30}""")!!.extraUntil)
        assertEquals(setOf("a"), change("""{"do":"app","package":"a","allowed":false}""", on.copy(known = setOf("a")))!!.blocked)
        // Nonsense changes nothing.
        assertEquals(null, change("""{"do":"extra","minutes":9999}"""))
        assertEquals(null, change("""{"do":"hours","schoolNight":"12:00","weekendNight":"00:00","wake":"06:00"}"""))
        assertEquals(null, change("""{"do":"dance"}"""))
        assertFalse(change("""{"do":"off"}""")!!.on)
        // Turning it on again allows what a parent installed while it was off.
        val again = parentChange(on.copy(on = false, known = setOf("a")), org.json.JSONObject("""{"do":"on"}"""), 0, setOf("a", "b"))!!
        assertTrue(again.on)
        assertEquals(emptySet<String>(), again.meet(setOf("a", "b"), 0).blocked)
    }

    @Test
    fun newPinFromAPhone() {
        val state = on.withPin("246810").copy(phones = listOf("mine", "other"))
        val (changed, after) = changePin(state, "246810", "135791", "mine", 0)
        assertTrue(changed)
        assertTrue(after.tryPin("135791", 0).first)
        assertEquals(listOf("mine"), after.phones)
        val (wrong, still) = changePin(state, "000000", "135791", "mine", 0)
        assertFalse(wrong)
        assertEquals(1, still.wrongPins)
        assertTrue(still.tryPin("246810", 0).first)
        assertEquals(false to state, changePin(state, "246810", "1234", "mine", 0))
    }

    @Test
    fun theTvWaitsForAPhone() {
        val began = on.copy(parentUntil = 5_000)
        val locked = TeenStatus.Locked(LockReason.Paused, null)
        assertFalse(phoneAnswered(ParentAsk.Menu, began, began, TeenStatus.Open))
        assertTrue(phoneAnswered(ParentAsk.AppStore, began, began.copy(parentUntil = 9_000), TeenStatus.Open))
        assertFalse(phoneAnswered(ParentAsk.MoreTime, began, began.copy(parentUntil = 9_000), locked))
        assertTrue(phoneAnswered(ParentAsk.MoreTime, began, began, TeenStatus.Open))
    }
}
