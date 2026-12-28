package com.redmesastudios.simpletv

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

// Ask SimpleTV to open a screen, from inside or outside the app (the remote's Star, Person and Free TV buttons).
const val OpenSearch = "com.redmesastudios.simpletv.OPEN_SEARCH"
const val OpenContinueWatching = "com.redmesastudios.simpletv.OPEN_CONTINUE_WATCHING"
const val OpenScreensaver = "com.redmesastudios.simpletv.OPEN_SCREENSAVER"
const val LockingExtra = "locking"

private sealed interface Screen {
    data object Home : Screen
    data object Search : Screen
    data object Movies : Screen
    data object ContinueWatching : Screen
    data object Screensaver : Screen
    data object Settings : Screen
    data class Parent(val ask: ParentAsk) : Screen
    data class Locked(val lock: TeenStatus.Locked) : Screen
    data class Info(val channel: Channel) : Screen
    data class Folder(val app: StreamingApp) : Screen
}

// A screen asked for from outside, numbered so asking for the same one twice still counts.
private data class ScreenRequest(val screen: Screen, val number: Int)

private fun requestedScreen(intent: Intent?): Screen? = when (intent?.action) {
    OpenSearch -> Screen.Search
    OpenContinueWatching -> Screen.ContinueWatching
    OpenScreensaver -> Screen.Screensaver
    OpenParent -> Screen.Parent(parentAskFrom(intent))
    else -> null
}

class MainActivity : ComponentActivity() {
    // Bumped by Home presses that arrive while SimpleTV is running.
    private val homePresses = mutableIntStateOf(0)
    private var screenRequest by mutableStateOf<ScreenRequest?>(null)

    private fun request(screen: Screen) {
        screenRequest = ScreenRequest(screen, (screenRequest?.number ?: 0) + 1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Birthdays, cards and holiday packs, as the household last set them.
        HouseSettings.load(applicationContext)
        // Continue Watching and the family photos, shared with the household's other sticks.
        Sync.start(applicationContext)
        // A newer SimpleTV installs itself while the home screen is up (Updater.kt).
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { Updater.run(applicationContext) } }
        requestedScreen(intent)?.let(::request)
        previewScene(intent)
        setContent {
            var screen by remember { mutableStateOf<Screen>(Screen.Home) }
            // Which tile or button to land on when coming back home.
            var returnFocusTo by remember { mutableStateOf<String?>(null) }

            // Home always means the home screen, on its top-left app, even from inside a
            // folder or search.
            val presses = homePresses.intValue
            LaunchedEffect(presses) {
                screen = Screen.Home
                returnFocusTo = null
            }
            val requested = screenRequest
            LaunchedEffect(requested) { requested?.let { screen = it.screen } }
            LaunchedEffect(screen) { Updater.homeShowing.value = screen == Screen.Home }

            // While Teenager Mode has the TV locked, only a parent's PIN gets past its screen.
            val teen by rememberTeenStatus()
            val lock = teen as? TeenStatus.Locked
            // The TV's Settings screen closes when the PIN's time runs out.
            val parentLocked by rememberParentLocked()
            LaunchedEffect(parentLocked) { if (parentLocked && screen == Screen.Settings) screen = Screen.Home }
            LaunchedEffect(lock != null) { if (lock != null && screen !is Screen.Parent) screen = Screen.Home }

            AnimatedContent(
                targetState = if (lock != null && screen !is Screen.Parent) Screen.Locked(lock) else screen,
                transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(250)) },
                label = "screen",
            ) { shown ->
                when (shown) {
                    Screen.Home -> HomeScreen(
                        returnFocusTo = returnFocusTo,
                        arrival = presses,
                        parentLocked = parentLocked,
                        onOpenFolder = {
                            returnFocusTo = it.packageName
                            screen = Screen.Folder(it)
                        },
                        onOpenSearch = {
                            returnFocusTo = SearchButtonFocus
                            screen = Screen.Search
                        },
                        onOpenMovies = {
                            returnFocusTo = MoviesButtonFocus
                            screen = Screen.Movies
                        },
                        onOpenChannel = {
                            returnFocusTo = glanceFocus(it)
                            screen = Screen.Info(it)
                        },
                        onOpenSettings = { screen = Screen.Settings },
                    )
                    Screen.Search -> SearchScreen(onClose = { screen = Screen.Home })
                    Screen.Movies -> MoviesScreen(onClose = { screen = Screen.Home })
                    Screen.ContinueWatching -> ContinueWatchingScreen(onClose = { screen = Screen.Home })
                    Screen.Screensaver -> ScreensaverScreen(onClose = { screen = Screen.Home })
                    Screen.Settings -> SettingsScreen(onClose = { screen = Screen.Home }, onPreview = { screen = Screen.Home }, onTeen = { screen = Screen.Parent(ParentAsk.Menu) })
                    is Screen.Parent -> ParentScreen(shown.ask, onClose = { screen = Screen.Home })
                    is Screen.Locked -> LockScreen(shown.lock, onAsk = { screen = Screen.Parent(ParentAsk.MoreTime) })
                    is Screen.Info -> ChannelScreen(shown.channel, onClose = { screen = Screen.Home })
                    is Screen.Folder -> FolderScreen(shown.app, onClose = { screen = Screen.Home })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Sync.pullSoon()
        // The show guide refreshes at most once a day, in the background, for the known
        // services and any installed app matched to a service by name.
        lifecycleScope.launch {
            ServiceDirectory.refreshIfStale(applicationContext)
            val matched = homeApps(installedTvApps()).map(ServiceDirectory.services.value::resolve)
            CatalogStore.refreshIfStale(applicationContext, (StreamingApps + matched).distinctBy { it.packageName })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val requested = requestedScreen(intent)
        previewScene(intent)
        when {
            requested != null -> request(requested)
            // The lock brings SimpleTV forward itself, which isn't a press of Home: a parent may
            // be partway through the PIN.
            intent.getBooleanExtra(LockingExtra, false) -> Unit
            intent.hasCategory(Intent.CATEGORY_HOME) -> homePresses.intValue++
        }
    }

    // A scene_date extra shows the scene for that date (HomeScene.kt); Home goes back to today,
    // and ends a holiday preview too.
    private fun previewScene(intent: Intent?) {
        val date = intent?.getStringExtra("scene_date")?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
        when {
            date != null -> ScenePreview.date.value = date
            intent?.hasCategory(Intent.CATEGORY_HOME) == true -> ScenePreview.stop()
        }
    }
}
