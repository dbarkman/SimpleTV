package com.redmesastudios.simpletv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

// tmdbProviders and watchmodeSources name the service in each show guide (US region).
// A service can appear under several IDs (with-ads tiers, free tiers), so both are sets.
// Apps with both get a folder of shows from the guides; YouTube's folder comes from
// YouTube itself; the rest open straight away. tmdbProviders alone lets search say a
// title is on that app.
data class StreamingApp(
    val label: String,
    val packageName: String,
    val tmdbProviders: Set<Int> = emptySet(),
    val watchmodeSources: Set<Int> = emptySet(),
) {
    val hasGuide: Boolean get() = tmdbProviders.isNotEmpty() && watchmodeSources.isNotEmpty()
    val hasFolder: Boolean get() = hasGuide || packageName == YouTubePackage
}

// The services SimpleTV knows, in home-screen order before there's any watch time. Every
// other installed TV app gets a tile too, after these (see homeApps).
const val YouTubePackage = "com.google.android.youtube.tv"
const val FandangoPackage = "air.com.vudu.air.DownloaderTablet"

val StreamingApps = listOf(
    StreamingApp("YouTube", YouTubePackage, tmdbProviders = setOf(192, 188)),
    StreamingApp("Netflix", "com.netflix.ninja", tmdbProviders = setOf(8, 1796), watchmodeSources = setOf(203)),
    StreamingApp("Disney+", "com.disney.disneyplus", tmdbProviders = setOf(337), watchmodeSources = setOf(372)),
    StreamingApp("Paramount+", "com.cbs.ott", tmdbProviders = setOf(2303, 2616), watchmodeSources = setOf(444)),
    StreamingApp("HBO Max", "com.wbd.stream", tmdbProviders = setOf(1899), watchmodeSources = setOf(387)),
    StreamingApp("Prime Video", "com.amazon.amazonvideo.livingroom", tmdbProviders = setOf(9, 2100), watchmodeSources = setOf(26)),
    StreamingApp("Fandango at Home", FandangoPackage, tmdbProviders = setOf(7, 332)),
    StreamingApp("Apple TV", "com.apple.atve.androidtv.appletv", tmdbProviders = setOf(350), watchmodeSources = setOf(371)),
    StreamingApp("Peacock", "com.peacocktv.peacockandroid", tmdbProviders = setOf(386, 387), watchmodeSources = setOf(388, 389)),
    StreamingApp("PBS", "com.pbs.video", tmdbProviders = setOf(209)),
    StreamingApp("Hulu", "com.hulu.livingroomplus", tmdbProviders = setOf(15), watchmodeSources = setOf(157)),
    StreamingApp("Pandora", "com.pandora.android.atv"),
    StreamingApp("Instagram", "com.instagram.airwave"),
)

fun installedApps(apps: List<StreamingApp>, isInstalled: (String) -> Boolean): List<StreamingApp> =
    apps.filter { isInstalled(it.packageName) }

// Apps with a place of their own on the home screen (Get Apps, Settings), SimpleTV itself, and
// Tailscale, our remote way in, kept out of sight so nobody removes it by mistake.
val NoTile = setOf(BuildConfig.APPLICATION_ID, PlayStorePackage, "com.android.tv.settings", TailscalePackage)

// Every installed TV app (package to label): the known services first in their curated
// order, then the rest by name.
fun homeApps(installed: Map<String, String>, known: List<StreamingApp> = StreamingApps): List<StreamingApp> {
    val shown = installed.filterKeys { it !in NoTile }
    val knownPackages = known.map { it.packageName }.toSet()
    val others = shown.filterKeys { it !in knownPackages }
        .map { (pkg, label) -> StreamingApp(label, pkg) }
        .sortedBy { it.label.lowercase() }
    return installedApps(known) { it in shown } + others
}

// Package to label for every app with a TV launcher entry.
fun Context.installedTvApps(): Map<String, String> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
    return packageManager.queryIntentActivities(intent, 0).associate {
        it.activityInfo.packageName to it.activityInfo.applicationInfo.loadLabel(packageManager).toString()
    }
}

// Most-watched first. The sort is stable, so ties (including apps never opened)
// keep the curated order.
fun rankByWatchTime(apps: List<StreamingApp>, watchTime: Map<String, Long>): List<StreamingApp> =
    apps.sortedByDescending { watchTime[it.packageName] ?: 0L }

// Lays apps out in a saved order. Apps the saved order doesn't know (newly installed)
// follow in their curated order, and saved apps that are gone drop out.
fun inSavedOrder(apps: List<StreamingApp>, savedOrder: List<String>): List<StreamingApp> {
    val position = savedOrder.withIndex().associate { (index, pkg) -> pkg to index }
    return apps.sortedBy { position[it.packageName] ?: Int.MAX_VALUE }
}

fun PackageManager.tvLaunchIntent(packageName: String): Intent? =
    getLeanbackLaunchIntentForPackage(packageName) ?: getLaunchIntentForPackage(packageName)

fun Context.openSystemSettings() {
    if (TeenMode.needsParent(this)) return askParent(ParentAsk.TvSettings)
    startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

const val TailscalePackage = "com.tailscale.ipn"

// Holding OK on Settings opens Tailscale, when it's installed.
fun Context.openTailscale() {
    if (TeenMode.needsParent(this)) return askParent(ParentAsk.TvSettings)
    val intent = packageManager.tvLaunchIntent(TailscalePackage) ?: return
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

const val PlayStorePackage = "com.android.vending"

// The Play Store, for installing apps; SimpleTV's tiles only cover the curated apps.
fun Context.openAppStore() {
    if (TeenMode.needsParent(this)) return askParent(ParentAsk.AppStore)
    val intent = packageManager.tvLaunchIntent(PlayStorePackage) ?: return
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

fun Context.launchApp(app: StreamingApp) {
    val intent = packageManager.tvLaunchIntent(app.packageName) ?: return
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

// Home-screen pages of ten tiles. A page with apps after it shows nine and gives its
// tenth tile to "More"; the last page shows up to ten. Always at least one page.
private const val PageTiles = 10

fun <T> homePages(apps: List<T>): List<List<T>> {
    val pages = mutableListOf<List<T>>()
    var rest = apps
    while (rest.size > PageTiles) {
        pages += rest.take(PageTiles - 1)
        rest = rest.drop(PageTiles - 1)
    }
    pages += rest
    return pages
}
