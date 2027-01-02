package com.redmesastudios.simpletv

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.concurrent.thread

private const val Tag = "SimpleTV.Parent"
private const val MaxBody = 16 * 1024
private const val PhonesKept = 10
private const val EarlierDays = 30

fun phoneHash(token: String): String =
    MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

// "22:00" as minutes on its evening, and "00:30" as half past midnight on the same evening.
fun eveningMinutes(time: LocalTime): Int = (time.hour * 60 + time.minute).let { if (time.hour < 12) it + 24 * 60 else it }

fun eveningTime(minutes: Int): LocalTime = LocalTime.of(minutes / 60 % 24, minutes % 60)

// One change from a parent's phone, or null if it doesn't make sense.
fun parentChange(state: TeenState, json: JSONObject, now: Long, installed: Set<String> = emptySet()): TeenState? = runCatching {
    when (json.getString("do")) {
        "pause" -> state.copy(paused = true)
        "resume" -> state.copy(paused = false)
        "extra" -> state.copy(extraUntil = now + json.getInt("minutes").also { require(it in 1..240) } * 60_000L, paused = false)
        "endExtra" -> state.copy(extraUntil = 0)
        "open" -> state.copy(parentUntil = now + ParentMinutes * 60_000L)
        "off" -> state.copy(on = false, paused = false)
        // Whatever was installed while it was off, a parent let in.
        "on" -> state.copy(on = true, known = state.known + installed)
        "close" -> state.copy(parentUntil = 0)
        "hours" -> state.copy(
            hours = BedtimeHours(
                eveningMinutes(LocalTime.parse(json.getString("schoolNight"))),
                eveningMinutes(LocalTime.parse(json.getString("weekendNight"))),
                LocalTime.parse(json.getString("wake")).also { require(it.hour in 3..11) },
            ).also { require(it.schoolNight >= 17 * 60 && it.weekendNight >= 17 * 60 && maxOf(it.schoolNight, it.weekendNight) < 27 * 60) },
        )
        "limit" -> state.copy(dailyLimit = json.getInt("minutes").also { require(it in 0..720) })
        "app" -> json.getString("package").let { pkg ->
            require(pkg in state.known)
            state.copy(blocked = if (json.getBoolean("allowed")) state.blocked - pkg else state.blocked + pkg)
        }
        else -> null
    }
}.getOrNull()

// A new PIN from a phone that's signed in, given the old one too: whether it took, and the
// state to keep. Every other phone is signed out.
fun changePin(state: TeenState, old: String, new: String, phone: String, now: Long): Pair<Boolean, TeenState> {
    if (new.length != PinDigits || !new.all { it in '0'..'9' }) return false to state
    val (ok, after) = state.tryPin(old, now)
    return ok to if (ok) after.withPin(new).copy(phones = listOf(phone)) else after
}

// Teenager Mode's page for a parent's phone, on the home network. It runs in the
// remote-button service, so it answers whatever the TV is showing. A phone signs in with the
// parent's PIN once and is remembered until the PIN changes.
class ParentServer(private val context: Context) {
    private var server: ServerSocket? = null

    fun start() {
        if (server != null) return
        val socket = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(ParentPort)) } }
            .onFailure { Log.w(Tag, "Couldn't start the phone page", it) }.getOrNull() ?: return
        server = socket
        thread(name = "parent", isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { client.use { serve(it) } }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun serve(client: Socket) {
        runCatching {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readHttpLine(input) ?: return
            val headerLines = generateSequence { readHttpLine(input)?.takeIf { it.isNotEmpty() } }.toList()
            val request = parseRequest(requestLine, headerLines) ?: return
            val out = client.getOutputStream()
            val length = request.headers["content-length"]?.toIntOrNull() ?: 0
            if (length !in 0..MaxBody) return text(out, 413, "Too big")
            val body = if (length > 0) String(input.readNBytes(length)) else ""
            when {
                request.method == "GET" && request.path == "/" -> writeHttpResponse(out, 200, "text/html; charset=utf-8", ParentPage.toByteArray())
                request.method == "POST" && request.path == "/api/login" -> login(body, out)
                phoneHash(request.headers["x-phone"].orEmpty()) !in TeenStore.read(context).phones -> text(out, 403, "Type the parent PIN.")
                request.method == "GET" && request.path == "/api/teen" -> page(out)
                request.method == "GET" && request.path == "/api/days" -> earlierDays(request.query["before"].orEmpty(), out)
                request.method == "GET" && request.path == "/api/watched" -> watched(request.query["day"].orEmpty(), out)
                request.method == "DELETE" && request.path == "/api/days" -> {
                    TeenWatch.clearBefore(context, tvDay(LocalDateTime.now(), TeenStore.read(context).hours.wake))
                    page(out)
                }
                request.method == "POST" && request.path == "/api/teen" -> {
                    val json = runCatching { JSONObject(body) }.getOrNull() ?: return text(out, 400, "That didn't work.")
                    val now = System.currentTimeMillis()
                    var understood = false
                    val installed = context.installedTvApps().keys
                    TeenStore.update(context) { state -> parentChange(state, json, now, installed)?.also { understood = true } ?: state }
                    if (!understood) return text(out, 400, "Check that and try again.")
                    TeenMode.apply(context)
                    page(out)
                }
                request.method == "POST" && request.path == "/api/pin" -> {
                    val json = runCatching { JSONObject(body) }.getOrNull() ?: return text(out, 400, "That didn't work.")
                    val now = System.currentTimeMillis()
                    var changed = false
                    val state = TeenStore.update(context) { before ->
                        val (ok, after) = changePin(before, json.optString("old"), json.optString("new"), phoneHash(request.headers["x-phone"].orEmpty()), now)
                        changed = ok
                        after
                    }
                    when {
                        changed -> page(out)
                        now < state.pinWaitUntil -> text(out, 400, "Too many tries. Wait five minutes.")
                        else -> text(out, 400, "That's not the PIN you have now.")
                    }
                }
                else -> text(out, 404, "Not found")
            }
        }.onFailure { Log.w(Tag, "Request failed", it) }
    }

    private fun text(out: OutputStream, status: Int, message: String) = writeHttpResponse(out, status, "text/plain; charset=utf-8", message.toByteArray())

    private fun login(body: String, out: OutputStream) {
        val pin = runCatching { JSONObject(body).getString("pin") }.getOrDefault("")
        val token = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        var right = false
        val state = TeenStore.update(context) { before ->
            val (ok, after) = before.tryPin(pin, now)
            right = ok
            if (ok) after.copy(phones = (after.phones + phoneHash(token)).takeLast(PhonesKept)) else after
        }
        when {
            right -> writeHttpResponse(out, 200, "application/json", JSONObject().put("phone", token).toString().toByteArray())
            now < state.pinWaitUntil -> text(out, 403, "Too many tries. Wait five minutes.")
            else -> text(out, 403, "That's not it. Try again.")
        }
    }

    private fun daySummary(day: LocalDate, labels: Map<String, String>): JSONObject {
        val apps = watchedByApp(TeenWatch.day(context, day)).entries.sortedByDescending { it.value }
        return JSONObject().put("day", day.toString()).put("minutes", apps.sumOf { it.value } / 60_000)
            .put("apps", JSONArray(apps.filter { it.value >= 60_000 }.map { JSONObject().put("label", labels[it.key] ?: it.key).put("minutes", it.value / 60_000) }))
    }

    // Logged days before the ones already on the page, a month or so at a time.
    private fun earlierDays(before: String, out: OutputStream) {
        val day = runCatching { LocalDate.parse(before) }.getOrNull() ?: return text(out, 400, "That didn't work.")
        val labels = context.installedTvApps()
        val older = TeenWatch.days(context).filter { it < day }
        writeHttpResponse(out, 200, "application/json", JSONObject()
            .put("days", JSONArray(older.take(EarlierDays).map { daySummary(it, labels) }))
            .put("more", older.size > EarlierDays).toString().toByteArray())
    }

    // Everything on one day, in order.
    private fun watched(wanted: String, out: OutputStream) {
        val day = runCatching { LocalDate.parse(wanted) }.getOrNull() ?: return text(out, 400, "That didn't work.")
        val labels = context.installedTvApps()
        val shows = watchList(TeenWatch.day(context, day)).map {
            JSONObject().put("at", LocalDateTime.ofInstant(Instant.ofEpochMilli(it.from), ZoneId.systemDefault()).toLocalTime().withNano(0).toString())
                .put("app", labels[it.app] ?: it.app).put("title", it.title).put("by", it.by).put("minutes", (it.millis + 30_000) / 60_000)
        }
        writeHttpResponse(out, 200, "application/json", JSONObject().put("shows", JSONArray(shows)).toString().toByteArray())
    }

    private fun page(out: OutputStream) {
        val state = TeenStore.read(context)
        val now = System.currentTimeMillis()
        val labels = context.installedTvApps()
        val status = TeenMode.status(context)
        val today = tvDay(LocalDateTime.now(), state.hours.wake)
        val week = (0L..6L).map { back -> daySummary(today.minusDays(back), labels) }
        val json = JSONObject()
            .put("on", state.on)
            .put("paused", state.paused)
            .put("lock", (status as? TeenStatus.Locked)?.reason?.name ?: "")
            .put("until", (status as? TeenStatus.Locked)?.until?.toString() ?: "")
            .put("extraLeft", ((state.extraUntil - now + 59_999) / 60_000).coerceAtLeast(0))
            .put("openLeft", ((state.parentUntil - now + 59_999) / 60_000).coerceAtLeast(0))
            .put("schoolNight", eveningTime(state.hours.schoolNight).toString())
            .put("weekendNight", eveningTime(state.hours.weekendNight).toString())
            .put("wake", state.hours.wake.toString())
            .put("limit", state.dailyLimit)
            .put("apps", JSONArray(labels.filterKeys { it !in NoTile }.entries.sortedBy { it.value.lowercase() }.map {
                JSONObject().put("package", it.key).put("label", it.value).put("allowed", it.key !in state.blocked)
            }))
            .put("week", JSONArray(week))
            .put("earlier", TeenWatch.days(context).any { it < today.minusDays(6) })
        writeHttpResponse(out, 200, "application/json", json.toString().toByteArray())
    }
}

private val ParentPage = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="apple-mobile-web-app-capable" content="yes">
<title>Teenager Mode</title>
<style>
  :root { --ground:#F4ECE1; --card:#FBF6EF; --edge:#E2D2BE; --ink:#2A211B; --soft:#6B5D52; --rust:#A84B3A; }
  * { box-sizing:border-box; }
  body { margin:0; background:var(--ground); color:var(--ink); font:16px/1.45 -apple-system, system-ui, sans-serif; padding:20px 16px 48px; }
  main { max-width:560px; margin:0 auto; opacity:0; transition:opacity .3s; }
  main.show { opacity:1; }
  h1 { font-size:26px; margin:4px 0; }
  h2 { font-size:19px; margin:28px 0 4px; }
  p { color:var(--soft); margin:0 0 12px; }
  section { background:var(--card); border:1px solid var(--edge); border-radius:14px; padding:6px 14px; }
  .row, label.toggle { display:flex; align-items:center; gap:12px; padding:12px 0; border-bottom:1px solid var(--edge); }
  .row:last-child, label.toggle:last-child { border-bottom:none; }
  .row > :first-child, label.toggle span { flex:1; }
  input[type=checkbox] { width:24px; height:24px; accent-color:var(--ink); }
  input[type=time], select { font-size:17px; padding:9px; border:1px solid var(--edge); border-radius:10px; background:#fff; color:var(--ink); }
  .pin { width:100%; font-size:28px; letter-spacing:8px; text-align:center; padding:12px; border:2px solid var(--ink); border-radius:12px; background:var(--card); }
  .pin.small { font-size:20px; letter-spacing:4px; border-width:1.5px; }
  .pin.small::placeholder { font-size:16px; letter-spacing:0; }
  button { padding:14px; border:1.5px solid var(--ink); border-radius:12px; background:none; color:var(--ink); font-size:17px; font-weight:700; width:100%; transition:background .2s, color .2s; }
  button.main { background:var(--ink); color:#FBF4EA; }
  .two { display:grid; grid-template-columns:1fr 1fr; gap:10px; margin-top:10px; }
  .bar { height:8px; border-radius:4px; background:var(--rust); margin-top:6px; transition:width .4s; }
  .day { width:100%; padding:0; border:none; border-radius:0; text-align:left; font-weight:400; font-size:16px; }
  .shows { display:grid; grid-template-rows:0fr; transition:grid-template-rows .3s; }
  .shows.open { grid-template-rows:1fr; }
  .shows > div { overflow:hidden; }
  .item { display:flex; gap:12px; padding:9px 0 0; }
  .item time { width:70px; flex:none; color:var(--soft); font-size:14px; padding-top:1px; }
  .item div { flex:1; min-width:0; overflow-wrap:anywhere; }
  .detail { color:var(--soft); font-size:14px; }
  #toast { position:fixed; left:50%; bottom:24px; transform:translateX(-50%); background:var(--ink); color:#FBF4EA; padding:10px 18px; border-radius:20px; font-weight:600; opacity:0; transition:opacity .25s; pointer-events:none; }
  #toast.show { opacity:1; }
</style>
</head>
<body>
<main id="login">
  <h1>Teenager Mode</h1>
  <p>Type the parent PIN. This phone stays signed in.</p>
  <form id="pinForm"><input id="pin" class="pin" type="password" inputmode="numeric" pattern="[0-9]*" maxlength="$PinDigits" autocomplete="off"><button class="main" style="margin-top:14px">Continue</button></form>
</main>
<main id="page" hidden>
  <section id="ask" hidden style="padding:14px; margin-bottom:20px">
    <p style="color:var(--ink)">The TV is waiting for you.</p>
    <button class="main" id="answer"></button>
  </section>
  <h1 id="title"></h1>
  <p id="about"></p>
  <button class="main" id="pause"></button>
  <div class="two"><button data-extra="30">30 more minutes</button><button data-extra="60">1 more hour</button></div>
  <div class="two" style="grid-template-columns:1fr"><button id="open"></button></div>

  <h2>Bedtime</h2>
  <p>The TV turns off by itself, with a ten-minute warning.</p>
  <section>
    <div class="row"><span>Sunday to Thursday nights</span><input type="time" id="schoolNight"></div>
    <div class="row"><span>Friday and Saturday nights</span><input type="time" id="weekendNight"></div>
    <div class="row"><span>Back on in the morning</span><input type="time" id="wake"></div>
  </section>

  <h2>Daily limit</h2>
  <section><div class="row"><span>TV time a day</span><select id="limit"></select></div></section>

  <h2>Apps</h2>
  <p>Turn off an app to lock it. New apps need your PIN.</p>
  <section id="apps"></section>

  <h2>What was watched</h2>
  <p>Tap a day to see what was on. Some apps don't say what's playing. Days run from one morning to the next.</p>
  <section id="week"></section>
  <div class="two"><button id="earlier">Earlier days</button><button id="clear">Clear past days</button></div>

  <h2>Parent PIN</h2>
  <p>Changing it signs out every other phone.</p>
  <form id="newPin">
    <input id="oldPin" class="pin small" type="password" inputmode="numeric" pattern="[0-9]*" maxlength="$PinDigits" autocomplete="off" placeholder="PIN now">
    <div class="two"><input id="pin1" class="pin small" type="password" inputmode="numeric" pattern="[0-9]*" maxlength="$PinDigits" autocomplete="off" placeholder="New PIN"><input id="pin2" class="pin small" type="password" inputmode="numeric" pattern="[0-9]*" maxlength="$PinDigits" autocomplete="off" placeholder="Once more"></div>
    <button style="margin-top:10px">Change the PIN</button>
  </form>
  <button id="power" style="margin-top:28px"></button>
</main>
<div id="toast"></div>
<script>
  var el = function (id) { return document.getElementById(id); };
  var phone = localStorage.getItem('phone') || '';
  // What the TV is waiting for, from the code on its screen.
  var ask = new URLSearchParams(location.search).get('ask');
  var asks = { AppStore: 'Open the app store', TvSettings: 'Open the TV\'s settings', Changes: 'Let apps be removed for 15 minutes', Menu: 'Show Get Apps and Settings for 15 minutes' };
  var last = null, toastTimer;
  function toast(text) { el('toast').textContent = text; el('toast').className = 'show'; clearTimeout(toastTimer); toastTimer = setTimeout(function () { el('toast').className = ''; }, 1800); }
  function show(id) {
    ['login', 'page'].forEach(function (m) { el(m).hidden = m !== id; });
    requestAnimationFrame(function () { el(id).classList.add('show'); });
  }
  function call(path, body, method) {
    return fetch(path, { method: method || (body ? 'POST' : 'GET'), headers: { 'X-Phone': phone }, body: body ? JSON.stringify(body) : undefined }).then(function (r) {
      if (r.ok) return r.json();
      return r.text().then(function (t) { var e = new Error(t); e.status = r.status; throw e; });
    });
  }
  function fail(e) { if (e.status === 403) show('login'); else { toast(e.status ? e.message : 'Can\'t reach the TV.'); if (last) render(last); } }
  function send(body, said) { return call('/api/teen', body).then(function (s) { render(s); toast(said || 'Saved'); }).catch(fail); }
  function span(m) { var h = Math.floor(m / 60), r = m % 60; return h ? h + ' hr' + (r ? ' ' + r + ' min' : '') : r + ' min'; }
  function clock(t) { var p = t.split(':'), h = +p[0]; return (h % 12 || 12) + ':' + p[1] + (h < 12 ? ' AM' : ' PM'); }
  function make(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }

  function render(s) {
    last = s;
    var back = s.until ? ' until ' + clock(s.until.split('T')[1]) : '';
    el('title').textContent = !s.on ? 'Teenager Mode is off' : s.lock === 'Paused' ? 'The TV is paused' : s.lock === 'Bedtime' ? 'The TV is off for the night' : s.lock ? 'Today\'s TV time is used up' : 'The TV is on';
    el('about').textContent = !s.on ? 'Bedtime, limits and locked apps are all off.' : s.lock ? (s.lock === 'Paused' ? 'It stays off until you turn it back on.' : 'Off' + back + '.') : (s.extraLeft ? 'Extra time: ' + span(s.extraLeft) + ' left.' : span(s.week[0].minutes) + ' watched today.');
    el('pause').textContent = s.paused ? 'Turn the TV back on' : 'Pause the TV now';
    el('open').textContent = s.openLeft ? 'Hide Get Apps and Settings (' + s.openLeft + ' min left)' : asks.Menu;
    el('ask').hidden = !(s.on && asks[ask]);
    el('answer').textContent = asks[ask] || '';
    el('open').hidden = !el('ask').hidden || !s.on;
    el('pause').hidden = !s.on;
    document.querySelectorAll('[data-extra]').forEach(function (b) { b.hidden = !s.on; });
    el('power').textContent = s.on ? 'Turn off Teenager Mode' : 'Turn on Teenager Mode';
    ['schoolNight', 'weekendNight', 'wake'].forEach(function (k) { if (document.activeElement !== el(k)) el(k).value = s[k]; });
    el('limit').value = s.limit;
    el('apps').innerHTML = '';
    s.apps.forEach(function (a) {
      var row = make('label', 'toggle'), box = make('input'); box.type = 'checkbox'; box.checked = a.allowed;
      box.onchange = function () { send({ do: 'app', package: a.package, allowed: box.checked }, a.label + (box.checked ? ' is allowed' : ' is locked')); };
      row.appendChild(make('span', '', a.label)); row.appendChild(box); el('apps').appendChild(row);
    });
    drawDays();
    el('clear').hidden = !(s.earlier || s.week.slice(1).some(function (d) { return d.minutes; }));
    el('earlier').hidden = !(older.length ? olderMore : s.earlier);
  }

  // The days, and what was on in the ones tapped open.
  var older = [], olderMore = false, opened = {};
  function fillShows(box, shows) {
    box.innerHTML = '';
    if (!shows.length) box.appendChild(make('div', 'detail', 'Nothing yet.'));
    shows.forEach(function (w) {
      var line = make('div', 'item'), what = make('div');
      line.appendChild(make('time', '', clock(w.at)));
      what.appendChild(make('div', '', w.title || w.app));
      what.appendChild(make('div', 'detail', (w.title ? w.app + (w.by ? ' · ' + w.by : '') + ' · ' : '') + (w.minutes ? span(w.minutes) : 'under a minute')));
      line.appendChild(what); box.appendChild(line);
    });
  }
  function loadShows(day) { return call('/api/watched?day=' + day).then(function (r) { opened[day] = r.shows; }); }
  function drawDays() {
    var days = last.week.concat(older);
    var most = Math.max.apply(null, days.map(function (d) { return d.minutes; }).concat(60));
    el('week').innerHTML = '';
    days.forEach(function (d, i) {
      var row = make('div', 'row'), whole = make('div'), main = make('button', 'day'), shows = make('div', 'shows'), inner = make('div');
      var name = i === 0 ? 'Today' : i === 1 ? 'Yesterday' : new Date(d.day + 'T12:00').toLocaleDateString('en-US', i < 7 ? { weekday: 'long' } : { weekday: 'long', month: 'long', day: 'numeric' });
      main.appendChild(make('div', '', name + ' · ' + span(d.minutes)));
      var bar = make('div', 'bar'); bar.style.width = (100 * d.minutes / most) + '%'; main.appendChild(bar);
      if (d.apps.length) main.appendChild(make('div', 'detail', d.apps.map(function (a) { return a.label + ' ' + span(a.minutes); }).join(', ')));
      shows.appendChild(inner);
      if (opened[d.day]) { shows.classList.add('open'); fillShows(inner, opened[d.day]); }
      main.onclick = function () {
        if (opened[d.day]) { delete opened[d.day]; shows.classList.remove('open'); return; }
        loadShows(d.day).then(function () {
          // The page refreshed meanwhile, so this row is gone.
          if (!shows.isConnected) return drawDays();
          fillShows(inner, opened[d.day]); void shows.offsetHeight; shows.classList.add('open');
        }).catch(fail);
      };
      whole.appendChild(main); whole.appendChild(shows); row.appendChild(whole); el('week').appendChild(row);
    });
  }
  el('earlier').onclick = function () {
    var shown = last.week.concat(older);
    call('/api/days?before=' + shown[shown.length - 1].day).then(function (r) { older = older.concat(r.days); olderMore = r.more; render(last); }).catch(fail);
  };
  el('clear').onclick = function () {
    if (!confirm('Clear everything watched before today? This can\'t be undone.')) return;
    call('/api/days', null, 'DELETE').then(function (s) { older = []; opened = {}; render(s); toast('Cleared'); }).catch(fail);
  };
  function load() { return call('/api/teen').then(function (s) { render(s); show('page'); }).catch(fail); }

  for (var m = 0; m <= 480; m += 30) el('limit').add(new Option(m ? span(m) : 'No limit', m));
  el('pinForm').onsubmit = function (e) {
    e.preventDefault();
    call('/api/login', { pin: el('pin').value }).then(function (r) { phone = r.phone; localStorage.setItem('phone', phone); el('pin').blur(); return load(); })
      .catch(function (e) { toast(e.message); }).then(function () { el('pin').value = ''; });
  };
  el('pause').onclick = function () { send({ do: last.paused ? 'resume' : 'pause' }, last.paused ? 'The TV is back on' : 'Paused'); };
  el('open').onclick = function () { send({ do: last.openLeft ? 'close' : 'open' }, last.openLeft ? 'Hidden' : 'Showing for 15 minutes'); };
  el('answer').onclick = function () {
    call('/api/teen', { do: 'open' }).then(function (s) { ask = null; history.replaceState(null, '', '/'); render(s); toast('Done. Look at the TV.'); }).catch(fail);
  };
  el('power').onclick = function () {
    if (last.on && !confirm('Turn off Teenager Mode? Bedtime and locked apps stop until you turn it on again.')) return;
    send({ do: last.on ? 'off' : 'on' }, last.on ? 'Teenager Mode is off' : 'Teenager Mode is on');
  };
  el('newPin').onsubmit = function (e) {
    e.preventDefault();
    if (!/^[0-9]{$PinDigits}$/.test(el('pin1').value)) return toast('The new PIN needs $PinDigits digits.');
    if (el('pin1').value !== el('pin2').value) return toast('The new PINs don\'t match.');
    call('/api/pin', { old: el('oldPin').value, new: el('pin1').value }).then(function (s) { render(s); el('newPin').reset(); document.activeElement.blur(); toast('PIN changed'); }).catch(fail);
  };
  document.querySelectorAll('[data-extra]').forEach(function (b) { b.onclick = function () { send({ do: 'extra', minutes: +b.dataset.extra }, 'Extra time added'); }; });
  ['schoolNight', 'weekendNight', 'wake'].forEach(function (k) { el(k).onblur = function () {
    if (last && el(k).value && el(k).value !== last[k]) send({ do: 'hours', schoolNight: el('schoolNight').value, weekendNight: el('weekendNight').value, wake: el('wake').value });
  }; });
  el('limit').onchange = function () { send({ do: 'limit', minutes: +el('limit').value }); };
  document.addEventListener('visibilitychange', function () { if (!document.hidden && phone) load(); });
  setInterval(function () { if (!document.hidden && !el('page').hidden) call('/api/teen').then(function (s) {
    var today = s.week[0].day;
    return (opened[today] ? loadShows(today) : Promise.resolve()).then(function () { render(s); });
  }).catch(function () {}); }, 30000);
  if (phone) load(); else show('login');
</script>
</body>
</html>
""".trimIndent()
