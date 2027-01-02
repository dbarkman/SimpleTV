package com.redmesastudios.simpletv

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

// What was watched and for how long, for Teenager Mode's daily limit and its phone page. The
// remote-button service notes the app in front every few seconds (RemoteButtons.kt), with the
// title playing when the app shares one. It's SimpleTV's own log because Android's usage log
// can lose days after the clock jumps. Each day of TV is a file, kept until a parent clears it
// and left out of Android's backups.

// A stretch of one app, and one title in it, on screen. by is a channel, artist or show.
data class Stretch(val app: String, val title: String, val by: String, val from: Long, val to: Long) {
    val millis: Long get() = to - from
    fun sameShow(other: NowWatching) = app == other.app && title == other.title && by == other.by
}

data class NowWatching(val app: String, val title: String = "", val by: String = "")

// Checks further apart than this mean the stick was asleep or off in between.
private const val WatchGapMillis = 20_000L

// The log with this moment added: more of the same stretch, or a new one that picks up where
// the last left off. Entries well into the future came from a clock that was wrong and are
// dropped; a clock nudged back a moment just waits to catch up.
fun List<Stretch>.noting(now: NowWatching, clock: Long): List<Stretch> {
    val at = if (isNotEmpty() && last().to - clock in 0..WatchGapMillis) last().to else clock
    val log = filter { it.to <= at }
    val last = log.lastOrNull()?.takeIf { at - it.to <= WatchGapMillis }
    return when {
        last == null -> log + Stretch(now.app, now.title, now.by, at, at)
        last.sameShow(now) -> log.dropLast(1) + last.copy(to = at)
        else -> log + Stretch(now.app, now.title, now.by, last.to, at)
    }
}

fun watchedByApp(log: List<Stretch>): Map<String, Long> = log.groupBy { it.app }.mapValues { (_, stretches) -> stretches.sumOf { it.millis } }

// The log as a parent reads it: glimpses of a few seconds are left out, and a show broken only
// by one (an ad's own title, say) reads as one stretch again.
fun watchList(log: List<Stretch>): List<Stretch> = log.filter { it.millis >= GlimpseMillis }.fold(emptyList()) { list, next ->
    val last = list.lastOrNull()
    if (last != null && last.sameShow(NowWatching(next.app, next.title, next.by)) && next.from - last.to <= 2 * 60_000L) {
        list.dropLast(1) + last.copy(to = next.to)
    } else {
        list + next
    }
}

private const val GlimpseMillis = 15_000L

fun watchedToJson(log: List<Stretch>): JSONArray =
    JSONArray(log.map { JSONObject().put("app", it.app).put("title", it.title).put("by", it.by).put("from", it.from).put("to", it.to) })

fun watchedFrom(array: JSONArray): List<Stretch> = List(array.length()) { array.getJSONObject(it) }
    .map { Stretch(it.getString("app"), it.optString("title"), it.optString("by"), it.getLong("from"), it.getLong("to")) }

object TeenWatch {
    private const val SaveMillis = 30_000L
    private var day: LocalDate? = null
    private var log: List<Stretch> = emptyList()
    private var savedAt = 0L
    private var unsaved = false

    // Only the remote-button service notes; the home screen's process just reads.
    @Synchronized
    fun note(context: Context, now: NowWatching, wake: LocalTime) {
        val at = System.currentTimeMillis()
        val today = tvDay(LocalDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneId.systemDefault()), wake)
        if (today != day) {
            day = today
            log = read(context, today)
            // Days still to come were written while the clock was wrong.
            days(context).filter { it > today }.forEach { file(context, it).delete() }
        }
        val before = log
        log = log.noting(now, at)
        if (log.size != before.size || at - savedAt !in 0..SaveMillis) {
            save(context, today, log)
            savedAt = at
            unsaved = false
        } else {
            unsaved = true
        }
    }

    // Nothing's on any more: the last moments go to the file.
    @Synchronized
    fun settle(context: Context) {
        val today = day ?: return
        if (unsaved) save(context, today, log)
        unsaved = false
    }

    // One day of TV, which runs between wake-up times.
    @Synchronized
    fun day(context: Context, wanted: LocalDate): List<Stretch> = if (wanted == day) log else read(context, wanted)

    fun minutesToday(context: Context, wake: LocalTime): Int =
        (day(context, tvDay(LocalDateTime.now(), wake)).sumOf { it.millis } / 60_000).toInt()

    // Every day with a log, newest first.
    fun days(context: Context): List<LocalDate> = dir(context).list().orEmpty()
        .mapNotNull { name -> runCatching { LocalDate.parse(name.removeSuffix(".json")) }.getOrNull() }.sortedDescending()

    // Today's stays, since the daily limit counts on it.
    @Synchronized
    fun clearBefore(context: Context, today: LocalDate) = days(context).filter { it < today }.forEach { file(context, it).delete() }

    private fun read(context: Context, day: LocalDate): List<Stretch> = file(context, day).takeIf { it.exists() }
        ?.let { runCatching { watchedFrom(JSONArray(it.readText())) }.getOrNull() }.orEmpty()

    private fun save(context: Context, day: LocalDate, log: List<Stretch>) {
        val temp = File(dir(context), "$day.tmp")
        temp.writeText(watchedToJson(log).toString())
        temp.renameTo(file(context, day))
    }

    private fun file(context: Context, day: LocalDate) = File(dir(context), "$day.json")

    private fun dir(context: Context) = File(context.noBackupFilesDir, "watched").apply { mkdirs() }
}

// Android tells only a notification listener which titles are playing. This one turns every
// kind of notification away (see the manifest) and is there just for that. Allowed over adb:
//   adb shell cmd notification allow_listener com.redmesastudios.simpletv/.TitleAccess
class TitleAccess : NotificationListenerService()

// What's playing in an app: from the app itself when it says, otherwise the show SimpleTV
// started in it.
fun nowWatching(context: Context, app: String): NowWatching {
    val playing = sessions(context).filter { it.packageName == app && it.playbackState?.state in WatchingStates }
        .firstNotNullOfOrNull { session -> session.metadata?.let { titleOf(app, it) } }
    return playing ?: NowPlaying.read(context)?.takeIf { it.packageName == app }?.let { NowWatching(app, it.title.name) } ?: NowWatching(app)
}

fun playingApp(context: Context): String? =
    sessions(context).firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }?.packageName

private fun sessions(context: Context): List<MediaController> {
    val access = ComponentName(context, TitleAccess::class.java)
    if (!context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(access)) return emptyList()
    return runCatching { context.getSystemService(MediaSessionManager::class.java).getActiveSessions(access) }.getOrDefault(emptyList())
}

private val WatchingStates = setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING)

private fun titleOf(app: String, data: MediaMetadata): NowWatching? {
    fun first(vararg keys: String) = keys.firstNotNullOfOrNull { key -> data.getText(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() } }
    val title = first(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: return null
    val by = first(MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ALBUM)
    return NowWatching(app, title, by?.takeIf { it != title }.orEmpty())
}
