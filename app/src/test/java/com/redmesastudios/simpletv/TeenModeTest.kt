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
    fun theWatchLogFollowsWhatsOn() {
        fun log(vararg moments: Pair<Long, NowWatching>) = moments.fold(emptyList<Stretch>()) { log, (at, now) -> log.noting(now, at * 1_000) }
        val menus = NowWatching("a")
        val show = NowWatching("a", "Show", "Channel")
        val day = log(0L to menus, 5L to menus, 10L to show, 15L to show, 20L to NowWatching("b"), 25L to NowWatching("b"))
        assertEquals(listOf("a" to 5L, "a" to 10L, "b" to 10L), day.map { it.app to it.millis / 1_000 })
        assertEquals(mapOf("a" to 15_000L, "b" to 10_000L), watchedByApp(day))
        // Asleep in between: the same show starts a new stretch and the gap doesn't count.
        assertEquals(listOf(5L, 5L), log(0L to show, 5L to show, 500L to show, 505L to show).map { it.millis / 1_000 })
        // Written while the clock was wrong, then put right.
        assertEquals(listOf(Stretch("a", "Show", "Channel", 5_000, 5_000)), log(9_000L to show, 9_005L to show, 5L to show))
        // A clock set back a second keeps the stretch.
        assertEquals(listOf(Stretch("a", "Show", "Channel", 0, 10_000)), log(0L to show, 10L to show, 9L to show))
        assertEquals(day, watchedFrom(org.json.JSONArray(watchedToJson(day).toString())))
    }

    @Test
    fun theListLeavesOutGlimpses() {
        fun on(title: String, from: Long, to: Long) = Stretch("a", title, "", from * 1_000, to * 1_000)
        val list = watchList(listOf(on("Show", 0, 600), on("Ad", 600, 610), on("Show", 610, 900), on("Next", 900, 1_000), on("Show", 1_200, 1_300)))
        assertEquals(listOf(on("Show", 0, 900), on("Next", 900, 1_000), on("Show", 1_200, 1_300)), list)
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
