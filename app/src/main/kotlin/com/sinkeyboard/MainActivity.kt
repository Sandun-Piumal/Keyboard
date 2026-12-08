package com.sinkeyboard

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import android.os.Build
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.sinkeyboard.ui.screens.DrawerDestination
import com.sinkeyboard.ui.screens.SinKeyDrawer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import com.sinkeyboard.data.KeyColorPalette
import com.sinkeyboard.data.KeyEffect
import com.sinkeyboard.data.PreferencesManager
import com.sinkeyboard.data.ThemeMode
import com.sinkeyboard.data.TypingStatsRepository
import com.sinkeyboard.keyboard.KeyboardView
import com.sinkeyboard.ui.screens.AppHeader
import com.sinkeyboard.ui.screens.HeaderMenuMode
import com.sinkeyboard.ui.screens.HomeScreen
import com.sinkeyboard.ui.screens.SinKeyBottomBar
import com.sinkeyboard.ui.screens.DeveloperBackground
import com.sinkeyboard.ui.screens.KeyboardHeightScreen
import com.sinkeyboard.ui.screens.StatusSaverScreen
import com.sinkeyboard.data.status.StatusSaver
import com.sinkeyboard.ui.screens.SoundVibrationScreen
import com.sinkeyboard.ui.screens.QuickTextScreen
import com.sinkeyboard.ui.screens.PersonalDictionaryScreen
import com.sinkeyboard.ui.screens.OnboardingScreen
import com.sinkeyboard.ui.screens.rememberImeStatus
import com.sinkeyboard.ui.screens.UserGuideScreen
import com.sinkeyboard.ui.screens.LegalTextScreen
import com.sinkeyboard.ui.screens.AboutDeveloperScreen
import com.sinkeyboard.ui.screens.PhotoCropScreen
import com.sinkeyboard.ui.screens.PhotoEditThemeScreen
import com.sinkeyboard.ui.screens.ProfileScreen
import com.sinkeyboard.ui.screens.ProfileSetupScreen
import com.sinkeyboard.ui.screens.SettingsScreen
import com.sinkeyboard.ui.screens.ThemesScreen
import com.sinkeyboard.ui.screens.TypingTestScreen
import com.sinkeyboard.ui.screens.medalTierForPoints
import com.sinkeyboard.ui.theme.SinKeyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val DeshGreen = Color(0xFF1B5E37)

private enum class Tab { HOME, THEMES, SETTINGS }

private enum class SettingsSubScreen {
    MAIN, KEYBOARD_HEIGHT, SOUND_VIBRATION, QUICK_TEXT, PERSONAL_DICTIONARY, STATUS_SAVER,
    USER_GUIDE, PRIVACY_POLICY, TERMS, ABOUT_DEVELOPER
}

/**
 * "My themes" custom-photo flow steps, layered the same way as
 * SettingsSubScreen above: NONE = normal Themes tab; CROP = the "Adjust the
 * frame" screen right after the system photo picker returns a raw Uri;
 * EDIT = the "Edit theme" (blur/brightness) screen after Next is tapped on
 * the crop screen. Held as a separate enum from SettingsSubScreen since
 * this flow can only ever be entered from the Themes tab, and keeping it
 * separate avoids a combinatorial MAIN/KEYBOARD_HEIGHT × NONE/CROP/EDIT
 * cross-product to reason about.
 */
private enum class PhotoEditStep { NONE, CROP, EDIT }

class MainActivity : ComponentActivity() {
    companion object {
        /** Intent extra: which tab to open on launch — see TAB_SETTINGS etc. below. */
        const val EXTRA_OPEN_TAB = "open_tab"
        const val TAB_HOME = "home"
        const val TAB_THEMES = "themes"
        const val TAB_SETTINGS = "settings"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        val prefs = PreferencesManager(applicationContext)
        // BUG FIX (something flashed open briefly on every cold/warm
        // launch, never on hot-start/recent-apps resume — matching
        // exactly when the system SplashScreen is shown vs. skipped):
        // installSplashScreen()'s default behavior dismisses the splash
        // the moment the very first Compose frame is drawn, regardless of
        // what that frame actually contains. SinKeyApp's own state
        // (hasSeenOnboardingState) starts at null for one frame while its
        // DataStore-backed Flow is still loading, so that literal first
        // frame drawn — the one the splash screen hands off to — could be
        // an intermediate/incomplete state of the tree rather than the
        // final settled UI. Keeping the splash on-screen until that Flow
        // has actually emitted at least once (isAppReady) means the
        // splash only ever hands off directly to the real, fully-resolved
        // first frame, with nothing transitional in between for a flash
        // to come from.
        var isAppReady = false
        splashScreen.setKeepOnScreenCondition { !isAppReady }
        // Lets external callers (currently: the "Settings" pill button on
        // the keyboard's tools row — see SinKeyInputMethodService's
        // onOpenAppSettings) launch straight into a specific tab instead of
        // always landing on Home. Absent/unrecognized extra falls through
        // to SinKeyApp's own Tab.HOME default.
        val initialTab = when (intent?.getStringExtra(EXTRA_OPEN_TAB)) {
            TAB_SETTINGS -> Tab.SETTINGS
            TAB_THEMES -> Tab.THEMES
            else -> Tab.HOME
        }

        setContent {
            LaunchedEffect(Unit) {
                prefs.hasSeenOnboarding.first()
                isAppReady = true
            }
            val themeMode by prefs.themeMode.collectAsState(initial = ThemeMode.SYSTEM)
            val isDark = when (themeMode) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }

            SinKeyTheme(themeMode = themeMode) {
                val statusBarColor = MaterialTheme.colorScheme.background.toArgb()
                val view = LocalView.current
                SideEffect {
                    val window = (view.context as Activity).window
                    window.statusBarColor = statusBarColor
                    WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !isDark
                }

                Surface(color = MaterialTheme.colorScheme.background) {
                    SinKeyApp(prefs, initialTab = initialTab)
                }
            }
        }
    }
}

/**
 * Opens the Play Store listing for this app, for About → Rate us. Tries
 * the market:// scheme first (opens directly in the Play Store app, which
 * is the better experience when it's installed); if no app can handle
 * that (Play Store not installed/available — e.g. some emulators, some
 * regions), falls back to the https:// Play Store web URL instead of
 * silently doing nothing.
 */
private fun openRateUs(context: android.content.Context) {
    val marketIntent = android.content.Intent(
        android.content.Intent.ACTION_VIEW,
        android.net.Uri.parse("market://details?id=${context.packageName}")
    )
    val opened = runCatching { context.startActivity(marketIntent) }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(
                android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://play.google.com/store/apps/details?id=${context.packageName}")
                )
            )
        }
    }
}

@Composable
private fun SinKeyApp(prefs: PreferencesManager, initialTab: Tab = Tab.HOME) {
    var tab by remember { mutableStateOf(initialTab) }
    var settingsSubScreen by remember { mutableStateOf(SettingsSubScreen.MAIN) }
    var photoEditStep by remember { mutableStateOf(PhotoEditStep.NONE) }
    // Raw picker Uri decoded to a Bitmap (CROP step's source), then the
    // user-cropped result (EDIT step's source) — both held only for the
    // duration of this in-progress flow, never persisted directly; only
    // Done's final blur/brightness + cropped-and-saved photo get written
    // to PreferencesManager.
    var rawPickedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var croppedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var showKeyboardPreview by remember { mutableStateOf(false) }
    var showTypingTest by remember { mutableStateOf(false) }
    var showProfile by remember { mutableStateOf(false) }
    var showEditProfile by remember { mutableStateOf(false) }
    // True only while Help & Support (AboutDeveloperScreen) was opened from
    // the Profile screen's menu, rather than from Settings — controls
    // whether its back button returns to Profile or to Settings' main list.
    var helpSupportFromProfile by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    // Hoisted here (not inside the showProfile branch below) so its
    // collectAsState doesn't restart from `initial` every time showProfile
    // is toggled — that restart was causing ProfileSetupScreen to flash
    // briefly even for users who'd already completed setup, before the
    // real DataStore value arrived.
    val profileSetupComplete: Boolean? by prefs.profileSetupComplete.collectAsState(initial = null)
    // Pre-fill values for the Edit Profile flow — same hoisting reasoning
    // as profileSetupComplete above.
    val profileFirstName by prefs.profileFirstName.collectAsState(initial = "")
    val profileLastName by prefs.profileLastName.collectAsState(initial = "")
    val profileGender by prefs.profileGender.collectAsState(initial = "")
    val profileBirthday by prefs.profileBirthday.collectAsState(initial = "")

    val themeMode by prefs.themeMode.collectAsState(initial = ThemeMode.SYSTEM)
    val isDark = when (themeMode) {
        ThemeMode.LIGHT  -> false
        ThemeMode.DARK   -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val defaultLanguage by prefs.defaultLanguage.collectAsState(initial = "si")
    val keySoundEnabled by prefs.keySoundEnabled.collectAsState(initial = false)
    val keyVibrateEnabled by prefs.keyVibrateEnabled.collectAsState(initial = false)
    val keyVibrationMs by prefs.keyVibrationMs.collectAsState(initial = 14f)
    val keyboardHeight by prefs.keyboardHeight.collectAsState(initial = 0f)
    val bottomSpaceEnabled by prefs.bottomSpaceEnabled.collectAsState(initial = true)
    val bottomSpaceSize by prefs.bottomSpaceSize.collectAsState(initial = 0f)
    val showKeyBorders by prefs.showKeyBorders.collectAsState(initial = true)
    val sinhalaKeyHintsEnabled by prefs.sinhalaKeyHintsEnabled.collectAsState(initial = true)
    val keyOpacity by prefs.keyOpacity.collectAsState(initial = 1f)
    val keySpacing by prefs.keySpacing.collectAsState(initial = 2f)
    val keyFontScale by prefs.keyFontScale.collectAsState(initial = 2f)
    val statusSaverEnabled by prefs.statusSaverEnabled.collectAsState(initial = false)
    val statusTreeWa by prefs.statusTreeWa.collectAsState(initial = "")
    val statusTreeBiz by prefs.statusTreeBiz.collectAsState(initial = "")
    val mixAutoSinhala by prefs.mixAutoSinhala.collectAsState(initial = false)
    val swipeTypingEnabled by prefs.swipeTypingEnabled.collectAsState(initial = false)
    val smoothImeTransition by prefs.smoothImeTransition.collectAsState(initial = true)
    val keyColorPalette by prefs.keyColorPalette.collectAsState(initial = KeyColorPalette.DEFAULT)
    val keyEffect by prefs.keyEffect.collectAsState(initial = KeyEffect.NONE)
    val customBackgroundUri by prefs.customBackgroundUri.collectAsState(initial = null)
    val customBackgroundBlur by prefs.customBackgroundBlur.collectAsState(initial = 0f)
    val customBackgroundBrightness by prefs.customBackgroundBrightness.collectAsState(initial = 0.5f)
    val backgroundStyle by prefs.backgroundStyle.collectAsState(initial = com.sinkeyboard.data.BackgroundStyle.SINKEY_LAVENDER)
    val typingAnimation by prefs.typingAnimation.collectAsState(initial = com.sinkeyboard.data.TypingAnimation.NONE)

    // ── "My themes" custom background: photo picker + preview decode ──────
    val context = LocalContext.current

    // App version shown at the bottom of About — read from the installed
    // package's own versionName rather than hardcoding it a second time
    // here, so it can never drift out of sync with build.gradle.kts'
    // versionName. remember(context) since PackageManager lookups aren't
    // free and this never changes during the activity's lifetime.
    val appVersionName = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    // ── Home header badge medal tier ────────────────────────────────────────
    // Same points source/thresholds as ProfileScreen's Medals card (1 point
    // per 1000 characters typed; 500/1500/2500 points = Bronze/Silver/Gold)
    // so the header badge always matches whatever tier is shown there.
    val statsRepo = remember(context) { TypingStatsRepository(context) }
    val totalCharactersForMedal by statsRepo.totalCharacters.collectAsState(initial = 0L)
    val headerMedalTier = medalTierForPoints(totalCharactersForMedal / 1000L)

    // ── Quick text shortcuts (Settings > Quick text) ───────────────────────
    // ── First-launch onboarding tutorial (see OnboardingScreen.kt) ─────────
    // Read as nullable rather than collectAsState(initial = false): a
    // returning user's real DataStore value is "true" but hasn't loaded
    // yet on the very first composition, and defaulting to false there
    // would flash the tutorial for one frame before the true value
    // arrives. null means "not loaded yet" and renders nothing (just the
    // background), true/false render normally once known — see the gate
    // further down where this is consumed.
    val hasSeenOnboardingState: androidx.compose.runtime.State<Boolean?> =
        prefs.hasSeenOnboarding.collectAsState(initial = null)
    val hasSeenOnboarding = hasSeenOnboardingState.value

    val quickTextEnabled by prefs.quickTextEnabled.collectAsState(initial = false)
    val shortcutRepo = remember(context) { com.sinkeyboard.data.shortcut.ShortcutRepository(context) }
    val shortcuts by shortcutRepo.all.collectAsState(initial = emptyList())
    val wordRepo = remember(context) { com.sinkeyboard.data.dictionary.WordRepository(context) }
    val sinhalaWords by wordRepo.sinhalaWords.collectAsState(initial = emptyList())
    val englishWords by wordRepo.englishWords.collectAsState(initial = emptyList())

    // Small in-memory preview bitmap for the Themes screen's "My themes"
    // tile — decoded off the main thread whenever customBackgroundUri
    // changes (including on first load, so the previously-picked photo
    // still shows after reopening the app). Separate from the keyboard's
    // own KeyboardCustomBackground decode/cache (KeyboardView is a
    // different composable tree, often not even composed while the app UI
    // is showing this screen), so this doesn't share or depend on that
    // cache.
    var customBackgroundPreview by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(customBackgroundUri) {
        val uriString = customBackgroundUri
        customBackgroundPreview = if (uriString != null) {
            withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriString))?.use {
                        BitmapFactory.decodeStream(it)
                    }
                }.getOrNull()
            }
        } else {
            null
        }
    }

    // PickVisualMedia is the modern Android Photo Picker — needs no
    // READ_MEDIA_IMAGES/READ_EXTERNAL_STORAGE runtime permission on any API
    // level (it runs out-of-process and only hands back a scoped Uri for
    // whatever the user picks), which is why AndroidManifest.xml needed no
    // changes for this feature. ImageOnly's filter is image/*, which
    // already includes image/gif, so "Image / GIF Backgrounds" needs no
    // separate picker mode — KeyboardCustomBackground below sniffs the
    // picked file's bytes and animates it if it turns out to be a GIF.
    // ── Status download: one-time folder permission for WhatsApp / Business ──
    // The system folder picker returns a tree Uri for the .Statuses folder; we
    // verify it is the right folder, keep the read grant across restarts and
    // remember the Uri. The keyboard (same app, same grant) reads it later.
    fun handleStatusTreePicked(pkg: String, tree: Uri?, save: suspend (String) -> Unit) {
        if (tree == null) return
        if (!StatusSaver.isValidStatusTree(tree, pkg)) {
            Toast.makeText(context, "Please choose the .Statuses folder", Toast.LENGTH_LONG).show()
            return
        }
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Toast.makeText(context, "Couldn't keep access to that folder", Toast.LENGTH_LONG).show()
            return
        }
        scope.launch { save(tree.toString()) }
    }
    fun statusPickerIntent(pkg: String): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra("android.provider.extra.INITIAL_URI", StatusSaver.initialPickerUri(pkg))
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
    fun releaseStatusTree(uriString: String) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(uriString), Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }
    val pickWhatsAppStatusLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        handleStatusTreePicked(StatusSaver.PKG_WHATSAPP, result.data?.data) { prefs.setStatusTreeWa(it) }
    }
    val pickBusinessStatusLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        handleStatusTreePicked(StatusSaver.PKG_BUSINESS, result.data?.data) { prefs.setStatusTreeBiz(it) }
    }

    val pickPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        // No takePersistableUriPermission needed here anymore — the crop
        // flow below decodes this Uri once, crops it, and saves the result
        // as our own app-internal file (see saveCroppedBackground), so
        // customBackgroundUri ends up pointing at a file:// path we own
        // rather than this picker Uri, which only needs to survive long
        // enough for the CROP/EDIT steps in this same session.
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
            if (bitmap != null) {
                rawPickedBitmap = bitmap
                photoEditStep = PhotoEditStep.CROP
            }
        }
    }

    // ── Back press priority (highest → lowest) ───────────────────────────────
    // 1. Keyboard preview open  → close preview
    // 2. In a sub-screen        → go back to Settings main
    // 3. On Themes / Settings tab → go to Home tab
    // 4. On Home tab            → default (app minimize / close)

    if (showKeyboardPreview) {
        BackHandler { showKeyboardPreview = false }
    }

    if (photoEditStep == PhotoEditStep.EDIT) {
        BackHandler { photoEditStep = PhotoEditStep.CROP }
    }

    if (photoEditStep == PhotoEditStep.CROP) {
        BackHandler {
            photoEditStep = PhotoEditStep.NONE
            rawPickedBitmap = null
        }
    }

    if (settingsSubScreen == SettingsSubScreen.KEYBOARD_HEIGHT) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }

    if (settingsSubScreen == SettingsSubScreen.STATUS_SAVER) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }

    if (settingsSubScreen == SettingsSubScreen.SOUND_VIBRATION) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }

    if (settingsSubScreen == SettingsSubScreen.QUICK_TEXT) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }
    if (settingsSubScreen == SettingsSubScreen.PERSONAL_DICTIONARY) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }
    // These four rows live directly in the ABOUT section of the main
    // Settings list (not behind a separate "About" sub-page), so back
    // from any of them returns straight to MAIN.
    if (settingsSubScreen == SettingsSubScreen.USER_GUIDE) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }
    if (settingsSubScreen == SettingsSubScreen.PRIVACY_POLICY) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }
    if (settingsSubScreen == SettingsSubScreen.TERMS) {
        BackHandler { settingsSubScreen = SettingsSubScreen.MAIN }
    }
    if (settingsSubScreen == SettingsSubScreen.ABOUT_DEVELOPER) {
        BackHandler {
            if (helpSupportFromProfile) {
                helpSupportFromProfile = false
                settingsSubScreen = SettingsSubScreen.MAIN
                showProfile = true
            } else {
                settingsSubScreen = SettingsSubScreen.MAIN
            }
        }
    }

    if (tab != Tab.HOME && !showKeyboardPreview) {
        BackHandler { tab = Tab.HOME }
    }
    if (drawerState.isOpen) {
        BackHandler { scope.launch { drawerState.close() } }
    }
    if (showTypingTest) {
        BackHandler { showTypingTest = false }
    }

    if (showProfile) {
        BackHandler {
            showProfile = false
            showEditProfile = false
        }
    }

    if (showEditProfile) {
        BackHandler { showEditProfile = false }
    }

    // ── First-launch onboarding gate ────────────────────────────────────────
    // null  -> DataStore hasn't emitted yet; render nothing this frame
    //          rather than flashing the tutorial for a returning user (see
    //          hasSeenOnboardingState's doc comment above).
    // false -> never seen it; show OnboardingScreen instead of the app.
    // true  -> already seen it (or just finished/skipped it this session);
    //          fall through to the normal app below.
    if (hasSeenOnboarding == null) {
        return
    }

    // ── Setup gate ──────────────────────────────────────────────────────────
    // Like other keyboard apps: if SinKey isn't enabled, isn't the default
    // keyboard, or there's no profile — at any time, not just first launch —
    // the app can't be used and the setup page is shown again. Once shown it
    // stays until the user taps Finish (otherwise it would vanish the instant
    // the last step flips to done). Not evaluated until the profile flag has
    // loaded, to avoid flashing the gate for a user who is fully set up.
    val imeStatus = rememberImeStatus()
    val setupComplete = imeStatus.enabled && imeStatus.isDefault && profileSetupComplete == true
    var setupGateLatched by remember { mutableStateOf(false) }
    val gateNeeded = hasSeenOnboarding == true && profileSetupComplete != null && !setupComplete
    LaunchedEffect(gateNeeded) { if (gateNeeded) setupGateLatched = true }

    if (hasSeenOnboarding == false || gateNeeded || setupGateLatched) {
        OnboardingScreen(
            profileDone = profileSetupComplete == true,
            setupOnly = hasSeenOnboarding == true,
            onSaveProfile = { firstName, lastName, gender, birthday ->
                prefs.saveProfileSetup(firstName, lastName, gender, birthday)
            },
            onFinish = {
                setupGateLatched = false
                scope.launch { prefs.setHasSeenOnboarding(true) }
            }
        )
        return
    }

    // ─────────────────────────────────────────────────────────────────────────

    // Full display name for the drawer's header monogram/greeting — falls
    // back to blank (drawer shows "Welcome") until profile setup is done,
    // same source profileFirstName/profileLastName already hoisted above
    // for the Edit Profile flow.
    val drawerDisplayName = listOf(profileFirstName, profileLastName)
        .filter { it.isNotBlank() }
        .joinToString(" ")

    ModalNavigationDrawer(
        drawerState = drawerState,
        // Swipe-to-open is disabled while closed (this app has
        // horizontally-scrollable content — emoji rows, theme swatches —
        // near the screen edge that an edge-swipe could conflict with),
        // but gestures (including scrim-tap-to-close, which Compose
        // Material3's ModalNavigationDrawer gates behind this same flag)
        // stay enabled once the drawer is actually open.
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            SinKeyDrawer(
                userDisplayName = drawerDisplayName,
                gender = profileGender,
                onDestinationClick = { destination ->
                    when (destination) {
                        DrawerDestination.PROFILE -> showProfile = true
                        DrawerDestination.PERSONAL_DICTIONARY -> settingsSubScreen = SettingsSubScreen.PERSONAL_DICTIONARY
                        DrawerDestination.QUICK_TEXT -> settingsSubScreen = SettingsSubScreen.QUICK_TEXT
                        DrawerDestination.ABOUT -> settingsSubScreen = SettingsSubScreen.ABOUT_DEVELOPER
                    }
                },
                onDismiss = { scope.launch { drawerState.close() } }
            )
        }
    ) {
    // Home, Themes and Settings tabs (and the four Settings sub-pages): the About Developer page background (blobs,
    // sparkles, bottom wave) sits behind header + content + floating bottom bar,
    // which are all transparent over it. Every other screen keeps the plain
    // background. The status bar is untouched (normal theme background colour).
    // The four Settings sub-pages (Sound & vibration, Quick text, Personal
    // dictionary, Keyboard height) use the same background as Home/Settings.
    val glassSubPage = settingsSubScreen == SettingsSubScreen.SOUND_VIBRATION ||
        settingsSubScreen == SettingsSubScreen.QUICK_TEXT ||
        settingsSubScreen == SettingsSubScreen.PERSONAL_DICTIONARY ||
        settingsSubScreen == SettingsSubScreen.KEYBOARD_HEIGHT ||
        settingsSubScreen == SettingsSubScreen.STATUS_SAVER
    // The Typing Test page and the Profile page (not its edit/setup forms) share it too.
    val profileGlass = showProfile && !showEditProfile && profileSetupComplete == true
    val homeLook = (
        ((tab == Tab.HOME || tab == Tab.SETTINGS || tab == Tab.THEMES) && settingsSubScreen == SettingsSubScreen.MAIN || glassSubPage) &&
            !showTypingTest && !showProfile ||
            showTypingTest && settingsSubScreen == SettingsSubScreen.MAIN ||
            profileGlass && settingsSubScreen == SettingsSubScreen.MAIN
        ) && photoEditStep == PhotoEditStep.NONE && !showKeyboardPreview
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
    if (homeLook) DeveloperBackground(dark = isDark)
    Scaffold(
        containerColor = Color.Transparent,
        floatingActionButton = {
            // Preview FAB is now an allow-list rather than a deny-list: it
            // only ever shows on the Themes tab and the Keyboard height
            // sub-screen (both are places where seeing a live keyboard
            // preview while adjusting colors/height genuinely helps).
            // Everywhere else — Home, Settings' main list, Sound &
            // vibration, Quick text, Personal dictionary, and every About
            // row (User guide, Privacy policy, Terms, About developer) —
            // it's hidden; those screens either have their own "+" FAB
            // (Quick text, Personal dictionary) or simply have no reason
            // to jump into a keyboard preview, and the extra floating
            // button was just visual clutter on top of their own content.
            // Still hidden inside the preview overlay itself and during
            // the Add Photo crop/edit flow, same as before.
            val showPreviewFab = (settingsSubScreen == SettingsSubScreen.MAIN && tab == Tab.THEMES) ||
                settingsSubScreen == SettingsSubScreen.KEYBOARD_HEIGHT
            if (!showKeyboardPreview && photoEditStep == PhotoEditStep.NONE && showPreviewFab) {
                FloatingActionButton(
                    onClick = { showKeyboardPreview = true },
                    containerColor = DeshGreen,
                    contentColor = Color.White,
                    elevation = FloatingActionButtonDefaults.elevation(6.dp)
                ) {
                    Text("⌨", fontSize = 22.sp)
                }
            }
        },
        bottomBar = {
            if (settingsSubScreen == SettingsSubScreen.MAIN && photoEditStep == PhotoEditStep.NONE && !showKeyboardPreview && !showTypingTest && !showProfile) {
                SinKeyBottomBar(
                    selectedIndex = when (tab) { Tab.HOME -> 0; Tab.THEMES -> 1; Tab.SETTINGS -> 2 },
                    onSelect = { tab = when (it) { 0 -> Tab.HOME; 1 -> Tab.THEMES; else -> Tab.SETTINGS } }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = if (homeLook) Color.Transparent else MaterialTheme.colorScheme.background
            ) {
                // ── Fixed (non-scrolling) header ────────────────────────────
                // Shown above the tab content on Home/Themes/Settings' MAIN
                // sub-screen only — hidden during the "My themes" photo crop/
                // edit flow, the Keyboard Height sub-screen, and the keyboard
                // preview overlay, all of which are full-screen flows of
                // their own. This Column itself never scrolls; each screen
                // below scrolls internally (see HomeScreen/ThemesScreen/
                // SettingsScreen's own verticalScroll Columns), so the header
                // stays fixed at the top while the page content scrolls
                // underneath it.
                val showHeader = photoEditStep == PhotoEditStep.NONE &&
                    settingsSubScreen == SettingsSubScreen.MAIN &&
                    !showKeyboardPreview &&
                    !showTypingTest &&
                    !showProfile

                Column(modifier = Modifier.fillMaxSize()) {
                    if (showHeader) {
                        val headerMenuMode = when (tab) {
                            Tab.HOME -> HeaderMenuMode.PREMIUM
                            Tab.THEMES -> HeaderMenuMode.THEME_RESET
                            Tab.SETTINGS -> HeaderMenuMode.SETTINGS_RESET
                        }
                        AppHeader(
                            menuMode = headerMenuMode,
                            medalTier = headerMedalTier,
                            onResetClick = {
                                scope.launch {
                                    when (tab) {
                                        Tab.THEMES -> prefs.resetThemeSettings()
                                        Tab.SETTINGS -> prefs.resetAppSettings()
                                        Tab.HOME -> {}
                                    }
                                }
                            },
                            onMenuClick = { scope.launch { drawerState.open() } },
                            onProfileClick = { showProfile = true }
                        )
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        when {
                    photoEditStep == PhotoEditStep.CROP && rawPickedBitmap != null -> {
                        PhotoCropScreen(
                            sourceBitmap = rawPickedBitmap!!,
                            onBack = {
                                photoEditStep = PhotoEditStep.NONE
                                rawPickedBitmap = null
                            },
                            onNext = { cropped ->
                                croppedBitmap = cropped
                                photoEditStep = PhotoEditStep.EDIT
                            }
                        )
                    }
                    photoEditStep == PhotoEditStep.EDIT && croppedBitmap != null -> {
                        PhotoEditThemeScreen(
                            croppedBitmap = croppedBitmap!!,
                            initialShowKeyBorders = showKeyBorders,
                            initialBlur = customBackgroundBlur,
                            initialBrightness = customBackgroundBrightness,
                            initialKeyOpacity = keyOpacity,
                            currentLanguage = defaultLanguage,
                            isDark = isDark,
                            onBack = { photoEditStep = PhotoEditStep.CROP },
                            onDone = { newShowKeyBorders, blur, brightness, newKeyOpacity ->
                                val finalBitmap = croppedBitmap!!
                                scope.launch {
                                    prefs.setShowKeyBorders(newShowKeyBorders)
                                    prefs.setCustomBackgroundBlur(blur)
                                    prefs.setCustomBackgroundBrightness(brightness)
                                    prefs.setKeyOpacity(newKeyOpacity)
                                    val savedUri = saveCroppedBackground(context, finalBitmap)
                                    prefs.setCustomBackgroundUri(savedUri)
                                }
                                photoEditStep = PhotoEditStep.NONE
                                rawPickedBitmap = null
                                croppedBitmap = null
                            }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.KEYBOARD_HEIGHT -> {
                        KeyboardHeightScreen(
                            keyboardHeight = keyboardHeight,
                            bottomSpaceEnabled = bottomSpaceEnabled,
                            bottomSpaceSize = bottomSpaceSize,
                            showKeyBorders = showKeyBorders,
                            keyOpacity = keyOpacity,
                            keySpacing = keySpacing,
                            keyFontScale = keyFontScale,
                            onKeySpacingChange = { v -> scope.launch { prefs.setKeySpacing(v) } },
                            onKeyFontScaleChange = { v -> scope.launch { prefs.setKeyFontScale(v) } },
                            onKeyboardHeightChange = { v -> scope.launch { prefs.setKeyboardHeight(v) } },
                            onBottomSpaceEnabledChange = { v -> scope.launch { prefs.setBottomSpaceEnabled(v) } },
                            onBottomSpaceSizeChange = { v -> scope.launch { prefs.setBottomSpaceSize(v) } },
                            onShowKeyBordersChange = { v -> scope.launch { prefs.setShowKeyBorders(v) } },
                            onKeyOpacityChange = { v -> scope.launch { prefs.setKeyOpacity(v) } },
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.STATUS_SAVER -> {
                        StatusSaverScreen(
                            supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
                            enabled = statusSaverEnabled,
                            waAllowed = statusTreeWa.isNotBlank(),
                            bizAllowed = statusTreeBiz.isNotBlank(),
                            onEnabledChange = { on -> scope.launch { prefs.setStatusSaverEnabled(on) } },
                            onAllowWhatsApp = { pickWhatsAppStatusLauncher.launch(statusPickerIntent(StatusSaver.PKG_WHATSAPP)) },
                            onRemoveWhatsApp = {
                                releaseStatusTree(statusTreeWa)
                                scope.launch { prefs.setStatusTreeWa("") }
                            },
                            onAllowBusiness = { pickBusinessStatusLauncher.launch(statusPickerIntent(StatusSaver.PKG_BUSINESS)) },
                            onRemoveBusiness = {
                                releaseStatusTree(statusTreeBiz)
                                scope.launch { prefs.setStatusTreeBiz("") }
                            },
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.SOUND_VIBRATION -> {
                        SoundVibrationScreen(
                            soundEnabled = keySoundEnabled,
                            vibrateEnabled = keyVibrateEnabled,
                            vibrationMs = keyVibrationMs,
                            onSoundEnabledChange = { enabled -> scope.launch { prefs.setKeySoundEnabled(enabled) } },
                            onVibrateEnabledChange = { enabled -> scope.launch { prefs.setKeyVibrateEnabled(enabled) } },
                            onVibrationMsChange = { ms -> scope.launch { prefs.setKeyVibrationMs(ms) } },
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.QUICK_TEXT -> {
                        QuickTextScreen(
                            enabled = quickTextEnabled,
                            shortcuts = shortcuts,
                            onEnabledChange = { enabled -> scope.launch { prefs.setQuickTextEnabled(enabled) } },
                            onSave = { shortcut, expansion -> scope.launch { shortcutRepo.save(shortcut, expansion) } },
                            onDelete = { shortcut -> scope.launch { shortcutRepo.delete(shortcut) } },
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.PERSONAL_DICTIONARY -> {
                        PersonalDictionaryScreen(
                            sinhalaWords = sinhalaWords,
                            englishWords = englishWords,
                            onDelete = { word, language -> scope.launch { wordRepo.delete(word, language) } },
                            onAdd = { word, language -> scope.launch { wordRepo.manualAdd(word, language) } },
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.USER_GUIDE -> {
                        UserGuideScreen(onBack = { settingsSubScreen = SettingsSubScreen.MAIN })
                    }
                    settingsSubScreen == SettingsSubScreen.PRIVACY_POLICY -> {
                        LegalTextScreen(
                            title = "Privacy policy",
                            body = com.sinkeyboard.ui.screens.AboutContent.PRIVACY_POLICY,
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.TERMS -> {
                        LegalTextScreen(
                            title = "Terms & conditions",
                            body = com.sinkeyboard.ui.screens.AboutContent.TERMS_AND_CONDITIONS,
                            onBack = { settingsSubScreen = SettingsSubScreen.MAIN }
                        )
                    }
                    settingsSubScreen == SettingsSubScreen.ABOUT_DEVELOPER -> {
                        AboutDeveloperScreen(
                            onOpenLink = { url ->
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                    )
                                }
                            },
                            onBack = {
                                if (helpSupportFromProfile) {
                                    helpSupportFromProfile = false
                                    settingsSubScreen = SettingsSubScreen.MAIN
                                    showProfile = true
                                } else {
                                    settingsSubScreen = SettingsSubScreen.MAIN
                                }
                            }
                        )
                    }
                    showTypingTest -> TypingTestScreen(
                        onBack = { showTypingTest = false },
                        isDark = isDark,
                        onSettingsClick = {
                            showTypingTest = false
                            tab = Tab.SETTINGS
                        }
                    )
                    showProfile -> {
                        when {
                            showEditProfile -> ProfileSetupScreen(
                                onComplete = { firstName: String, lastName: String, gender: String, birthday: String ->
                                    prefs.saveProfileSetup(firstName, lastName, gender, birthday)
                                },
                                isEditMode = true,
                                initialFirstName = profileFirstName,
                                initialLastName = profileLastName,
                                initialGender = profileGender,
                                initialBirthday = profileBirthday,
                                onBack = { showEditProfile = false },
                                isDark = isDark
                            )
                            profileSetupComplete == true -> ProfileScreen(
                                onBack = {
                                    showProfile = false
                                    showEditProfile = false
                                },
                                onEditProfile = { showEditProfile = true },
                                onHelpSupport = {
                                    showProfile = false
                                    helpSupportFromProfile = true
                                    settingsSubScreen = SettingsSubScreen.ABOUT_DEVELOPER
                                },
                                isDark = isDark,
                                currentPalette = keyColorPalette,
                                defaultLanguage = defaultLanguage
                            )
                            profileSetupComplete == false -> ProfileSetupScreen(
                                onComplete = { firstName: String, lastName: String, gender: String, birthday: String ->
                                    prefs.saveProfileSetup(firstName, lastName, gender, birthday)
                                },
                                isDark = isDark
                            )
                            else -> Unit // DataStore's first value hasn't arrived yet this frame
                        }
                    }
                    tab == Tab.HOME -> HomeScreen(
                        isDark = isDark,
                        onStartTest = { showTypingTest = true },
                        onViewProfile = { showProfile = true }
                    )
                    tab == Tab.THEMES -> ThemesScreen(
                        currentMode = themeMode,
                        onSelect = { mode -> scope.launch { prefs.setThemeMode(mode) } },
                        keyColorPalette = keyColorPalette,
                        onKeyColorPaletteChange = { palette -> scope.launch { prefs.setKeyColorPalette(palette) } },
                        keyEffect = keyEffect,
                        onKeyEffectChange = { effect -> scope.launch { prefs.setKeyEffect(effect) } },
                        customBackgroundPreview = customBackgroundPreview,
                        onPickCustomBackground = {
                            pickPhotoLauncher.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly
                                )
                            )
                        },
                        onClearCustomBackground = {
                            scope.launch {
                                prefs.setCustomBackgroundUri(null)
                                withContext(Dispatchers.IO) { cleanupOldBackgroundFiles(context) }
                            }
                        },
                        backgroundStyle = backgroundStyle,
                        onBackgroundStyleChange = { style -> scope.launch { prefs.setBackgroundStyle(style) } },
                        typingAnimation = typingAnimation,
                        onTypingAnimationChange = { anim -> scope.launch { prefs.setTypingAnimation(anim) } }
                    )
                    tab == Tab.SETTINGS -> SettingsScreen(
                        defaultLanguage = defaultLanguage,
                        themeMode = themeMode,
                        mixAutoSinhala = mixAutoSinhala,
                        swipeTypingEnabled = swipeTypingEnabled,
                        smoothImeTransition = smoothImeTransition,
                        sinhalaKeyHintsEnabled = sinhalaKeyHintsEnabled,
                        onLanguageChange = { lang -> scope.launch { prefs.setDefaultLanguage(lang) } },
                        onThemeModeChange = { mode -> scope.launch { prefs.setThemeMode(mode) } },
                        onMixAutoSinhalaChange = { enabled -> scope.launch { prefs.setMixAutoSinhala(enabled) } },
                        onSwipeTypingChange = { enabled -> scope.launch { prefs.setSwipeTypingEnabled(enabled) } },
                        onSmoothImeTransitionChange = { enabled -> scope.launch { prefs.setSmoothImeTransition(enabled) } },
                        onSinhalaKeyHintsChange = { enabled -> scope.launch { prefs.setSinhalaKeyHintsEnabled(enabled) } },
                        onOpenKeyboardHeight = { settingsSubScreen = SettingsSubScreen.KEYBOARD_HEIGHT },
                        onOpenStatusSaver = { settingsSubScreen = SettingsSubScreen.STATUS_SAVER },
                        onOpenSoundVibration = { settingsSubScreen = SettingsSubScreen.SOUND_VIBRATION },
                        onOpenQuickText = { settingsSubScreen = SettingsSubScreen.QUICK_TEXT },
                        onOpenPersonalDictionary = { settingsSubScreen = SettingsSubScreen.PERSONAL_DICTIONARY },
                        appVersion = appVersionName,
                        onOpenUserGuide = { settingsSubScreen = SettingsSubScreen.USER_GUIDE },
                        onShowTutorial = { scope.launch { prefs.setHasSeenOnboarding(false) } },
                        onOpenPrivacyPolicy = { settingsSubScreen = SettingsSubScreen.PRIVACY_POLICY },
                        onOpenTerms = { settingsSubScreen = SettingsSubScreen.TERMS },
                        onOpenAboutDeveloper = { settingsSubScreen = SettingsSubScreen.ABOUT_DEVELOPER },
                        onRateUs = { openRateUs(context) }
                    )
                        }
                    }
                }
            }

            // ── Keyboard preview overlay ──────────────────────────────────
            AnimatedVisibility(
                visible = showKeyboardPreview,
                enter = slideInVertically { it },
                exit = slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                // Bug O6 Fix: Preview keyboard is display-only — no real
                // InputConnection exists here. Previously onKey was a no-op
                // lambda but the emoji picker inside KeyboardView could still
                // open, and selecting an emoji called prefs.addRecentEmoji()
                // via a PreferencesManager created with LocalContext (the
                // Activity context, not the IME context) which is fine, but
                // onSuggestionSelected was missing entirely, risking a NPE on
                // some Compose versions. Both callbacks are now explicit no-ops.
                // onDismiss is wired to close the preview — previously it was
                // passed but KeyboardView never called it (Bug N7); the FAB
                // BackHandler still handles dismiss for now.
                KeyboardView(
                    currentLanguage = defaultLanguage,
                    keyboardHeight = keyboardHeight,
                    keySpacing = keySpacing,
                    keyFontScale = keyFontScale,
                    bottomSpaceEnabled = bottomSpaceEnabled,
                    bottomSpaceSize = bottomSpaceSize,
                    showKeyBorders = showKeyBorders,
                    sinhalaKeyHintsEnabled = sinhalaKeyHintsEnabled,
                    isDark = isDark,
                    suggestions = emptyList(),
                    onSuggestionSelected = { _, _ -> /* preview — no input dispatch */ },
                    onKey = { /* preview — no input dispatch */ },
                    onDismiss = { showKeyboardPreview = false }
                )
            }
        }
    }
    }
    }
}

/**
 * Saves the final cropped "My themes" photo to this app's internal files
 * dir as a JPEG and returns a file:// Uri string suitable for
 * PreferencesManager.setCustomBackgroundUri — self-owned storage means no
 * persistable-permission dance is needed (unlike the raw picker Uri), and
 * it survives exactly as long as the app's own data does.
 *
 * IMPORTANT: the filename includes a timestamp rather than being fixed
 * (e.g. always "custom_background.jpg"). Every place that reads this Uri
 * (KeyboardCustomBackground's bitmap cache, MainActivity's "My themes" tile
 * preview) keys its decode/cache off the Uri *string itself* via
 * remember(uriString)/LaunchedEffect(uriString) — if re-applying a new
 * photo always produced the exact same string, none of those would ever
 * see a change and re-decode, so the old image would keep showing forever
 * even though the file's bytes on disk did change. A unique filename per
 * save makes the string itself the change signal. Old files are cleaned up
 * best-effort (see cleanupOldBackgroundFiles) so this doesn't grow
 * unbounded.
 */
private suspend fun saveCroppedBackground(context: android.content.Context, bitmap: Bitmap): String =
    withContext(Dispatchers.IO) {
        cleanupOldBackgroundFiles(context)
        val file = java.io.File(context.filesDir, "custom_background_${System.currentTimeMillis()}.jpg")
        file.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        Uri.fromFile(file).toString()
    }

/** Deletes any previously-saved custom_background_*.jpg files, so re-applying a new photo doesn't leak the old ones forever. */
private fun cleanupOldBackgroundFiles(context: android.content.Context) {
    runCatching {
        context.filesDir
            .listFiles { f -> f.name.startsWith("custom_background_") && f.name.endsWith(".jpg") }
            ?.forEach { it.delete() }
    }
}
