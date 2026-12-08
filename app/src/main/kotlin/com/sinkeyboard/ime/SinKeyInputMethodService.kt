package com.sinkeyboard.ime

import androidx.compose.ui.layout.positionInWindow
import android.inputmethodservice.InputMethodService
import android.inputmethodservice.InputMethodService.Insets
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.sinkeyboard.R
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import com.sinkeyboard.data.PreferencesManager
import com.sinkeyboard.data.clipboard.ClipRepository
import com.sinkeyboard.data.dictionary.WordRepository
import com.sinkeyboard.keyboard.Board
import com.sinkeyboard.keyboard.KeyboardView
import com.sinkeyboard.keyboard.SinhalaTransliterator
import com.sinkeyboard.ui.theme.SinKeyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// Caps how many distinct words a single clipboard copy can add to the
// personal dictionary in one go — see learnWordsFromClipboard(). Keeps one
// large paste from flooding the dictionary; a genuine "copied a couple of
// words" case is well under this.
private const val MAX_CLIPBOARD_WORDS_PER_COPY = 12

// How long the "just copied" preview strip (justCopiedText) stays visible
// before auto-hiding itself — see registerClipboardListener.
private const val COPY_PREVIEW_TIMEOUT_MS = 60_000L

// A status card is only re-offered for this long after it first appeared, so
// opening the keyboard somewhere else later doesn't bring it back.
private const val STATUS_RESHOW_WINDOW_MS = 90_000L

/**
 * The keyboard engine itself. Android binds this service whenever SinKey is
 * the active input method; [onCreateInputView] returns the Compose UI that
 * the system displays above the app currently being typed into.
 */
class SinKeyInputMethodService : InputMethodService() {

    init {
        setTheme(R.style.Theme_SinKey_IME)
    }

    private lateinit var lifecycleOwner: ImeLifecycleOwner
    private lateinit var prefs: PreferencesManager
    private lateinit var wordRepo: WordRepository
    private lateinit var statsRepo: com.sinkeyboard.data.TypingStatsRepository
    private lateinit var clipRepo: ClipRepository
    private lateinit var stickerRepo: com.sinkeyboard.data.sticker.StickerRepository
    private lateinit var shortcutRepo: com.sinkeyboard.data.shortcut.ShortcutRepository
    // In-memory cache of shortcut -> expansion (lowercase keys), refreshed
    // whenever shortcutRepo.all emits a change (see the serviceScope.launch
    // collector set up in onCreate). Checking a keystroke against Room on
    // every SPACE/ENTER would be wasteful; this map is rebuilt only when
    // the list actually changes, which is rare compared to how often
    // SPACE/ENTER fire.
    @Volatile
    private var shortcutCache: Map<String, String> = emptyMap()
    // Mirrors PreferencesManager.quickTextEnabled — collected once in
    // onCreate (see registerShortcutObserver) rather than re-read from
    // DataStore on every keystroke.
    @Volatile
    private var cachedQuickTextPref: Boolean = false
    // No shortcut expansion inside secure fields (a password must stay exactly as typed).
    private val cachedQuickTextEnabled: Boolean get() = cachedQuickTextPref && !secureInput
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Listens system-wide for clipboard changes (not just copies made inside
    // SinKey) so the clipboard history board has something to show even when
    // the user copied text from another app. Registered in onCreate,
    // unregistered in onDestroy to avoid leaking the listener.
    private var clipboardListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null

    private var wordBuffer = StringBuilder()
    private var englishBuffer = StringBuilder()
    // Set by reseedSuggestionsForWordAtCursor when the cursor lands inside/
    // after an EXISTING word already sitting in the field as plain text
    // (the user tapped back into something already typed) — holds exactly
    // that on-screen word so the next commitPendingWord()/
    // maybeAutocorrectAndCommitSpace() knows to delete it before committing
    // the (possibly-corrected) word instead of inserting a second copy
    // beside it. null in the ordinary case (word being typed fresh, never
    // resumed), so those commit paths behave exactly as before. Cleared
    // after being consumed, and any time the buffers themselves are cleared
    // for an unrelated reason, so it can never apply to a different word
    // than the one it was captured for.
    private var resumedWordBeforeCursor: String? = null
    // The most recently committed word and the language it was committed in,
    // used as context for next-word prediction (see learnWordWithContext /
    // updateSuggestions). Reset whenever the cursor moves or the field
    // changes so a prediction never carries over from unrelated text.
    private var lastCommittedWord: String = ""
    private var lastCommittedLanguage: String = ""
    // "si" = pure Sinhala, "en" = pure English, "mix" = default mode — types
    // Sinhala phonetically same as "si" (LANG_TOGGLE still switches to "en"
    // mid-message), but is visually distinguished by a black composing
    // underline instead of Sinhala's green one (see composingSpanFor).
    private var currentLanguage = mutableStateOf("mix")

    /** True when the buffer typing engine should run in Sinhala/phonetic mode ("si" or "mix"). */
    private fun isSinhalaTyping(): Boolean = currentLanguage.value != "en" && !latinOnlyInput

    /**
     * Auto-shift (capital at field start / after a sentence end) is for English only.
     * In Sinhala and mix mode the phonetic map is case-sensitive (A = ඇ, D = ඪ …), so
     * a shift that switches itself on would make the first letter come out wrong and
     * show a capital keyboard nobody asked for. Shift there is always an explicit tap.
     */
    private fun autoShiftAllowed(): Boolean = currentLanguage.value == "en"
    private var suggestions = mutableStateOf<List<String>>(emptyList())
    // Bumped on every updateSuggestions() — lets the toolbar's temporary
    // "show tools" peek end the moment the user types again.
    private val suggestionRefreshTick = mutableStateOf(0)
    // Set right after an autocorrect silently swaps what the user typed for
    // a dictionary/spell-checker word at SPACE — holds the original typed
    // word so the "Undo" chip (rendered by KeyboardView whenever this is
    // non-null, see AutocorrectUndo) can put it back if tapped. Cleared on
    // the next keystroke/suggestion tap/field switch — see clearAutocorrectUndo().
    private var autocorrectUndo = mutableStateOf<AutocorrectUndo?>(null)
    private var currentInputTypeState = mutableStateOf(0)

    // Board state lives at service level — NOT inside the Composable — so it
    // survives keyboard hide/show cycles. If held in remember{} it resets to
    // MAIN every time the user dismisses and reopens the keyboard.
    private var boardStack = mutableStateOf(listOf(Board.MAIN))

    // Set right before pushing Board.STICKER_EDIT (via pickImageForSticker's
    // callback) and read by KeyboardView to render StickerImageEditorView's
    // preview. Hoisted here rather than kept as remember{} state inside
    // KeyboardView for the same reason boardStack is: it must survive the
    // keyboard's hide/show recomposition cycles while the editor is open.
    private var pendingStickerImagePath = mutableStateOf<String?>(null)

    // ── Translate row state (TOOL_TRANSLATE) ──────────────────────────
    // DESIGN (rewritten per user request — this used to "watch" the real
    // field and write live translations directly into it as the user
    // typed, the same way normal typing does. That meant the translate
    // row's own preview was read-only and typing/translation could only
    // ever move forward — no way to tap back in and fix a typo, no way to
    // see what you'd actually typed once the translation overwrote it.
    // User wants the other keyboards' behaviour instead: the row is its
    // own self-contained notepad-style buffer, exactly like Gboard's
    // translate bar — type/edit/delete freely in the row itself, nothing
    // touches the real target field while you're doing that, and the
    // CURRENT translation of the row's current contents is kept
    // continuously synced into the real field in the background (replacing
    // whatever the previous synced translation was) — not on some explicit
    // "Done" action, just live, the same "no extra step" feel the old
    // design had, but now edit-friendly.
    //
    // This means keys typed while the row is open are now intercepted
    // before reaching the normal typing pipeline (handleKey routes to
    // handleTranslateKey instead — see its own doc comment) rather than
    // passing through it. Sinhala transliteration still runs — via
    // SinhalaTransliterator.transliterate(), which is a pure function with
    // no InputConnection dependency, so it works just as well against this
    // local buffer as it did against wordBuffer.
    private var isTranslateMode = mutableStateOf(false)
    private var translateSourceLang = mutableStateOf("en")
    private var translateTargetLang = mutableStateOf("si")
    // "Hidden message" decode preview — non-null holds the just-decoded
    // real text from something the user copied (see registerClipboardListener's
    // hidden-message branch), shown as a translate-row-style banner over
    // the keyboard until dismissed. Deliberately its own state rather than
    // reusing isTranslateMode/translateResultText — this is a passive,
    // read-only reveal triggered by an external copy, not an interactive
    // typing mode the user opened themselves.
    private var hiddenMessageDecodedText = mutableStateOf<String?>(null)
    // "Just copied" preview strip — non-null shows a dismissible banner
    // (in the same toolbar slot as the suggestion strip / tools row) with
    // a preview of whatever text was just copied, so the user can see at a
    // glance what's on the clipboard and re-paste it with one tap without
    // opening the full clipboard history board. Auto-hides itself after
    // COPY_PREVIEW_TIMEOUT_MS (see registerClipboardListener), same as a
    // toast, but stays up if the user is actively looking at it (no
    // interaction-based reset — simple fixed timer, matching the requested
    // "always exactly 1 minute" behaviour). Cleared immediately on tap
    // (paste) or explicit close.
    private var justCopiedText = mutableStateOf<String?>(null)
    private var copyPreviewHideJob: kotlinx.coroutines.Job? = null
    // The row's own notepad buffer — what the user has typed/edited since
    // opening translate mode (or since Clear/swap), in RAW form (Latin for
    // English/mix-mode-as-typed, exactly as the user's fingers hit keys —
    // NOT yet transliterated). translateCursorPos is this buffer's own
    // cursor position (0..length), completely independent of the real
    // field's cursor, since the two are now different documents.
    private var translateBuffer = mutableStateOf("")
    private var translateCursorPos = mutableStateOf(0)
    // What was actually last WRITTEN into the real field — both the source
    // text it was translated from and the translated result itself — so
    // the next sync knows exactly what to delete before writing the new
    // result. null means nothing has been synced into the real field yet
    // this translate-mode session (or since the buffer was last cleared to
    // empty), so there's nothing to delete first.
    private data class LastFieldSync(val translatedText: String)
    private var lastFieldSync: LastFieldSync? = null
    private var translateSourceText = mutableStateOf("")
    // BUG FIX: cursor offset into translateSourceText's coordinate space
    // (as opposed to translateCursorPos, which is in translateBuffer's raw-
    // keystroke coordinate space) — see transliterateTranslateBufferWithCursor's
    // doc comment for why these two spaces can disagree and need a separate
    // tracked value. Recomputed every time translateSourceText is, in
    // requestTranslateBufferSync.
    private var translateSourceCursorDisplay = mutableStateOf(0)
    private var translateResultText = mutableStateOf("")
    private var isTranslating = mutableStateOf(false)
    // BUG FIX: previously a failed translate() call (offline, timeout, 403,
    // endpoint shape changed) just left translateResultText showing
    // whatever the last successful translation was — or blank — with no
    // way for the user to tell "still working" apart from "gave up and
    // failed", and no way to tell "no internet" apart from "reached
    // Google but the translation failed" — those need different messages
    // (one is fixable by the user checking their connection, the other
    // isn't). Set on a failed reply (to the specific reason), cleared on
    // the next successful reply or the next attempt starting. KeyboardView
    // can render this to show the right error state instead of silently
    // doing nothing.
    enum class TranslateErrorState { NONE, NO_CONNECTION, SERVICE_ERROR }
    private var translateErrorState = mutableStateOf(TranslateErrorState.NONE)
    // Bumped on every source-text/language change so a late-arriving
    // translation reply for stale input can recognize itself as stale and
    // discard itself — same staleness-guard idea as mixEnglishRequestId.
    private var translateRequestId = 0L
    private var translateJob: kotlinx.coroutines.Job? = null

    // Shift has 3 states: OFF, ONE_SHOT (next letter only), LOCKED (caps lock).
    // Stored at service level so it survives hide/show cycles.
    // AUTO-SHIFT: enabled at sentence start (after . ! ? or at field open).
    enum class ShiftState { OFF, ONE_SHOT, LOCKED }

    /**
     * What a silent autocorrect swapped, so the undo chip can put it back
     * exactly: [correctedWord] is what's currently committed in the field
     * (what tapping undo needs to delete), [originalTyped] is what the user
     * actually typed (what undo re-commits), and [hadTrailingSpace] records
     * whether the autocorrect's own auto-space-after-word should be undone
     * too — reverting should restore the exact text state from right before
     * the correction, not leave an extra space autocorrect added.
     */
    data class AutocorrectUndo(
        val originalTyped: String,
        val correctedWord: String,
        val hadTrailingSpace: Boolean
    )
    private var shiftState = mutableStateOf(ShiftState.OFF) // auto-shift only in English (see autoShiftAllowed)
    // True only when the current ONE_SHOT came from the user tapping SHIFT
    // themselves, not from auto-capitalize at sentence/field start. Sinhala
    // mode needs this distinction since case there selects a different
    // letter rather than just styling one (see the isSinhalaTyping() branch
    // in handleKey's letter-key case).
    private var wasExplicitShift = false

    // Update banner dismiss state — deliberately in-memory only (NOT
    // DataStore/PreferencesManager), and deliberately at service level (not
    // remember{} inside the Composable) for the opposite reason boardStack
    // is hoisted here: boardStack needs to SURVIVE hide/show, but this flag
    // needs to be UNDONE on every hide/show. A dismissed update banner must
    // come back the next time the keyboard is reopened (per product
    // decision — dismiss is a "not right now", not a permanent opt-out),
    // so it's reset unconditionally in onStartInputView below, which fires
    // on every keyboard show including simple hide→show of the same field.
    private var dismissedUpdateVersionCode = mutableStateOf(0)

    // FIX #1 & #3: Cached prefs — read once on start, updated via coroutine.
    // Eliminates runBlocking on every key tap (was causing main-thread lag / ANR).
    // Also enables key sound which was previously unimplemented.
    private var cachedVibrateEnabled = false
    private var cachedSoundEnabled = false
    private var cachedVibrationMs = 14L

    // Fancy-text style (TOOL_FONT) applied to committed ENGLISH text only —
    // see FancyTextMapper. Cached the same way as the feedback prefs above:
    // read once via a Flow collector so applying it on every keystroke never
    // blocks. Sinhala typing ignores this — there's no styled-Unicode
    // equivalent for Sinhala script, so it's applied only in the "en" branch
    // of handleKey/handleSuggestion below.
    private var cachedFancyTextStyle = com.sinkeyboard.data.FancyTextStyle.NONE
    // "Decorative text" feature (see TextDecorator.kt) — unlike
    // cachedFancyTextStyle above, this is intentionally NOT applied at any
    // per-character commit site (the live-typing commitText calls). It only
    // wraps text at whole-word finalization points (picking a suggestion,
    // committing a gesture-typed word) — see handleSuggestion/
    // commitGestureWord. Wrapping every keystroke would nest the template
    // around each letter individually instead of the finished word.
    private var cachedDecorationEnabled = false
    private var cachedDecorationStyle = com.sinkeyboard.keyboard.DecorationStyle.NONE
    private var cachedDecorationVaryStyles = true
    // "Hidden message" tools-row toggle — see ZeroWidthEncoder.kt. Applied
    // at the same whole-word commit points as decoration (never per-
    // character composing text — same reasoning as cachedDecorationEnabled
    // above), and layered AFTER decoration/fancy-font styling: the already-
    // styled word becomes the *hidden* payload, and — if decoration is also
    // on — the decorated text's own wrapper doubles as the *visible*
    // pattern instead of generating the default dot/quote one, so a user
    // with both features on sees one coherent decorative-looking result
    // rather than two independent wrappers stacked on each other.
    private var cachedHiddenMessagePref = false
    // Never hide-encode (or decode-reveal) anything in a secure field.
    private val cachedHiddenMessageEnabled: Boolean get() = cachedHiddenMessagePref && !secureInput
    // "Incognito" — Decorative-text page toggle, above "Decorate
    // suggestions" (see KeyboardView's DecorationPickerView /
    // PreferencesManager.Keys.INCOGNITO_ENABLED). Read at every place this
    // service would otherwise persist something derived from what the user
    // typed or copied — learnWord() (personal dictionary + next-word
    // bigrams), the clipboard listener's history record + clipboard-word
    // learning, and addRecentEmoji — so turning it on pauses all of them at
    // once without touching typing/suggestions/decoration themselves,
    // which keep working normally.
    private var cachedIncognitoPref = false
    // Secure input (password-type field, or the host asked for no personalised
    // learning): behaves like Incognito for as long as that field is focused,
    // on top of the user's own Incognito setting — nothing typed is learned,
    // recorded, counted or suggested. Reset on every onStartInputView.
    private var secureInput = false
    // Email / URL / password fields: letters go in exactly as typed (Latin),
    // never converted to Sinhala, whatever the keyboard's language is.
    private var latinOnlyInput = false
    // Host asked for no suggestions (TYPE_TEXT_FLAG_NO_SUGGESTIONS).
    private var noSuggestionsInput = false
    // Saved email (Profile > Email for autofill) offered as a one-tap chip in
    // empty email fields. emailChipShowing is true only while that chip is the
    // sole thing in the suggestion strip.
    private var cachedSavedEmail = ""
    private var emailChipShowing = false
    // "Download this status" card (WhatsApp / WhatsApp Business): shown in the
    // toolbar slot, like the just-copied preview, when you tap the reply box of
    // a status you viewed in the last ~10 min and have allowed its folder.
    private val statusOffer = mutableStateOf<com.sinkeyboard.data.status.StatusSaver.OfferUi?>(null)
    private var statusOfferJob: kotlinx.coroutines.Job? = null
    private var statusHideJob: kotlinx.coroutines.Job? = null
    private val statusFirstShown = HashMap<String, Long>()   // key -> when its card first appeared
    private val handledStatusKeys = HashSet<String>()      // saved or dismissed: never offer again
    private var cachedStatusSaverEnabled = false
    private var cachedStatusTreeWa = ""
    private var cachedStatusTreeBiz = ""
    // Inline autofill chips (Android 11+): views inflated from the system
    // autofill service's suggestions (saved emails / passwords). Shown in the
    // toolbar strip while non-empty; cleared when the field loses focus.
    private val inlineAutofillViews = mutableStateOf<List<android.view.View>>(emptyList())
    private val cachedIncognitoEnabled: Boolean get() = cachedIncognitoPref || secureInput
    // Hidden-message "session" state: while the feature is on, every word
    // commit re-encodes the WHOLE sentence typed so far (not just the new
    // word) into one single ZW_START…ZW_END span, replacing whatever
    // encoded span is currently on screen. This is required because
    // ZeroWidthEncoder.decode() only ever finds the FIRST encoded span in a
    // text — if each word were encoded as its own separate span (the
    // original, buggy behavior), only the first word of a multi-word
    // message ever decoded on the receiving end; later words' spans were
    // silently ignored. hiddenMessageSessionWords holds the plain words
    // committed so far in the current message; hiddenMessageLastEncodedLength
    // is how many UTF-16 units of encoded text are currently sitting in the
    // field so the next commit can delete exactly that much before
    // re-inserting the updated encoding — see commitHiddenMessageSession().
    private val hiddenMessageSessionWords = mutableListOf<String>()
    private var hiddenMessageLastEncodedLength = 0
    // Mix mode: when true, space/enter converts the typed word to Sinhala
    // (same as pure "si"); when false (default), it commits the raw typed
    // Latin text as-is unless the user picked a suggestion.
    private var cachedMixAutoSinhala = false

    // FIX #2: Single reusable SpellCheckerSession — created once, reused across
    // keystrokes. Previous code created a new session per keystroke, leaking OS
    // resources and causing memory growth over time.
    private var spellCheckerSession: android.view.textservice.SpellCheckerSession? = null

    // Tracks the raw Latin buffer last sent to the spell checker from mix
    // mode, so the async onGetSuggestions callback above knows what it's
    // answering (mix mode reuses wordBuffer, not englishBuffer, for typing).
    private var mixEnglishQuery: String = ""

    // BUG FIX: mixEnglishQuery alone isn't enough to tell replies apart —
    // it's overwritten on every keystroke, so if a fast typist fires two
    // spell-check requests before the first reply arrives, and the buffer
    // later returns to a value equal to the *older* request's query (e.g.
    // typing then backspacing back to the same text), the stale reply could
    // pass the "wordBuffer.toString() == raw" check and get applied even
    // though a newer, still-pending request is what should actually answer
    // for that text. A monotonically increasing token disambiguates: only
    // the reply matching the most recently issued request is ever applied.
    private var mixEnglishRequestId: Long = 0

    // BUG FIX (suggestions sometimes stop updating in pure English mode):
    // same race as mixEnglishRequestId above, but for the "en" branch of
    // onGetSuggestions. getSuggestions() is fired on every keystroke
    // (updateSuggestions' else-branch) and its replies are NOT guaranteed
    // to arrive in the order they were sent — a fast typist can have an
    // older, shorter-prefix query's reply land after a newer one's. The
    // English branch used to just re-read englishBuffer.toString() live at
    // callback time with no check that the reply actually belongs to that
    // text, so a late-arriving stale reply could silently overwrite
    // suggestions.value with results for a word already left behind,
    // making the bar look frozen/wrong until the next full keyboard
    // restart reset all the buffers and cleared the in-flight race.
    // englishQuery holds the exact word most recently sent to
    // getSuggestions() for pure English mode, since SuggestionsInfo doesn't
    // echo the original query text back to onGetSuggestions — set right
    // before every getSuggestions() call in updateSuggestions' else-branch,
    // checked against englishBuffer's live content in the callback above.
    private var englishQuery: String = ""

    // Holds the Sinhala/transliteration side of the current suggestion list
    // separately from the async English (mix mode) results, so the two
    // async sources (Room personal-dictionary lookup + spell-checker) can
    // each update their own half and be recombined, instead of one write
    // clobbering whatever the other already placed into suggestions.value —
    // previously the mix-mode spell-checker callback did
    // `suggestions.value = (suggestions.value + englishWords)...`, which
    // silently ate the other source's results whenever it ran first.
    private var mixSinhalaSuggestions: List<String> = emptyList()
    private var mixEnglishSuggestions: List<String> = emptyList()

    /** Recombines the two mix-mode suggestion sources into a single deduped list. */
    private fun recomputeMixSuggestions() {
        suggestions.value = (mixSinhalaSuggestions + mixEnglishSuggestions).distinct().take(6)
    }

    /**
     * Clears the suggestion strip AND the mix-mode buckets behind it, and
     * invalidates any in-flight mix English request. Use this instead of
     * `suggestions.value = emptyList()` directly at any point where typing
     * has moved on (word committed, buffer cleared, field/language
     * switched, etc.) — BUG FIX: previously only suggestions.value itself
     * was cleared at these sites, leaving mixSinhalaSuggestions /
     * mixEnglishSuggestions holding stale data that a subsequent
     * recomputeMixSuggestions() call (e.g. a late-arriving async reply
     * that still passes its own staleness checks) could resurrect into a
     * suggestion for the wrong word.
     */
    private fun clearSuggestions() {
        emailChipShowing = false
        suggestions.value = emptyList()
        mixSinhalaSuggestions = emptyList()
        mixEnglishSuggestions = emptyList()
        mixEnglishQuery = ""
        mixEnglishRequestId += 1
        // BUG FIX: also invalidate any in-flight pure-English request the
        // same way — otherwise a late reply for a word the user has since
        // moved past could still match englishBuffer's live content by
        // coincidence (e.g. backspaced back to the same text) and get
        // wrongly applied. Blanking it here means it can only ever match
        // again once a genuinely new request sets it.
        englishQuery = ""
    }

    // Tracks where WE expect the cursor to be after our own edits (typing,
    // backspace, committing a suggestion, etc.) — see onUpdateSelection.
    // -1 means "unknown / just switched fields", which suppresses the first
    // check after onStartInputView so that call doesn't spuriously look like
    // an external cursor jump.
    private var expectedCursorPosition = -1

    // BUG FIX (type-then-instantly-erase): syncExpectedCursorPosition() used
    // to read the cursor back via ic.getExtractedText() *synchronously*,
    // right after sending setComposingText()/commitText(). But many editors
    // (WebViews, some messaging apps, some custom EditTexts) don't apply a
    // composing edit and report it back through getExtractedText()
    // synchronously — the real update arrives later, asynchronously, as its
    // own onUpdateSelection() callback. That race meant
    // getExtractedText() sometimes still reflected the *pre-edit* cursor
    // position at the moment we read it, so expectedCursorPosition got set
    // to a stale value. When the real onUpdateSelection() for our own edit
    // then arrived with the correct (different) newSelEnd, it no longer
    // matched expectedCursorPosition, so the edit was misclassified as an
    // "external" cursor jump — and the composing text we'd just set was
    // immediately finished/cleared. Net effect: a letter appears for an
    // instant and then vanishes.
    //
    // Fix: instead of trying to predict/read back the resulting position
    // ourselves, just count how many onUpdateSelection() calls we're
    // expecting as a direct result of edits we made. Every call to
    // syncExpectedCursorPosition() increments this; every onUpdateSelection()
    // callback consumes one (if any are pending) before deciding whether a
    // move looks external. This is race-proof because it doesn't depend on
    // reading the cursor position back at all — only on our own edit having
    // been sent before the resulting callback fires, which is guaranteed by
    // InputConnection ordering.
    private var pendingSelfEdits = 0
    // When the last self-edit was sent. A self-edit's onUpdateSelection echo
    // normally arrives within a few ms, but editors send NO callback at all
    // when an edit leaves the selection unchanged (or coalesce several edits
    // into one). pendingSelfEdits then stays > 0 forever and silently
    // swallows the user's NEXT real tap (no reseed, no suggestions). A stale
    // count is detected by age and dropped.
    private var lastSelfEditUptimeMs = 0L
    private val STALE_SELF_EDIT_MS = 350L

    override fun onEvaluateFullscreenMode(): Boolean = false

    // REQUIRED companion to the MATCH_PARENT window-height experiment
    // above (see the comment on composeView.layoutParams in
    // onCreateInputView). A MATCH_PARENT-height IME window covers the
    // WHOLE screen from Android's perspective, not just the visible
    // keyboard strip at the bottom — without telling Android which part
    // of that window is actually "the keyboard", the host app (WhatsApp)
    // would stop receiving touches on its own content above the keyboard,
    // because our now-full-screen window would intercept them first. This
    // did not need to exist before because a WRAP_CONTENT-height window
    // was automatically only as tall as its content, so Android already
    // knew its bounds equalled the visible keyboard. onComputeInsets is
    // the API InputMethodService expects apps to use for exactly this:
    // it reports where the actual usable/touchable IME content starts,
    // measured from the top of our window.
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val windowHeight = window?.window?.decorView?.height ?: 0
        // contentTopInsets / visibleTopInsets are both measured as an
        // absolute Y coordinate within our window, not a height — so we
        // need "window height minus the keyboard's own measured height",
        // not the keyboard's height by itself. If the compose content
        // hasn't been measured yet (e.g. very first frame, or hidden via
        // hostWindowFocused), fall back to reporting the full window as
        // content, matching the platform default so nothing regresses
        // before our first layout pass / while content is intentionally
        // blank.
        // Same approach as AOSP LatinIME: content/visible insets tell the host
        // app how much to shrink/pan (must be exact, or an extra gap appears
        // above the keyboard), while an explicit touchable REGION decides
        // what the keyboard window receives touches for.
        val measuredTop = if (keyboardContentTopPx >= 0) keyboardContentTopPx else -1
        val formulaTop = if (keyboardContentHeightPx > 0) {
            (windowHeight - keyboardContentHeightPx).coerceAtLeast(0)
        } else {
            -1
        }
        // Exact value for the host app's resize (no extra gap).
        val keyboardTop = when {
            measuredTop >= 0 -> measuredTop
            formulaTop >= 0 -> formulaTop
            else -> 0
        }
        // Touch region starts at the HIGHER of the two estimates so no key
        // can ever fall outside it (Android 15 / OEM edge-to-edge builds).
        val touchTop = when {
            measuredTop >= 0 && formulaTop >= 0 -> minOf(measuredTop, formulaTop)
            else -> keyboardTop
        }
        outInsets.contentTopInsets = keyboardTop
        outInsets.visibleTopInsets = keyboardTop
        val windowWidth = window?.window?.decorView?.width ?: 0
        if (windowWidth > 0 && windowHeight > 0) {
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.set(0, touchTop, windowWidth, windowHeight)
        } else {
            // Window not laid out yet: never leave an empty touch region.
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_FRAME
        }
    }

    override fun onCreate() {
        super.onCreate()
        lifecycleOwner = ImeLifecycleOwner()
        lifecycleOwner.performRestore()
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        // Set ViewTree owners on the IME window's decorView so that Compose can
        // find them when onAttachedToWindow fires. The IME window exists from
        // onCreate onward, so this is the correct and earliest possible place.
        // Setting on decorView propagates to all children via the view tag system.
        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(lifecycleOwner)
            decor.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            decor.setViewTreeViewModelStoreOwner(lifecycleOwner)
        }
        prefs = PreferencesManager(this)
        wordRepo = WordRepository(this)
        statsRepo = com.sinkeyboard.data.TypingStatsRepository(this)
        clipRepo = ClipRepository(this)
        stickerRepo = com.sinkeyboard.data.sticker.StickerRepository(this)
        shortcutRepo = com.sinkeyboard.data.shortcut.ShortcutRepository(this)
        registerClipboardListener()

        // Loads the bundled base word lists (common English/Sinhala
        // vocabulary — see DictionarySeeder) into the personal dictionary
        // once, mainly so gesture typing (GestureWordMatcher) has a real
        // vocabulary to match against from a fresh install rather than
        // just whatever's been typed so far. Runs off the main thread and
        // is a near-instant no-op on every subsequent start (see
        // DictionarySeeder.seedIfNeeded's version check), so it's safe to
        // fire-and-forget here rather than gating keyboard startup on it.
        serviceScope.launch { wordRepo.seedBaseDictionaryIfNeeded() }
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try { clipRepo.moveExistingHiddenClips() } catch (e: Exception) { /* non-critical */ }
        }

        // Warm-up: the first keystroke used to pay for building the Sinhala
        // candidate/transliteration tables and opening the word database on
        // the main thread (the small lag when you start typing, and slow
        // first suggestions). Do that work once, in the background, now.
        serviceScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            try {
                SinhalaTransliterator.transliterate("kohoma")
                com.sinkeyboard.keyboard.SinhalaCandidateMap.candidatesFor("ka")
                com.sinkeyboard.keyboard.SinhalaVariants.generate("kohoma")
                wordRepo.suggestionsFor("ක", "si", 1)
                wordRepo.suggestionsFor("he", "en", 1)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SinKey", "warm-up failed", e)
            }
        }

        // BUG FIX (keyboard sometimes never appears): this used to be
        // `runBlocking { prefs.defaultLanguage.first() }` — a synchronous
        // DataStore disk read on the main thread, during onCreate(), which
        // is exactly when the system is waiting on this service to finish
        // initializing before it can show the IME window. DataStore's
        // first read after process start is not always fast (cold page
        // cache, device under load, first-run file creation) — when it's
        // slow, this blocks the whole IME window setup and can make the
        // system give up on showing the keyboard in time, or show it only
        // after a visible stall. currentLanguage already has a safe
        // default ("mix", set at field declaration), so it's fine to load
        // the real stored value asynchronously and let the UI update the
        // moment it arrives, same as every other cached pref below.
        serviceScope.launch {
            prefs.defaultLanguage.collect { currentLanguage.value = it }
        }

        // FIX #1 + #3: Keep feedback prefs cached in memory; update asynchronously
        // whenever the user changes them in Settings. No blocking reads on key taps.
        serviceScope.launch {
            prefs.keyVibrateEnabled.collect { cachedVibrateEnabled = it }
        }
        serviceScope.launch {
            prefs.keyVibrationMs.collect { cachedVibrationMs = it.toLong().coerceIn(1L, 50L) }
        }
        serviceScope.launch {
            prefs.keySoundEnabled.collect { cachedSoundEnabled = it }
        }
        serviceScope.launch {
            prefs.keyboardFont.collect { cachedFancyTextStyle = com.sinkeyboard.data.FancyTextStyle.fromKey(it) }
        }
        serviceScope.launch {
            prefs.decorationEnabled.collect { cachedDecorationEnabled = it }
        }
        serviceScope.launch {
            prefs.decorationStyle.collect { cachedDecorationStyle = com.sinkeyboard.keyboard.DecorationStyle.fromKey(it) }
        }
        serviceScope.launch {
            prefs.decorationVaryStyles.collect { cachedDecorationVaryStyles = it }
        }
        serviceScope.launch {
            prefs.hiddenMessageEnabled.collect {
                // Toggling off mid-message means whatever comes next is
                // ordinary plain text, not a continuation of the hidden
                // sentence — reset so a later toggle-back-on starts a fresh
                // session instead of silently resuming a stale one (which
                // would also desync hiddenMessageLastEncodedLength from
                // whatever plain text got typed while the feature was off).
                if (!it && cachedHiddenMessagePref) resetHiddenMessageSession()
                cachedHiddenMessagePref = it
            }
        }
        serviceScope.launch {
            prefs.mixAutoSinhala.collect { cachedMixAutoSinhala = it }
        }
        serviceScope.launch {
            prefs.incognitoEnabled.collect { cachedIncognitoPref = it }
        }
        serviceScope.launch {
            prefs.profileEmail.collect { cachedSavedEmail = it }
        }
        serviceScope.launch { prefs.statusSaverEnabled.collect { cachedStatusSaverEnabled = it } }
        serviceScope.launch { prefs.statusTreeWa.collect { cachedStatusTreeWa = it } }
        serviceScope.launch { prefs.statusTreeBiz.collect { cachedStatusTreeBiz = it } }
        serviceScope.launch {
            prefs.quickTextEnabled.collect { cachedQuickTextPref = it }
        }
        // Keeps shortcutCache in sync with Settings > Quick text — every
        // add/edit/delete there re-emits the full list here, so a shortcut
        // just added takes effect on the very next keystroke without
        // needing the IME to restart.
        serviceScope.launch {
            shortcutRepo.all.collect { list ->
                shortcutCache = list.associate { it.shortcut to it.expansion }
            }
        }

        // FIX #2: Create spell-checker session once for the lifetime of the service.
        initSpellCheckerSession()

        initEmojiCompat()
    }

    private fun initEmojiCompat() {
        if (runCatching { EmojiCompat.get() }.isSuccess) return
        try {
            val config = BundledEmojiCompatConfig(this)
                .setReplaceAll(true)
                .registerInitCallback(object : EmojiCompat.InitCallback() {
                    override fun onInitialized() {
                        android.util.Log.i("SinKey", "EmojiCompat (bundled) initialized")
                    }
                    override fun onFailed(throwable: Throwable?) {
                        android.util.Log.w("SinKey", "EmojiCompat init failed", throwable)
                    }
                })
            EmojiCompat.init(config)
        } catch (e: Exception) {
            android.util.Log.w("SinKey", "EmojiCompat init exception", e)
        }
    }

    /**
     * Records every text copied anywhere on the device (not just inside
     * SinKey) into the persistent clipboard history, so TOOL_CLIPBOARD can
     * show more than "whatever is on the clipboard right now". Fires
     * immediately when registered if a clip already exists, and again on
     * every subsequent copy for the lifetime of the service.
     */
    private fun registerClipboardListener() {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return
        val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this)?.toString()
                if (!text.isNullOrBlank()) {
                    // "Hidden message" — only decode-and-reveal when the
                    // user has the feature toggled on themselves; someone
                    // without it enabled just sees the ordinary visible
                    // pattern text as plain clipboard content, same as
                    // anyone without this keyboard at all.
                    if (cachedHiddenMessageEnabled && com.sinkeyboard.keyboard.ZeroWidthEncoder.containsEncoded(text)) {
                        val decoded = com.sinkeyboard.keyboard.ZeroWidthEncoder.decode(text)
                        if (!decoded.isNullOrEmpty()) {
                            hiddenMessageDecodedText.value = decoded
                        }
                    }
                    // Incognito: don't add this copy to clipboard history or
                    // learn any words out of it. The hidden-message decode
                    // above still runs regardless — that's a read of what's
                    // already on the clipboard, not a new write to storage,
                    // so it isn't something Incognito needs to suppress.
                    // Items the source app flags as sensitive (password managers,
                    // OTP/banking apps; Android 13+) are never recorded, shown
                    // in the copy preview or learned from.
                    val isSensitiveClip = try {
                        clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
                    } catch (e: Exception) { false }
                    if (!cachedIncognitoEnabled && !isSensitiveClip) {
                        serviceScope.launch { clipRepo.record(text) }
                        learnWordsFromClipboard(text)
                        // Hidden message ON: never show the copy-preview
                        // strip, even for an ordinary (non-encoded) copy.
                        // The whole point of that toggle is discretion —
                        // a strip flashing the just-copied text over the
                        // keyboard defeats that regardless of whether
                        // this particular copy happens to be encoded.
                        if (!cachedHiddenMessageEnabled) {
                            showCopyPreview(text)
                        }
                    }
                }
            }
        }
        clipboard.addPrimaryClipChangedListener(listener)
        clipboardListener = listener
    }

    /**
     * Shows the "just copied" preview strip (justCopiedText) with [text]
     * and (re)starts its auto-hide timer. Called on every new copy — if
     * the strip is already showing from an earlier copy, the previous
     * timer is cancelled so the new copy gets its own full
     * COPY_PREVIEW_TIMEOUT_MS window rather than possibly being hidden
     * almost immediately by the old timer still running.
     */
    // ── "Download this status" ───────────────────────────────────────────────
    /**
     * WhatsApp uses the same kind of text box for chats, search, etc., so the
     * package name alone is not enough. The status reply box has a recognisable
     * EditorInfo "fingerprint" (the same one the Desh Keyboard status saver uses):
     * plain text field, no hint, auto-correct and no-suggestions flags off,
     * IME_FLAG_NO_FULLSCREEN off, IME action not SEARCH/PREVIOUS, portrait.
     * Chat boxes, search boxes etc. differ in at least one of these.
     */
    private fun isStatusReplyField(info: EditorInfo?): Boolean {
        if (info == null) return false
        val type = info.inputType
        val ime = info.imeOptions
        val hint = info.hintText?.toString()?.trim().orEmpty()
        val portrait = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val ok = portrait &&
            type != 0 &&
            (type and android.text.InputType.TYPE_MASK_CLASS) == android.text.InputType.TYPE_CLASS_TEXT &&
            (ime and 3) != 3 &&
            (type and android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT) == 0 &&
            (type and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) == 0 &&
            (ime and EditorInfo.IME_FLAG_NO_FULLSCREEN) == 0 &&
            hint.isEmpty()
        android.util.Log.d(
            "SinKeyStatus",
            "statusReply=$ok type=0x${Integer.toHexString(type)} ime=0x${Integer.toHexString(ime)} hint='$hint' portrait=$portrait"
        )
        return ok
    }

    private fun maybeOfferStatus(info: EditorInfo?) {
        val pkg = info?.packageName
        val isWa = pkg == com.sinkeyboard.data.status.StatusSaver.PKG_WHATSAPP
        val isBiz = pkg == com.sinkeyboard.data.status.StatusSaver.PKG_BUSINESS
        if (!(isWa || isBiz) ||
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
            secureInput ||
            !isStatusReplyField(info)
        ) {
            hideStatusOffer()
            return
        }
        statusOfferJob?.cancel()
        statusOfferJob = serviceScope.launch {
            // Read the settings fresh: the cached copies are filled by background
            // collectors and can still be empty right after the keyboard process starts.
            val enabled = prefs.statusSaverEnabled.first()
            val tree = if (isWa) prefs.statusTreeWa.first() else prefs.statusTreeBiz.first()
            if (!enabled || tree.isBlank()) {
                statusOffer.value = null
                return@launch
            }
            // The next status in a row is often still downloading when you tap Reply,
            // so keep looking for ~30 s and swap the card to the newest unhandled one.
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
            while (true) {
                val now = System.currentTimeMillis()
                val offer = com.sinkeyboard.data.status.StatusSaver.newestRecent(
                    this@SinKeyInputMethodService, tree,
                    skip = { key ->
                        key in handledStatusKeys ||
                            (statusFirstShown[key]?.let { now - it > STATUS_RESHOW_WINDOW_MS } == true)
                    }
                )
                val showing = statusOffer.value
                if (offer != null && showing?.offer?.key != offer.key && showing?.phase != 1 && showing?.phase != 2) {
                    val thumb = com.sinkeyboard.data.status.StatusSaver.thumbnail(this@SinKeyInputMethodService, offer)
                    statusFirstShown.getOrPut(offer.key) { now }
                    statusOffer.value = com.sinkeyboard.data.status.StatusSaver.OfferUi(offer, thumb, 0)
                    statusHideJob?.cancel()
                    statusHideJob = serviceScope.launch {
                        delay(COPY_PREVIEW_TIMEOUT_MS)
                        if (statusOffer.value?.phase != 1) statusOffer.value = null
                    }
                }
                if (android.os.SystemClock.elapsedRealtime() >= deadline) break
                delay(1000)
            }
        }
    }

    private fun hideStatusOffer() {
        statusOfferJob?.cancel()
        statusHideJob?.cancel()
        statusOffer.value = null
    }

    /** X on the card: never offer this exact status again. */
    private fun dismissStatusOffer() {
        statusOffer.value?.let { handledStatusKeys.add(it.offer.key) }
        hideStatusOffer()
    }

    private fun saveStatusOffer() {
        val ui = statusOffer.value ?: return
        if (ui.phase == 1 || ui.phase == 2) return
        statusOffer.value = ui.copy(phase = 1)
        serviceScope.launch {
            val ok = com.sinkeyboard.data.status.StatusSaver.saveToGallery(this@SinKeyInputMethodService, ui.offer)
            if (statusOffer.value?.offer?.key == ui.offer.key) {
                statusOffer.value = statusOffer.value?.copy(phase = if (ok) 2 else 3)
            }
            if (ok) handledStatusKeys.add(ui.offer.key)
            android.widget.Toast.makeText(
                this@SinKeyInputMethodService,
                if (ok) "Saved to gallery" else "Couldn't save this status",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            delay(if (ok) 1500L else 2000L)
            if (statusOffer.value?.offer?.key == ui.offer.key) {
                statusOffer.value = if (ok) null else statusOffer.value?.copy(phase = 0)
            }
        }
    }

    private fun showCopyPreview(text: String) {
        justCopiedText.value = text
        copyPreviewHideJob?.cancel()
        copyPreviewHideJob = serviceScope.launch {
            delay(COPY_PREVIEW_TIMEOUT_MS)
            justCopiedText.value = null
        }
    }

    /** Dismisses the copy-preview strip immediately — explicit close (X) or after paste. */
    private fun hideCopyPreview() {
        copyPreviewHideJob?.cancel()
        copyPreviewHideJob = null
        justCopiedText.value = null
    }

    /**
     * Feeds real words the user copied anywhere on the device — not just
     * text typed through this keyboard — into the same personal dictionary
     * ordinary typing builds, so those words start showing up as
     * suggestions the next time their prefix is typed. This is the practical
     * substitute for reading the device's actual search/browsing/message
     * history, which a third-party keyboard has no permission to access at
     * all (Android's sandboxing has no exception for keyboard apps) —
     * clipboard content is the one cross-app source of "words the user
     * cares about" this app can legitimately see.
     *
     * Deliberately calls wordRepo.learn() directly per word instead of
     * routing through learnWord() (used for actually-typed words): learnWord
     * also updates lastCommittedWord/lastCommittedLanguage for next-word
     * bigram prediction, which must only reflect the live typing flow, not
     * a block of pasted text that has no relationship to whatever the user
     * types next.
     *
     * Deliberately conservative about what counts as a "word" worth
     * learning — clipboard content is far noisier than typed text (whole
     * paragraphs, URLs, code, phone numbers, receipts, OTP codes, etc.), so
     * this only learns short, clean, letters-only tokens, capped per copy so
     * one big paste can't flood the dictionary with junk in a single event.
     */
    private fun learnWordsFromClipboard(text: String) {
        // Skip anything link/code/structured-data-shaped outright rather
        // than trying to salvage individual words out of it — a URL's path
        // segments or a JSON blob's keys aren't real vocabulary.
        if (text.contains("://") || text.contains("@") ||
            text.contains("{") || text.contains("<")
        ) return
        // A long paste is much more likely to be an article/message body
        // than a short list of words worth learning individually; a real
        // "I copied a couple of words" case is comfortably under this.
        if (text.length > 300) return

        val tokens = text.split(Regex("[\\s,.;:!?\"'()\\[\\]{}/\\\\|]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_CLIPBOARD_WORDS_PER_COPY)

        if (tokens.isEmpty()) return

        serviceScope.launch {
            for (token in tokens) {
                val language = detectWordScript(token) ?: continue
                wordRepo.learn(token, language)
            }
        }
    }

    /**
     * Classifies [word] as "si" (Sinhala), "en" (Latin), or null (neither —
     * e.g. a number, emoji, or mixed-script token, none of which are useful
     * dictionary entries). Checked by Unicode block rather than by reusing
     * isSinhalaTyping()/currentLanguage, since those describe which script
     * the keyboard is *currently configured to type in* — completely
     * unrelated to what script a piece of copied text happens to be in.
     */
    private fun detectWordScript(word: String): String? {
        if (word.length > 40 || word.length < 2) return null
        var sinhalaCount = 0
        var latinCount = 0
        for (ch in word) {
            when {
                ch.code in 0x0D80..0x0DFF -> sinhalaCount++
                ch.isLetter() && ch.code < 0x0250 -> latinCount++ // Basic Latin + Latin-1 Supplement + Latin Extended-A/B letters
                ch.isLetter() -> return null // some other script — not one we suggest in
                ch.isDigit() -> return null  // e.g. "2024", order numbers — not vocabulary
            }
        }
        return when {
            sinhalaCount > 0 && latinCount == 0 -> "si"
            latinCount > 0 && sinhalaCount == 0 -> "en"
            else -> null // mixed script or no letters at all
        }
    }

    // Tracks the most recent pure-English spell-check verdict for
    // englishBuffer's current word — set in initSpellCheckerSession's
    // onGetSuggestions, read by maybeAutocorrectAndCommitSpace() at SPACE.
    // null means "no verdict yet for the current word" (spell checker
    // hasn't replied, or its reply was for a since-changed word) — treated
    // as "don't autocorrect", since acting on a stale or missing verdict
    // risks correcting the wrong word entirely.
    private var lastSpellCheckVerdict: SpellCheckVerdict? = null

    /**
     * [typedWord] is the word this verdict is *for* — guards against a slow
     * async reply landing after englishBuffer has moved on to a different
     * word (same staleness concern as elsewhere in this file, e.g.
     * fetchNextWordSuggestions). [looksLikeTypo] mirrors the spell
     * checker's own RESULT_ATTR_LOOKS_LIKE_TYPO flag — autocorrect only
     * acts when the platform's own spell checker, not just our heuristics,
     * considers the word wrong. [topCorrection] is its first suggested
     * replacement, if any.
     */
    private data class SpellCheckVerdict(
        val typedWord: String,
        val looksLikeTypo: Boolean,
        val topCorrection: String?
    )

    // BUG FIX (suggestions sometimes never work): initSpellCheckerSession()
    // used to run exactly once, from onCreate(), with no retry. If it
    // failed at that moment — TextServicesManager not yet ready this early
    // in process startup, the system's spell-checker service not bound
    // yet, or newSpellCheckerSession() throwing/returning a session that
    // silently never delivers a callback because the underlying service
    // connection raced with our own service's init — spellCheckerSession
    // stayed null (or dead) for the entire remaining lifetime of this IME
    // process, which Android can keep alive for hours. English suggestions
    // and English-mode autocorrect both depend entirely on this session
    // (see updateSuggestions' else-branch and fetchEnglishSuggestionsForMix),
    // so that one failed attempt silently broke suggestions until the user
    // happened to restart the app/device. This count lets a handful of
    // retry points below re-attempt initialization instead of accepting a
    // single cold-start failure as permanent.
    private var spellCheckerInitAttempts = 0
    private val MAX_SPELL_CHECKER_INIT_ATTEMPTS = 3

    // FIX #2: Single SpellCheckerSession created once and reused (now with
    // retry — see field comment on spellCheckerInitAttempts above).
    private fun initSpellCheckerSession() {
        if (spellCheckerSession != null) return
        spellCheckerInitAttempts++
        val tsm = getSystemService(android.view.textservice.TextServicesManager::class.java)
            ?: return
        try {
            spellCheckerSession = tsm.newSpellCheckerSession(
                null,
                java.util.Locale.ENGLISH,
                object : android.view.textservice.SpellCheckerSession.SpellCheckerSessionListener {
                    override fun onGetSuggestions(results: Array<out android.view.textservice.SuggestionsInfo>?) {
                        // Pure English mode: ("en") — this callback owns the whole
                        // suggestion bar keyed off englishBuffer, as before.
                        if (currentLanguage.value == "en") {
                            // BUG FIX: getSuggestions() replies are NOT
                            // guaranteed to arrive in the order they were
                            // sent. Every request updates englishQuery to the
                            // word it was issued for; this callback has no
                            // way to know which request it's a reply to, so
                            // instead it only trusts the CURRENT englishQuery
                            // (the most recently issued request's word) —
                            // if that still matches what's live in
                            // englishBuffer right now, apply the results;
                            // any older, slower reply either won't match
                            // englishQuery by the time it lands (a newer
                            // request already overwrote it) or, if it
                            // spuriously does, is indistinguishable from a
                            // fresh correct reply and is safe to apply.
                            // Without this, an out-of-order reply for an old
                            // prefix landing after a newer request was
                            // already fired could silently overwrite
                            // suggestions.value with stale/wrong results,
                            // making the suggestion bar appear frozen or
                            // wrong mid-typing.
                            val raw = englishQuery
                            if (raw.isEmpty()) return
                            if (englishBuffer.toString() != raw) return
                            val words = mutableListOf<String>()
                            words.add(raw)
                            var looksLikeTypo = false
                            var topCorrection: String? = null
                            results?.forEach { info ->
                                if (info.suggestionsCount > 0) {
                                    looksLikeTypo = (info.suggestionsAttributes and
                                        android.view.textservice.SuggestionsInfo.RESULT_ATTR_LOOKS_LIKE_TYPO) != 0
                                }
                                for (i in 0 until info.suggestionsCount) {
                                    val s = info.getSuggestionAt(i)
                                    if (topCorrection == null && s != raw) topCorrection = s
                                    if (s != raw && words.size < 5) words.add(s)
                                }
                            }
                            suggestions.value = words
                            lastSpellCheckVerdict = SpellCheckVerdict(raw, looksLikeTypo, topCorrection)
                            return
                        }

                        // Mix mode: this callback is answering the extra English-side
                        // lookup fired from fetchEnglishSuggestionsForMix — merge its
                        // results into mixEnglishSuggestions and recombine with
                        // whatever the Sinhala side has separately, instead of
                        // clobbering suggestions.value wholesale. Bail out if the
                        // buffer has since moved on (cleared, or now a different
                        // word) — checked both by request id (guards against a
                        // stale in-flight reply whose query text happens to match
                        // the current buffer again, e.g. after a backspace-retype)
                        // and by the buffer content itself, so a slow async reply
                        // can never attach stale suggestions.
                        val raw = mixEnglishQuery
                        val requestId = mixEnglishRequestId
                        if (currentLanguage.value != "mix" || raw.isEmpty()) return
                        if (wordBuffer.toString() != raw) return
                        if (requestId != mixEnglishRequestId) return
                        val englishWords = mutableListOf<String>()
                        englishWords.add(raw)
                        results?.forEach { info ->
                            for (i in 0 until info.suggestionsCount) {
                                val s = info.getSuggestionAt(i)
                                if (s != raw && englishWords.size < 3) englishWords.add(s)
                            }
                        }
                        mixEnglishSuggestions = englishWords
                        recomputeMixSuggestions()
                    }
                    override fun onGetSentenceSuggestions(results: Array<out android.view.textservice.SentenceSuggestionsInfo>?) {}
                },
                false
            )
        } catch (e: Exception) {
            android.util.Log.w("SinKey", "SpellCheckerSession init failed", e)
        }
    }

    // The single ImeComposeView instance reused for the lifetime of the
    // service.
    // (ported from FlorisBoard's proven approach — see
    // FlorisImeService.onCreateInputView()): the previous approach here
    // tried to keep onCreateInputView() returning a normal View and then
    // patch around InputMethodService's own internal setInputView()/
    // mInputFrame add-remove machinery from the outside (decorView tag
    // checks, manually detaching stale parents in onWindowShown, etc).
    // That machinery is what actually owns the swap-in/swap-out of the
    // input view on every window show, and different OEM window managers
    // schedule that swap slightly differently — no amount of guessing at
    // "is the old view's parent stale yet" from outside could reliably
    // win that race on every device, which is why the double-keyboard bug
    // kept resurfacing after each attempted patch.
    //
    // FlorisBoard's approach sidesteps the race entirely instead of
    // trying to win it: onCreateInputView() returns null (disabling the
    // framework's default input view placement/swap logic altogether),
    // and the Compose root is added directly, once, as a plain child of
    // the IME window's own content ViewGroup (android.R.id.content) in
    // onCreate() equivalent (here: the first onCreateInputView() call).
    // Since the framework's setInputView()/mInputFrame swapping is never
    // invoked for our view at all, there is no framework-driven add/
    // remove sequence left to race with — the view is attached exactly
    // once for the service's whole lifetime and never re-attached, so two
    // live copies can never be composited together.
    private var imeComposeView: ImeComposeView? = null

    // The Compose UI itself, kept so the view can be rebuilt (see
    // ensureComposeViewAttached).
    private var composeContent: (@androidx.compose.runtime.Composable () -> Unit)? = null

    // True once the compose view has been detached from its window at least
    // once. Compose cancels the view's Recomposer on detach, so after that
    // the composition is dead (keyboard still drawn, but taps do nothing and
    // theme/state changes never apply) until the view is rebuilt.
    private var composeViewStale = false

    private fun watchComposeView(view: ImeComposeView) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                composeViewStale = true
            }
        })
    }

    // BUG FIX (WhatsApp-header-tap double/ghost keyboard): confirmed via
    // logcat instrumentation that onCreateInputView never re-fires and the
    // content ViewGroup's childCount stays constant (2) across this
    // transition — there is genuinely only ONE live keyboard view at all
    // times, so this was never a duplicate-attachment bug on our side.
    // Screen recording of the bug frame-by-frame showed the "second"
    // keyboard is a snapshot/screenshot of the outgoing chat screen (which
    // visually includes our docked keyboard) that WhatsApp's own Activity
    // transition animates off-screen when navigating to/from
    // ContactInfoActivity — Android's screenshot-transition machinery
    // captures whatever is currently composited on screen, including our
    // IME window, before our window has actually been torn down for this
    // transition. We cannot prevent WhatsApp from taking that screenshot,
    // but we CAN make sure our content is already blank at the moment it's
    // taken: this flag drives the composition to render nothing the instant
    // the *host app's* window loses focus, which happens at the START of
    // that transition — well before WhatsApp's screenshot is captured.
    // Driven from a View.OnWindowFocusChangeListener on the decorView
    // (attached in onCreateInputView below), NOT from onWindowShown/
    // onWindowHidden — those fire on OUR window's own show/hide, which for
    // a transient blip like this often lags behind or never fires at all,
    // since our window may never actually be told to hide for a same-app
    // Activity transition.
    private var hostWindowFocused = mutableStateOf(true)

    // Tracks the actual visible keyboard content's measured height in
    // pixels — NOT the same as imeComposeView's own height, which is now
    // MATCH_PARENT (full window height) as part of the FlorisBoard-style
    // window-sizing fix. onComputeInsets needs the real content height to
    // correctly report where the keyboard starts, so touches above it
    // reach the host app instead of being swallowed by our now-full-size
    // window. Updated via Modifier.onGloballyPositioned on the bottom-
    // aligned content Box in onCreateInputView below.
    @Volatile
    private var keyboardContentHeightPx = 0
    // Absolute Y of the keyboard's top edge inside the IME window, measured
    // directly (positionInWindow) so nav-bar/edge-to-edge offsets are included.
    private var keyboardContentTopPx = -1

    override fun onCreateInputView(): View? {
        android.util.Log.d("SinKeyDebug", "onCreateInputView called, imeComposeView is null? ${imeComposeView == null}")
        if (imeComposeView != null) {
            // FIX (keyboard icon shows but keyboard never opens until you
            // switch to another keyboard and back): the framework calls
            // initViews() on every configuration change (dark-mode switch,
            // rotation, font/display size, locale...), which REPLACES the
            // window's whole content view. Our compose view lived in the
            // old content, so it is silently orphaned while this field is
            // still non-null -> returning early here left the window blank
            // for the rest of the service's life. Re-attach it instead.
            ensureComposeViewAttached()
            return null
        }

        val composeBody: @androidx.compose.runtime.Composable () -> Unit = {
                val themeMode by prefs.themeMode.collectAsState(initial = com.sinkeyboard.data.ThemeMode.SYSTEM)
                val isDark = when (themeMode) {
                    com.sinkeyboard.data.ThemeMode.LIGHT  -> false
                    com.sinkeyboard.data.ThemeMode.DARK   -> true
                    com.sinkeyboard.data.ThemeMode.SYSTEM -> androidx.compose.foundation.isSystemInDarkTheme()
                }
                val keyboardHeight by prefs.keyboardHeight.collectAsState(initial = 0f)
                val keySpacing by prefs.keySpacing.collectAsState(initial = 2f)
                val keyFontScale by prefs.keyFontScale.collectAsState(initial = 2f)
                val bottomSpaceEnabled by prefs.bottomSpaceEnabled.collectAsState(initial = true)
                val bottomSpaceSize by prefs.bottomSpaceSize.collectAsState(initial = 0f)
                val showKeyBorders by prefs.showKeyBorders.collectAsState(initial = true)
                val sinhalaKeyHintsEnabled by prefs.sinhalaKeyHintsEnabled.collectAsState(initial = true)
                val swipeTypingEnabled by prefs.swipeTypingEnabled.collectAsState(initial = false)
                val smoothImeTransition by prefs.smoothImeTransition.collectAsState(initial = true)
                SinKeyTheme(themeMode = themeMode) {
                  // REMOVED: AnimatedVisibility-based "Smooth IME Transition".
                  //
                  // Every other keyboard app tested (FlorisBoard, and the
                  // user's confirmation that no other keyboard shows this
                  // bug) renders its content with a single, direct
                  // measure/layout pass — no AnimatedVisibility, no
                  // lookahead layout. This composable was the one piece of
                  // this app's rendering pipeline that had no equivalent
                  // anywhere else, and multiple other fix attempts (window
                  // attach/detach, onWindowShown/onWindowHidden logic, even
                  // toggling this feature's own animation curve off via
                  // smoothImeTransition=false) did not resolve the
                  // duplicate-keyboard bug — which pointed away from this
                  // composable, since disabling the animation curve alone
                  // didn't help.
                  //
                  // The detail that mattes: AnimatedVisibility always runs
                  // a two-pass "lookahead" measurement internally (as part
                  // of Compose's LookaheadScope machinery) to compute
                  // enter/exit transitions — this happens regardless of
                  // whether the enter/exit transition itself is
                  // EnterTransition.None/ExitTransition.None. Setting
                  // smoothImeTransition=false only swaps out the animation
                  // curve used *within* that lookahead pass; it does not
                  // remove the lookahead pass itself. If a recomposition of
                  // this subtree is triggered at the exact moment the host
                  // app (WhatsApp) is itself mid-transition — e.g. from a
                  // window-insets change, a configuration change, or simply
                  // one of the collectAsState() flows above re-emitting —
                  // Compose can commit two different measured layout
                  // positions for the same content across consecutive
                  // frames, both of which get drawn before the newer one
                  // fully replaces the older one on screen. That reads
                  // exactly as "duplicate keyboard" and is timing-dependent
                  // in a way that would explain why it reproduces
                  // specifically around WhatsApp's own header-tap
                  // navigation transition and nowhere else.
                  //
                  // Removing AnimatedVisibility entirely removes the
                  // lookahead pass entirely, not just the animation that
                  // played through it. KeyboardView now composes directly;
                  // there is only ever one measure/layout pass for this
                  // content, so there is nothing left that could commit two
                  // different layout positions for the same frame range.
                  //
                  // smoothImeTransition is intentionally left unused here
                  // rather than deleted outright, in case a non-
                  // AnimatedVisibility-based entrance effect (e.g. a plain
                  // Modifier.graphicsLayer { alpha = ... } animated by
                  // Animatable, which does NOT trigger a lookahead pass) is
                  // wanted back later.
                  run {
                    val focused by hostWindowFocused

                    // BUG FIX (WhatsApp-header-tap double/ghost keyboard):
                    // render nothing while the host app's window is
                    // unfocused. See hostWindowFocused field comment for
                    // the full mechanism. This means our content goes
                    // blank an instant before WhatsApp's own screenshot-
                    // transition captures the screen, so the "second"
                    // keyboard that transition animates away is blank —
                    // no visible duplicate. Content reappears the instant
                    // focus returns, which happens fast enough (same
                    // frame budget as any other keyboard show) that it
                    // reads as an ordinary keyboard show, not a flicker.
                    if (focused) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                    Box(
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val h = coords.size.height
                            val top = coords.positionInWindow().y.toInt()
                            if (h != keyboardContentHeightPx || top != keyboardContentTopPx) {
                                keyboardContentHeightPx = h
                                keyboardContentTopPx = top
                                // Re-run onComputeInsets with the new height so
                                // the touchable area never stays stale.
                                imeComposeView?.requestLayout()
                            }
                        }
                    ) {
                    KeyboardView(
                        currentLanguage = currentLanguage.value,
                        keyboardHeight = keyboardHeight,
                        keySpacing = keySpacing,
                        keyFontScale = keyFontScale,
                        bottomSpaceEnabled = bottomSpaceEnabled,
                        bottomSpaceSize = bottomSpaceSize,
                        showKeyBorders = showKeyBorders,
                        sinhalaKeyHintsEnabled = sinhalaKeyHintsEnabled,
                        isDark = isDark,
                        hiddenMessageDecodedText = hiddenMessageDecodedText.value,
                        onDismissHiddenMessageBanner = { hiddenMessageDecodedText.value = null },
                        justCopiedText = justCopiedText.value,
                        statusOffer = statusOffer.value,
                        onStatusSave = { saveStatusOffer() },
                        onStatusDismiss = { dismissStatusOffer() },
                        onDismissCopyPreview = { hideCopyPreview() },
                        onCopyPreviewPaste = { text ->
                            hideCopyPreview()
                            handleKey("PASTE_TEXT:$text")
                        },
                        onCopyPreviewExpand = {
                            hideCopyPreview()
                            boardStack.value = boardStack.value + Board.CLIPBOARD
                        },
                        suggestions = suggestions.value,
                        suggestionRefreshTick = suggestionRefreshTick.value,
                        autofillViews = inlineAutofillViews.value,
                        onSuggestionSelected = { word, idx -> if (isTranslateMode.value) handleTranslateSuggestion(word) else handleSuggestion(word, idx) },
                        autocorrectUndoWord = autocorrectUndo.value?.originalTyped,
                        onUndoAutocorrect = ::undoAutocorrect,
                        swipeTypingEnabled = swipeTypingEnabled,
                        onSwipeGesture = ::resolveGestureCandidates,
                        onGestureWordCommitted = ::commitGestureWord,
                        onKey = ::handleKey,
                        onOpenAppSettings = ::openAppSettingsFromKeyboard,
                        inputType = currentInputTypeState.value,
                        boardStack = boardStack.value,
                        onBoardStackChange = { boardStack.value = it },
                        shiftState = shiftState.value,
                        onShiftStateChange = { shiftState.value = it },
                        dismissedUpdateVersionCode = dismissedUpdateVersionCode.value,
                        onDismissedUpdateVersionCodeChange = { dismissedUpdateVersionCode.value = it },
                        onStickerSend = { filePath, mimeType -> onStickerSelected(filePath, mimeType) },
                        onPickStickerImage = { pickImageForSticker() },
                        pendingStickerImagePath = pendingStickerImagePath.value,
                        isTranslateMode = isTranslateMode.value,
                        onTranslateModeChange = { open -> if (open) openTranslateMode() else closeTranslateMode() },
                        translateSourceLang = translateSourceLang.value,
                        translateTargetLang = translateTargetLang.value,
                        onTranslateLanguagesSwapped = ::swapTranslateLanguages,
                        // BUG FIX (rewrite): this used to be
                        // translateSourceText — "what's been typed since
                        // the anchor point" — because the row was a
                        // read-only watch on the real field. Now the row
                        // IS the buffer (see the translate-state block's
                        // doc comment).
                        //
                        // BUG FIX: showing translateBuffer.value directly
                        // (the RAW keystrokes, e.g. "mama gedara") meant
                        // Sinhala/mix mode never appeared to transliterate
                        // in the row at all — it always looked like plain
                        // English no matter what was typed, since the raw
                        // buffer never gets converted. translateSourceText
                        // is the already-transliterated version (computed
                        // in requestTranslateBufferSync via
                        // transliterateTranslateBuffer, the same function
                        // that produces what's actually sent to the
                        // translate API) — showing that instead means the
                        // row now displays real Sinhala script as the user
                        // types, matching what normal typing looks like
                        // outside translate mode.
                        translateSourceText = translateSourceText.value,
                        // BUG FIX: previously the cursor position was never
                        // passed down into KeyboardView at all, so the row
                        // had no way to render it anywhere but the end of
                        // the text. Pass translateSourceCursorDisplay (the
                        // cursor position already converted into
                        // translateSourceText's coordinate space — see
                        // transliterateTranslateBufferWithCursor) rather
                        // than the raw translateCursorPos, since the two
                        // coordinate spaces disagree whenever Sinhala
                        // transliteration changes the text length.
                        translateSourceCursor = translateSourceCursorDisplay.value,
                        onTranslateSourceTextTapped = ::moveTranslateCursorTo,
                        translateResultText = translateResultText.value,
                        isTranslating = isTranslating.value,
                        // BUG FIX: resolve the enum to actual user-facing
                        // text here (the IME layer, which owns the state)
                        // rather than pushing the enum itself into
                        // KeyboardView.kt — keeps that file's translate
                        // row free of any dependency on this service's
                        // internal error-state type, just a plain string.
                        translateErrorMessage = when (translateErrorState.value) {
                            TranslateErrorState.NONE -> null
                            TranslateErrorState.NO_CONNECTION -> "No internet connection"
                            TranslateErrorState.SERVICE_ERROR -> "Translation failed. Try again."
                        },
                        onSaveImageSticker = { draft ->
                            saveEditedImageSticker(
                                imageScale = draft.imageScale,
                                imageOffsetXFraction = draft.imageOffsetXFraction,
                                imageOffsetYFraction = draft.imageOffsetYFraction,
                                shape = draft.shape,
                                text = draft.text,
                                textColor = draft.textColor,
                                textSizeFraction = draft.textSizeFraction,
                                textXFraction = draft.textXFraction,
                                textYFraction = draft.textYFraction,
                                fontTypeface = when (draft.fontStyle) {
                                    com.sinkeyboard.keyboard.StickerFontStyle.BOLD -> android.graphics.Typeface.DEFAULT_BOLD
                                    com.sinkeyboard.keyboard.StickerFontStyle.CLASSIC -> android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
                                    com.sinkeyboard.keyboard.StickerFontStyle.TYPEWRITER -> android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                                    com.sinkeyboard.keyboard.StickerFontStyle.HANDWRITTEN -> android.graphics.Typeface.create("cursive", android.graphics.Typeface.NORMAL)
                                    com.sinkeyboard.keyboard.StickerFontStyle.CLEAN -> android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL)
                                },
                                outlineEnabled = draft.outlineEnabled
                            )
                        }
                    )
                    }
                    }
                    }
                  }
                }
        }
        composeContent = composeBody
        val composeView = ImeComposeView(this, lifecycleOwner, composeBody)
        watchComposeView(composeView)

        // Owners must be installed on the decorView before the compose
        // view is attached, same as before (see onCreate()).
        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(lifecycleOwner)
            decor.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            decor.setViewTreeViewModelStoreOwner(lifecycleOwner)

            // See hostWindowFocused field comment above for why this is
            // driven from a raw window-focus listener rather than
            // onWindowShown/onWindowHidden. hasWindowFocus() here reflects
            // OUR IME window's focus state — which Android reliably flips
            // to false at the very start of a same-app Activity transition
            // (e.g. WhatsApp navigating to ContactInfoActivity and back),
            // even in cases where onWindowHidden/onWindowShown don't fire
            // for the transition at all because our window is never fully
            // torn down.
            decor.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
                android.util.Log.d("SinKeyDebug", "decor window focus changed: hasFocus=$hasFocus")
                hostWindowFocused.value = hasFocus
                if (!hasFocus) {
                    // FIX: never stay blank. If the "focus regained" callback
                    // is lost/late (OEM timing, or the listener being dropped
                    // when the window is re-attached), the keyboard used to
                    // stay invisible until the service was restarted.
                    decor.postDelayed({ hostWindowFocused.value = true }, 500L)
                }
            }
        }

        // EXPERIMENT (WhatsApp double-keyboard bug): switched from
        // WRAP_CONTENT height to MATCH_PARENT, matching FlorisBoard's
        // ImeRootView exactly (see ime/window/ImeRootView.kt in
        // FlorisBoard's source — LayoutParams(MATCH_PARENT, MATCH_PARENT)).
        // The user confirmed FlorisBoard does not reproduce this bug on
        // the same device performing the same WhatsApp header-tap/back
        // reproduction steps that reliably reproduce it here, and multiple
        // rounds of logcat-verified fixes targeting attach/detach and
        // render-visibility logic did not resolve it — narrowing the
        // remaining plausible cause to this one specific, deep
        // architectural difference: a window that Android auto-resizes
        // to wrap its content (this app, previously) is fundamentally a
        // different kind of window than one with fixed MATCH_PARENT
        // bounds that never resizes (FlorisBoard) from Android's
        // window-manager/compositor perspective, and WhatsApp's own
        // screen-transition screenshot machinery may treat/composite
        // those two cases differently. The keyboard's visual position and
        // size are unchanged for the user — KeyboardView is now wrapped
        // in a full-bounds Box that bottom-aligns it (see below) — only
        // the *window's own* layout params changed.
        composeView.layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        )
        val content = window?.window?.findViewById<ViewGroup>(android.R.id.content)
        android.util.Log.d("SinKeyDebug", "onCreateInputView: content childCount BEFORE addView = ${content?.childCount}")
        content?.addView(composeView)
        android.util.Log.d("SinKeyDebug", "onCreateInputView: content childCount AFTER addView = ${content?.childCount}")

        imeComposeView = composeView
        // null disables the framework's own input-view placement — see
        // the field comment on imeComposeView above for why.
        return null
    }

    // NOTE: no setInputView() override, and no attempt to intercept
    // Android's own input-frame add/remove sequence at all — see the
    // field comment on imeComposeView above. onCreateInputView() now
    // returns null and disables that machinery entirely, so there's
    // nothing left here to patch around.

    /**
     * Makes sure the (single, reused) compose view is a child of the IME
     * window's CURRENT content view. See the FIX note in onCreateInputView.
     */
    private fun ensureComposeViewAttached() {
        val view = imeComposeView ?: return
        val content = window?.window?.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (view.parent === content && !composeViewStale) return
        val body = composeContent ?: return
        android.util.Log.w("SinKeyDebug", "compose view orphaned/stale - rebuilding with a fresh composition")
        // Re-assert the ViewTree owners in case the decor was rebuilt.
        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(lifecycleOwner)
            decor.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            decor.setViewTreeViewModelStoreOwner(lifecycleOwner)
        }
        view.disposeComposition()
        (view.parent as? ViewGroup)?.removeView(view)
        // A brand-new view gets a brand-new Recomposer; re-adding the old
        // one would reuse the cancelled one and stay frozen.
        val fresh = ImeComposeView(this, lifecycleOwner, body)
        fresh.layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        )
        watchComposeView(fresh)
        content.addView(fresh)
        imeComposeView = fresh
        composeViewStale = false
    }

    override fun onWindowShown() {
        super.onWindowShown()
        ensureComposeViewAttached()
        android.util.Log.d("SinKeyDebug", "onWindowShown called, lifecycle state before = ${lifecycleOwner.lifecycle.currentState}, content childCount = ${window?.window?.findViewById<ViewGroup>(android.R.id.content)?.childCount}")
        // Unconditional, matching FlorisBoard's LifecycleInputMethodService
        // exactly. Earlier versions of this method tried to guard against
        // "redundant" resumes with decorView-tag checks and manual stale-
        // parent cleanup, reasoning that re-firing ON_RESUME on a view that
        // was already fully attached and composed was itself forcing an
        // extra recomposition/relayout pass that a race with the window
        // manager could turn into a visible duplicate frame. That guard
        // logic is what kept producing new variants of the same bug —
        // because the actual source of the duplicate-attachment race was
        // the framework's own setInputView() swap machinery, not this
        // lifecycle call. Now that onCreateInputView() returns null and
        // our view is attached exactly once directly to the window content
        // (never re-attached by the framework), simply firing ON_RESUME
        // every time onWindowShown() is called is safe and correct — it
        // only updates lifecycle-aware state (collectAsState flows, etc),
        // it does not touch view attachment at all.
        if (lifecycleOwner.lifecycle.currentState != Lifecycle.State.RESUMED) {
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        // BUG FIX (keyboard sometimes never appears), revised: only correct
        // a STUCK false, never write false here. hasWindowFocus() can
        // legitimately read false at this exact point even on a totally
        // normal show — focus is frequently granted a moment AFTER the
        // window is shown, not before — so forcing hostWindowFocused to
        // whatever hasWindowFocus() says right now risked blanking the
        // keyboard on every single show instead of just the rare stuck
        // case this was meant to fix. Only flip it back to true here; the
        // real OnWindowFocusChangeListener (registered once in
        // onCreateInputView) remains the sole source that can ever set it
        // false, exactly as before.
        if (!hostWindowFocused.value) {
            hostWindowFocused.value = true
        }
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        android.util.Log.d("SinKeyDebug", "onWindowHidden called, lifecycle state before = ${lifecycleOwner.lifecycle.currentState}")
        // Unconditional, matching FlorisBoard exactly — see onWindowShown
        // for why the earlier "only pause if resumed" guard is no longer
        // needed (and never was the actual fix for the duplicate-keyboard
        // bug; the framework's own view-swap machinery was).
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    }

    /**
     * Decides how careful to be in the field that just got focus. Mirrors what
     * mainstream keyboards do: password fields (and fields that ask for no
     * personalised learning) get no suggestions, no learning, no stats, no
     * clipboard/hidden-message features and plain Latin typing; email and URL
     * fields just type Latin.
     */
    private fun classifyInputField(info: EditorInfo?) {
        val type = info?.inputType ?: 0
        val cls = type and android.text.InputType.TYPE_MASK_CLASS
        val variation = type and android.text.InputType.TYPE_MASK_VARIATION
        val isTextClass = cls == android.text.InputType.TYPE_CLASS_TEXT
        val isPassword = (isTextClass && (
            variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) ||
            (cls == android.text.InputType.TYPE_CLASS_NUMBER &&
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val noLearning = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        val isEmailOrUri = isTextClass && (
            variation == android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_URI
            )
        secureInput = isPassword || noLearning
        latinOnlyInput = isPassword || isEmailOrUri
        noSuggestionsInput = isTextClass &&
            (type and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0

        // One-tap saved-email chip: only in an email-type field (or one whose
        // hint/label says "email"), when nothing has been typed there yet.
        val hint = ((info?.hintText ?: "").toString() + " " + (info?.label ?: "").toString()).lowercase()
        val looksLikeEmailField = isTextClass && (
            variation == android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
            ) || hint.contains("email") || hint.contains("e-mail")
        emailChipShowing = false
        if (looksLikeEmailField && !isPassword && !secureInput && cachedSavedEmail.isNotBlank()) {
            val ic = currentInputConnection
            val alreadyTyped = ic?.getTextBeforeCursor(1, 0)?.isNotEmpty() == true ||
                ic?.getTextAfterCursor(1, 0)?.isNotEmpty() == true
            if (!alreadyTyped) {
                emailChipShowing = true
                suggestions.value = listOf(cachedSavedEmail)
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        ensureComposeViewAttached()
        if (lifecycleOwner.lifecycle.currentState != Lifecycle.State.RESUMED) {
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        android.util.Log.d("SinKeyDebug", "onStartInputView called, restarting=$restarting, packageName=${info?.packageName}")
        // lifecycle ON_RESUME is driven by onWindowShown()

        // BUG FIX (keyboard sometimes never appears): hostWindowFocused is
        // otherwise ONLY ever written by the decorView's
        // OnWindowFocusChangeListener (registered once, in
        // onCreateInputView). If that listener's last delivered value
        // before this show was `false` — e.g. the host app's window was
        // transiently unfocused right as the keyboard was being dismissed
        // last time, or the callback simply never fired for a particular
        // OEM's window-manager timing — hostWindowFocused stays stuck
        // false forever afterward, since nothing else ever corrects it.
        // With focused=false, the Compose content renders nothing at all
        // (see the field comment on hostWindowFocused), so the keyboard
        // silently fails to show even though the window itself is up.
        // BUG FIX (keyboard sometimes never appears), revised: only correct
        // a STUCK false — never force-write false here. See the matching
        // comment in onWindowShown for why writing hasWindowFocus()'s
        // live value unconditionally was wrong (it can legitimately be
        // false at this exact point on an ordinary show, which was
        // blanking the keyboard every time instead of just fixing the
        // rare stuck case).
        if (!hostWindowFocused.value) {
            hostWindowFocused.value = true
        }

        // BUG FIX (suggestions sometimes never work): retry spell-checker
        // init here if it never succeeded — see spellCheckerInitAttempts'
        // field comment. onStartInputView is a good retry point because it
        // fires on every fresh keyboard show, well after the process's own
        // cold-start window (where the original failure most likely
        // happened) has passed, and it's naturally rate-limited to a
        // handful of attempts rather than retrying on every keystroke.
        if (spellCheckerSession == null && spellCheckerInitAttempts < MAX_SPELL_CHECKER_INIT_ATTEMPTS) {
            initSpellCheckerSession()
        }

        // Bug O4 Fix: Cancel any active composing span on the previous
        // InputConnection before switching fields. Without this, the underlined
        // Sinhala preview text stays visible in the old field after focus moves
        // to a new one, and the new field starts with a stale composing state —
        // creating the appearance of keyboard text appearing in two places at once.
        currentInputConnection?.finishComposingText()

        wordBuffer.clear()
        englishBuffer.clear()
        resumedWordBeforeCursor = null
        clearSuggestions()
        // A new field (even if restarting=true for the same one) means any
        // hidden-message sentence built up so far belongs to a different
        // on-screen message — see resetHiddenMessageSession's doc comment.
        resetHiddenMessageSession()
        // A pending undo chip refers to text in the field we're leaving —
        // meaningless (and potentially actionable-on-the-wrong-field) once
        // focus moves elsewhere.
        clearAutocorrectUndoIfAny()
        currentInputTypeState.value = info?.inputType ?: 0
        classifyInputField(info)
        maybeOfferStatus(info)
        // -1 = "don't know yet" — the very first onUpdateSelection call for
        // this field will just record the real position instead of treating
        // it as a jump (see onUpdateSelection).
        expectedCursorPosition = -1
        // Any edits made in the previous field are irrelevant now — don't
        // let stale pending-edit counts suppress external-move detection
        // (or worse, get consumed by) callbacks belonging to the new field.
        pendingSelfEdits = 0
        // Moving to a different field (or restarting the same one) means the
        // text before the cursor may no longer be what we last committed —
        // don't carry stale next-word context across the switch.
        lastCommittedWord = ""
        lastCommittedLanguage = ""

        // Update-banner dismissal is undone on every keyboard show (not
        // gated by `restarting` like the board-reset below) — see the field
        // comment on dismissedUpdateVersionCode for why this must fire on
        // every show, including simple hide→show of the same field.
        dismissedUpdateVersionCode.value = 0

        // Reset board to MAIN when the user moves to a different input field
        // (not on simple hide/show of the same field). restarting=true means
        // the same field re-focused, so we keep the current board in that case.
        if (!restarting) {
            boardStack.value = listOf(Board.MAIN)
            shiftState.value = if (autoShiftAllowed()) ShiftState.ONE_SHOT else ShiftState.OFF // auto-shift: English only

            // BUG FIX: isTranslateMode is hoisted independently of boardStack
            // (see its doc comment), so it was never reset here — leaving the
            // translate row open across a real field/app switch, still
            // anchored (translateAnchorText) to text in the field the user
            // just left. Typing in the new field then got diffed against
            // that stale anchor and could be silently rewritten. Closing it
            // here mirrors the boardStack reset above: a genuine field
            // switch should end translate mode the same way it ends any
            // other tool/board.
            if (isTranslateMode.value) {
                closeTranslateMode()
            }
        }
    }

    /**
     * Fires whenever the cursor/selection actually changes in the field —
     * including moves WE didn't cause (the user tapping elsewhere in the
     * text, using the system's cursor handle, arrow keys from a hardware
     * keyboard, another app repositioning it, etc). Previously this had no
     * override at all, so none of those moves were ever detected: wordBuffer/
     * englishBuffer (this service's in-memory "what's being composed" state)
     * and the suggestion strip kept reflecting whatever was being typed
     * *before* the jump, even though the cursor — and therefore the actual
     * word under it — had changed. E.g. type a partial word, tap earlier in
     * the sentence: the suggestion strip kept showing suggestions for the
     * word you'd abandoned instead of clearing or reflecting the new spot.
     *
     * expectedCursorPosition is updated after every edit *we* make (typing,
     * backspace, committing a suggestion — see setExpectedCursorAfterEdit()
     * calls below) specifically so this override can tell "cursor moved
     * because of our own edit" apart from "cursor moved for some other
     * reason" by comparing newSelEnd against it. Only the latter case needs
     * to abandon in-progress composing state; reacting to our own
     * self-caused moves too would be redundant (updateSuggestions() already
     * runs right after those edits) and would also race with it.
     */
    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)

        // If we have edits in flight, this callback is (at least most
        // likely) the async echo of one of them, not a real external jump —
        // consume it and skip the external-move handling below. See the
        // pendingSelfEdits doc comment for why this replaced comparing
        // newSelEnd against a synchronously-read expectedCursorPosition.
        // The cursor was moved INTO / away from the word we are composing
        // (user tapped in the middle of the word to add a missing letter).
        // Our own setComposingText() always leaves the cursor exactly at the
        // end of the composing region, so any other position is a real move —
        // even when pendingSelfEdits is stale and would otherwise swallow it
        // (which left the old buffer alive and made the next letter land at
        // the end of the word, or delete the text before the cursor).
        val leftComposingRegion = wordBuffer.isNotEmpty() &&
            candidatesStart >= 0 && candidatesEnd >= 0 &&
            (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)
        if (leftComposingRegion) pendingSelfEdits = 0
        if (pendingSelfEdits > 0 &&
            android.os.SystemClock.uptimeMillis() - lastSelfEditUptimeMs > STALE_SELF_EDIT_MS
        ) {
            pendingSelfEdits = 0
        }

        if (pendingSelfEdits > 0) {
            pendingSelfEdits--
            expectedCursorPosition = newSelEnd
            return
        }

        val isFirstCallbackInField = expectedCursorPosition == -1
        val isExternalMove = leftComposingRegion ||
            (expectedCursorPosition != -1 && newSelEnd != expectedCursorPosition)
        // Recorded before finishComposingText() runs below — see the
        // StackOverflowError note on that call for why this ordering
        // matters, not just tidiness.
        expectedCursorPosition = newSelEnd
        // The tap that OPENS the keyboard arrives as this first callback;
        // it used to be swallowed, so tapping into an existing word right
        // as the keyboard appeared showed no suggestions at all.
        if (isFirstCallbackInField && newSelStart == newSelEnd &&
            wordBuffer.isEmpty() && englishBuffer.isEmpty()
        ) {
            currentInputConnection?.let { reseedSuggestionsForWordAtCursor(it) }
        }
        if (isExternalMove) {
            // Cursor landed somewhere we didn't put it — whatever was being
            // composed is no longer at the cursor, so there's nothing
            // coherent left to keep typing into. Finish it as plain text
            // (matches the Bug O4 Fix behaviour in onStartInputView for the
            // same underlying reason: never leave a stale composing span
            // visible) and clear the now-irrelevant suggestion strip.
            if (wordBuffer.isNotEmpty() || englishBuffer.isNotEmpty()) {
                // wordBuffer/englishBuffer are cleared *before* calling
                // finishComposingText(), not after. Many editors/frameworks
                // dispatch finishComposingText() synchronously back into
                // this same onUpdateSelection() (that round-trip is
                // reflected in real crash traces as
                // SinKeyInputMethodService.onUpdateSelection ->
                // ...finishComposingText -> ...updateSelection ->
                // onUpdateSelection again). With the old clear-after
                // ordering, that reentrant call still saw a non-empty
                // buffer and an unmatched expectedCursorPosition (also
                // fixed above by moving that assignment earlier), so it
                // took the same "isExternalMove" branch and called
                // finishComposingText() again — recursing until a
                // StackOverflowError. Clearing first means the reentrant
                // call's own isExternalMove check (now also seeing a
                // matching expectedCursorPosition) finds nothing left to do.
                wordBuffer.clear()
                englishBuffer.clear()
                // Whatever word was previously resumed (if any) is no
                // longer relevant — this cursor move has abandoned it, same
                // as the buffers themselves just above. Prevents a stale
                // value here from wrongly deleting text near an unrelated
                // later commit.
                resumedWordBeforeCursor = null
                currentInputConnection?.finishComposingText()
            }
            clearSuggestions()
            lastCommittedWord = ""
            lastCommittedLanguage = ""
            wasExplicitShift = false
            // The undo chip's delete-then-retype logic assumes the cursor
            // is still sitting right after the word it corrected — once the
            // user has tapped elsewhere, that assumption no longer holds,
            // so the chip must not be actionable anymore.
            clearAutocorrectUndoIfAny()

            // BUG FIX: the cursor landing mid/after an *existing* word (the
            // user tapping back into text they already typed) used to just
            // leave the suggestion strip empty forever, since nothing here
            // ever looked at what's actually around the new cursor position.
            // Re-derive that word from the field and re-run suggestions for
            // it, so tapping into an existing word offers corrections/
            // completions for it exactly like typing it fresh would.
            currentInputConnection?.let { reseedSuggestionsForWordAtCursor(it) }
        }
    }

    /**
     * Reads the word immediately touching the cursor (before it, extending
     * back to the previous whitespace/punctuation boundary) and reseeds
     * wordBuffer/englishBuffer + the suggestion strip from it, as if the
     * user had just finished typing that word. Only handles the "cursor is
     * right after or inside a word" case — if the cursor is between words
     * (e.g. right after a space), there's no partial word to resume, so
     * this intentionally leaves the buffers empty and lets updateSuggestions()
     * fall back to next-word prediction as before.
     *
     * Deliberately conservative about what counts as "part of a word": stops
     * at the first whitespace or ASCII punctuation character, same set used
     * to detect the composing-word boundary elsewhere (learnWordsFromClipboard's
     * tokenizer). Sinhala combining marks are within 0x0D80-0x0DFF so they're
     * naturally included as letters, not treated as boundaries.
     */
    private fun reseedSuggestionsForWordAtCursor(ic: android.view.inputmethod.InputConnection) {
        val before = ic.getTextBeforeCursor(64, 0)?.toString() ?: ""
        if (before.isEmpty()) return
        val boundary = Regex("[\\s,.;:!?\"'()\\[\\]{}/\\\\|]")
        var start = before.length
        while (start > 0 && !boundary.matches(before[start - 1].toString())) start--
        val word = before.substring(start)
        if (word.isEmpty()) return

        // Route into whichever buffer matches the word's own script rather
        // than currentLanguage — the user may have typed this word in a
        // different mode than the one they're currently in (e.g. typed in
        // "si", then switched to "en", then tapped back into the Sinhala
        // word), and resuming into the wrong buffer would just transliterate
        // it incorrectly.
        //
        // detectWordScript returns null for short (<2 char), mixed-script,
        // digit, or other-script words — treat that as "can't tell" and
        // leave the buffers empty rather than guessing, instead of the
        // earlier `script != "si"` check which incorrectly folded null into
        // the English branch and would wrongly try to resume e.g. a lone
        // punctuation-adjacent character or a "2024"-style token as English.
        val script = detectWordScript(word) ?: return
        if (script == "si" && isSinhalaTyping()) {
            wordBuffer.append(word)
        } else if (script == "en" && isSinhalaTyping()) {
            // Latin-letter word (e.g. "kohoma") sitting in the field while
            // the keyboard is in Sinhala or mix mode: feed it to the
            // Sinhala pipeline exactly as if the user had just typed it, so
            // the bar offers its Sinhala form (කොහොම / කොහොමද ...).
            wordBuffer.append(word)
        } else if (script == "en") {
            englishBuffer.append(word)
        } else {
            // Sinhala-script word but keyboard is currently in pure "en"
            // mode — nothing sensible to resume typing into; leave buffers
            // empty rather than guess.
            return
        }
        // The word is still sitting in the field as plain committed text —
        // wordBuffer/englishBuffer now also hold a copy of it, purely to
        // drive the suggestion strip as if the user were still mid-typing
        // it. Deliberately NOT touching the field itself here (no delete/
        // recompose): this function runs from onUpdateSelection on every
        // cursor move onUpdateSelection classifies as "external", which can
        // fire more often/eagerly than just deliberate user taps into old
        // text (including races during fast typing) — mutating the field on
        // every such call previously caused text to vanish mid-type. See
        // resumedWordBeforeCursor below, which is what actually makes the
        // next SPACE replace this word instead of duplicating it, without
        // needing to touch the field until SPACE is really pressed.
        resumedWordBeforeCursor = word
        updateSuggestions()
    }

    /**
     * Call after any edit `handleKey` itself makes to the field (typing,
     * backspace, committing a suggestion, punctuation, etc.) so
     * onUpdateSelection can tell that edit's own cursor move apart from an
     * external one (user tapping elsewhere, etc — see onUpdateSelection's
     * doc). Reads the real resulting position back from the InputConnection
     * rather than trying to predict it per edit type (composing spans,
     * multi-codepoint deletes, and styled text all change the cursor by a
     * different amount than the raw key text's length would suggest, so
     * predicting it would be fragile and easy to get subtly wrong).
     */
    private fun syncExpectedCursorPosition(ic: android.view.inputmethod.InputConnection) {
        // Don't try to read the resulting cursor position back synchronously
        // (via getExtractedText()) — on many editors the composing/commit
        // edit we just sent hasn't actually been applied and reflected back
        // yet when this runs, so that read can return a stale (pre-edit)
        // position. Comparing a later, correct onUpdateSelection() callback
        // against that stale value was misclassifying our own edits as
        // external cursor jumps and erasing what was just typed — see the
        // pendingSelfEdits doc comment above its declaration. Instead, just
        // mark that we're expecting one more self-caused onUpdateSelection()
        // callback; that callback itself is what records the real position.
        pendingSelfEdits++
        lastSelfEditUptimeMs = android.os.SystemClock.uptimeMillis()
    }

    /**
     * Consumes resumedWordBeforeCursor (see its own doc comment) right
     * before a keystroke is about to continue typing/deleting into a
     * resumed word: deletes the on-screen original so the caller's own
     * composing/commit call replaces it instead of duplicating it beside it.
     *
     * Verifies the text immediately before the cursor actually still equals
     * resumedWordBeforeCursor before deleting anything. onUpdateSelection's
     * own external-move detection can occasionally misfire on OUR OWN edits
     * (a known platform timing race — see its doc comment on the
     * StackOverflowError this already once caused), which would otherwise
     * re-trigger reseedSuggestionsForWordAtCursor mid-type and leave
     * resumedWordBeforeCursor set for a word the user is still actively,
     * correctly typing — blindly trusting it here would then delete text
     * that was never stale in the first place, mid-keystroke. Checking
     * against the real field contents makes this a no-op whenever that
     * race happens, instead of eating live text.
     */
    private fun consumeResumedWordIfStillPresent(ic: android.view.inputmethod.InputConnection): Boolean {
        val resumed = resumedWordBeforeCursor ?: return false
        resumedWordBeforeCursor = null
        val before = ic.getTextBeforeCursor(resumed.length, 0)?.toString()
        if (before == resumed) {
            ic.deleteSurroundingText(resumed.length, 0)
            return true
        }
        return false
    }

    /**
     * Latin stem for a Sinhala consonant glyph, from the phonetic map
     * (ම → "m", ද → "dh", ග → "g" …). Used to turn a trailing "consonant + hal"
     * back into typeable Latin when a vowel is typed right after it.
     */
    private fun latinStemForConsonant(glyph: Char): String? =
        com.sinkeyboard.keyboard.SinhalaPhoneticMap.entries.entries
            .filter { it.key.length >= 2 && it.key.endsWith("a") && it.value.length == 1 && it.value[0] == glyph }
            .minByOrNull { it.key.length }
            ?.key?.dropLast(1)

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(
        uiExtras: android.os.Bundle
    ): android.view.inputmethod.InlineSuggestionsRequest? {
        return try {
            val density = resources.displayMetrics.density
            val minSize = android.util.Size((48 * density).toInt(), (36 * density).toInt())
            val maxSize = android.util.Size(resources.displayMetrics.widthPixels, (48 * density).toInt())
            val style = androidx.autofill.inline.v1.InlineSuggestionUi.newStyleBuilder().build()
            val styles = androidx.autofill.inline.UiVersions.newStylesBuilder().addStyle(style).build()
            val spec = android.widget.inline.InlinePresentationSpec.Builder(minSize, maxSize)
                .setStyle(styles)
                .build()
            android.view.inputmethod.InlineSuggestionsRequest.Builder(listOf(spec))
                .setMaxSuggestionCount(6)
                .build()
        } catch (e: Exception) {
            android.util.Log.w("SinKey", "inline suggestions request failed", e)
            null
        }
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(
        response: android.view.inputmethod.InlineSuggestionsResponse
    ): Boolean {
        val list = response.inlineSuggestions
        if (list.isEmpty()) {
            inlineAutofillViews.value = emptyList()
            return false
        }
        val collected = arrayOfNulls<android.view.View>(list.size)
        var remaining = list.size
        val wrap = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        val size = android.util.Size(wrap, wrap)
        fun oneDone() {
            remaining--
            if (remaining == 0) inlineAutofillViews.value = collected.filterNotNull()
        }
        list.forEachIndexed { index, suggestion ->
            try {
                suggestion.inflate(this, size, mainExecutor) { view ->
                    collected[index] = view
                    oneDone()
                }
            } catch (e: Exception) {
                android.util.Log.w("SinKey", "inline suggestion inflate failed", e)
                oneDone()
            }
        }
        return true
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        inlineAutofillViews.value = emptyList()
        hideStatusOffer()
        super.onFinishInputView(finishingInput)
        android.util.Log.d("SinKeyDebug", "onFinishInputView called, finishingInput=$finishingInput")
        // lifecycle ON_PAUSE is driven by onWindowHidden()
        commitPendingWord()
    }

    override fun onDestroy() {
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        serviceScope.cancel()
        // FIX #2: Close spell-checker session to release OS resources.
        spellCheckerSession?.close()
        spellCheckerSession = null
        // Unregister the clipboard listener to avoid leaking it past this
        // service instance's lifetime.
        clipboardListener?.let { listener ->
            getSystemService(android.content.ClipboardManager::class.java)
                ?.removePrimaryClipChangedListener(listener)
        }
        clipboardListener = null
        // Dispose the Compose composition explicitly now that the service
        // (and therefore this view) is truly being torn down, so it stops
        // observing state and releases its composition resources instead
        // of lingering as a zombie collector.
        imeComposeView?.disposeComposition()
        imeComposeView = null
        super.onDestroy()
    }

    /**
     * Roman letters whose case changes which Sinhala consonant they map to
     * in [com.sinkeyboard.keyboard.SinhalaTransliterator] (n/N, l/L, t/T,
     * d/D, sh/Sh, th/TH, dh/DH). For these, an uppercase letter must only
     * come from an explicit user Shift press — never from auto-capitalize —
     * or the wrong Sinhala letter gets typed. Every other Roman letter
     * (vowels, k/g/j/p/b/m/y/r/v/w/s/h/f, etc.) has no case-meaning, so it's
     * safe to let auto-shift capitalize it like a normal English keyboard.
     * The keyboard sends single characters here, so "sh"/"th"/"dh" show up
     * as separate keystrokes — checking the leading consonant ('s', 't',
     * 'd', plus 'n' and 'l') covers all of them.
     */
    private fun isCaseSensitiveSinhalaLetter(key: String): Boolean =
        key.length == 1 && key[0].isLetter()

    private fun handleKey(key: String) {
        // Translate row active (TOOL_TRANSLATE) — route entirely to its
        // own self-contained buffer instead of the normal typing pipeline
        // below. See the translate-state block's doc comment and
        // handleTranslateKey's own doc comment for why: the row is now a
        // notepad-style buffer completely separate from the real target
        // field, so none of the InputConnection-writing logic below
        // applies while it's open.
        if (isTranslateMode.value) {
            handleTranslateKey(key)
            return
        }
        maybeFeedback()
        val ic = currentInputConnection
        if (ic == null) android.util.Log.w("SinKeyDebug", "handleKey: currentInputConnection is NULL")
        if (ic == null) return
        // Any key press other than tapping the undo chip itself (which goes
        // through undoAutocorrect(), not this function) means the user has
        // moved on from the word that was just autocorrected — the chip
        // shouldn't linger describing a correction that's no longer the
        // most recent thing that happened.
        clearAutocorrectUndoIfAny()

        // Real typed-character counter for the Profile screen's stats
        // (see TypingStatsRepository). Every printable key the user
        // actually presses reaches this single point before any of the
        // dispatch branches below run, so counting here (once) covers
        // letters, Sinhala glyphs, punctuation, and space alike without
        // needing a separate hook at each commitText() call site. Control
        // keys (BACKSPACE, SHIFT, LANG_TOGGLE, tool buttons, multi-char
        // internal tokens like "PASTE_TEXT:...") are excluded since they
        // aren't a character the user composed themselves. Skipped
        // entirely in Incognito, matching how word-learning/clipboard
        // history are already skipped there.
        if (key.length == 1 && !cachedIncognitoEnabled) {
            serviceScope.launch { statsRepo.recordCharacterTyped() }
        }

        when (key) {
            "BACKSPACE" -> {
                val selectedText = ic.getSelectedText(0)
                if (!selectedText.isNullOrEmpty()) {
                    wordBuffer.clear()
                    englishBuffer.clear()
                    resumedWordBeforeCursor = null
                    ic.finishComposingText()
                    ic.commitText("", 1)
                    // Same bug as the wordBuffer branch below: clearing the
                    // buffer without refreshing the strip left whatever was
                    // suggested for the just-deleted selection still showing.
                    updateSuggestions()
                } else if (wordBuffer.isNotEmpty()) {
                    // Same resumed-word handling as the per-letter typing
                    // branches: if this word came from reseedSuggestionsForWordAtCursor
                    // rather than being typed fresh, it's still on screen as
                    // plain text with no composing span — delete it first so
                    // the composing text set below replaces it instead of
                    // duplicating it.
                    consumeResumedWordIfStillPresent(ic)
                    wordBuffer.deleteCharAt(wordBuffer.length - 1)
                    if (wordBuffer.isEmpty()) {
                        ic.setComposingText("", 1)
                        ic.finishComposingText()
                    } else {
                        setComposingTextStyled(ic, renderStyledBuffer())
                    }
                    // BUG FIX: this branch used to never refresh the
                    // suggestion strip, so backspacing through a
                    // partially-typed Sinhala word left stale suggestions
                    // from before the backspace on screen. updateSuggestions()
                    // itself already handles the wordBuffer-now-empty case
                    // (falls back to next-word prediction / clears the bar),
                    // so it's safe to call unconditionally here.
                    updateSuggestions()
                } else {
                    if (englishBuffer.isNotEmpty()) englishBuffer.deleteCharAt(englishBuffer.length - 1)
                    if (englishBuffer.isEmpty()) resumedWordBeforeCursor = null
                    val beforeCursor = ic.getTextBeforeCursor(4, 0)
                    if (!beforeCursor.isNullOrEmpty()) {
                        val lastCodePoint = Character.codePointBefore(beforeCursor, beforeCursor.length)
                        val charCount = Character.charCount(lastCodePoint)
                        ic.deleteSurroundingText(charCount, 0)
                    } else {
                        ic.deleteSurroundingText(1, 0)
                    }
                    updateSuggestions()
                }
                // After backspace, check if we're now at a sentence start
                updateAutoShift(ic)
            }
            "SPACE" -> {
                if (isSinhalaTyping()) {
                    // Mix mode only (see tryExpandMixQuickText) — checked
                    // before commitPendingWord() since that call
                    // transliterates+commits wordBuffer's raw Latin text,
                    // which is exactly what a shortcut needs to match
                    // against before it's converted away.
                    if (!tryExpandMixQuickText(ic, " ")) {
                        // Passes " " as commitPendingWord's own trailing
                        // param so the word AND the space it's followed by
                        // commit inside one batch edit — see that
                        // function's doc comment for why a separate,
                        // later commitText(" ", 1) call here was exactly
                        // the kind of unbatched follow-up edit that could
                        // race against Compose's BasicTextField buffer.
                        commitPendingWord(trailing = " ")
                    }
                } else {
                    maybeAutocorrectAndCommitSpace(ic)
                }
                // After space, check if previous char was sentence-ending punctuation
                updateAutoShift(ic)
                // Word just finished — offer a next-word prediction instead of
                // leaving the suggestion bar empty.
                updateSuggestions()
            }
            "ENTER" -> {
                if (isSinhalaTyping()) {
                    // Mix mode only (see tryExpandMixQuickText) — must
                    // happen before commitPendingWord() for the same reason
                    // as the SPACE branch above, and before
                    // performEditorAction below, since a "Send"/"Search"
                    // action submits whatever is on screen right now.
                    // No trailing text here (unlike SPACE) — ENTER's own
                    // newline/action handling below runs regardless of
                    // which path committed the word.
                    if (!tryExpandMixQuickText(ic, "")) {
                        commitPendingWord()
                    }
                } else {
                    val typed = englishBuffer.toString()
                    // Same "Quick text" shortcut expansion as SPACE (see
                    // maybeAutocorrectAndCommitSpace's doc comment) — must
                    // happen before performEditorAction below, since a
                    // "Send"/"Search" action submits whatever is on screen
                    // right now; expanding after the fact would be too late.
                    val expansion = if (cachedQuickTextEnabled && typed.isNotBlank()) {
                        com.sinkeyboard.data.shortcut.ShortcutRepository.expand(typed, shortcutCache)
                    } else null
                    if (expansion != null) {
                        ic.deleteSurroundingText(typed.length, 0)
                        ic.commitText(expansion, 1)
                        // See the matching comment in
                        // maybeAutocorrectAndCommitSpace's SPACE-path fix —
                        // without this, the cursor move from this
                        // delete+commit gets misread as an external jump,
                        // causing the just-committed expansion to be
                        // resumed into englishBuffer and duplicated on the
                        // next word boundary.
                        syncExpectedCursorPosition(ic)
                    } else {
                        learnWord(typed, "en")
                    }
                    englishBuffer.clear()
                    resumedWordBeforeCursor = null
                    clearSuggestions()
                }

                val editorInfo = currentInputEditorInfo
                val action = editorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                val forceMultiline = editorInfo?.inputType
                    ?.and(android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0

                val handledAsAction = action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED &&
                    !forceMultiline &&
                    ic.performEditorAction(action)

                // The message was just submitted (Send/Search/Done/...) —
                // whatever comes next is a new message, so the hidden-message
                // running sentence buffer must not carry over into it. See
                // resetHiddenMessageSession's doc comment.
                if (handledAsAction) resetHiddenMessageSession()

                if (!handledAsAction) {
                    if (action == EditorInfo.IME_ACTION_SEARCH ||
                        action == EditorInfo.IME_ACTION_GO ||
                        action == EditorInfo.IME_ACTION_SEND ||
                        action == EditorInfo.IME_ACTION_DONE
                    ) {
                        // The field advertises a real single-line action
                        // (Search/Go/Send/Done) but performEditorAction()
                        // above didn't handle it — ic.performEditorAction()
                        // returns false whenever the target app never wired
                        // up an EditorInfo.onEditorAction callback at all.
                        // Some search bars and single-line fields (common in
                        // WebView-based search boxes, and some custom search
                        // implementations) instead only listen for a raw
                        // hardware-style Enter key event, exactly the same
                        // situation Translate mode's ENTER branch already
                        // works around elsewhere in this file. Falling
                        // through to a literal "\n" below would be wrong for
                        // a single-line search field anyway (it would just
                        // silently do nothing visible, which is the reported
                        // "Enter doesn't search" bug) — send the raw keycode
                        // instead, which most such search bars do respond to.
                        ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                        ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                        resetHiddenMessageSession()
                    } else {
                        // Uses the tracking-aware helper for the same reason
                        // SPACE does above — an uncounted commitText("\n", 1)
                        // here would desync hiddenMessageLastEncodedLength from
                        // what's actually on screen for the next word's replace.
                        appendTrailingAfterHiddenMessageCommit(ic, "\n")
                    }
                }
                // New line = sentence start → auto-shift (English only)
                if (autoShiftAllowed() && shiftState.value == ShiftState.OFF) shiftState.value = ShiftState.ONE_SHOT
            }
            "SHIFT" -> {
                // Single tap cycles: OFF → ONE_SHOT → OFF
                // Double tap (handled via SHIFT_LOCK from KeyboardView) → LOCKED
                //
                // FIX (Sinhala/mix): at sentence/field start the shift key is
                // already lit by AUTO-capitalize (ONE_SHOT, not explicit).
                // Tapping SHIFT then used to switch it OFF, so t/d/n/l/s
                // still came out as the plain letters (ට/ද/න/ල/ස) and the
                // user needed a second tap to get ත/ඩ/ණ/ළ/ශ. In Sinhala
                // typing a tap on an auto-lit shift now converts it into an
                // EXPLICIT one-shot shift instead of cancelling it.
                if (isSinhalaTyping() &&
                    shiftState.value == ShiftState.ONE_SHOT && !wasExplicitShift
                ) {
                    wasExplicitShift = true
                } else {
                    shiftState.value = when (shiftState.value) {
                        ShiftState.OFF      -> ShiftState.ONE_SHOT
                        ShiftState.ONE_SHOT -> ShiftState.OFF
                        ShiftState.LOCKED   -> ShiftState.OFF
                    }
                    wasExplicitShift = shiftState.value != ShiftState.OFF
                }
            }
            "SHIFT_LOCK" -> {
                shiftState.value = if (shiftState.value == ShiftState.LOCKED) ShiftState.OFF else ShiftState.LOCKED
                wasExplicitShift = shiftState.value != ShiftState.OFF
            }
            "SYMBOLS_SHIFT", "EMOJI", "NUMPAD" -> { /* handled in KeyboardView */ }
            "TOOL_MIC" -> { sendDefaultEditorAction(true) }
            // TOOL_STICKER, TOOL_FONT, TOOL_TRANSLATE, and TOOL_APPS never
            // reach here — AppsMicBar intercepts them directly
            // (onStickerOpen/onFontOpen/onTranslateOpen/onDecorationOpen)
            // before calling onKey, same as TOOL_CLIPBOARD. TOOL_SETTINGS
            // still falls through to here (not yet implemented).
            "TOOL_SETTINGS" -> {
                android.util.Log.d("SinKey", "Tool action: $key (not yet implemented)")
            }
            "SWITCH_KEYBOARD" -> {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showInputMethodPicker()
            }
            "LANG_TOGGLE" -> {
                commitPendingWord()
                englishBuffer.clear()
                resumedWordBeforeCursor = null
                clearSuggestions()
                val newLang = when (currentLanguage.value) {
                    "mix" -> "en"
                    "en"  -> "si"
                    else  -> "mix" // "si" -> "mix"
                }
                currentLanguage.value = newLang
                if (!autoShiftAllowed() && shiftState.value == ShiftState.ONE_SHOT && !wasExplicitShift) shiftState.value = ShiftState.OFF
                // BUG FIX (toggled language silently reverts mid-session,
                // both in normal typing and inside the translate row): this
                // only ever updated currentLanguage.value in memory. The
                // actual source of truth is prefs.defaultLanguage (DataStore),
                // which onCreate keeps collecting for the service's entire
                // lifetime (`prefs.defaultLanguage.collect { currentLanguage.value = it }`)
                // so the Settings screen's own language picker can push
                // live updates into a keyboard that's already open. Because
                // LANG_TOGGLE never wrote back to that same DataStore key,
                // the in-memory value and the persisted value could disagree
                // for the rest of the session — and the moment that Flow
                // re-emitted for ANY reason (DataStore's underlying file
                // being touched, the Settings screen's own collector
                // re-syncing, etc.), the collector above would snap
                // currentLanguage.value back to the stale persisted value,
                // silently undoing the toggle while typing kept behaving
                // like the old mode. Persisting here keeps both in sync, so
                // a re-emission just re-confirms the same value instead of
                // reverting it.
                serviceScope.launch { prefs.setDefaultLanguage(newLang) }
            }
            "," , "." -> {
                commitPendingWord()
                englishBuffer.clear()
                resumedWordBeforeCursor = null
                clearSuggestions()
                ic.commitText(key, 1)
                // Period → next word should be capitalized
                if (key == ".") {
                    if (autoShiftAllowed() && shiftState.value == ShiftState.OFF) shiftState.value = ShiftState.ONE_SHOT
                }
            }
            else -> {
                if (key.startsWith("PASTE_TEXT:")) {
                    // User picked an entry from the clipboard history board
                    // (KeyboardView's ClipboardHistoryView) — paste it at the
                    // cursor exactly like TOOL_CLIPBOARD used to, then finish
                    // any in-progress word/suggestions first.
                    val text = key.removePrefix("PASTE_TEXT:")
                    if (text.isNotEmpty()) {
                        commitPendingWord()
                        englishBuffer.clear()
                        resumedWordBeforeCursor = null
                        clearSuggestions()
                        ic.commitText(text, 1)
                    }
                    syncExpectedCursorPosition(ic)
                    return
                }
                val isSinglePrintable = key.length == 1 && !key[0].isLetter()
                if (isSinglePrintable) {
                    commitPendingWord()
                    englishBuffer.clear()
                    resumedWordBeforeCursor = null
                    ic.commitText(key, 1)
                    // Check sentence-ending punctuation (! ?)
                    if (key == "!" || key == "?") {
                        if (autoShiftAllowed() && shiftState.value == ShiftState.OFF) shiftState.value = ShiftState.ONE_SHOT
                    }
                    syncExpectedCursorPosition(ic)
                    return
                }
                if (isEmoji(key)) {
                    commitPendingWord()
                    ic.commitText(key, 1)
                    // Incognito: still sends the emoji, just doesn't record
                    // it into "recent" — same treatment as clipboard
                    // history/word learning above.
                    if (!cachedIncognitoEnabled) {
                        serviceScope.launch { prefs.addRecentEmoji(key) }
                    }
                } else if (isSinhalaTyping()) {
                    // Sinhala's phonetic scheme uses case to pick between
                    // real, distinct letters for a specific subset of keys
                    // (lowercase n=න vs uppercase N=ණ, l=ල vs L=ළ, t=ට vs
                    // T=ත, d=ද vs D=ඩ, "sh"=ශ vs "Sh"=ෂ, "th"=ත vs "TH"=ඨ) —
                    // for those, case is never cosmetic, so auto-capitalize
                    // (ONE_SHOT at sentence/field start) must NOT apply the
                    // way it does for English; only an explicit user Shift
                    // press should uppercase them. wasExplicitShift tracks
                    // shift presses that happened after the current
                    // word/field started, distinguishing that from auto.
                    //
                    // Every other letter (vowels, k/g/j/p/b/m/y/r/v/w/h/f)
                    // has no alternate meaning by case, so it's free to
                    // follow normal shift/auto-capitalize behaviour like an
                    // English keyboard — this is what mix mode users expect
                    // when a word starts a sentence.
                    val allowShiftHere = shiftState.value != ShiftState.OFF &&
                        (wasExplicitShift || !isCaseSensitiveSinhalaLetter(key))
                    val typed = if (allowShiftHere) key.uppercase() else key.lowercase()
                    // If wordBuffer's current contents came from resuming an
                    // existing on-screen word (reseedSuggestionsForWordAtCursor —
                    // cursor tapped back into it) rather than being typed fresh
                    // this session, that word is still sitting in the field as
                    // plain text with no composing span backing it. Now that
                    // the user is actually continuing to type it, delete that
                    // original on-screen copy before appending — otherwise the
                    // upcoming setComposingTextStyled below would insert a
                    // second copy beside the first instead of replacing it.
                    //
                    // Cursor tapped into an existing word to add a missing
                    // letter: everything before the cursor is re-composed
                    // together with the new letter (text after the cursor is
                    // never touched), all in ONE batch so the host reports a
                    // single consistent state back.
                    ic.beginBatchEdit()
                    try {
                        // A Latin word resumed into englishBuffer (mix mode shows
                        // raw Latin on screen) must continue in wordBuffer, or the
                        // word before the cursor would be deleted and replaced by
                        // just the new letter. In pure Sinhala mode it is left
                        // alone as plain text and the new letter starts fresh.
                        if (resumedWordBeforeCursor != null && wordBuffer.isEmpty() && englishBuffer.isNotEmpty()) {
                            if (currentLanguage.value == "mix") wordBuffer.append(englishBuffer)
                            else resumedWordBeforeCursor = null
                            englishBuffer.clear()
                        }
                        val hadResumed = resumedWordBeforeCursor != null
                        val removed = consumeResumedWordIfStillPresent(ic)
                        // The on-screen word could not be removed (text changed under
                        // us) — never duplicate it; start the buffer fresh instead.
                        if (hadResumed && !removed) wordBuffer.clear()
                        // "consonant + hal" right before the cursor followed by a vowel
                        // (mma → ම්ම, tap between, type a): reopen the consonant as
                        // Latin so the vowel joins it (m + a → ම) instead of ම්අ.
                        if (removed && typed.length == 1 && typed[0] in "aeiouAEIOU" &&
                            wordBuffer.length >= 2 && wordBuffer[wordBuffer.length - 1] == '\u0DCA') {
                            val stem = latinStemForConsonant(wordBuffer[wordBuffer.length - 2])
                            if (stem != null) {
                                wordBuffer.setLength(wordBuffer.length - 2)
                                wordBuffer.append(stem)
                            }
                        }
                        wordBuffer.append(typed)
                        setComposingTextStyled(ic, renderStyledBuffer())
                    } finally {
                        ic.endBatchEdit()
                    }
                    updateSuggestions()
                    // Consume one-shot shift after first Sinhala letter
                    if (shiftState.value == ShiftState.ONE_SHOT) { shiftState.value = ShiftState.OFF; wasExplicitShift = false }
                } else {
                    // Apply shift to English letter
                    val typed = if (shiftState.value != ShiftState.OFF) key.uppercase() else key.lowercase()
                    // Same resumed-word handling as the Sinhala branch above —
                    // see that comment. English's on-screen original was set
                    // by reseedSuggestionsForWordAtCursor as plain committed
                    // text (not composing), so it must be deleted before the
                    // live per-letter commitText below, or this would insert
                    // a second copy beside the original.
                    //
                    // The resumed word simply stays on screen: commitText below
                    // inserts the letter at the cursor, so nothing must be
                    // deleted here (deleting it left only the new letter).
                    resumedWordBeforeCursor = null
                    englishBuffer.append(typed)
                    val styled = com.sinkeyboard.keyboard.FancyTextMapper.apply(typed, cachedFancyTextStyle)
                    ic.commitText(styled, 1)
                    updateSuggestions()
                    // Consume one-shot shift after letter
                    if (shiftState.value == ShiftState.ONE_SHOT) shiftState.value = ShiftState.OFF
                }
            }
        }
        // Sync expectedCursorPosition after every key handled above — see
        // onUpdateSelection's doc comment for why this needs to run
        // unconditionally on every edit path (typing, backspace, committing
        // a suggestion, punctuation, etc.) rather than only some of them:
        // any path that skips it would make the *next* onUpdateSelection
        // call wrongly look like an external cursor jump and clear
        // in-progress composing state that's actually still valid.
        syncExpectedCursorPosition(ic)
    }

    /**
     * Tap-to-position-cursor for the translate row's own buffer (see
     * KeyboardView's TranslateRow doc comment — that field isn't a real
     * BasicTextField, so it can't move the cursor itself; it just reports
     * where the user tapped and this is what actually acts on it).
     *
     * [offsetInDisplayedText] is an offset into what's actually shown in
     * the row — translateSourceText (transliterated Sinhala, when that
     * mode is active), NOT translateBuffer (raw Latin keystrokes).
     *
     * BUG FIX: this used to only honor the tap when
     * translateSourceText.value.length == translateBuffer's raw length,
     * and silently moved the cursor to the end of the buffer for every tap
     * otherwise — which was effectively always, since Sinhala
     * transliteration almost never preserves length 1:1 ("th" → "ත", two
     * keystrokes collapse into one glyph). That made tap-to-position
     * cursor placement not work at all while typing Sinhala, the main use
     * case for this row. Now uses displayOffsetToRawOffset to properly
     * translate the tapped display-space offset into the correct
     * raw-buffer offset regardless of transliteration ratio.
     */
    private fun moveTranslateCursorTo(offsetInDisplayedText: Int) {
        val buf = translateBuffer.value
        translateCursorPos.value = displayOffsetToRawOffset(buf, offsetInDisplayedText).coerceIn(0, buf.length)
        // BUG FIX: translateSourceCursorDisplay (what the UI actually
        // renders against) is only ever recomputed inside
        // requestTranslateBufferSync — without this call here, moving
        // translateCursorPos above would silently have zero visible
        // effect, since the row reads translateSourceCursorDisplay, not
        // translateCursorPos directly.
        translateSourceCursorDisplay.value = transliterateTranslateBufferWithCursor(buf, translateCursorPos.value).second
    }

    /** Auto-shift: if the text before cursor ends with ". ", "! ", "? " or is empty → ONE_SHOT */
    private fun updateAutoShift(ic: android.view.inputmethod.InputConnection) {
        if (shiftState.value == ShiftState.LOCKED) return
        if (!autoShiftAllowed()) {
            // Sinhala / mix: never auto-shift; drop a leftover automatic one-shot
            if (shiftState.value == ShiftState.ONE_SHOT && !wasExplicitShift) shiftState.value = ShiftState.OFF
            return
        }
        val before = ic.getTextBeforeCursor(3, 0)?.toString() ?: ""
        val shouldShift = before.isEmpty() ||
            before.endsWith(". ") || before.endsWith("! ") || before.endsWith("? ") ||
            before.endsWith(".\n") || before.endsWith("!\n") || before.endsWith("?\n")
        shiftState.value = if (shouldShift) ShiftState.ONE_SHOT else ShiftState.OFF
    }

    /**
     * Composing-preview text for the current buffer. Pure Sinhala mode shows
     * the live transliteration ("මම"); mix mode shows the raw Latin text
     * exactly as typed ("mama"), since mix mode types English-looking text
     * on screen and only offers the Sinhala reading via the suggestion bar.
     *
     * For pure Sinhala mode specifically, the first 1–2 keys of a fresh word
     * prefer the empirically-weighted [com.sinkeyboard.keyboard.SinhalaCandidateMap]
     * (its #1 ranked candidate) over the deterministic rule-based
     * [SinhalaTransliterator], since the weighted map better reflects what
     * users actually mean for short, ambiguous prefixes (e.g. "s" alone is
     * more often ස than ශ). Once the buffer grows past what the map covers,
     * or for mix mode's own English-Latin preview, this falls back to the
     * rule-based transliterator as before.
     */
    private fun renderBuffer(): String {
        if (currentLanguage.value == "mix") return wordBuffer.toString()
        // Always the map-driven transliteration, so what shows while typing is
        // exactly what gets committed: a bare consonant ("k") shows ක් (hal)
        // straight away, no need to press space first.
        return SinhalaTransliterator.transliterate(wordBuffer.toString())
    }

    /**
     * Same as [renderBuffer] but with fancy-font styling applied when in mix
     * mode (which types plain Latin text and should match pure English's
     * font styling); pure Sinhala mode's transliteration is returned as-is.
     */
    private fun renderStyledBuffer(): String {
        val raw = renderBuffer()
        return if (currentLanguage.value == "mix")
            com.sinkeyboard.keyboard.FancyTextMapper.apply(raw, cachedFancyTextStyle)
        else raw
    }

    // Sinhala composing underline — matches the app's DeshGreen accent.
    private val sinhalaUnderlineColor = android.graphics.Color.rgb(0x6E, 0x9A, 0x65)
    // Mix-mode composing underline — plain black, so it's visually distinct
    // from pure Sinhala mode's green while typing.
    private val mixUnderlineColor = android.graphics.Color.BLACK

    /** CharacterStyle that draws the composing-text underline in a fixed [color]. */
    private class ColoredUnderlineSpan(private val color: Int) : android.text.style.CharacterStyle() {
        override fun updateDrawState(tp: android.text.TextPaint) {
            tp.isUnderlineText = true
            tp.underlineColor = color
            tp.underlineThickness = 4f
        }
    }

    /**
     * Sends [text] to the editor as composing text with an underline colored
     * according to the current language mode: green for pure Sinhala ("si"),
     * black for the default mix mode, and the system default for plain
     * English (no custom span needed there).
     */
    private fun setComposingTextStyled(ic: android.view.inputmethod.InputConnection, text: String) {
        val color = when (currentLanguage.value) {
            "si" -> sinhalaUnderlineColor
            "mix" -> mixUnderlineColor
            else -> null
        }
        if (color == null) {
            ic.setComposingText(text, 1)
        } else {
            val spanned = android.text.SpannableString(text)
            spanned.setSpan(
                ColoredUnderlineSpan(color),
                0, text.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ic.setComposingText(spanned, 1)
        }
    }

    /**
     * TOOL_TRANSLATE — opens the translate row (AppsMicBar's isTranslateMode
     * branch). Flushes any in-progress normal typing first, the same as
     * other tools that interrupt typing (e.g. LANG_TOGGLE), so the real
     * field is left in a clean state before switching to the row's own
     * buffer — normal typing and the translate row are now two completely
     * separate typing surfaces (see the translate-state block's doc
     * comment), so there's no anchor point to record here anymore; the row
     * always starts from an empty buffer.
     */
    private fun openTranslateMode() {
        // Translate sends the text to an online service — never from a
        // password / no-learning field.
        if (secureInput) {
            android.widget.Toast.makeText(this, "Translate is off in password fields", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        commitPendingWord()
        englishBuffer.clear()
        resumedWordBeforeCursor = null
        clearSuggestions()
        currentInputConnection?.finishComposingText()
        translateBuffer.value = ""
        translateCursorPos.value = 0
        lastFieldSync = null
        translateSourceText.value = ""
        translateSourceCursorDisplay.value = 0
        translateResultText.value = ""
        isTranslating.value = false
        translateErrorState.value = TranslateErrorState.NONE
        isTranslateMode.value = true
    }

    /**
     * Close (X) on the translate row. Leaves whatever's currently in the
     * field exactly as it is — by the time Close is tapped, the row's most
     * recent translation (if any) has already been synced into the real
     * field by syncTranslationToField, so there's nothing left to commit or
     * discard; Close just stops the row and returns the toolbar to its
     * normal tools-row/suggestion-strip behaviour. The real field's cursor
     * is left wherever the last sync put it (right after the translated
     * text), same as tapping Close in Gboard's translate bar leaves the
     * cursor after the inserted translation.
     */
    private fun closeTranslateMode() {
        translateJob?.cancel()
        translateRequestId++
        isTranslateMode.value = false
        translateBuffer.value = ""
        translateCursorPos.value = 0
        lastFieldSync = null
        translateSourceText.value = ""
        translateSourceCursorDisplay.value = 0
        translateResultText.value = ""
        isTranslating.value = false
        translateErrorState.value = TranslateErrorState.NONE
        // BUG FIX: wordBuffer/englishBuffer mirror translateBuffer's
        // current word while typing inside the row (see handleTranslateKey's
        // letter branch), so suggestions keep working the same way they do
        // in normal typing. But they were never cleared here — so after
        // Close, they'd still hold whatever word was last typed in the
        // translate row. The very next SPACE/ENTER back in normal typing
        // mode would then run commitPendingWord()/maybeAutocorrectAndCommitSpace(),
        // which commit whatever's sitting in these buffers straight into
        // the real field — silently re-inserting that leftover word a
        // second time, right after the translation that was already synced
        // in. Clearing them here is what stops that double-commit.
        wordBuffer.clear()
        englishBuffer.clear()
        resumedWordBeforeCursor = null
        clearSuggestions()
    }

    private fun swapTranslateLanguages() {
        val newSource = translateTargetLang.value
        val newTarget = translateSourceLang.value
        translateSourceLang.value = newSource
        translateTargetLang.value = newTarget
        // Clear the buffer and whatever was last synced — the buffer's
        // current contents were composed (and, if synced, translated) in
        // the old direction; carrying them over as source text in the
        // swapped direction would immediately re-translate the previous
        // translation back toward where it started. Simplest correct
        // behaviour: swap starts a fresh buffer, same as opening translate
        // mode. This also means the real field is left holding whatever
        // was last synced before the swap — same as Close, just without
        // actually closing the row.
        translateBuffer.value = ""
        translateCursorPos.value = 0
        lastFieldSync = null
        translateSourceText.value = ""
        translateSourceCursorDisplay.value = 0
        translateResultText.value = ""
        translateErrorState.value = TranslateErrorState.NONE
        // BUG FIX: same reasoning as closeTranslateMode — wordBuffer/
        // englishBuffer mirror the buffer's current word for suggestions,
        // and were never cleared here, so a swap mid-word would leave the
        // old word's letters bleeding into whatever's typed next.
        wordBuffer.clear()
        englishBuffer.clear()
        resumedWordBeforeCursor = null
        clearSuggestions()
    }

    /**
     * Single entry point for every key while the translate row is open —
     * handleKey routes here instead of its normal pipeline (see handleKey's
     * own doc comment on the isTranslateMode branch at its top). Edits
     * translateBuffer/translateCursorPos only; the real InputConnection is
     * never touched here — see syncTranslationToField for the one place
     * that happens, driven by the debounced translation result rather than
     * by each individual keystroke.
     *
     * Deliberately handles only the keys that make sense inside a single-
     * purpose notepad buffer (letters, backspace, space, punctuation,
     * shift) plus ENTER, which acts on the real target field directly
     * (see its own branch below) rather than the buffer. Other keys that
     * only make sense against a real target field/app (emoji-picker
     * commits, clipboard paste, stickers, sound/vibrate feedback) are
     * intentionally a no-op — TOOL_TRANSLATE's own row already hides the
     * emoji/sticker/clipboard tools while open (see AppsMicBar), so this
     * is just being defensive about any that reach here anyway.
     */
    private fun handleTranslateKey(key: String) {
        maybeFeedback()
        val buf = translateBuffer.value
        val pos = translateCursorPos.value.coerceIn(0, buf.length)
        when {
            key == "BACKSPACE" -> {
                if (pos == 0) return
                // Delete the codepoint immediately before the cursor, not
                // just one UTF-16 char — Sinhala combining sequences and
                // any surrogate-pair codepoints must come out as a single
                // unit, same reasoning as handleKey's own BACKSPACE branch
                // for the real field.
                val deleteFrom = Character.offsetByCodePoints(buf, pos, -1)
                translateBuffer.value = buf.removeRange(deleteFrom, pos)
                translateCursorPos.value = deleteFrom
                // Also apply immediately to the real field — user wants
                // Backspace/Space/Enter to take effect right away, not
                // wait for the 350ms translate debounce like letters do
                // (there's nothing to translate about a delete). Letters
                // still only reach the real field via the debounced
                // translation in requestTranslateBufferSync/
                // syncTranslationToField below.
                currentInputConnection?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL))
                currentInputConnection?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL))
                // The real field just changed independently of
                // syncTranslationToField's own bookkeeping — lastFieldSync's
                // remembered length no longer describes what's actually
                // there, so the next sync must not try to delete based on
                // it (that would eat the wrong amount of text). Treat this
                // point as a fresh baseline instead.
                lastFieldSync = null
                // wordBuffer/englishBuffer mirror translateBuffer's current
                // word (see the letter branch below) — pop the last
                // character from whichever one is active so the
                // suggestion bar (updateSuggestions, called at the end of
                // this function) reflects the shortened word instead of
                // staying one character stale.
                if (isSinhalaTyping()) {
                    if (wordBuffer.isNotEmpty()) wordBuffer.deleteCharAt(wordBuffer.length - 1)
                } else {
                    if (englishBuffer.isNotEmpty()) englishBuffer.deleteCharAt(englishBuffer.length - 1)
                }
            }
            key == "SPACE" -> {
                translateBuffer.value = buf.substring(0, pos) + " " + buf.substring(pos)
                translateCursorPos.value = pos + 1
                // Also apply immediately to the real field — see
                // BACKSPACE's comment above for why this doesn't wait for
                // the translate debounce.
                currentInputConnection?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_SPACE))
                currentInputConnection?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_SPACE))
                lastFieldSync = null
                // Word boundary — same reset normal typing does at SPACE.
                wordBuffer.clear()
                englishBuffer.clear()
                // BUG FIX: previously fell through to requestTranslateBufferSync()
                // below like the letter branch does. That meant every SPACE
                // scheduled a re-translation of the *entire* translateBuffer
                // (all the already-translated source text, now with a
                // trailing space) 350ms later — which then deleted and
                // re-inserted a fresh translation into the field, silently
                // overwriting whatever the user typed after the space in
                // the meantime. SPACE already commits itself straight to
                // the field above (nothing to translate about whitespace),
                // so — like SHIFT/LANG_TOGGLE above — it must return here
                // instead of re-arming the debounce.
                updateSuggestions()
                return
            }
            key == "ENTER" -> {
                // BUG FIX: this used to unconditionally send a raw
                // KEYCODE_ENTER to the real field — but many single-line
                // fields (search bars, this translate box included, most
                // login/URL fields) don't insert a newline on a raw Enter
                // keycode at all; they expect the field's own IME action
                // (Send/Search/Done/Go/...) to be invoked instead, exactly
                // like the normal (non-translate-mode) typing pipeline's
                // own ENTER branch already does above. Previously that
                // meant Enter frequently did nothing visible in translate
                // mode. Mirror that same imeOptions-driven behavior here:
                // try the field's real action first, and only fall back to
                // inserting a literal newline when there's no such action
                // (or the field is explicitly multiline).
                val editorInfo = currentInputEditorInfo
                val action = editorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                val forceMultiline = editorInfo?.inputType
                    ?.and(android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
                val ic = currentInputConnection
                val handledAsAction = action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED &&
                    !forceMultiline &&
                    ic?.performEditorAction(action) == true

                if (!handledAsAction) {
                    translateBuffer.value = buf.substring(0, pos) + "\n" + buf.substring(pos)
                    translateCursorPos.value = pos + 1
                    ic?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                    ic?.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                    lastFieldSync = null // see BACKSPACE's comment above
                    wordBuffer.clear()
                    englishBuffer.clear()
                    // BUG FIX: same reasoning as SPACE above — the newline
                    // was already committed to the field directly, so this
                    // must not fall through to requestTranslateBufferSync()
                    // or the next debounce tick re-translates the whole
                    // buffer and overwrites what's typed after it.
                    updateSuggestions()
                    return
                }
                // When handled as an action (Send/Search/Done/...), the
                // field's contents are the app's concern now, not ours —
                // leaving translateBuffer/translateCursorPos untouched
                // matches how a real Enter-as-submit never edits the text
                // that was just submitted. Must also return here (not fall
                // through to requestTranslateBufferSync() below) — the field
                // was just submitted, so re-syncing the translated text into
                // it afterward would incorrectly re-populate a field the
                // user just cleared by submitting it.
                if (handledAsAction) return
            }
            key == "SHIFT" || key == "SHIFT_LOCK" -> {
                // Same Sinhala fix as handleKey's "SHIFT" branch: a tap on an
                // auto-lit (non-explicit) one-shot shift makes it explicit
                // rather than cancelling it.
                if (key == "SHIFT" && isSinhalaTyping() &&
                    shiftState.value == ShiftState.ONE_SHOT && !wasExplicitShift
                ) {
                    wasExplicitShift = true
                } else {
                    shiftState.value = when (shiftState.value) {
                        ShiftState.OFF      -> ShiftState.ONE_SHOT
                        ShiftState.ONE_SHOT -> if (key == "SHIFT_LOCK") ShiftState.LOCKED else ShiftState.OFF
                        ShiftState.LOCKED   -> ShiftState.OFF
                    }
                    wasExplicitShift = shiftState.value != ShiftState.OFF
                }
                return // no buffer change — don't fall through to re-translate below
            }
            key == "LANG_TOGGLE" -> {
                // BUG FIX: this is a SEPARATE LANG_TOGGLE handler from the
                // main one in handleKey (used while the translate row is
                // open) — it only flipped currentLanguage.value and never
                // touched wordBuffer/englishBuffer/suggestions the way the
                // main handler does. That left the typing buffers holding
                // whatever partial word was typed under the OLD language,
                // now mismatched against the NEW currentLanguage.value —
                // e.g. toggle mid-word from mix to en, and englishBuffer
                // stays empty while wordBuffer still has the Sinhala partial
                // sitting in it, so suggestions/typing behave like the old
                // mode kept running until translate mode was closed (which
                // does reset everything in closeTranslateMode). Clearing
                // them here the same way keeps behavior consistent with a
                // fresh language switch, matching the main LANG_TOGGLE path.
                wordBuffer.clear()
                englishBuffer.clear()
                resumedWordBeforeCursor = null
                clearSuggestions()
                val newLang = when (currentLanguage.value) {
                    "mix" -> "en"
                    "en"  -> "si"
                    else  -> "mix"
                }
                currentLanguage.value = newLang
                if (!autoShiftAllowed() && shiftState.value == ShiftState.ONE_SHOT && !wasExplicitShift) shiftState.value = ShiftState.OFF
                // Same persistence fix as the main LANG_TOGGLE handler in
                // handleKey — see its comment for the full reasoning. Both
                // handlers must persist via prefs.setDefaultLanguage, or
                // whichever one runs, the toggle can still get silently
                // reverted by the other's stale currentLanguage.value.collect.
                serviceScope.launch { prefs.setDefaultLanguage(newLang) }
                return // language switched; typing buffers reset above
            }
            key.length == 1 -> {
                // Sinhala/mix mode: same case-sensitivity handling as the
                // real typing pipeline's letter branch (n vs N = ණ vs න,
                // etc.) — see handleKey's isSinhalaTyping() branch for the
                // full reasoning; kept identical here so the row's
                // transliteration behaves exactly like normal typing does.
                val typed = if (isSinhalaTyping() && key[0].isLetter()) {
                    val allowShiftHere = shiftState.value != ShiftState.OFF &&
                        (wasExplicitShift || !isCaseSensitiveSinhalaLetter(key))
                    if (allowShiftHere) key.uppercase() else key.lowercase()
                } else if (key[0].isLetter()) {
                    if (shiftState.value != ShiftState.OFF) key.uppercase() else key.lowercase()
                } else {
                    key
                }
                translateBuffer.value = buf.substring(0, pos) + typed + buf.substring(pos)
                translateCursorPos.value = pos + typed.length
                // BUG FIX: mirror into wordBuffer/englishBuffer too — the
                // SAME buffers normal typing uses — instead of a separate
                // translate-only suggestion function. This is what makes
                // updateSuggestions() below produce the exact same
                // suggestion bar (weighted candidates, personal dictionary,
                // mix-mode English spell-check, everything) the user
                // already knows from normal typing, with no duplicated
                // logic to keep in sync with it. Only reasonable because
                // translateBuffer's "current word" and wordBuffer/
                // englishBuffer's contents are meant to be the same thing
                // here — the word currently being typed — just written to
                // two places at once.
                if (isSinhalaTyping()) wordBuffer.append(typed) else englishBuffer.append(typed)
                if (key[0].isLetter() && shiftState.value == ShiftState.ONE_SHOT) {
                    shiftState.value = ShiftState.OFF
                    wasExplicitShift = false
                }
            }
            else -> return // unhandled key (emoji, paste, tools, etc.) — no-op, see doc comment
        }
        updateSuggestions()
        requestTranslateBufferSync()
    }

    /**
     * Suggestion-chip tap while the translate row is open — routes to the
     * row's own buffer instead of the real field (see handleSuggestion for
     * the normal-typing equivalent this mirrors, and the letter branch of
     * handleTranslateKey for why wordBuffer/englishBuffer mirror the
     * translate buffer's current word). Replaces the current word at the
     * cursor with [word], same "replace the word being typed" behaviour as
     * normal typing's suggestion bar, and clears wordBuffer/englishBuffer
     * so the next letter starts a fresh word in both places.
     */
    private fun handleTranslateSuggestion(word: String) {
        val buf = translateBuffer.value
        val pos = translateCursorPos.value.coerceIn(0, buf.length)
        var wordStart = pos
        while (wordStart > 0 && !buf[wordStart - 1].isWhitespace()) wordStart--
        translateBuffer.value = buf.substring(0, wordStart) + word + " " + buf.substring(pos)
        translateCursorPos.value = wordStart + word.length + 1
        wordBuffer.clear()
        englishBuffer.clear()
        clearSuggestions()
        requestTranslateBufferSync()
    }

    /**
     * Converts translateBuffer's current raw contents into the actual
     * source text to translate: mix/Sinhala mode transliterates it exactly
     * the way normal typing would (word by word, so partial-word-in-
     * progress at the cursor still transliterates as far as it's been
     * typed), pure English/mix-without-auto-Sinhala mode uses it as-is.
     * Reuses SinhalaTransliterator directly — a pure function, no
     * InputConnection coupling — rather than duplicating its logic.
     */
    private fun transliterateTranslateBuffer(raw: String): String {
        return transliterateTranslateBufferWithCursor(raw, 0).first
    }

    /**
     * Same transliteration as transliterateTranslateBuffer, but additionally
     * maps [rawCursor] (an offset into [raw], i.e. translateBuffer/
     * translateCursorPos's coordinate space) into the equivalent offset in
     * the transliterated output (translateSourceText's coordinate space).
     *
     * BUG FIX: translateCursorPos is always measured against the RAW
     * buffer, but the row displays translateSourceText — the transliterated
     * text, which is NOT 1:1 with the raw keystrokes that produced it (e.g.
     * "th" → "ත", two keystrokes collapse into one glyph). Previously the
     * raw offset was used directly as if the two were the same length,
     * which only happened to be correct in pure English mode; in Sinhala/
     * mix mode the cursor would render at the wrong spot after almost every
     * keystroke. This transliterates word by word (same splitting as
     * before) and, for whichever word rawCursor falls inside, transliterates
     * just the portion up to rawCursor to find out how many output
     * characters that portion produced — that count, plus the already-
     * finalized output before that word, is the correct display-space
     * offset.
     */
    private fun transliterateTranslateBufferWithCursor(raw: String, rawCursor: Int): Pair<String, Int> {
        if (raw.isEmpty()) return "" to 0
        val clampedCursor = rawCursor.coerceIn(0, raw.length)
        val convertToSinhala = currentLanguage.value != "mix" || cachedMixAutoSinhala
        if (currentLanguage.value == "en" || !convertToSinhala) {
            // FancyTextMapper maps character-for-character (no glyph
            // collapsing), so the raw offset is already correct here.
            val mapped = com.sinkeyboard.keyboard.FancyTextMapper.apply(raw, cachedFancyTextStyle)
            return mapped to clampedCursor.coerceIn(0, mapped.length)
        }
        val result = StringBuilder()
        var displayCursor = -1
        var wordStart = 0
        fun appendWord(start: Int, end: Int) {
            // end is exclusive; a word here never contains whitespace.
            if (displayCursor == -1 && clampedCursor in start..end) {
                // The cursor falls inside (or right at the edge of) this
                // word — transliterate just the prefix up to the cursor to
                // find out how many output characters it produced so far.
                val prefixOut = if (clampedCursor > start) SinhalaTransliterator.transliterate(raw.substring(start, clampedCursor)) else ""
                displayCursor = result.length + prefixOut.length
            }
            if (end > start) result.append(SinhalaTransliterator.transliterate(raw.substring(start, end)))
        }
        for (i in raw.indices) {
            if (raw[i].isWhitespace()) {
                appendWord(wordStart, i)
                if (displayCursor == -1 && clampedCursor == i) displayCursor = result.length
                result.append(raw[i])
                if (displayCursor == -1 && clampedCursor == i + 1) displayCursor = result.length
                wordStart = i + 1
            }
        }
        if (wordStart < raw.length) appendWord(wordStart, raw.length)
        if (displayCursor == -1) displayCursor = result.length
        return result.toString() to displayCursor.coerceIn(0, result.length)
    }

    /**
     * Reverse of transliterateTranslateBufferWithCursor's cursor mapping —
     * given [displayOffset], an offset into the transliterated
     * translateSourceText that the user tapped, finds the corresponding
     * offset in the RAW translateBuffer (translateCursorPos's coordinate
     * space).
     *
     * BUG FIX: moveTranslateCursorTo previously only used the tapped offset
     * directly when translateSourceText.value.length == translateBuffer's
     * raw length, and fell back to "end of buffer" for every tap otherwise
     * — which in practice meant almost every tap while typing Sinhala (the
     * whole point of this keyboard) just moved the cursor to the end
     * regardless of where the user actually tapped, since transliteration
     * almost never preserves length exactly. This walks the same word-by-
     * word transliteration as the forward direction and, for whichever
     * word displayOffset falls inside, transliterates growing prefixes of
     * that word's raw text until the output length reaches displayOffset —
     * the raw prefix length at that point is the correct raw-buffer
     * offset. This is safe against multi-keystroke-to-one-glyph
     * transliteration since it works from the raw side outward rather than
     * assuming a fixed ratio.
     */
    private fun displayOffsetToRawOffset(raw: String, displayOffset: Int): Int {
        if (raw.isEmpty()) return 0
        val convertToSinhala = currentLanguage.value != "mix" || cachedMixAutoSinhala
        if (currentLanguage.value == "en" || !convertToSinhala) {
            // FancyTextMapper is character-for-character — offsets already agree.
            return displayOffset.coerceIn(0, raw.length)
        }
        var displayPos = 0
        var wordStart = 0
        fun rawOffsetWithinWord(start: Int, end: Int, targetDisplayLen: Int): Int {
            // Try successively longer raw prefixes of this word until the
            // transliterated output is at least targetDisplayLen long —
            // returns the shortest raw prefix length whose output reaches
            // that length (i.e. the tap landed within/at the glyph that
            // prefix produced).
            for (rawLen in 0..(end - start)) {
                val out = SinhalaTransliterator.transliterate(raw.substring(start, start + rawLen))
                if (out.length >= targetDisplayLen) return rawLen
            }
            return end - start
        }
        for (i in raw.indices) {
            if (raw[i].isWhitespace()) {
                val wordOut = if (i > wordStart) SinhalaTransliterator.transliterate(raw.substring(wordStart, i)) else ""
                if (displayOffset <= displayPos + wordOut.length) {
                    return wordStart + rawOffsetWithinWord(wordStart, i, displayOffset - displayPos)
                }
                displayPos += wordOut.length
                if (displayOffset == displayPos + 1) return i + 1 // tap landed on the space itself
                displayPos += 1 // the whitespace character itself
                wordStart = i + 1
            }
        }
        if (wordStart < raw.length) {
            val wordOut = SinhalaTransliterator.transliterate(raw.substring(wordStart))
            if (displayOffset <= displayPos + wordOut.length) {
                return wordStart + rawOffsetWithinWord(wordStart, raw.length, displayOffset - displayPos)
            }
        }
        return raw.length
    }

    /**
     * Kicks off a debounced translate request for translateBuffer's current
     * contents, same debounce/staleness-guard shape as the row had before
     * this rewrite — see requestId's doc comment on translateRequestId
     * above. Called after every buffer-changing key in handleTranslateKey.
     */
    private fun requestTranslateBufferSync() {
        val (sourceText, displayCursor) = transliterateTranslateBufferWithCursor(translateBuffer.value, translateCursorPos.value)
        translateSourceText.value = sourceText
        translateSourceCursorDisplay.value = displayCursor
        translateJob?.cancel()
        translateRequestId++
        val requestId = translateRequestId

        if (sourceText.isBlank()) {
            translateResultText.value = ""
            isTranslating.value = false
            translateErrorState.value = TranslateErrorState.NONE
            // Buffer emptied out (e.g. backspaced to nothing) — nothing
            // left to keep synced into the real field either.
            syncTranslationToField(null)
            return
        }

        isTranslating.value = true
        // BUG FIX: don't leave a stale error indicator showing while a new
        // attempt is in flight — each new keystroke gets a clean slate to
        // succeed or fail on its own.
        translateErrorState.value = TranslateErrorState.NONE
        translateJob = serviceScope.launch {
            kotlinx.coroutines.delay(350)
            val result = com.sinkeyboard.data.TranslateService.translate(
                sourceText, translateSourceLang.value, translateTargetLang.value
            )
            // Stale-reply guard — if the user kept editing (or swapped
            // languages, or closed the row) while this request was in
            // flight, requestId no longer matches and the reply must be
            // discarded rather than overwriting newer state.
            if (requestId != translateRequestId) return@launch
            isTranslating.value = false
            when (result) {
                is com.sinkeyboard.data.TranslateService.TranslateResult.Success -> {
                    translateResultText.value = result.text
                    translateErrorState.value = TranslateErrorState.NONE
                    syncTranslationToField(result.text)
                }
                is com.sinkeyboard.data.TranslateService.TranslateResult.NoConnection -> {
                    translateErrorState.value = TranslateErrorState.NO_CONNECTION
                }
                is com.sinkeyboard.data.TranslateService.TranslateResult.ServiceError -> {
                    translateErrorState.value = TranslateErrorState.SERVICE_ERROR
                }
                null -> {
                    // Blank input reached this far (shouldn't normally
                    // happen given the isBlank() check above, but the
                    // service also treats blank as "nothing to do" — not
                    // an error, so no error state either).
                    translateErrorState.value = TranslateErrorState.NONE
                }
            }
        }
    }

    /**
     * Keeps the real target field continuously synced to the translate
     * row's current translation, replacing whatever this same function
     * last wrote there — this is what makes translation "just apply,
     * live, no extra step" the way the user wants, while still letting the
     * row itself be a fully free-form editable buffer (see the
     * translate-state block's doc comment for the overall design).
     *
     * [newTranslation] is the full translated text to sync in, or null to
     * mean "the buffer is now empty, remove whatever was previously
     * synced and leave nothing in its place" (e.g. the user backspaced the
     * row back to nothing).
     *
     * Always deletes exactly [lastFieldSync]'s previous translatedText
     * length before inserting the new one, rather than trying to diff old
     * vs new translation and patch just the changed part — a full replace
     * is simpler and correct for arbitrary edits (the user could have
     * changed the buffer's meaning entirely, not just appended to it), and
     * the whole operation is one batched edit so it appears as a single
     * atomic change to the target app, not a delete-then-insert flicker.
     */
    private fun syncTranslationToField(newTranslation: String?) {
        val ic = currentInputConnection ?: return
        val previous = lastFieldSync
        ic.beginBatchEdit()
        ic.finishComposingText()
        if (previous != null) {
            ic.deleteSurroundingText(previous.translatedText.length, 0)
        }
        if (newTranslation != null && newTranslation.isNotEmpty()) {
            ic.commitText(newTranslation, 1)
            lastFieldSync = LastFieldSync(newTranslation)
        } else {
            lastFieldSync = null
        }
        ic.endBatchEdit()
        syncExpectedCursorPosition(ic)
    }

    /**
     * FIX #10: Removed the `key.length > 8` guard that rejected ZWJ emoji
     * sequences (family emojis, skin-tone variants, flags) which are often
     * longer than 8 UTF-16 chars. Now we only check for emoji code-point ranges.
     * Tool-action strings are excluded because they contain only ASCII letters.
     */
    private fun isEmoji(key: String): Boolean {
        // Tool action strings (e.g. "LANG_TOGGLE") contain only ASCII letters —
        // they will never match the emoji code-point ranges below.
        return key.codePoints().anyMatch { cp ->
            cp in 0x2600..0x27BF ||
            cp in 0x1F300..0x1FAFF ||
            cp in 0x1F900..0x1F9FF ||
            cp in 0x2300..0x23FF ||
            cp in 0x25A0..0x25FF ||
            cp in 0x2B00..0x2BFF
        }
    }

    /**
     * Applies a decoration template around [word] if the feature is on —
     * used only at genuine whole-word commit points (never per-character
     * composing text; see cachedDecorationEnabled's doc comment above for
     * why). [suggestionIndex] is the suggestion bar slot that was tapped
     * (null for commitPendingWord's space/enter path, which has no bar
     * slot); when "Vary styles" is on and an index is available, the style
     * is picked to match exactly what that chip was previewing (via
     * TextDecorator.cycleStyleFor) rather than always the one style saved
     * in cachedDecorationStyle — otherwise the committed text could differ
     * from what the user saw and tapped. When "Vary styles" is on but no
     * index is available (the space/enter commit path has no suggestion
     * chip to match), falls back to cycleStyleFor(0) — the first style in
     * rotation — rather than cachedDecorationStyle, which is NONE by
     * default in vary-styles mode (no single style needs picking) and
     * would otherwise silently commit undecorated text.
     */
    private fun decorate(word: String, suggestionIndex: Int? = null): String {
        if (!cachedDecorationEnabled) return word
        val style = if (cachedDecorationVaryStyles) {
            com.sinkeyboard.keyboard.TextDecorator.cycleStyleFor(suggestionIndex ?: 0)
        } else {
            cachedDecorationStyle
        }
        return com.sinkeyboard.keyboard.TextDecorator.apply(word, style)
    }

    /**
     * Call when hidden-message mode is off, or the field/input session has
     * changed underneath us (e.g. onStartInputView for a new field) — clears
     * the running sentence buffer so a stale session doesn't bleed into a
     * different message or field. Deliberately NOT called on every commit;
     * see commitHiddenMessageSession's own doc comment for the normal reset
     * points (space after a completed send, Enter-as-submit).
     */
    private fun resetHiddenMessageSession() {
        hiddenMessageSessionWords.clear()
        hiddenMessageLastEncodedLength = 0
    }

    /**
     * Adds [plainWord] to the running hidden-message sentence buffer,
     * re-encodes the WHOLE sentence so far as one span, and replaces
     * whatever encoded span is currently on screen with the updated one —
     * see hiddenMessageSessionWords's doc comment for why re-encoding the
     * full sentence (not appending a second independent span) is required.
     * [visiblePattern] is the same per-word decoration/dot-quote pattern
     * ZeroWidthEncoder.encode would otherwise generate for a single word;
     * here it's passed through unchanged as the visible text surrounding
     * the (now full-sentence) hidden payload, so the visible pattern still
     * grows/updates to roughly track the message rather than staying
     * whatever length the first word alone produced.
     * Returns the text to commit to the field (the caller still does the
     * actual delete-old / commit-new via the InputConnection — this
     * function only computes what that new text should be).
     */
    private fun commitHiddenMessageSession(plainWord: String, visiblePattern: String): String {
        if (plainWord.isNotEmpty()) hiddenMessageSessionWords.add(plainWord)
        val fullSentence = hiddenMessageSessionWords.joinToString(" ")
        // hiddenMessageLastEncodedLength is NOT set here — it's set by
        // replaceHiddenMessageSpan once the trailing space is also known
        // (this function only computes the encoded text itself; it doesn't
        // touch the InputConnection or know whether a space will follow).
        return com.sinkeyboard.keyboard.ZeroWidthEncoder.encode(
            hiddenText = fullSentence,
            visibleText = visiblePattern
        )
    }

    /**
     * If "Hidden message" is on, encodes [plainWord] (the real, undecorated
     * word — always the hidden payload, regardless of decoration) as an
     * invisible payload inside a visible pattern. The visible pattern is
     * [styledWord] when decoration/fancy-font styling produced something
     * different from [plainWord] (so decoration ON + hidden-message ON
     * shows the decorated word as the visible "pattern" — the point of
     * passing both here separately instead of only the already-styled
     * text), or ZeroWidthEncoder's own default ".....'''''..." pattern
     * when there's no decoration to show (styledWord == plainWord).
     * No-op (returns [styledWord] unchanged) if the feature is off.
     *
     * IMPORTANT: this only returns what the NEXT word's own visible pattern
     * would look like in isolation — callers that actually commit to the
     * field must go through commitHiddenMessageSession (which folds this
     * word into the running multi-word sentence) rather than committing
     * this function's return value directly, or only the most recent word
     * ends up in the encoded payload. See commitPendingWord/handleSuggestion
     * for the correct two-step call pattern.
     */
    private fun applyHiddenMessage(plainWord: String, styledWord: String): String {
        if (!cachedHiddenMessageEnabled || plainWord.isEmpty()) return styledWord
        val visible = if (styledWord != plainWord) styledWord else ""
        return commitHiddenMessageSession(plainWord, visible)
    }

    /**
     * Deletes the currently-on-screen encoded hidden-message span (if any —
     * see hiddenMessageLastEncodedLength) immediately before committing
     * [newEncodedText] in its place, then commits [trailingText] right
     * after it (may be "" — e.g. commitPendingWord's callers don't all want
     * a trailing space; handleSuggestion's auto-space does).
     * hiddenMessageLastEncodedLength is updated to cover BOTH
     * newEncodedText and trailingText together, as one unit — so the *next*
     * word's delete-before-replace removes exactly "this span + whatever
     * followed it" and nothing more/less. Passing trailingText as a
     * parameter (rather than this function always adding its own fixed
     * space, or the caller adding a space via a separate commitText call
     * afterward) is what keeps that length accurate for every caller: a
     * space added outside this function, after it returns, wouldn't be
     * reflected in hiddenMessageLastEncodedLength, and the following word's
     * delete would then be one character short — clipping the tail of the
     * new span while leaving the stray old trailing character behind.
     */
    private fun replaceHiddenMessageSpan(
        ic: android.view.inputmethod.InputConnection?,
        newEncodedText: String,
        trailingText: String = ""
    ) {
        if (hiddenMessageLastEncodedLength > 0) {
            ic?.deleteSurroundingText(hiddenMessageLastEncodedLength, 0)
        }
        ic?.commitText(newEncodedText, 1)
        if (trailingText.isNotEmpty()) ic?.commitText(trailingText, 1)
        hiddenMessageLastEncodedLength = newEncodedText.length + trailingText.length
    }

    /**
     * Mix-mode counterpart to maybeAutocorrectAndCommitSpace's / ENTER's
     * quick-text expansion. Mix mode doesn't commit anything to the field
     * live per letter the way English mode does — the raw Latin typed so
     * far sits only in wordBuffer until commitPendingWord() transliterates
     * and commits it at the word boundary (see that function's doc
     * comment) — so unlike the English path, there's nothing already on
     * screen to delete here; this only needs to check wordBuffer's raw
     * text against the shortcut cache and, on a match, commit the
     * expansion directly instead of calling commitPendingWord() at all.
     *
     * Returns true if a shortcut matched and was committed (caller should
     * skip its normal commitPendingWord() call and append [trailing]
     * itself was already handled here), false if there was no match
     * (caller should fall through to its normal commitPendingWord() path).
     */
    private fun tryExpandMixQuickText(ic: android.view.inputmethod.InputConnection?, trailing: String): Boolean {
        if (!cachedQuickTextEnabled) return false
        if (currentLanguage.value != "mix") return false
        val raw = wordBuffer.toString()
        if (raw.isBlank()) return false
        val expansion = com.sinkeyboard.data.shortcut.ShortcutRepository.expand(raw, shortcutCache) ?: return false
        // Same resumed-word handling as commitPendingWord — if wordBuffer's
        // contents came from tapping back into an existing on-screen word
        // rather than being typed fresh, that original text is still
        // sitting in the field as plain text and must be deleted first, or
        // the expansion would land beside it instead of replacing it.
        if (ic != null) consumeResumedWordIfStillPresent(ic) else resumedWordBeforeCursor = null
        // See the matching comment in commitPendingWord's fix for why this
        // doesn't rely on setComposingText("", 1) to clear the on-screen
        // preview — some hosts (e.g. this dialog's Compose TextField) don't
        // reliably replace the composing span that way, which left the
        // typed shortcut on screen with the expansion committed beside it
        // instead of over it.
        //
        // Wrapped in beginBatchEdit/endBatchEdit — same fix and same
        // reasoning as commitPendingWord: hosts that reconcile their own
        // text buffer per InputConnection call (Compose's BasicTextField)
        // can otherwise apply deleteSurroundingText against a buffer that
        // hasn't caught up with the finishComposingText() just before it,
        // deleting the wrong span. Batching makes the whole sequence atomic.
        ic?.beginBatchEdit()
        ic?.finishComposingText()
        if (raw.isNotEmpty()) ic?.deleteSurroundingText(raw.length, 0)
        ic?.commitText(expansion, 1)
        if (trailing.isNotEmpty()) ic?.commitText(trailing, 1)
        ic?.endBatchEdit()
        wordBuffer.clear()
        clearSuggestions()
        // Without this, the cursor move this commit just caused gets
        // misread by onUpdateSelection as an external jump — see the
        // matching fix/comment in maybeAutocorrectAndCommitSpace — which
        // would resume the just-committed expansion back into wordBuffer
        // and duplicate it on the next word boundary.
        if (ic != null) syncExpectedCursorPosition(ic)
        return true
    }

    /**
     * Commits whatever's in wordBuffer to the real field. [trailing] is
     * extra text (typically a single space) to commit immediately
     * afterward, inside the SAME batch edit as the word commit itself —
     * see the beginBatchEdit/endBatchEdit comment below for why this must
     * not be a separate, later InputConnection call.
     */
    private fun commitPendingWord(trailing: String = "") {
        if (wordBuffer.isEmpty()) {
            // BUG FIX: there's no pending word to commit, but `trailing`
            // (e.g. the space from the SPACE key handler) still needs to
            // reach the field. Returning here unconditionally used to
            // silently drop it, which is why SPACE appeared to do nothing
            // in Sinhala/mix mode whenever the buffer was already empty —
            // pressing space twice in a row, or right after punctuation,
            // an emoji, or a freshly committed suggestion chip.
            if (trailing.isNotEmpty()) {
                currentInputConnection?.commitText(trailing, 1)
            }
            return
        }
        val ic = currentInputConnection
        val raw = wordBuffer.toString()
        // What's actually showing on screen right now as composing text —
        // captured before anything below touches wordBuffer. For mix mode
        // this equals raw (see renderStyledBuffer's doc comment); for pure
        // Sinhala mode it's the *transliterated* preview (e.g. "ද" for "d"),
        // a different length than raw, which is why the delete below needs
        // this and not raw.length.
        val onScreenPreview = renderStyledBuffer()
        // Mix mode: commit the raw Latin text as typed unless the user has
        // turned on "auto-convert to Sinhala" in settings — pure "si" mode
        // always converts, same as before.
        val convertToSinhala = currentLanguage.value != "mix" || cachedMixAutoSinhala
        val plainWord = if (convertToSinhala) SinhalaTransliterator.transliterate(raw) else raw
        val decorated = decorate(
            if (convertToSinhala) plainWord
            else com.sinkeyboard.keyboard.FancyTextMapper.apply(raw, cachedFancyTextStyle)
        )
        // Hidden message wraps LAST, after decoration — see
        // applyHiddenMessage's doc comment for why the real undecorated
        // word (not the decorated form) is always what's actually hidden.
        val finalWord = applyHiddenMessage(plainWord = if (convertToSinhala) plainWord else raw, styledWord = decorated)
        // Clear the composing span before committing finalWord.
        //
        // setComposingText("", 1) is the "textbook" way to do this — on a
        // standard Android InputConnection it replaces the existing
        // composing span's contents with nothing. But some InputConnection
        // implementations don't reliably perform that replace; Compose's
        // TextField/OutlinedTextField (which is what Settings > Quick
        // text's "Add shortcut" dialog uses) is one of them — calling it
        // there could leave onScreenPreview's characters (the just-typed
        // preview, e.g. "dd") still sitting on screen, with finalWord then
        // committed right beside it instead of over it, i.e. exactly the
        // doubling reported when hitting space/enter after typing in
        // Sinhala/mix mode inside that dialog.
        //
        // finishComposingText() first converts the span into plain
        // committed text (a no-op if there's no active span), so its
        // length is then always safe to delete unconditionally via
        // deleteSurroundingText — this doesn't depend on setComposingText's
        // replace behaviour at all, the same defensive approach the
        // quick-text expansion paths above already use (explicit
        // deleteSurroundingText rather than trusting a composing-span
        // replace).
        //
        // The whole finishComposingText -> deleteSurroundingText ->
        // commitText sequence is wrapped in beginBatchEdit/endBatchEdit
        // (same pattern as syncTranslationToField) so the host sees it as
        // ONE atomic edit instead of 2-3 separate ones. Without this,
        // hosts that reconcile their own text buffer against each
        // InputConnection call independently — Compose's BasicTextField
        // does this, e.g. this app's own Typing Test screen — could
        // recompute deleteSurroundingText's cursor-relative range against
        // a buffer state that hadn't yet caught up with the
        // finishComposingText() that just ran a moment earlier, deleting
        // the wrong span (observed as the previous word + its trailing
        // space vanishing, or the new word landing beside stale text,
        // right when SPACE is pressed in Sinhala/mix mode). Batching
        // removes that gap entirely: the host applies all three commands
        // against one consistent snapshot before reporting anything back.
        //
        // [trailing] (e.g. the space that follows a word at SPACE) is
        // committed inside this SAME batch, right after finalWord — not as
        // a separate call after endBatchEdit(). Previously the SPACE
        // handler called commitPendingWord() and then, once it returned
        // (batch already closed), made its own separate commitText(" ", 1)
        // call for the trailing space. That second call was exactly as
        // vulnerable to the stale-buffer race described above as the
        // original unbatched delete+commit was: Compose's BasicTextField
        // could reconcile it against a buffer that hadn't caught up with
        // this function's own batch yet. Folding it into the same batch
        // removes that gap the same way batching finalWord's own commit
        // did.
        ic?.beginBatchEdit()
        ic?.finishComposingText()
        // Remove a tapped-back-into word by its REAL on-screen text first:
        // for a Latin word (e.g. "kohoma") the rendered Sinhala preview has
        // a different length and would delete the wrong characters.
        val removedResumedWord = if (ic != null) consumeResumedWordIfStillPresent(ic) else false
        if (!removedResumedWord && onScreenPreview.isNotEmpty()) ic?.deleteSurroundingText(onScreenPreview.length, 0)
        // If this word was resumed from an existing on-screen word (cursor
        // tapped back into it — see reseedSuggestionsForWordAtCursor), that
        // original text is still sitting in the field as plain committed
        // text; delete exactly it before committing finalWord, or this
        // would insert a second copy right beside the first instead of
        // replacing it. Ordinary fresh-typed words never set this, so this
        // is a no-op for the normal case. Verifies the text is still really
        // there first — see consumeResumedWordIfStillPresent's doc comment.
        if (ic != null) consumeResumedWordIfStillPresent(ic) else resumedWordBeforeCursor = null
        // Hidden message: finalWord already contains the WHOLE sentence's
        // encoding (see commitHiddenMessageSession) when the feature is on,
        // so the previous word's span must be deleted first — a plain
        // commitText here would leave both spans on screen. When the
        // feature is off, finalWord is just the ordinary styled word and
        // this is equivalent to the old plain commitText call
        // (hiddenMessageLastEncodedLength stays 0, so no delete happens).
        if (cachedHiddenMessageEnabled) {
            replaceHiddenMessageSpan(ic, finalWord)
        } else {
            ic?.commitText(finalWord, 1)
        }
        if (trailing.isNotEmpty()) {
            ic?.commitText(trailing, 1)
            if (cachedHiddenMessageEnabled) hiddenMessageLastEncodedLength += trailing.length
        }
        ic?.endBatchEdit()
        ic?.let { syncExpectedCursorPosition(it) }
        wordBuffer.clear()
        clearSuggestions()
        // Learn the plain (unstyled, un-decorated) word, not the fancy-font
        // glyphs or decoration wrapping, so the personal dictionary and
        // future suggestions stay in normal text.
        learnWord(if (convertToSinhala) plainWord else raw, if (convertToSinhala) "si" else "en")
        // See onUpdateSelection's doc comment. Redundant when called from
        // within handleKey (which syncs again at its own end) but needed
        // for commitPendingWord's other callers (e.g. onFinishInputView) —
        // harmless either way since it just re-reads the real position.
        ic?.let { syncExpectedCursorPosition(it) }
    }

    /**
     * Call when committing extra text (typically a newline) as its own,
     * later InputConnection edit — i.e. NOT immediately adjacent to a
     * commitPendingWord() call, unlike SPACE's trailing space which is now
     * folded into commitPendingWord()'s own batch (see that function's doc
     * comment). Syncs cursor tracking and keeps hiddenMessageLastEncodedLength
     * accurate the same way that inline batching does for SPACE.
     */
    private fun appendTrailingAfterHiddenMessageCommit(ic: android.view.inputmethod.InputConnection?, text: String) {
        ic?.commitText(text, 1)
        ic?.let { syncExpectedCursorPosition(it) }
        if (cachedHiddenMessageEnabled) hiddenMessageLastEncodedLength += text.length
    }

    /**
     * Pure-English SPACE handling: the word was already committed to the
     * field live, letter by letter, as the user typed it (see the per-letter
     * "else" branch in handleKey, which uses ic.commitText, not composing
     * text) — so by the time SPACE is pressed, exactly what the user typed
     * is already on screen. SPACE therefore only ever commits the space
     * itself; it never silently rewrites what's already there.
     *
     * Autocorrect is intentionally NOT applied here. A spell-checker
     * correction, if one exists for this word, only ever reaches the user
     * via the suggestion strip (see updateSuggestions/handleSuggestion) —
     * committed only if they actually tap it. This keeps typing predictable:
     * what you type is what stays, unless you deliberately pick a
     * suggestion.
     */
    private fun maybeAutocorrectAndCommitSpace(ic: android.view.inputmethod.InputConnection) {
        val typed = englishBuffer.toString()
        // Whatever word is here — freshly typed or resumed from an existing
        // on-screen word via reseedSuggestionsForWordAtCursor — is already
        // exactly what's on screen. Nothing left to delete or re-commit;
        // resumedWordBeforeCursor just needs clearing so it can't linger
        // into a later, unrelated commit.
        resumedWordBeforeCursor = null

        // "Quick text" shortcut expansion (Settings > Quick text) — e.g.
        // "gm" -> "Good morning". Checked before the plain-space path
        // below: if typed matches a saved shortcut, replace what's already
        // on screen (exactly `typed`, per the doc comment above) with the
        // expansion instead of committing the shortcut text itself.
        if (cachedQuickTextEnabled && typed.isNotBlank()) {
            val expansion = com.sinkeyboard.data.shortcut.ShortcutRepository.expand(typed, shortcutCache)
            if (expansion != null) {
                ic.deleteSurroundingText(typed.length, 0)
                ic.commitText(expansion, 1)
                ic.commitText(" ", 1)
                clearAutocorrectUndoIfAny()
                englishBuffer.clear()
                lastSpellCheckVerdict = null
                // Without this, the onUpdateSelection() callback for the
                // cursor move this delete+commit just caused arrives with
                // pendingSelfEdits == 0, gets compared against the stale
                // pre-expansion expectedCursorPosition, and is wrongly
                // classified as an external cursor jump. That re-runs
                // reseedSuggestionsForWordAtCursor, which reads the
                // expansion word right before the cursor and re-appends it
                // into englishBuffer — so the *next* space/enter re-commits
                // it again, making the expansion appear doubled.
                syncExpectedCursorPosition(ic)
                return
            }
        }

        ic.commitText(" ", 1)
        clearAutocorrectUndoIfAny()
        if (typed.isNotBlank()) {
            learnWord(typed, "en")
        }
        englishBuffer.clear()
        lastSpellCheckVerdict = null
    }

    /**
     * Reverts the most recent autocorrect (see maybeAutocorrectAndCommitSpace):
     * deletes the corrected word + trailing space it committed and retypes
     * exactly what the user originally typed, then a space, so the visible
     * result matches what would be on screen had autocorrect never fired.
     * Also re-learns the original word — one deliberate revert is a much
     * stronger signal than the single autocorrect that preceded it, so it
     * should outweigh that one auto-learned "correction" going forward.
     */
    private fun undoAutocorrect() {
        val undo = autocorrectUndo.value ?: return
        val ic = currentInputConnection ?: return
        val deleteLength = undo.correctedWord.length + if (undo.hadTrailingSpace) 1 else 0
        ic.deleteSurroundingText(deleteLength, 0)
        ic.commitText(undo.originalTyped, 1)
        if (undo.hadTrailingSpace) ic.commitText(" ", 1)
        learnWord(undo.originalTyped, "en")
        autocorrectUndo.value = null
        syncExpectedCursorPosition(ic)
    }

    /**
     * Clears a pending autocorrect-undo chip without acting on it — called
     * from every edit path that isn't undoAutocorrect() itself, so the chip
     * only ever stays visible for the single word it was created for. Kept
     * as its own function (rather than inlining `autocorrectUndo.value =
     * null` everywhere) so every call site reads as an intentional
     * "this edit invalidates any pending undo" rather than looking like
     * unrelated cleanup.
     */
    private fun clearAutocorrectUndoIfAny() {
        if (autocorrectUndo.value != null) autocorrectUndo.value = null
    }

    /**
     * Bridges GestureTypingOverlay's raw swiped-letter sequence to actual
     * word candidates. Called from KeyboardView's onSwipeGesture — see that
     * param's doc comment for why this lives here rather than in the
     * Compose layer (it needs wordRepo + a coroutine context, neither of
     * which the overlay itself has).
     *
     * [language] is whatever GestureTypingOverlay was showing when the
     * swipe happened (currentLanguage.value at drag-start). "si"/"en" score
     * against their one matching dictionary as before. "mix" doesn't have a
     * single fixed dictionary, so instead of bailing out with no
     * candidates it now scores the swipe against *both* dictionaries and
     * merges the results — same subsequence/length heuristic run twice,
     * best matches from either language interleaved by score. This mirrors
     * how mix mode already treats typed (non-gesture) input: both
     * languages are live candidates at once, not a hard either/or choice.
     */
    private suspend fun resolveGestureCandidates(letters: String, language: String): List<String> {
        if (letters.length < 2) return emptyList()

        val languages = if (language == "mix") listOf("si", "en") else listOf(language)
        if (languages.any { it != "si" && it != "en" }) return emptyList()

        // GestureWordMatcher's full path-shape scoring already ran inside
        // GestureTypingOverlay (which has the actual on-screen key
        // coordinates) to reduce the raw touch path down to this plain
        // letter sequence. Ranking here works directly off that string via
        // subsequence/length heuristics instead, which keeps this function
        // independent of Compose/coordinate state — it only ever receives
        // a String from the overlay, never screen positions.
        //
        // For mix mode, each language's dictionary is ranked separately
        // (its own scores aren't comparable across languages purely by
        // number, since e.g. word-length distributions differ), then the
        // two ranked lists are interleaved so the best candidate from
        // whichever language matched more cleanly comes first, rather than
        // one language's whole list always winning over the other's.
        val rankedPerLanguage = languages.mapNotNull { lang ->
            // topWords (frequency-capped), not allWords: wordlist_si.txt is
            // now a 200K-word frequency corpus (see DictionarySeeder's
            // v2->v3 note), and scoring every candidate against the swipe
            // path on every single gesture doesn't scale to that — see
            // WordDao.getTopForLanguage's doc comment.
            val dictionary = wordRepo.topWords(lang)
            if (dictionary.isEmpty()) null else rankWordsByLetterSequence(letters, dictionary)
        }
        if (rankedPerLanguage.isEmpty()) return emptyList()
        if (rankedPerLanguage.size == 1) return rankedPerLanguage[0].take(5)

        val merged = LinkedHashSet<String>()
        var index = 0
        while (merged.size < 5) {
            var addedAny = false
            for (ranked in rankedPerLanguage) {
                if (index < ranked.size) {
                    merged.add(ranked[index])
                    addedAny = true
                    if (merged.size >= 5) break
                }
            }
            if (!addedAny) break
            index++
        }
        return merged.toList()
    }

    /**
     * Scores every word in [dictionary] against the swiped [letters]
     * sequence and returns the best matches, best first. This is a
     * simpler, coordinate-free companion to GestureWordMatcher's full
     * path-shape scoring (which already ran inside GestureTypingOverlay to
     * reduce the raw touch path down to this letter sequence in the first
     * place) — it doesn't need key positions, only string containment, so
     * it can run here in the service without threading screen coordinates
     * across the Compose/service boundary.
     *
     * Scoring favors words whose letters appear as a subsequence of
     * [letters] in the same relative order (how a real swipe naturally
     * traces a word's letters), then breaks ties by how close the
     * candidate's length is to the swiped sequence's length and by
     * dictionary frequency already baked into [dictionary]'s ordering
     * (WordDao.getAllForLanguage sorts by frequency DESC, and this
     * function's own sortedBy is stable, so equal-scoring words keep that
     * frequency order).
     */
    private fun rankWordsByLetterSequence(letters: String, dictionary: List<String>): List<String> {
        val swiped = letters.lowercase()
        return dictionary
            .mapNotNull { word ->
                val lower = word.lowercase()
                val subsequenceCost = subsequenceGapCost(swiped, lower) ?: return@mapNotNull null
                val lengthPenalty = kotlin.math.abs(lower.length - swiped.length)
                word to (subsequenceCost + lengthPenalty)
            }
            .sortedBy { it.second }
            .map { it.first }
    }

    /**
     * Null if [word]'s letters don't all appear in [swiped] in order (not a
     * plausible match for this swipe at all). Otherwise, the total gap
     * between consecutive matched letters' positions in [swiped] — a small
     * gap means the swipe passed directly from one of the word's letters to
     * the next with nothing else "detected" in between, which is what a
     * clean, accurate swipe for that exact word looks like; a large gap
     * means the swipe path wandered near a lot of other keys along the way,
     * so it's a weaker match even though every letter technically appears
     * in order.
     */
    private fun subsequenceGapCost(swiped: String, word: String): Int? {
        var searchFrom = 0
        var totalGap = 0
        var lastIndex = -1
        for (ch in word) {
            val idx = swiped.indexOf(ch, searchFrom)
            if (idx == -1) return null
            if (lastIndex >= 0) totalGap += (idx - lastIndex - 1).coerceAtLeast(0)
            lastIndex = idx
            searchFrom = idx + 1
        }
        return totalGap
    }

    /**
     * Commits the word GestureTypingOverlay/resolveGestureCandidates
     * resolved a swipe to. Unlike commitPendingWord()/handleSuggestion(),
     * there's no Latin-to-Sinhala transliteration step needed here: gesture
     * matching scores directly against wordRepo's stored words, which for
     * "si" are already real Sinhala-script text (that's what got learned/
     * seeded into the dictionary in the first place), not a Latin buffer
     * awaiting conversion. So this only needs to apply English fancy-text
     * styling where relevant and commit, mirroring handleSuggestion's
     * trailing-space/learn/undo-clearing behaviour for consistency with
     * how picking an ordinary suggestion feels.
     */
    private fun commitGestureWord(word: String) {
        val ic = currentInputConnection ?: return
        clearAutocorrectUndoIfAny()
        wordBuffer.clear()
        englishBuffer.clear()
        resumedWordBeforeCursor = null
        val language = if (isSinhalaTyping()) "si" else "en"
        val styled = decorate(
            if (language == "en") {
                com.sinkeyboard.keyboard.FancyTextMapper.apply(word, cachedFancyTextStyle)
            } else {
                word
            }
        )
        ic.commitText(styled, 1)
        ic.commitText(" ", 1)
        learnWord(word, language)
        clearSuggestions()
        updateSuggestions()
        syncExpectedCursorPosition(ic)
    }

    /**
     * User picked a suggestion from the strip (spell-checker word, Sinhala
     * transliteration variant, or a word learned from their own typing).
     * After committing it we also add a trailing space, since picking a
     * suggestion means the word is finished and the user will keep typing.
     */
    private fun handleSuggestion(word: String, suggestionIndex: Int? = null) {
        val ic = currentInputConnection ?: return
        if (emailChipShowing && word == cachedSavedEmail) {
            // Saved-email chip: insert exactly the address — no learning, no
            // trailing space (some email/login fields reject whitespace).
            emailChipShowing = false
            ic.commitText(word, 1)
            clearSuggestions()
            return
        }
        // Picking a suggestion is a separate edit from whatever autocorrect
        // last did — same reasoning as the clearAutocorrectUndoIfAny() call
        // at the top of handleKey.
        clearAutocorrectUndoIfAny()
        // The whole delete-old / commit-new / trailing-space sequence below
        // is wrapped in one beginBatchEdit/endBatchEdit — same fix and same
        // reasoning as commitPendingWord's: finishComposingText(),
        // deleteSurroundingText(), commitText(), and the trailing
        // commitText(" ", 1) were previously four separate InputConnection
        // calls. On Compose's BasicTextField (this app's own Typing Test
        // screen uses it) that gap between calls was exactly where the
        // previous word could get wiped instead of just the intended
        // composing text — tapping a suggestion chip goes through this
        // function, not commitPendingWord(), so it needed the identical fix
        // separately.
        ic.beginBatchEdit()
        if (isSinhalaTyping()) {
            // In mix mode the suggestion bar can hold both a Sinhala rendering
            // and the raw-Latin English reading of the same buffer (see
            // fetchEnglishSuggestionsForMix) — style and learn each into its
            // matching path rather than always treating it as Sinhala.
            val pickedEnglish = currentLanguage.value == "mix" &&
                word.equals(mixEnglishQuery, ignoreCase = true)
            val decorated = if (pickedEnglish)
                decorate(com.sinkeyboard.keyboard.FancyTextMapper.apply(word, cachedFancyTextStyle), suggestionIndex)
            else decorate(word, suggestionIndex)
            val toCommit = applyHiddenMessage(plainWord = word, styledWord = decorated)
            // See commitPendingWord's fix comment for why this doesn't rely
            // on setComposingText("", 1) alone to clear the on-screen
            // preview — some hosts (e.g. Settings > Quick text's "Add
            // shortcut" dialog, a Compose TextField) don't reliably replace
            // the composing span that way, which left the raw typed text
            // on screen with the picked suggestion committed beside it
            // instead of over it. onScreenPreview is captured before this
            // clears anything, so it reflects exactly what's displayed.
            val onScreenPreview = renderStyledBuffer()
            // What the user actually typed for this word — kept for the
            // "remember which reading I picked" learning further down.
            val rawTypedForLearning = wordBuffer.toString()
            ic.finishComposingText()
            // Tapped-back-into word (possibly Latin, e.g. "kohoma"): remove
            // it by its real on-screen text, not the rendered preview.
            val removedResumedWord = consumeResumedWordIfStillPresent(ic)
            if (!removedResumedWord && onScreenPreview.isNotEmpty()) ic.deleteSurroundingText(onScreenPreview.length, 0)
            if (cachedHiddenMessageEnabled) {
                // The auto-space below (after this if/else) is folded in
                // here as trailingText instead — see replaceHiddenMessageSpan's
                // doc comment for why a separately-committed space would
                // desync hiddenMessageLastEncodedLength from what's actually
                // on screen.
                replaceHiddenMessageSpan(ic, toCommit, trailingText = " ")
            } else {
                ic.commitText(toCommit, 1)
            }
            wordBuffer.clear()
            resumedWordBeforeCursor = null
            // BUG FIX: previously the mix-mode suggestion buckets
            // (mixSinhalaSuggestions/mixEnglishSuggestions) weren't reset
            // here. wordBuffer.clear() alone doesn't stop a still-in-flight
            // spell-checker reply for the just-committed word from later
            // calling recomputeMixSuggestions() and re-showing a stale
            // suggestion for a word that's already been typed — clearing
            // here (via the same helper onUpdateSelection/etc. use) closes
            // that window and also invalidates the in-flight request id.
            clearSuggestions()
            learnWord(word, if (pickedEnglish) "en" else "si")
            // Remember which reading was picked for this typing so it ranks
            // first next time (see WordRepository.rankSinhalaVariants). Only
            // explicit taps on Latin typing count: a "resumed" on-screen word
            // has Sinhala text in the buffer, and next-word predictions have
            // an empty one.
            if (!pickedEnglish && !cachedIncognitoEnabled &&
                rawTypedForLearning.isNotEmpty() && rawTypedForLearning.all { it.code < 128 }
            ) {
                serviceScope.launch { wordRepo.learnVariantChoice(rawTypedForLearning, word) }
            }
        } else {
            // Delete the length of what's actually on screen (the styled/
            // fancy text as it was live-typed — NOT decoration, since
            // decoration is only ever applied at this final commit step,
            // never to the letter-by-letter text already sitting in the
            // field), not the plain-text buffer length — fancy fonts map
            // many letters to surrogate-pair Unicode glyphs (2 UTF-16 units
            // each), so the two lengths can differ and a raw-length delete
            // leaves stray fancy characters behind.
            val committedStyled = com.sinkeyboard.keyboard.FancyTextMapper.apply(
                englishBuffer.toString(), cachedFancyTextStyle
            )
            val len = committedStyled.length
            if (len > 0) ic.deleteSurroundingText(len, 0)
            val decorated = decorate(com.sinkeyboard.keyboard.FancyTextMapper.apply(word, cachedFancyTextStyle), suggestionIndex)
            val styled = applyHiddenMessage(plainWord = word, styledWord = decorated)
            if (cachedHiddenMessageEnabled) {
                replaceHiddenMessageSpan(ic, styled, trailingText = " ")
            } else {
                ic.commitText(styled, 1)
            }
            englishBuffer.clear()
            resumedWordBeforeCursor = null
            clearSuggestions()
            learnWord(word, "en")
        }
        // Auto-space after applying a suggestion — already committed as
        // part of replaceHiddenMessageSpan's trailingText above when hidden
        // message mode is on (see that function's doc comment for why it
        // can't be a separate commitText call in that case); only commit it
        // here for the ordinary, feature-off path. Still inside the same
        // batch opened above — see this function's own batching comment.
        if (!cachedHiddenMessageEnabled) ic.commitText(" ", 1)
        ic.endBatchEdit()
        updateAutoShift(ic)
        // Word just finished — offer a next-word prediction instead of
        // leaving the suggestion bar empty.
        updateSuggestions()
        // See onUpdateSelection's doc comment — this edits the field outside
        // handleKey's own sync call, so it needs its own.
        syncExpectedCursorPosition(ic)
    }

    /**
     * Persist [word] into the personal dictionary (Room) so it can be
     * suggested later. Also learns the (previous word -> this word) pair
     * for next-word prediction, provided the previous word was committed
     * in the same language — mixing languages mid-pair would only ever
     * produce noise, never a useful prediction. The pair is learned before
     * [lastCommittedWord] is updated, so it always reflects "what came
     * before this word", not itself.
     */
    private fun learnWord(word: String, language: String) {
        if (word.isBlank()) return
        val prev = lastCommittedWord
        val prevLanguage = lastCommittedLanguage
        // Incognito: skip the actual dictionary/bigram writes, but still
        // update lastCommittedWord/lastCommittedLanguage below — those only
        // drive in-session next-word prediction ordering for the rest of
        // this typing session, not persisted storage, so keeping them
        // updated doesn't leak anything once Incognito ends and just keeps
        // suggestions coherent while it's on.
        if (!cachedIncognitoEnabled) {
            serviceScope.launch {
                wordRepo.learn(word, language)
                if (prev.isNotBlank() && prevLanguage == language) {
                    wordRepo.learnBigram(prev, word, language)
                }
                // Real word-count for the Profile screen — learnWord() is
                // only ever called with words the user actually typed and
                // finished (see this function's doc comment), never pasted
                // text, so this is a true "words typed" counter.
                statsRepo.recordWordTyped()
            }
        }
        lastCommittedWord = word
        lastCommittedLanguage = language
    }

    /**
     * Converts an app-private sticker file path (StickerEntity.filePath)
     * into a content:// Uri other apps can actually read, via the
     * FileProvider declared in the manifest. External (WhatsApp/Telegram)
     * stickers never go through this — they already have their own
     * content:// Uri from DocumentFile.
     */
    private fun stickerContentUri(filePath: String): android.net.Uri =
        androidx.core.content.FileProvider.getUriForFile(
            this,
            "$packageName.stickerprovider",
            java.io.File(filePath)
        )

    /**
     * Launches the system gallery picker (via StickerPickerActivity, since
     * this Service can't host an ActivityResultLauncher itself — see that
     * class's doc comment) for Board.STICKER_CREATE's "Image Sticker"
     * option. On completion the picked image's temp file path is handed to
     * StickerEditActivity, a full-screen Activity of its own — not rendered
     * inline inside the keyboard's Compose tree — so the user can crop/zoom
     * the photo and add a text caption (matching WhatsApp's own sticker
     * maker) on a screen that isn't constrained to the keyboard's docked
     * panel size. See StickerEditActivity's doc comment for why this needs
     * to be its own Activity rather than a pushed Board state.
     */
    fun pickImageForSticker() {
        com.sinkeyboard.ime.StickerPickerActivity.onImagePicked = { tempPath ->
            if (tempPath != null) {
                val editIntent = android.content.Intent(this, com.sinkeyboard.ime.StickerEditActivity::class.java).apply {
                    putExtra(com.sinkeyboard.ime.StickerEditActivity.EXTRA_IMAGE_PATH, tempPath)
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(editIntent)
                } catch (e: Exception) {
                    android.widget.Toast.makeText(
                        this@SinKeyInputMethodService,
                        "Couldn't open the sticker editor — try again",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                android.widget.Toast.makeText(
                    this@SinKeyInputMethodService,
                    "Couldn't read that image",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        val intent = android.content.Intent(this, com.sinkeyboard.ime.StickerPickerActivity::class.java).apply {
            putExtra(com.sinkeyboard.ime.StickerPickerActivity.EXTRA_MODE, com.sinkeyboard.ime.StickerPickerActivity.MODE_IMAGE)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            // Most likely cause: the OEM/platform blocked a background
            // activity start from this IME process. "Current input method"
            // is documented as an exception to that restriction, but some
            // OEM skins (or a moment where the IME briefly isn't considered
            // foreground) can still reject it — surfacing this beats a
            // silent no-op, which otherwise looks exactly like "does nothing".
            android.widget.Toast.makeText(
                this,
                "Couldn't open the picker — try again",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Launches SinKey's own Settings tab (MainActivity) from the keyboard's
     * "Settings" pill button — see AppsMicBar's onOpenAppSettings doc
     * comment (replaces the old mic button, which never did real voice
     * typing — just sendDefaultEditorAction(true)). A real member function
     * called by reference (::openAppSettingsFromKeyboard) rather than an
     * inline lambda at the KeyboardView(...) call site: written inline
     * there, `this`/`startActivity` sat inside the Composable lambda tree
     * and failed to resolve to the Service at all (build error) — as a
     * member function, `this` is unambiguous.
     */
    private fun openAppSettingsFromKeyboard() {
        val intent = android.content.Intent(this, com.sinkeyboard.MainActivity::class.java).apply {
            addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(com.sinkeyboard.MainActivity.EXTRA_OPEN_TAB, com.sinkeyboard.MainActivity.TAB_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            android.util.Log.w("SinKey", "Failed to open Settings from keyboard", e)
        }
    }

    /**
     * Called from KeyboardView when the user taps "Add to stickers" on
     * Board.STICKER_EDIT. Composites [pendingStickerImagePath]'s image with
     * the crop/zoom/text the editor collected, saves it as a sticker, then
     * pops back to Board.STICKER. [fontTypeface] is resolved here (an
     * Android framework type) from the editor's UI-layer StickerFontStyle
     * enum, keeping StickerRepository/StickerFileStore free of any Compose
     * dependency.
     */
    fun saveEditedImageSticker(
        imageScale: Float,
        imageOffsetXFraction: Float,
        imageOffsetYFraction: Float,
        shape: com.sinkeyboard.keyboard.StickerShape,
        text: String,
        textColor: Int,
        textSizeFraction: Float,
        textXFraction: Float,
        textYFraction: Float,
        fontTypeface: android.graphics.Typeface,
        outlineEnabled: Boolean
    ) {
        val tempPath = pendingStickerImagePath.value ?: return
        pendingStickerImagePath.value = null
        serviceScope.launch {
            val created = stickerRepo.createFromImageEdit(
                sourceFile = java.io.File(tempPath),
                imageScale = imageScale,
                imageOffsetXFraction = imageOffsetXFraction,
                imageOffsetYFraction = imageOffsetYFraction,
                shape = shape,
                text = text,
                textColor = textColor,
                textSizeFraction = textSizeFraction,
                textXFraction = textXFraction,
                textYFraction = textYFraction,
                fontTypeface = fontTypeface,
                outlineEnabled = outlineEnabled
            )
            if (!created) {
                android.widget.Toast.makeText(
                    this@SinKeyInputMethodService,
                    "Couldn't save that sticker",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            // Pop both STICKER_EDIT and STICKER_CREATE, landing back on the
            // sticker tray (Board.STICKER) where the new sticker now shows up.
            val stack = boardStack.value
            boardStack.value = if (stack.size >= 2 &&
                stack.last() == com.sinkeyboard.keyboard.Board.STICKER_EDIT &&
                stack[stack.size - 2] == com.sinkeyboard.keyboard.Board.STICKER_CREATE
            ) {
                stack.dropLast(2)
            } else {
                stack.dropLast(1)
            }
        }
    }

    /**
     * Called from KeyboardView when the user taps a sticker.
     *
     * Sends via commitContent using WhatsApp's special sticker mime type
     * "image/webp.wasticker" (not plain "image/webp" — WhatsApp's compose
     * field specifically declares support for the ".wasticker" suffixed
     * type, confirmed by WhatsApp's own sticker API maintainers, and is
     * how Gboard/Bobble/other keyboards deliver stickers straight into an
     * open WhatsApp chat with no picker screen: see
     * https://github.com/WhatsApp/stickers/issues/619). For apps that
     * don't recognise that exact mime type but do support commitContent
     * generally (Telegram, SMS/Messages, etc.), falls back to plain
     * "image/webp". If neither is accepted, falls back further to
     * ACTION_SEND targeted directly at WhatsApp/WhatsApp Business, which
     * opens WhatsApp's own chat picker with the sticker pre-attached.
     */
    fun onStickerSelected(filePath: String, mimeType: String) {
        val webpPath = com.sinkeyboard.data.sticker.StickerFileStore.webpPathFor(filePath)
        if (!java.io.File(webpPath).exists()) {
            // Sticker predates WebP export — backfill synchronously (a single
            // small bitmap decode/encode) so this send still goes out as a
            // proper sticker instead of falling back to the raw PNG.
            com.sinkeyboard.data.sticker.StickerFileStore.backfillWebp(filePath)
        }
        val webpExists = java.io.File(webpPath).exists()
        val sendPath = if (webpExists) webpPath else filePath
        val sendUri = stickerContentUri(sendPath)

        if (webpExists) {
            // WhatsApp's own sticker mime type — this is what makes the
            // send land silently in the open chat instead of falling
            // through to a picker.
            val sentAsWhatsAppSticker = sendSticker(sendUri, "image/webp.wasticker")
            if (sentAsWhatsAppSticker) return
        }

        val sendMime = if (webpExists) "image/webp" else mimeType
        val sentViaCommitContent = sendSticker(sendUri, sendMime)
        if (sentViaCommitContent) return

        val sentViaShare = shareStickerToWhatsApp(sendUri, sendMime)
        if (!sentViaShare) {
            android.widget.Toast.makeText(
                this,
                "WhatsApp isn't installed, or this field doesn't support stickers",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Launches ACTION_SEND for [uri] targeted directly at whichever of
     * WhatsApp / WhatsApp Business is installed (checked in that order;
     * the first one found wins — most devices only have one). Skips the
     * system share sheet by setting the package explicitly, so the user
     * goes straight into WhatsApp's own chat picker with the sticker
     * pre-attached, instead of picking WhatsApp from a chooser first.
     * Returns false if neither is installed.
     */
    private fun shareStickerToWhatsApp(uri: android.net.Uri, mimeType: String): Boolean {
        val targetPackage = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { pkg ->
            try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                false
            }
        } ?: return false

        grantUriPermission(targetPackage, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            setPackage(targetPackage)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            startActivity(intent)
            true
        } catch (e: android.content.ActivityNotFoundException) {
            false
        }
    }

    /**
     * Sends a sticker image to the currently focused field via the
     * InputConnection#commitContent (Commit Content API, N+). This is the
     * same mechanism Gboard uses for its own stickers/GIFs — the receiving
     * app (WhatsApp, Telegram, Messages, etc.) must opt in by declaring
     * EditorInfo.EXTRA_CONTENT_MIME_TYPES on its input field, which chat
     * apps generally do; plain single-line text fields (URL bars, search
     * boxes) typically don't, and commitContent then simply returns false.
     *
     * [uri] must be readable by the receiving app — always a FileProvider
     * content:// Uri here (see stickerContentUri), since the raw file://
     * path in app-private storage isn't accessible outside this app's own
     * process. Read permission for the *receiving* app comes from the
     * FLAG_GRANT_READ_URI_PERMISSION passed below, which the platform
     * upgrades into a one-off grant scoped to that receiving package.
     *
     * Returns true if the receiving app accepted the content, false if it
     * doesn't support commitContent (caller should fall back — e.g. no-op
     * with a toast — since there is no universal fallback for images the
     * way there is for text).
     */
    private fun sendSticker(uri: android.net.Uri, mimeType: String): Boolean {
        val ic = currentInputConnection ?: return false
        val editorInfo = currentInputEditorInfo ?: return false

        val supportedMimeTypes = androidx.core.view.inputmethod.EditorInfoCompat
            .getContentMimeTypes(editorInfo)
        val accepts = supportedMimeTypes.any { pattern ->
            android.content.ClipDescription.compareMimeTypes(mimeType, pattern)
        }
        if (!accepts) return false

        grantUriPermission(
            editorInfo.packageName,
            uri,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        )

        val contentInfo = androidx.core.view.inputmethod.InputContentInfoCompat(
            uri,
            android.content.ClipDescription("sticker", arrayOf(mimeType)),
            null
        )

        val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N_MR1) {
            androidx.core.view.inputmethod.InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
        } else 0

        return androidx.core.view.inputmethod.InputConnectionCompat.commitContent(
            ic, editorInfo, contentInfo, flags, null
        )
    }

    private fun updateSuggestions() {
        suggestionRefreshTick.value = suggestionRefreshTick.value + 1
        emailChipShowing = false
        if (secureInput || noSuggestionsInput) {
            // Password / no-suggestions field: nothing is looked up or shown,
            // and no spell-check request carrying the typed text is made.
            clearSuggestions()
            return
        }
        val raw = if (isSinhalaTyping()) wordBuffer.toString() else englishBuffer.toString()
        if (raw.isEmpty()) {
            // Nothing typed yet for the next word — if we know what word
            // came before the cursor, offer next-word predictions instead of
            // clearing the bar. isSinhalaTyping() picks the language bucket
            // to predict in ("si" also covers mix-mode Sinhala typing), which
            // matches how learnWord records the pair in the first place.
            val predictLanguage = if (isSinhalaTyping()) "si" else "en"
            if (lastCommittedWord.isNotBlank() && lastCommittedLanguage == predictLanguage) {
                fetchNextWordSuggestions(lastCommittedWord, predictLanguage)
            } else {
                clearSuggestions()
            }
            return
        }

        if (isSinhalaTyping()) {
            // Resumed word already in Sinhala script (user tapped inside an
            // existing word): phonetic variants make no sense for it (the
            // old path produced junk like word+"අ"). Show the word itself
            // plus learned/dictionary completions of it.
            val isPureSinhalaScript = raw.any { it.code in 0x0D80..0x0DFF } &&
                raw.none { it in 'a'..'z' || it in 'A'..'Z' }
            if (isPureSinhalaScript) {
                val only = listOf(raw)
                if (currentLanguage.value == "mix") {
                    mixSinhalaSuggestions = only
                    recomputeMixSuggestions()
                } else {
                    suggestions.value = only
                }
                fetchPersonalSuggestions(
                    raw, "si", baseList = only,
                    rawSnapshot = raw, variantRaw = null
                )
                return
            }
            val primary = SinhalaTransliterator.transliterate(raw)
            val list = mutableListOf<String>()

            // For the first 1–2 keys of a word, prefer the empirically
            // weighted candidates (top 3–5, already ranked best-first) over
            // the deterministic rule-based variants below — they reflect
            // real usage frequency, so e.g. typing "s" surfaces ස before
            // the rarer ශ/ෂ readings a purely rule-based pass would give
            // equal footing.
            //
            // But once raw is long enough to plausibly be a finished (or
            // near-finished) word — 3+ characters — the user almost always
            // wants the full-word transliteration itself (e.g. "sinhal" ->
            // සිංහල) shown, not just short weighted syllable fragments like
            // සි/සී/ශි left over from when the prefix was 1-2 chars. So
            // for longer input, put `primary` first and only fill the
            // remaining slots with weighted candidates, instead of letting
            // weighted candidates fill all 5 slots and crowd primary out.
            val weighted = com.sinkeyboard.keyboard.SinhalaCandidateMap.candidatesFor(raw)
            if (raw.length >= 3) {
                list.add(primary)
                for (w in weighted) {
                    if (list.size >= 5) break
                    if (!list.contains(w)) list.add(w)
                }
            } else {
                if (weighted.isNotEmpty()) {
                    list.addAll(weighted.take(5))
                }
                if (!list.contains(primary)) list.add(primary)
            }
            val withA = SinhalaTransliterator.transliterate("${raw}a")
            if (!list.contains(withA) && list.size < 5) list.add(withA)
            if (raw.length > 1) {
                val cap = SinhalaTransliterator.transliterate(raw[0].uppercaseChar() + raw.substring(1))
                if (!list.contains(cap) && list.size < 5) list.add(cap)
            }
            // BUG FIX: the `cap` candidate above only ever uppercases
            // raw[0], so it can only surface the alternate letter (ණ/ත/ඩ/ළ
            // instead of න/ට/ද/ල) when the ambiguous consonant is the very
            // first character of the word (e.g. "Da" -> ඩ candidate). Mid-word
            // occurrences — "ado" (wants අඩො, not just අදො), "kade" (wants
            // කඩේ) — never got an alt candidate at all, since nothing else
            // in this function re-checks case sensitivity past position 0.
            // Fix: try uppercasing each case-sensitive letter (n/t/d/l, one
            // at a time, isCaseSensitiveSinhalaLetter's set) at every
            // position in raw, and offer whichever of those actually
            // changes the output as additional candidates. One swap at a
            // time (not all combinations) keeps this to at most raw.length
            // extra transliterate() calls and covers the common case of a
            // single ambiguous consonant per word.
            //
            // dictionaryAmbiguousAlt captures the FIRST such swap that
            // actually changes the transliteration output — this is what
            // gets passed to fetchPersonalSuggestions for the dictionary
            // disambiguation check below. It must be captured here,
            // directly from this loop, rather than assumed to be at some
            // fixed position in `list` afterward: `list` can already
            // contain other unrelated candidates (weighted syllable
            // guesses, the withA/cap variants above) ahead of any
            // ntdl-swap candidate this loop adds, so list.drop(1)
            // .firstOrNull() — what this used to do — often grabbed one of
            // those unrelated candidates instead of the actual ambiguous
            // alt, silently breaking the dictionary check for any word
            // where the ambiguous letter isn't the very first character
            // (e.g. "ado"/"adoo" -> අඩෝ, where the d is at index 1).
            var dictionaryAmbiguousAlt: String? = null
            for (idx in raw.indices) {
                val ch = raw[idx]
                if (ch.lowercaseChar() !in "ntdlsjpbcae" || ch.isUpperCase()) continue
                val swapped = raw.substring(0, idx) + ch.uppercaseChar() + raw.substring(idx + 1)
                val altCandidate = SinhalaTransliterator.transliterate(swapped)
                if (altCandidate == primary) continue
                if (dictionaryAmbiguousAlt == null) dictionaryAmbiguousAlt = altCandidate
                // BUG FIX: this used to be gated behind `list.size < 5`,
                // same as every other candidate added above (weighted,
                // withA, cap). For a short word like "ada" that reduces to
                // a single-letter fallback in SinhalaCandidateMap
                // (candidatesFor("ada") -> candidateMap["a"], since
                // there's no two-letter "a|d" entry — see candidatesFor's
                // twoKey lookup), that fallback alone is 5 generic
                // standalone-vowel guesses (අ/ඇ/ආ/එ/ඈ per
                // candidateMap["a"]) totally unrelated to "ada" as a whole
                // word. Those filled every remaining slot in `list` before
                // this loop even ran, so `list.size < 5` was always false
                // here and "අඩ" (aDa) never made it into the visible
                // suggestion strip at all — even though
                // dictionaryAmbiguousAlt above still captured it correctly
                // for the async dictionary check, that check can only
                // reorder what's already in the list (see
                // fetchPersonalSuggestions below), not add a candidate
                // that was never in it. The ambiguous-consonant alt is a
                // real, specific reading of the exact word just typed —
                // strictly more relevant than a generic single-letter
                // fallback guess — so it earns a guaranteed slot: drop the
                // lowest-priority existing entry (the end of the list) to
                // make room instead of silently discarding this candidate
                // when full.
                if (!list.contains(altCandidate)) {
                    if (list.size >= 5) list.removeAt(list.size - 1)
                    list.add(altCandidate)
                }
            }
            // Dictionary-based disambiguation for ambiguous consonants
            // (n/t/d/l — see SinhalaTransliterator's consonant table
            // comment on why bare lowercase currently defaults to ද over
            // ඩ for "d" specifically, since ද is ~3.5x more common
            // overall — but plenty of real words genuinely need ඩ, e.g.
            // කොඩිය, and there's no way to tell which one the user means
            // from "kodiya" alone without checking the dictionary).
            //
            // The actual disambiguation logic lives inside
            // fetchPersonalSuggestions (see ambiguousAlt parameter there),
            // not here. It used to live in its own separate
            // serviceScope.launch block right at this spot, but that
            // raced against fetchPersonalSuggestions's own
            // serviceScope.launch just below — both are async (isKnownWord
            // and fuzzySuggestionsFor are both suspend Room queries) and
            // both ultimately write the same mixSinhalaSuggestions/
            // suggestions.value fields, so whichever one's coroutine
            // happened to finish last silently won, discarding the
            // other's result. In practice fetchPersonalSuggestions's fuzzy
            // dictionary search usually finished last (it does more work —
            // a fuzzy edit-distance scan over up to 200 candidates — so it
            // isn't reliably faster or slower, just uncoordinated), which
            // is why the disambiguation fix appeared to do nothing: a
            // stray fuzzy match like "කා" would land in position 0 right
            // after this block's own correction had already written the
            // right word there. Passing the alt-candidate into
            // fetchPersonalSuggestions instead means both checks happen in
            // the same coroutine, in a fixed order, with one final write —
            // no race possible.
            val ambiguousAlt = if (raw.length >= 3) dictionaryAmbiguousAlt else null
            // BUG FIX: in mix mode this used to write straight into
            // suggestions.value, which the async English spell-check reply
            // (see onGetSuggestions' mix branch) or the personal-dictionary
            // merge below could then partially or fully overwrite depending
            // on which one landed last — a plain last-write-wins race.
            // Sinhala results now live in their own bucket and get
            // recombined with the English bucket explicitly, so neither
            // source can erase the other's results.
            if (currentLanguage.value == "mix") {
                mixSinhalaSuggestions = list.take(5)
                recomputeMixSuggestions()
            } else {
                suggestions.value = list.take(5)
            }
            // Merge in personal-dictionary words the user has typed before that
            // start with the same rendered prefix (e.g. previously typed
            // Sinhala words matching what's being composed right now).
            fetchPersonalSuggestions(
                primary, "si", baseList = list, ambiguousAlt = ambiguousAlt,
                rawSnapshot = raw,
                // 2+ typed letters: try every reading of the ambiguous letters
                // against the dictionary (see WordRepository.rankSinhalaVariants).
                variantRaw = if (raw.length >= 2) raw else null
            )

            // Mix mode only: also surface the raw Latin buffer as a plain-English
            // suggestion (and its spell-checker completions) alongside the Sinhala
            // ones above, since the user may actually be typing an English word
            // while in the default mix mode rather than Singlish.
            if (currentLanguage.value == "mix") {
                fetchEnglishSuggestionsForMix(raw)
            }
        } else {
            // FIX #2: Use the single reusable session instead of creating a new one per keystroke.
            val session = spellCheckerSession
            if (session != null) {
                // Show typed word immediately; async callback will update with real suggestions.
                if (suggestions.value.firstOrNull() != raw) suggestions.value = listOf(raw)
                // BUG FIX: record which word this request is for so the
                // (possibly out-of-order) reply in onGetSuggestions above
                // can tell a stale reply apart from the current one — see
                // englishQuery's field comment.
                englishQuery = raw
                try {
                    session.getSuggestions(android.view.textservice.TextInfo(raw), 4)
                } catch (e: Exception) {
                    android.util.Log.w("SinKey", "getSuggestions failed", e)
                }
            } else {
                suggestions.value = listOf(raw)
            }
            fetchPersonalSuggestions(raw, "en", baseList = listOf(raw))
        }
    }

    /**
     * Mix mode only: asks the English spell checker about the raw Latin text
     * the user is typing (e.g. "office"), so its English reading can show up
     * in the suggestion bar next to the Sinhala transliteration ("ඔෆිස්")
     * without the user needing to switch modes first. Also merges the
     * learned personal English dictionary immediately (synchronous data
     * already in memory via wordRepo below), then the async spell-checker
     * results arrive via the shared session's onGetSuggestions.
     */
    private fun fetchEnglishSuggestionsForMix(raw: String) {
        mixEnglishQuery = raw
        // BUG FIX: bump the request id so the onGetSuggestions reply for
        // *this* request can be told apart from a still-pending reply to an
        // earlier request that happens to share the same query text (e.g.
        // type "of", backspace to "o", retype "of" — two requests both
        // querying "of", but only the second's reply should count). See the
        // mixEnglishRequestId field comment for the full race this closes.
        mixEnglishRequestId += 1
        val session = spellCheckerSession
        if (session != null) {
            try {
                session.getSuggestions(android.view.textservice.TextInfo(raw), 3)
            } catch (e: Exception) {
                android.util.Log.w("SinKey", "getSuggestions (mix) failed", e)
            }
        } else {
            // No spell-checker available — still surface the raw word itself.
            mixEnglishSuggestions = listOf(raw)
            recomputeMixSuggestions()
        }
        // Also merge in personal-dictionary English words (things the user
        // has typed as English before, in mix mode or pure "en" mode) that
        // start with the same prefix — mirrors the equivalent
        // fetchPersonalSuggestions(primary, "si", ...) call already made for
        // the Sinhala side of mix mode, just above where this is called
        // from. Without this, mix mode only ever offered spell-checker
        // dictionary words for English, never words the user had actually
        // typed and built up frequency for themselves. Routed through the
        // English bucket (not suggestions.value directly) for the same
        // reason as above — keeps it from clobbering the Sinhala bucket.
        fetchPersonalSuggestionsMixEnglish(raw)
    }

    /**
     * Same idea as [fetchPersonalSuggestions] but for mix mode's English
     * bucket specifically: merges learned personal-dictionary English words
     * into mixEnglishSuggestions and recombines via [recomputeMixSuggestions]
     * instead of writing suggestions.value directly, so it can never race
     * against / erase the Sinhala bucket's results.
     */
    private fun fetchPersonalSuggestionsMixEnglish(prefix: String) {
        if (prefix.isEmpty()) return
        val requestId = mixEnglishRequestId
        serviceScope.launch {
            val learned = wordRepo.suggestionsFor(prefix, "en", limit = 5)
            if (learned.isEmpty()) return@launch
            // Stale-reply guard, same reasoning as onGetSuggestions' mix
            // branch: only apply if this is still the most recent request
            // and the buffer hasn't moved on to different text.
            if (requestId != mixEnglishRequestId) return@launch
            if (currentLanguage.value != "mix" || wordBuffer.toString() != prefix) return@launch
            val current = mixEnglishSuggestions.ifEmpty { listOf(prefix) }
            mixEnglishSuggestions = (learned + current).distinct().take(5)
            recomputeMixSuggestions()
        }
    }

    /**
     * Looks up the personal dictionary (Room, async) for words starting with
     * [prefix] and merges any new ones onto the end of the current suggestion
     * list once they arrive, without disturbing suggestions already shown
     * (spell-checker results / transliteration variants stay first).
     */
    /**
     * Predicts the word likely to follow [previousWord] (the last word
     * committed) and shows it in the suggestion bar before the user has
     * typed anything of the next word. Async like [fetchPersonalSuggestions]
     * since it's a Room query; shows nothing while waiting rather than
     * flashing stale suggestions, since there's no typed text to fall back to.
     */
    private fun fetchNextWordSuggestions(previousWord: String, language: String) {
        clearSuggestions()
        serviceScope.launch {
            val predicted = wordRepo.nextWordSuggestions(previousWord, language, limit = 3)
            // Guard against a stale async reply landing after the user has
            // since started typing the next word or moved on entirely.
            val stillRelevant = lastCommittedWord == previousWord &&
                (if (isSinhalaTyping()) wordBuffer else englishBuffer).isEmpty()
            if (stillRelevant && predicted.isNotEmpty()) {
                suggestions.value = predicted
            }
        }
    }

    // Latest in-flight personal-dictionary lookup. A newer keystroke makes any
    // older one pointless (its result would be dropped as stale anyway), and
    // the variant ranking below is heavy enough that letting old ones keep
    // running while the user types fast would only waste time.
    private var personalSuggestionJob: kotlinx.coroutines.Job? = null

    private fun fetchPersonalSuggestions(
        prefix: String,
        language: String,
        baseList: List<String>,
        ambiguousAlt: String? = null,
        // The buffer text this lookup was started for. For English this is
        // the same as [prefix]; for Sinhala [prefix] is the TRANSLITERATED
        // text while the live buffers hold the raw Latin typing, so the
        // stale-reply guards below must compare against this instead.
        rawSnapshot: String = prefix,
        // Raw Latin typing to rank all readings of (Sinhala only); null = skip.
        variantRaw: String? = null
    ) {
        if (prefix.isEmpty()) return
        // BUG FIX: in mix mode, "si" personal-dictionary results used to be
        // merged straight into suggestions.value, the same shared field the
        // async English mix results (recomputeMixSuggestions) also write
        // to — whichever finished last won, silently dropping the other's
        // suggestions. Route mix-mode Sinhala results through
        // mixSinhalaSuggestions instead, same as the synchronous list
        // higher up in updateSuggestions(), so this can only ever affect
        // the Sinhala half of the merged result.
        val isMixSinhala = language == "si" && currentLanguage.value == "mix"
        // Sentence context for the variant ranker: only meaningful when the
        // previous word was Sinhala too (same rule learnWord uses for bigrams).
        val previousWord = if (lastCommittedLanguage == "si" && lastCommittedWord.isNotBlank()) lastCommittedWord else null
        personalSuggestionJob?.cancel()
        personalSuggestionJob = serviceScope.launch {
            val learned = if (language == "si") {
                // A half-typed word renders with a trailing hal kirima (්),
                // which would make the prefix search miss every longer word.
                wordRepo.fuzzySuggestionsFor(
                    com.sinkeyboard.keyboard.SinhalaVariants.completionPrefix(prefix),
                    language, limit = 5
                )
            } else {
                wordRepo.suggestionsFor(prefix, language, limit = 5)
            }
            val ranked: List<String> = if (variantRaw != null && language == "si") {
                try {
                    wordRepo.rankSinhalaVariants(variantRaw, previousWord)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("SinKey", "rankSinhalaVariants failed", e)
                    emptyList()
                }
            } else emptyList()
            // Dictionary-based disambiguation for ambiguous consonants
            // (n/t/d/l — see SinhalaTransliterator's consonant table
            // comment on why bare lowercase "d" defaults to ද over ඩ).
            // [ambiguousAlt], when non-null, is the case-swapped reading
            // of [prefix] (e.g. prefix="ගෙදර", ambiguousAlt="ගෙඩර") — see
            // onGetSuggestions' Sinhala branch for how it's computed. This
            // check runs HERE, inside the same coroutine as the fuzzy
            // personal-dictionary lookup above, rather than in its own
            // separate serviceScope.launch (which is where it originally
            // lived): that separate coroutine had no way to coordinate
            // with this one, and since both ultimately write the same
            // mixSinhalaSuggestions/suggestions.value fields, whichever
            // one's coroutine happened to finish last silently overwrote
            // the other's result — in practice this fuzzy lookup usually
            // won, discarding the disambiguation fix's correction. Doing
            // both checks in one coroutine with one final write removes
            // the race entirely.
            val disambiguated: List<String> = if (ranked.isNotEmpty()) {
                // Best dictionary-backed readings first, but always keep the
                // plain transliteration of what was typed within reach.
                ranked.take(3) + prefix
            } else if (ambiguousAlt != null) {
                val primaryIsKnown = wordRepo.isKnownWord(prefix, "si")
                val altIsKnown = wordRepo.isKnownWord(ambiguousAlt, "si")
                when {
                    primaryIsKnown && altIsKnown -> listOf(prefix, ambiguousAlt)
                    altIsKnown && !primaryIsKnown -> listOf(ambiguousAlt, prefix)
                    else -> emptyList()
                }
            } else {
                emptyList()
            }
            if (learned.isEmpty() && disambiguated.isEmpty()) return@launch
            // Personal-dictionary words are the user's own real, previously
            // typed vocabulary — a much stronger signal than the generic
            // transliteration/weighted-candidate guesses in baseList. Put
            // `learned` first so it can't get crowded out of the 5 slots by
            // a baseList that's already full (which happens for any 3+
            // char word since the transliteration fix above), then fill
            // any remaining room with baseList entries not already present.
            // `disambiguated` (when present) goes even before `learned`:
            // it's a direct dictionary confirmation of the exact word just
            // typed, a stronger signal than fuzzy matches against
            // *other*, only edit-distance-similar words.
            if (isMixSinhala) {
                // Stale-reply guard: only apply if mix mode's Sinhala buffer
                // still holds the word this lookup was for.
                if (currentLanguage.value != "mix" || wordBuffer.toString() != rawSnapshot) return@launch
                val current = mixSinhalaSuggestions.ifEmpty { baseList }
                mixSinhalaSuggestions = (disambiguated + learned + current).distinct().take(5)
                recomputeMixSuggestions()
            } else {
                // BUG FIX (suggestions sometimes never show — affects BOTH
                // Sinhala and English, not just mix mode): this branch had
                // no staleness check at all, unlike isMixSinhala's above.
                // wordRepo.fuzzySuggestionsFor/suggestionsFor are Room
                // queries with variable latency (fuzzy edit-distance scans
                // especially), so on fast typing an OLDER prefix's lookup
                // can finish and land here after a NEWER prefix's lookup
                // already did — silently overwriting suggestions.value
                // with a merge built around a word the user has since
                // typed past. Guard the same way the mix branch does:
                // only apply if the live buffer still holds exactly the
                // word this lookup was for.
                val liveBuffer = if (language == "si") wordBuffer else englishBuffer
                if (liveBuffer.toString() != rawSnapshot) return@launch
                val current = suggestions.value.ifEmpty { baseList }
                val merged = (disambiguated + learned + current).distinct().take(5)
                suggestions.value = merged
            }
        }
    }

    /**
     * FIX #1: No more runBlocking. Reads cached in-memory values (updated via
     * Flow collectors in onCreate) — zero blocking, zero DataStore I/O per tap.
     * FIX #3: Key sound now actually implemented using AudioManager.FX_KEYPRESS_STANDARD.
     *
     * Vibration duration/strength now matches FlorisBoard's own defaults
     * exactly (ime/input/InputFeedbackController.kt's keyPress(), and the
     * underlying Vibrator.vibrate(duration, strength, factor) extension in
     * lib/android/.../Vibrator.kt): 50ms at 50% strength, using amplitude
     * control when the device supports it rather than always firing at
     * full/default amplitude regardless of the configured strength. The
     * previous 12ms/DEFAULT_AMPLITUDE was both much shorter and, on
     * amplitude-capable hardware, effectively always "full strength"
     * (DEFAULT_AMPLITUDE ignores any strength setting entirely) — together
     * that read as a single abrupt, same-feeling click no matter how hard
     * or fast you were typing, rather than the fuller, slightly softer tap
     * FlorisBoard (and most other keyboards) actually produce.
     */
    private fun maybeFeedback() {
        if (cachedVibrateEnabled) {
            val vibrator = getSystemService(Vibrator::class.java)
            if (vibrator != null) {
                // Duration now comes from the "Vibration level" setting
                // (Settings > Sound & vibration) instead of a fixed 50ms —
                // see cachedVibrationMs, refreshed live from
                // PreferencesManager.keyVibrationMs above. Strength stays
                // fixed at FlorisBoard's default (50 of 100) — the
                // reference screen's slider controls duration, not
                // amplitude, matching its "Default (14 ms)" label.
                val durationMs = cachedVibrationMs
                val strengthPercent = 50
                val amplitude = if (vibrator.hasAmplitudeControl()) {
                    (255.0 * (strengthPercent / 100.0)).toInt().coerceIn(1, 255)
                } else {
                    VibrationEffect.DEFAULT_AMPLITUDE
                }
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            }
        }
        if (cachedSoundEnabled) {
            val audio = getSystemService(AudioManager::class.java)
            audio?.playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD, -1f)
        }
    }
}
