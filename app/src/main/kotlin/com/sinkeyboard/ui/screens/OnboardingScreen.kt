package com.sinkeyboard.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import android.database.ContentObserver
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.sinkeyboard.R
import kotlinx.coroutines.launch

/**
 * Same checks HomeScreen's setup card uses (see isImeEnabled/isImeDefault
 * there) — duplicated locally rather than shared, since neither is more
 * than a couple of lines and pulling them into a shared file for two
 * call sites isn't worth the indirection.
 */
private fun isImeEnabled(context: Context): Boolean {
    val imm = context.getSystemService(InputMethodManager::class.java)
    return imm.enabledInputMethodList.any { it.packageName == context.packageName }
}

private fun isImeDefault(context: Context): Boolean {
    val defaultIme = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
    )
    return defaultIme?.startsWith(context.packageName) == true
}

/** Live "is SinKey enabled / default" flags; see [rememberImeStatus]. */
@Stable
internal class ImeStatus {
    var enabled by mutableStateOf(false)
    var isDefault by mutableStateOf(false)

    fun refresh(context: Context) {
        enabled = isImeEnabled(context)
        isDefault = isImeDefault(context)
    }
}

/**
 * Keeps [ImeStatus] current: re-checked on every ON_RESUME (coming back from
 * the system settings / keyboard picker) and whenever the system's enabled or
 * default input-method settings change. Used by the onboarding screen and by
 * MainActivity's "setup must stay complete" gate.
 */
@Composable
internal fun rememberImeStatus(): ImeStatus {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val status = remember { ImeStatus().also { it.refresh(context) } }

    DisposableEffect(lifecycleOwner) {
        val handler = Handler(Looper.getMainLooper())
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = status.refresh(context)
        }
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
            false, contentObserver
        )
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS),
            false, contentObserver
        )

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) status.refresh(context)
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            context.contentResolver.unregisterContentObserver(contentObserver)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return status
}

// ── Onboarding palette ──────────────────────────────────────────────
// Background = the About Developer page's (blobs, sparkles, bottom wave).
// Light / Dark values are copied from its LightDev / DarkDev palettes.
// Which one is used follows the app theme (SinKeyTheme → MaterialTheme), so
// both the system dark mode and the in-app Light/Dark/System override work.
// The artwork PNGs have transparent backgrounds, so they sit fine on either.
@Immutable
private class ObColors(
    val bg: Color,
    val title: Color,
    val body: Color,
    val accent: Color,
    val buttonStart: Color,
    val buttonEnd: Color,
    val dotIdle: Color,
    // background — same values as AboutDeveloperScreen's LightDev / DarkDev
    val blobL: Color,
    val blobR: Color,
    val sparkleBig: Color,
    val sparkleSmall: Color,
    val waveLightTop: Color,
    val waveLightBottom: Color,
    val waveDeepTop: Color,
    val waveDeepBottom: Color,
    val waveSwell: Color,
    val stepRowBg: Color,
    val stepRowBorder: Color,
    val link: Color,        // Skip / Finish text buttons
    val onButton: Color     // text/icon on the gradient button
) {
    val buttonBrush: Brush get() = Brush.horizontalGradient(listOf(buttonStart, buttonEnd))
}

private val ObLight = ObColors(
    bg = Color(0xFFF8F6FC),
    title = Color(0xFF1E0B6E),
    body = Color(0xFF2B1A7A),
    accent = Color(0xFF7B2FFF),
    buttonStart = Color(0xFF5B2BEF),
    buttonEnd = Color(0xFF8A1FFF),
    dotIdle = Color(0xFFD3C2F7),
    blobL = Color(0xFFE6DBFE),
    blobR = Color(0xFFE4D9FD),
    sparkleBig = Color(0xFF6D3CF0),
    sparkleSmall = Color(0xFF8B62F5),
    waveLightTop = Color(0xFFE2D4FE),
    waveLightBottom = Color(0xFFDACAFD),
    waveDeepTop = Color(0xFFB684FC),
    waveDeepBottom = Color(0xFF9450FB),
    waveSwell = Color(0xFF672DDE),
    stepRowBg = Color(0xFFFCFBFE),
    stepRowBorder = Color(0xFFE8DEFB),
    link = Color(0xFF5B2BEF),
    onButton = Color.White
)

private val ObDark = ObColors(
    bg = Color(0xFF0F0C1D),
    title = Color(0xFFF2EEFF),
    body = Color(0xFFCFC8F2),
    accent = Color(0xFFB093FF),
    buttonStart = Color(0xFF6D3BF5),
    buttonEnd = Color(0xFF9B4DFF),
    dotIdle = Color(0xFF3A2F66),
    blobL = Color(0xFF231A49),
    blobR = Color(0xFF20174A),
    sparkleBig = Color(0xFF9B7BFF),
    sparkleSmall = Color(0xFF7F5FE0),
    waveLightTop = Color(0xFF30246A),
    waveLightBottom = Color(0xFF281E5C),
    waveDeepTop = Color(0xFF5E38CC),
    waveDeepBottom = Color(0xFF3F20A3),
    waveSwell = Color(0xFF2B1580),
    stepRowBg = Color(0xFF181331),
    stepRowBorder = Color(0xFF2D2452),
    link = Color(0xFFB093FF),
    onButton = Color.White
)

/** Picks the palette from the app's active colour scheme (respects the in-app theme override). */
@Composable
private fun obColors(): ObColors =
    if (MaterialTheme.colorScheme.background.luminance() < 0.5f) ObDark else ObLight

/**
 * One tutorial slide. The title is split in three so the middle part can
 * be drawn in the accent colour — every page uses the same pattern.
 */
private data class OnboardingSlide(
    val illustration: Int,
    val titleStart: String,
    val titleHighlight: String,
    val titleEnd: String,
    val description: String
)

private val slides = listOf(
    OnboardingSlide(
        illustration = R.drawable.onb_sinhala,
        titleStart = "Type ",
        titleHighlight = "Sinhala",
        titleEnd = " naturally",
        description = "Type in English letters and SinKey converts it to Sinhala as you go – e.g. “kohomada” becomes “කොහොමද”. No separate Sinhala keyboard layout to learn."
    ),
    OnboardingSlide(
        illustration = R.drawable.onb_modes,
        titleStart = "Sinhala, ",
        titleHighlight = "English",
        titleEnd = ", or both",
        description = "Switch between pure Sinhala, pure English, and Mix mode (Sinhala + English together in the same sentence) any time from the language key."
    ),
    OnboardingSlide(
        illustration = R.drawable.onb_shortcuts,
        titleStart = "Quick text ",
        titleHighlight = "shortcuts",
        titleEnd = "",
        description = "Set up a shortcut like “gm” to expand into a full phrase like “Good morning” as you type. Find it under Settings → Quick text."
    ),
    OnboardingSlide(
        illustration = R.drawable.onb_dictionary,
        titleStart = "Your own ",
        titleHighlight = "dictionary",
        titleEnd = "",
        description = "SinKey learns the words you type so they're suggested again next time. Manage them any time under Settings → Personal dictionary."
    ),
    OnboardingSlide(
        illustration = R.drawable.onb_keyboard,
        titleStart = "One ",
        titleHighlight = "last",
        titleEnd = " step",
        description = "To start typing with SinKey, enable it and set it as your default keyboard."
    )
)

/** Shown alone (no tutorial pages) when the setup has to be redone — see `setupOnly`. */
private val setupOnlySlide = OnboardingSlide(
    illustration = R.drawable.onb_keyboard,
    titleStart = "Complete ",
    titleHighlight = "setup",
    titleEnd = "",
    description = "SinKey must be enabled, set as your default keyboard and have a profile before you can use the app."
)

/**
 * First-launch onboarding tutorial (see MainActivity's hasSeenOnboarding
 * gate). All five pages share ONE template so nothing jumps around when
 * swiping: same background, Skip button, illustration box, title + swoosh,
 * 3-line description, dots, and a fixed-height bottom action area.
 *
 * Pages 1–4 show a "Next" button in the bottom area; "Skip" jumps straight to
 * page 5. Page 5 shows three setup steps — Enable SinKey, Set as default
 * keyboard, Create profile — and a "Finish" button that stays disabled until
 * all three are done. The setup logic (isImeEnabled / isImeDefault,
 * ContentObserver + ON_RESUME refresh) is unchanged.
 *
 * [setupOnly] = true shows just the last (setup) page with no tutorial pages — used
 * when the app is opened later and a step is no longer satisfied.
 * [profileDone] mirrors PreferencesManager.profileSetupComplete and
 * [onSaveProfile] persists the form (PreferencesManager.saveProfileSetup) —
 * both are supplied by MainActivity so this screen stays storage-agnostic.
 */
@Composable
fun OnboardingScreen(
    profileDone: Boolean,
    setupOnly: Boolean = false,
    onSaveProfile: suspend (firstName: String, lastName: String, gender: String, birthday: String) -> Unit,
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    val imeStatus = rememberImeStatus()
    val enabled = imeStatus.enabled
    val isDefault = imeStatus.isDefault

    val pagerState = rememberPagerState(pageCount = { if (setupOnly) 1 else slides.size })
    val scope = rememberCoroutineScope()
    val isLastSlide = setupOnly || pagerState.currentPage == slides.lastIndex
    // Next sits where it always did (168dp area); the setup page needs a taller
    // area and extra bottom room so its buttons clear the wave.
    val actionHeight by animateDpAsState(if (isLastSlide) 340.dp else 168.dp, label = "actionHeight")
    val bottomGap by animateDpAsState(if (isLastSlide) 72.dp else 40.dp, label = "bottomGap")
    val colors = obColors()
    var showProfileSetup by remember { mutableStateOf(false) }
    val allDone = enabled && isDefault && profileDone
    val stepsLeft = listOf(enabled, isDefault, profileDone).count { !it }

    Box(modifier = Modifier.fillMaxSize()) {
        OnboardingBackground(colors)

        // The whole page scrolls: on small screens / large font sizes the
        // content no longer gets squeezed or clipped, you just scroll down.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {
        val pagerHeight = (maxHeight - 52.dp - 38.dp - actionHeight - bottomGap)
            .coerceAtLeast(300.dp)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // Skip — jumps to the last (setup) page. Hidden there, but the row
            // keeps its height so nothing shifts between pages.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!isLastSlide) {
                    TextButton(
                        onClick = {
                            scope.launch { pagerState.animateScrollToPage(slides.lastIndex) }
                        }
                    ) {
                        Text("Skip", color = colors.link, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.link)
                    }
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.height(pagerHeight)
            ) { page ->
                OnboardingSlideContent(if (setupOnly) setupOnlySlide else slides[page], colors)
            }

            if (setupOnly) {
                Spacer(modifier = Modifier.height(38.dp))   // same height the dots row takes
            } else {
                PagerDots(
                    colors = colors,
                    pageCount = slides.size,
                    currentPage = pagerState.currentPage,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 14.dp)
                )
            }

            // Action area keeps a minimum height so dots/content do not jump between pages.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = actionHeight)
                    .padding(horizontal = 24.dp)
            ) {
                if (isLastSlide) {
                    val dark = colors === ObDark
                    SetupStepCard(
                        colors = colors,
                        dark = dark,
                        icon = Icons.Filled.Shield,
                        tint = Color(0xFF6C4CE0),
                        title = "1. Enable SinKey",
                        subtitle = "Turn on SinKey in system keyboard settings.",
                        actionLabel = "Enable Now",
                        done = enabled,
                        onClick = {
                            try {
                                context.startActivity(
                                    Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } catch (e: Exception) {
                                Toast.makeText(context, "Open Settings > Language & input > On-screen keyboard and enable SinKey", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SetupStepCard(
                        colors = colors,
                        dark = dark,
                        icon = Icons.Filled.Star,
                        tint = Color(0xFFE0498A),
                        title = "2. Set as Default Keyboard",
                        subtitle = "Choose SinKey as your default keyboard.",
                        actionLabel = "Set as Default",
                        done = isDefault,
                        onClick = {
                            try {
                                val imm = context.getSystemService(InputMethodManager::class.java)
                                imm.showInputMethodPicker()
                            } catch (e: Exception) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SetupStepCard(
                        colors = colors,
                        dark = dark,
                        icon = Icons.Filled.Person,
                        tint = Color(0xFF0E9AA7),
                        title = "3. Create Profile",
                        subtitle = "Add your name, gender and birthday.",
                        actionLabel = "Create Now",
                        done = profileDone,
                        onClick = { showProfileSetup = true }
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    FinishButton(
                        colors = colors,
                        enabled = allDone,
                        stepsLeft = stepsLeft,
                        onClick = onFinish
                    )
                } else {
                    GradientPillButton(
                        colors = colors,
                        text = "Next",
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(pagerState.currentPage + 1)
                            }
                        }
                    )
                }
            }

            // Leaves room for the decorative wave at the very bottom.
            Spacer(modifier = Modifier.height(bottomGap))
        }
        }

        // "Create profile" — the same form the Profile screen uses, shown
        // full-screen over the onboarding. Back dismisses it; saving closes it
        // and profileDone flips to true via PreferencesManager.
        if (showProfileSetup) {
            BackHandler { showProfileSetup = false }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .windowInsetsPadding(WindowInsets.systemBars)
                    .imePadding()
            ) {
                ProfileSetupScreen(
                    onComplete = { first, last, gender, birthday ->
                        onSaveProfile(first, last, gender, birthday)
                        showProfileSetup = false
                    },
                    isDark = colors === ObDark
                )
            }
        }
    }
}

/** Shared page template: illustration → title + swoosh → description. */
@Composable
private fun OnboardingSlideContent(slide: OnboardingSlide, colors: ObColors) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val illustrationHeight: Dp = (maxHeight * 0.50f).coerceIn(170.dp, 300.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(slide.illustration),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(illustrationHeight)
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = buildAnnotatedString {
                    append(slide.titleStart)
                    withStyle(SpanStyle(color = colors.accent)) { append(slide.titleHighlight) }
                    append(slide.titleEnd)
                },
                color = colors.title,
                fontSize = 30.sp,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            TitleSwoosh(colors.accent)
            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = slide.description,
                color = colors.body,
                fontSize = 17.sp,
                lineHeight = 26.sp,
                textAlign = TextAlign.Center,
                minLines = 3
            )
        }
    }
}

/** Curved underline drawn under every title. */
@Composable
private fun TitleSwoosh(color: Color) {
    Canvas(modifier = Modifier.width(170.dp).height(12.dp)) {
        val path = Path().apply {
            moveTo(0f, size.height * 0.85f)
            quadraticBezierTo(size.width * 0.5f, -size.height * 0.35f, size.width, size.height * 0.45f)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun GradientPillButton(colors: ObColors, text: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(60.dp)
            .shadow(12.dp, CircleShape, ambientColor = colors.buttonStart, spotColor = colors.buttonStart)
            .clip(CircleShape)
            .background(colors.buttonBrush)
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = colors.onButton, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.width(8.dp))
        Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.onButton)
    }
}

/**
 * Final button. Disabled (muted, lock icon, "N steps left") until every setup
 * step is done; then it lights up as the brand gradient pill with a glow and a
 * check mark. The shadow/colour change is animated so the unlock is noticeable.
 */
@Composable
private fun FinishButton(colors: ObColors, enabled: Boolean, stepsLeft: Int, onClick: () -> Unit) {
    val unlock by animateFloatAsState(if (enabled) 1f else 0f, label = "finishUnlock")
    val brush: Brush = if (enabled) colors.buttonBrush else SolidColor(colors.dotIdle.copy(alpha = 0.55f))
    val content = if (enabled) colors.onButton else colors.title.copy(alpha = 0.45f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .shadow(
                elevation = (14f * unlock).dp,
                shape = CircleShape,
                ambientColor = colors.buttonStart,
                spotColor = colors.buttonStart
            )
            .clip(CircleShape)
            .background(brush)
            .then(
                if (enabled) Modifier.clickable(onClick = onClick)
                else Modifier.border(1.dp, colors.stepRowBorder, CircleShape)
            ),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (enabled) Icons.Filled.Check else Icons.Filled.Lock,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = if (enabled) "Finish" else "Finish  ·  $stepsLeft ${if (stepsLeft == 1) "step" else "steps"} left",
            color = content,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * One setup step on the last page — same look as HomeScreen's "Let's get you
 * started" card rows: icon circle (green ✔ when done), numbered title, one-line
 * description, and an outlined action pill that becomes a green "Done" pill.
 * [onClick] only launches the system flow — the status refresh in
 * rememberImeStatus / MainActivity is what flips [done] afterwards.
 */
@Composable
private fun SetupStepCard(
    colors: ObColors,
    dark: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    actionLabel: String,
    done: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    val doneFg = if (dark) Color(0xFF4ADE80) else Color(0xFF1E8A4C)
    val doneBg = if (dark) Color(0xFF1E8A4C).copy(alpha = 0.22f) else Color(0xFFE3F5EA)
    val subColor = if (dark) Color(0xFFB9B6E0) else Color(0xFF6B7280)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(3.dp, shape, ambientColor = colors.buttonStart, spotColor = colors.buttonStart)
            .clip(shape)
            .background(colors.stepRowBg)
            .border(1.dp, colors.stepRowBorder, shape)
            // Whole card is the tap target (not just the small pill) and is
            // at least 56dp tall, so taps land reliably on every phone.
            .clickable(enabled = !done, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (done) doneBg else tint.copy(alpha = if (dark) 0.22f else 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (done) Icons.Filled.Check else icon,
                contentDescription = null,
                tint = if (done) doneFg else tint,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = colors.title, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(subtitle, color = subColor, fontSize = 11.sp, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (done) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(doneBg)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = doneFg, modifier = Modifier.size(14.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Done", color = doneFg, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .border(1.dp, tint.copy(alpha = 0.5f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(actionLabel, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
            }
        }
    }
}

/** Dot indicator — selected dot is a wider pill. Same position on every page. */
@Composable
private fun PagerDots(colors: ObColors, pageCount: Int, currentPage: Int, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.Center) {
        repeat(pageCount) { index ->
            val isSelected = index == currentPage
            val width by animateFloatAsState(if (isSelected) 28f else 10f, label = "dotWidth")
            Box(
                modifier = Modifier
                    .padding(horizontal = 5.dp)
                    .width(width.dp)
                    .height(10.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) colors.buttonStart else colors.dotIdle)
            )
        }
    }
}

// ── Background — same artwork as the About Developer page ───────────
// Geometry uses that page's design coordinates (852 px reference width),
// scaled by p = width / 852, so it looks identical on every screen size.

private const val ObRefWidth = 852f

/** The About Developer page background (blobs, sparkles, bottom wave) for other screens (Home, Settings). */
@Composable
internal fun DeveloperBackground(dark: Boolean) = OnboardingBackground(if (dark) ObDark else ObLight)

@Composable
private fun OnboardingBackground(colors: ObColors) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val p = size.width / ObRefWidth
        drawRect(colors.bg)
        drawHeroDecor(p, colors)
        drawBottomWave(p, colors)
    }
}

private fun DrawScope.drawHeroDecor(p: Float, c: ObColors) {
    // coordinates are the design's own, minus the 70 px status-bar offset
    fun pt(x: Float, y: Float) = Offset(x * p, (y - 70f) * p)

    // top-left lavender blob
    val left = Path().apply {
        smoothThrough(
            listOf(
                pt(0f, 100f), pt(45f, 118f), pt(100f, 128f), pt(124f, 148f), pt(125f, 170f),
                pt(118f, 195f), pt(98f, 225f), pt(62f, 255f), pt(32f, 270f), pt(0f, 288f)
            ),
            moveFirst = true
        )
        close()
    }
    drawPath(left, c.blobL)

    // top-right lavender blob
    val right = Path().apply {
        smoothThrough(
            listOf(
                pt(852f, 135f), pt(818f, 145f), pt(793f, 160f), pt(776f, 175f), pt(765f, 190f),
                pt(757f, 205f), pt(752f, 220f), pt(749f, 235f), pt(749f, 250f), pt(752f, 265f),
                pt(757f, 280f), pt(765f, 295f), pt(775f, 310f), pt(782f, 325f), pt(785f, 340f),
                pt(785f, 355f), pt(780f, 370f), pt(803f, 385f), pt(827f, 400f), pt(852f, 412f)
            ),
            moveFirst = true
        )
        close()
    }
    drawPath(right, c.blobR)

    // sparkles
    sparkle(pt(180f, 258f), 28f * p, c.sparkleBig)
    sparkle(pt(120f, 306f), 9f * p, c.sparkleSmall)
    sparkle(pt(716f, 313f), 28f * p, c.sparkleBig)
    sparkle(pt(671f, 236f), 9f * p, c.sparkleSmall)
}

/** Purple wave pinned to the bottom edge (196 design units tall, like the About page). */
private fun DrawScope.drawBottomWave(p: Float, c: ObColors) {
    val waveTop = size.height - 196f * p       // where the About page's wave canvas starts
    val designTop = 1650f                       // design y of that canvas's top edge
    fun pt(x: Float, y: Float) = Offset(x * p, waveTop + (y - designTop) * p)
    val bottom = size.height

    val lightEdge = listOf(
        pt(0f, 1689f), pt(43f, 1702f), pt(86f, 1725f), pt(129f, 1753f), pt(172f, 1776f),
        pt(215f, 1788f), pt(258f, 1791f), pt(301f, 1787f), pt(344f, 1780f), pt(387f, 1773f),
        pt(430f, 1769f), pt(473f, 1773f), pt(516f, 1780f), pt(559f, 1786f), pt(602f, 1789f),
        pt(645f, 1783f), pt(688f, 1766f), pt(731f, 1739f), pt(774f, 1707f), pt(817f, 1683f),
        pt(852f, 1670f)
    )
    val deepEdge = listOf(
        pt(0f, 1730f), pt(43f, 1737f), pt(86f, 1755f), pt(129f, 1781f), pt(172f, 1803f),
        pt(215f, 1813f), pt(258f, 1811f), pt(301f, 1800f), pt(344f, 1786f), pt(387f, 1775f),
        pt(430f, 1771f), pt(473f, 1775f), pt(516f, 1787f), pt(559f, 1801f), pt(602f, 1810f),
        pt(645f, 1811f), pt(688f, 1799f), pt(731f, 1775f), pt(774f, 1750f), pt(817f, 1734f),
        pt(852f, 1722f)
    )

    // light lavender wave behind
    val light = Path().apply {
        smoothThrough(lightEdge, moveFirst = true)
        lineTo(size.width, bottom); lineTo(0f, bottom); close()
    }
    drawPath(light, Brush.verticalGradient(listOf(c.waveLightTop, c.waveLightBottom)))

    // main purple wave
    val deep = Path().apply {
        smoothThrough(deepEdge, moveFirst = true)
        lineTo(size.width, bottom); lineTo(0f, bottom); close()
    }
    drawPath(
        deep,
        Brush.verticalGradient(
            listOf(c.waveDeepTop, c.waveDeepBottom),
            startY = pt(0f, 1730f).y,
            endY = bottom
        )
    )

    // darker swell in the bottom-left corner
    val swell = Path().apply {
        smoothThrough(listOf(pt(0f, 1795f), pt(200f, 1824f), pt(430f, 1846f)), moveFirst = true)
        lineTo(pt(430f, 1846f).x, bottom); lineTo(0f, bottom); close()
    }
    drawPath(
        swell,
        Brush.horizontalGradient(
            listOf(c.waveSwell, c.waveSwell.copy(alpha = 0f)),
            startX = 0f,
            endX = 440f * p
        )
    )
}

private fun DrawScope.sparkle(c: Offset, r: Float, color: Color) {
    val i = r * 0.14f
    val path = Path().apply {
        moveTo(c.x, c.y - r)
        quadraticBezierTo(c.x + i, c.y - i, c.x + r, c.y)
        quadraticBezierTo(c.x + i, c.y + i, c.x, c.y + r)
        quadraticBezierTo(c.x - i, c.y + i, c.x - r, c.y)
        quadraticBezierTo(c.x - i, c.y - i, c.x, c.y - r)
        close()
    }
    drawPath(path, color)
}

/** Catmull-Rom spline through [pts] expressed as cubic Béziers. */
private fun Path.smoothThrough(pts: List<Offset>, moveFirst: Boolean) {
    if (pts.isEmpty()) return
    if (moveFirst) moveTo(pts[0].x, pts[0].y) else lineTo(pts[0].x, pts[0].y)
    for (i in 0 until pts.size - 1) {
        val p0 = pts[maxOf(i - 1, 0)]
        val p1 = pts[i]
        val p2 = pts[i + 1]
        val p3 = pts[minOf(i + 2, pts.size - 1)]
        cubicTo(
            p1.x + (p2.x - p0.x) / 6f, p1.y + (p2.y - p0.y) / 6f,
            p2.x - (p3.x - p1.x) / 6f, p2.y - (p3.y - p1.y) / 6f,
            p2.x, p2.y
        )
    }
}
