package com.redmesastudios.simpletv

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

// Teenager Mode: overnight hours, a parent's PIN for installs, removals and settings, and
// which apps are allowed. It needs SimpleTV to be the stick's device owner (TvManager.kt).
// Everything here belongs to this one stick and is never shared with the others.

private const val Tag = "SimpleTV.Teen"
const val ParentPort = 8728
const val TvSettingsPackage = "com.android.tv.settings"

data class TeenState(
    val on: Boolean = false,
    val pinSalt: String = "",
    val pinHash: String = "",
    val hours: BedtimeHours = BedtimeHours(),
    // Minutes of TV a day; 0 is no limit.
    val dailyLimit: Int = 0,
    // Every app seen so far, and the ones he can't open. An app that turns up without a
    // parent's PIN starts out blocked.
    val known: Set<String> = emptySet(),
    val blocked: Set<String> = emptySet(),
    val paused: Boolean = false,
    // Epoch milliseconds: a parent's extra time, and how long the PIN keeps installs and
    // settings open.
    val extraUntil: Long = 0,
    val parentUntil: Long = 0,
    // SimpleTV's own update is going in.
    val updateUntil: Long = 0,
    val wrongPins: Int = 0,
    val pinWaitUntil: Long = 0,
    // Hashes of the sign-ins handed to parents' phones (ParentServer.kt), oldest first.
    val phones: List<String> = emptyList(),
) {
    // Once set up, this stick keeps its Continue Watching to itself (Sync.kt).
    val ownHistory: Boolean get() = on || pinHash.isNotEmpty()
}

fun TeenState.toJson(): JSONObject = JSONObject()
    .put("on", on).put("pinSalt", pinSalt).put("pinHash", pinHash)
    .put("schoolNight", hours.schoolNight).put("weekendNight", hours.weekendNight).put("wake", hours.wake.toString())
    .put("dailyLimit", dailyLimit)
    .put("known", JSONArray(known.sorted())).put("blocked", JSONArray(blocked.sorted()))
    .put("paused", paused).put("extraUntil", extraUntil).put("parentUntil", parentUntil).put("updateUntil", updateUntil)
    .put("wrongPins", wrongPins).put("pinWaitUntil", pinWaitUntil)
    .put("phones", JSONArray(phones))

fun teenStateFrom(json: JSONObject): TeenState {
    val defaults = BedtimeHours()
    fun strings(name: String) = json.optJSONArray(name)?.let { a -> (0 until a.length()).map(a::getString).toSet() }.orEmpty()
    return TeenState(
        on = json.optBoolean("on"),
        pinSalt = json.optString("pinSalt"),
        pinHash = json.optString("pinHash"),
        hours = BedtimeHours(
            schoolNight = json.optInt("schoolNight", defaults.schoolNight),
            weekendNight = json.optInt("weekendNight", defaults.weekendNight),
            wake = json.optString("wake").takeIf { it.isNotEmpty() }?.let(LocalTime::parse) ?: defaults.wake,
        ),
        dailyLimit = json.optInt("dailyLimit"),
        known = strings("known"),
        blocked = strings("blocked"),
        paused = json.optBoolean("paused"),
        extraUntil = json.optLong("extraUntil"),
        parentUntil = json.optLong("parentUntil"),
        updateUntil = json.optLong("updateUntil"),
        wrongPins = json.optInt("wrongPins"),
        pinWaitUntil = json.optLong("pinWaitUntil"),
        phones = json.optJSONArray("phones")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
    )
}

// The PIN is kept only as a salted hash.
fun hashPin(pin: String, salt: String): String {
    val spec = PBEKeySpec(pin.toCharArray(), salt.toByteArray(), 20_000, 256)
    return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
}

fun TeenState.withPin(pin: String): TeenState {
    require(pin.length == PinDigits && pin.all(Char::isDigit))
    val salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    return copy(pinSalt = salt, pinHash = hashPin(pin, salt), wrongPins = 0, pinWaitUntil = 0, phones = emptyList())
}

private const val FreeTries = 5
private const val PinWaitMillis = 5 * 60_000L

// One try at the PIN: whether it opened, and the state to keep. After five wrong ones each
// further try waits five minutes, so it can't be guessed by going through them all.
fun TeenState.tryPin(pin: String, now: Long): Pair<Boolean, TeenState> {
    if (pinHash.isEmpty() || now < pinWaitUntil) return false to this
    if (MessageDigest.isEqual(hashPin(pin, pinSalt).toByteArray(), pinHash.toByteArray())) {
        return true to copy(wrongPins = 0, pinWaitUntil = 0)
    }
    val wrong = wrongPins + 1
    return false to copy(wrongPins = wrong, pinWaitUntil = if (wrong >= FreeTries) now + PinWaitMillis else 0)
}

// Apps not seen before: allowed when a parent's PIN is open, blocked otherwise.
fun TeenState.meet(installed: Set<String>, now: Long): TeenState {
    val fresh = installed - known
    if (fresh.isEmpty()) return this
    return copy(known = known + fresh, blocked = if (now < parentUntil) blocked else blocked + fresh)
}

// Whether a parent's phone has done what the TV was waiting for since it began waiting: more
// time, or opening installs and settings.
fun phoneAnswered(ask: ParentAsk, began: TeenState, now: TeenState, status: TeenStatus): Boolean =
    if (ask == ParentAsk.MoreTime) status !is TeenStatus.Locked else now.parentUntil > began.parentUntil || now.on != began.on

enum class LockReason { Bedtime, Paused, DailyLimit }

sealed interface TeenStatus {
    data object Open : TeenStatus
    data class ClosingSoon(val at: LocalDateTime) : TeenStatus
    // until is null while paused: only a parent ends that.
    data class Locked(val reason: LockReason, val until: LocalDateTime?) : TeenStatus
}

// Where things stand at a moment, given today's minutes of TV so far (a day of TV runs from
// one wake-up time to the next).
fun teenStatus(state: TeenState, now: LocalDateTime, minutesToday: Int = 0, zone: ZoneId = ZoneId.systemDefault()): TeenStatus {
    if (!state.on) return TeenStatus.Open
    if (state.paused) return TeenStatus.Locked(LockReason.Paused, null)
    val extra = state.extraUntil.takeIf { it > 0 }?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it), zone) }
    val night = tvHours(now, state.hours, extra)
    if (night is TvHours.Locked) return TeenStatus.Locked(LockReason.Bedtime, night.until)
    if (state.dailyLimit > 0 && (extra == null || now >= extra)) {
        val left = state.dailyLimit - minutesToday
        if (left <= 0) return TeenStatus.Locked(LockReason.DailyLimit, tvDay(now, state.hours.wake).plusDays(1).atTime(state.hours.wake))
        if (left <= BedtimeWarning.toMinutes() && night == TvHours.Open) return TeenStatus.ClosingSoon(now.plusMinutes(left.toLong()))
    }
    return if (night is TvHours.ClosingSoon) TeenStatus.ClosingSoon(night.at) else TeenStatus.Open
}

fun tvDay(now: LocalDateTime, wake: LocalTime): java.time.LocalDate = now.minusSeconds(wake.toSecondOfDay().toLong()).toLocalDate()

// Which packages are shut right now: all of them while the TV is locked, otherwise the
// blocked ones. Android won't let the Play Store or its settings be shut this way, so the
// remote-button service guards those two (RemoteButtons.kt).
val ParentPackages = setOf(PlayStorePackage, TvSettingsPackage)

fun shutPackages(state: TeenState, status: TeenStatus, installed: Set<String>): Set<String> {
    if (!state.on) return emptySet()
    val apps = installed - ParentPackages - BuildConfig.APPLICATION_ID - TailscalePackage
    return if (status is TeenStatus.Locked) apps else apps intersect state.blocked
}

// The saved state. SimpleTV's screens and the remote-button service both change it, each
// from its own process, so every change holds a lock on the file.
object TeenStore {
    private const val Name = "teen.json"

    fun read(context: Context): TeenState {
        val file = File(context.filesDir, Name)
        if (!file.exists()) return TeenState()
        return teenStateFrom(JSONObject(file.readText()))
    }

    @Synchronized
    fun update(context: Context, change: (TeenState) -> TeenState): TeenState =
        RandomAccessFile(File(context.filesDir, "$Name.lock"), "rw").use { lock ->
            lock.channel.lock().use {
                val before = read(context)
                val after = change(before)
                if (after != before) {
                    val temp = File(context.filesDir, "$Name.tmp")
                    temp.writeText(after.toJson().toString())
                    check(temp.renameTo(File(context.filesDir, Name))) { "Couldn't save Teenager Mode" }
                }
                after
            }
        }
}

object TeenMode {
    // What a device owner takes away while Teenager Mode is on.
    private val always = listOf(
        UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_SAFE_BOOT, UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
    )
    // And what the PIN opens for a while.
    private val parentOnly = listOf(UserManager.DISALLOW_UNINSTALL_APPS, UserManager.DISALLOW_APPS_CONTROL)

    fun available(context: Context) = TvManager.isOwner(context)

    fun status(context: Context): TeenStatus = status(context, TeenStore.read(context))

    private fun status(context: Context, state: TeenState): TeenStatus =
        teenStatus(state, LocalDateTime.now(), if (state.on && state.dailyLimit > 0) TeenWatch.minutesToday(context, state.hours.wake) else 0)

    // Whether installs, removals and settings want a parent's PIN right now.
    fun needsParent(context: Context): Boolean {
        if (!available(context)) return false
        val state = TeenStore.read(context)
        return state.on && System.currentTimeMillis() >= state.parentUntil
    }

    // Lets SimpleTV's own update in (Updater.kt).
    fun openForUpdate(context: Context) {
        if (!available(context) || !TeenStore.read(context).on) return
        TeenStore.update(context) { it.copy(updateUntil = System.currentTimeMillis() + 2 * 60_000L) }
        apply(context)
    }

    // Brings Android in line with the state: which apps are shut, and what's restricted.
    // Safe to call often; it changes only what differs.
    fun apply(context: Context, now: Long = System.currentTimeMillis()): TeenStatus {
        val saved = TeenStore.read(context)
        if (!available(context)) return TeenStatus.Open
        val installed = context.installedTvApps().keys
        val state = if (saved.on && (installed - saved.known).isNotEmpty()) TeenStore.update(context) { it.meet(installed, now) } else saved
        val status = status(context, state)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = TvManager.component(context)

        val restrictions = dpm.getUserRestrictions(admin)
        val parentIn = now < state.parentUntil
        fun restrict(name: String, wanted: Boolean) {
            if (restrictions.getBoolean(name) == wanted) return
            if (wanted) dpm.addUserRestriction(admin, name) else dpm.clearUserRestriction(admin, name)
        }
        always.forEach { restrict(it, state.on) }
        parentOnly.forEach { restrict(it, state.on && !parentIn) }
        // Installs also open overnight, while he can't use the TV, so his apps can update; one
        // sent from the web then still starts out blocked.
        val overnight = status is TeenStatus.Locked && status.reason == LockReason.Bedtime
        restrict(UserManager.DISALLOW_INSTALL_APPS, state.on && !parentIn && !overnight && now >= state.updateUntil)

        val shut = shutPackages(state, status, installed)
        val (toShut, toOpen) = (installed - ParentPackages - BuildConfig.APPLICATION_ID - TailscalePackage).filter { pkg ->
            runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrNull()?.let { it != (pkg in shut) } == true
        }.partition { it in shut }
        fun suspend(packages: List<String>, on: Boolean) {
            if (packages.isEmpty()) return
            val refused = dpm.setPackagesSuspended(admin, packages.toTypedArray(), on)
            Log.i(Tag, "${if (on) "Shut" else "Opened"} ${packages - refused.toSet()}")
            if (refused.isNotEmpty()) Log.w(Tag, "Android refused: ${refused.toList()}")
        }
        suspend(toShut, true)
        suspend(toOpen, false)
        return status
    }
}

// Teenager Mode over adb, for setting up and helping from afar. Only adb's shell holds DUMP:
//   adb shell am broadcast -n com.redmesastudios.simpletv/.TeenShell --es do pause
// do: on, off, pause, resume, extra (--ei minutes 30), parent (--ei minutes 15),
// school (--ei minutes 1320, counted from midnight).
class TeenShell : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val until = System.currentTimeMillis() + intent.getIntExtra("minutes", 15) * 60_000L
        if (intent.getStringExtra("do") == "on" && !TeenStore.read(context).ownHistory) WatchHistory.clear(context)
        val state = TeenStore.update(context) { state ->
            when (intent.getStringExtra("do")) {
                "on" -> state.copy(on = true, known = state.known + context.installedTvApps().keys)
                "off" -> state.copy(on = false, paused = false)
                "pause" -> state.copy(paused = true)
                "resume" -> state.copy(paused = false)
                "extra" -> state.copy(extraUntil = until)
                "parent" -> state.copy(parentUntil = until)
                "school" -> state.copy(hours = state.hours.copy(schoolNight = intent.getIntExtra("minutes", 22 * 60)))
                else -> state
            }
        }
        val status = TeenMode.apply(context)
        setResult(0, "on=${state.on} status=$status blocked=${state.blocked}", null)
    }
}
