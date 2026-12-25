package app.wingfall

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.content.edit
import androidx.core.view.isVisible
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Tidepool: offline commands, answers and timers. A request is shown first and runs only
 * after Confirm, or at once when it is a plain request and the user has left "Run" on.
 */
open class MainActivity : Activity() {
    private lateinit var home: HomeScreen
    private val session = Session(SystemClock::elapsedRealtime)
    private val phrases by lazy { PersonalPhrases(this) }
    private val dialogs by lazy { CommandDialogs(this, ::submit, { countdown != null }) { stop(R.string.stopped) } }

    // --- opening and leaving

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareDriftWindow()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        home = HomeScreen(this, ::submit)
        connectAsking()
        connectTools()
        home.keepStopVisible { busy || countdown != null }
        setContentView(home.surface)
        if (state == null) openEntry(intent)
    }

    override fun onNewIntent(next: Intent) {
        super.onNewIntent(next)
        openEntry(next)
    }

    /** A shortcut picks a screen to open. It never carries a command. */
    private fun openEntry(request: Intent) {
        val entry = quickEntry(request) ?: return
        dialogs.dismiss()
        reset(R.string.initial_hint)
        home.root.scrollTo(0, 0)
        when (entry) {
            QuickEntry.TIMER -> dialogs.timer()
            QuickEntry.PLACE -> dialogs.place()
            QuickEntry.CATALOG -> dialogs.catalog()
            QuickEntry.COMPOSE -> startTyping()
        }
    }

    private fun startTyping() = with(home.input) {
        text.clear()
        requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        post { if (hasWindowFocus()) keyboard().showSoftInput(this, 0) }
    }

    private fun keyboard() = getSystemService(InputMethodManager::class.java)

    override fun onResume() {
        super.onResume()
        window.applyCapturePolicy()
        refreshSetup()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The notification shade takes focus without pausing the activity.
        if (!hasFocus && ::home.isInitialized && busy) reset(R.string.paused)
    }

    override fun onPause() {
        dialogs.dismiss()
        val timing = countdown != null
        val timerNews = timing && showsTimerNews()
        if (busy) stop(R.string.paused) else if (timing) {
            countdown = null
            showCountdown()
            if (timerNews) home.status.setText(R.string.paused)
        }
        super.onPause()
    }

    override fun onDestroy() {
        options.unregisterOnSharedPreferenceChangeListener(directChanged)
        reader.shutdownNow()
        super.onDestroy()
    }

    // --- what is pending, and letting go of it

    /** Every new request gets a new number, so that late answers to an old one can be dropped. */
    private var requestNumber = 0L
    private var lookup: Future<*>? = null
    private val expire = Runnable { if (busy) reset(R.string.preview_expired) }

    private val busy get() = session.hasPendingWork || lookup != null || voice.isListening ||
        home.suggestion.isShown

    private fun expireLater() = home.root.postDelayed(expire, Session.LIFETIME_MS)

    private fun dropOffers() {
        requestNumber++
        lookup?.cancel(true)
        lookup = null
        home.suggestion.isVisible = false
        home.suggestion.setOnClickListener(null)
        home.root.removeCallbacks(expire)
    }

    /** Takes back everything that waits for approval, and says why. */
    private fun reset(reason: Int) {
        voice.cancel()
        session.cancel()
        dropOffers()
        home.ready(false)
        home.status.setText(reason)
    }

    private fun stop(reason: Int) {
        countdown = null
        showCountdown()
        reset(reason)
    }

    // --- typing

    private var filling = false

    private fun connectAsking() = with(home) {
        input.onEditorSubmit(EditorInfo.IME_ACTION_GO) { ask(direct = quick.isChecked) }
        input.onEdit { if (!filling) edited() }
        preview.setOnClickListener { ask(direct = quick.isChecked) }
        confirm.setOnClickListener { carryOut() }
        stop.setOnClickListener { stop(R.string.stopped) }
        speak.setOnClickListener { listen() }
    }

    /** Any edit takes approval away. Sums are answered while typing, and nothing else is. */
    private fun edited() {
        voice.cancel()
        val field = home.input.text
        val text = if (field.length <= 120 && !field.hasAmbiguousFormatting()) field.toString() else null
        val sum = text?.takeIf { it.length >= 3 }?.let(::mathAnswer)
        session.cancel()
        dropOffers()
        home.ready(false)
        if (sum != null) return home.showAnswer(sum)
        val message = getString(if (home.quick.isChecked) R.string.quick_help else R.string.preview_first)
        // Setting the same words again would make a screen reader repeat them.
        if (home.status.text.toString() != message) home.status.text = message
    }

    private fun submit(text: String) = submit(text, null, false)

    private fun submit(text: String, chosen: LaunchableApp?, direct: Boolean) {
        filling = true
        try {
            home.input.setText(text)
            home.input.setSelection(home.input.length())
        } finally {
            filling = false
        }
        ask(chosen, direct)
    }

    // --- asking

    private fun ask(chosen: LaunchableApp? = null, direct: Boolean = false) {
        if (voice.isListening) return reset(R.string.stopped)
        dropOffers()
        leaveField()
        home.root.scrollTo(0, 0)
        val command = home.input.text.toString()
        when {
            home.input.text.hasAmbiguousFormatting() -> return reset(R.string.no_match)
            direct && !hasWindowFocus() -> return reset(R.string.paused)
            isAppRequest(command) -> return askForApp(command, chosen, direct)
        }
        val request = ParsedRequest(command)
        val saved = if (request.command == null) phrases[command] else null
        val action = session.preview(request, saved)
        if (action == null) {
            home.ready(false)
            return answer(command, request)
        }
        if (direct && action.canRunDirectly(request.command, countdown != null)) return carryOut()
        home.ready(action !is LaunchApp)
        expireLater()
        home.status.text = question(action)
    }

    private fun leaveField() {
        val field = home.input
        if (!field.hasFocus()) return
        if (field.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) {
            keyboard().hideSoftInputFromWindow(field.windowToken, 0)
        }
        if (!home.preview.requestFocus()) home.surface.requestFocus()
    }

    private fun question(action: Action): String = when (action) {
        is Action.Timer -> getString(if (countdown == null) R.string.timer_question else R.string.timer_replace,
            durationLabel(action.seconds))
        is Action.Handoff -> action.destination.question(this)
        is LaunchApp -> with(action.target) { getString(R.string.app_question, label, packageName) }
    }

    /** Nothing to approve: answer it, suggest something close, or say what is wrong. */
    private fun answer(command: String, request: ParsedRequest) {
        val parsed = request.command
        when {
            parsed == Command.Stop -> return stop(R.string.stopped)
            parsed is Command.Open && command.none(Char::isISOControl) -> {
                val close = request.suggestCommand { false }
                if (close != null) return suggest(close)
                val app = lookupSuggestion(parsed)
                if (app != null) {
                    return offer(getString(R.string.launch_app, app), getString(R.string.app_lookup, app), R.string.app_lookup_help)
                }
            }
            parsed == null -> {
                if (isMapRequest(command)) return reset(R.string.place_error)
                val fact = builtInAnswer(this, command)
                if (fact != null) return home.showAnswer(fact)
                val close = request.suggestCommand()
                if (close != null) return suggest(close)
            }
        }
        home.status.setText(R.string.no_match)
    }

    private fun suggest(command: String) {
        val target = (parseCommand(command) as? Command.Launch)?.destination as? Destination ?: return reset(R.string.no_match)
        val example = target.example
        offer(example, getString(R.string.suggestion, example), R.string.suggestion_help)
    }

    /** One button that fills in [command] and previews it. */
    private fun offer(command: String, label: String, why: Int) {
        val number = requestNumber
        val until = SystemClock.elapsedRealtime() + Session.LIFETIME_MS
        home.status.setText(why)
        with(home.suggestion) {
            text = label
            isVisible = true
            setOnClickListener {
                if (number != requestNumber) return@setOnClickListener
                if (SystemClock.elapsedRealtime() < until) submit(command) else reset(R.string.preview_expired)
            }
        }
        expireLater()
    }

    // --- doing

    private fun carryOut() {
        val command = home.input.text.toString()
        if (home.input.text.hasAmbiguousFormatting()) return reset(R.string.preview_expired)
        dropOffers()
        home.ready(false)
        when (val action = session.confirm(command)) {
            is Action.Timer -> startTimer(action.seconds)
            is Action.Handoff -> handOff(action.destination.displayName(this)) { action.destination.intent(this) }
            is LaunchApp -> openApp(command, action.target)
            null -> reset(R.string.preview_expired)
        }
    }

    private fun handOff(name: String, target: () -> Intent) {
        try {
            startActivity(target())
            home.status.setText(R.string.handoff_result)
        } catch (_: ActivityNotFoundException) {
            home.status.text = getString(R.string.handoff_unavailable, name)
        } catch (_: SecurityException) {
            stop(R.string.handoff_blocked)
        }
    }

    // --- installed apps

    private val directory by lazy { AppDirectory(applicationContext) }
    private val reader = Executors.newSingleThreadExecutor()

    /** The package manager can be slow, so it is asked off the main thread. */
    private fun <T> readApps(read: AppDirectory.() -> T, use: (T) -> Unit) {
        reset(R.string.app_checking)
        home.root.scrollTo(0, 0)
        val number = requestNumber
        val until = SystemClock.elapsedRealtime() + Session.LIFETIME_MS
        expireLater()
        lookup = reader.submit {
            val found = directory.read()
            runOnUiThread {
                if (number != requestNumber || isFinishing || isDestroyed) return@runOnUiThread
                lookup = null
                home.root.removeCallbacks(expire)
                if (SystemClock.elapsedRealtime() < until) use(found) else reset(R.string.preview_expired)
            }
        }
    }

    private fun browseApps() = readApps(AppDirectory::entries) { all ->
        if (all.isEmpty()) return@readApps reset(R.string.app_missing)
        home.status.setText(R.string.initial_hint)
        dialogs.apps(all) { submit(getString(R.string.launch_app, it.label), it, false) }
    }

    private fun askForApp(command: String, chosen: LaunchableApp?, direct: Boolean) {
        val name = requestedApp(command) ?: return reset(R.string.app_missing)
        readApps(AppDirectory::entries) { all ->
            val app = resolveApp(name, all)
            if (app == null) {
                val several = all.count { it.label.equals(name, ignoreCase = true) } > 1
                return@readApps reset(if (several) R.string.app_ambiguous else R.string.app_missing)
            }
            val same = command == home.input.text.toString() && (chosen == null || chosen == app)
            val action = if (same) session.previewApp(command, app) else null
            if (action == null) return@readApps reset(R.string.app_changed)
            if (direct && hasWindowFocus()) return@readApps carryOut()
            home.status.text = question(action)
            home.ready(true)
            expireLater()
        }
    }

    private fun openApp(command: String, app: LaunchableApp) {
        readApps({ checkedIntent(app) }) { launch ->
            val same = command == home.input.text.toString() && hasWindowFocus()
            if (launch == null || !same) reset(R.string.app_changed) else handOff(app.label) { launch }
        }
    }

    // --- the timer

    private var countdown: Countdown? = null
    private val tick = Runnable { showCountdown() }

    private fun startTimer(seconds: Int) {
        val now = SystemClock.elapsedRealtime()
        if (countdown?.milliseconds(now) == 0L) {
            // The old one ended while its replacement was waiting for approval.
            showCountdown()
            return reset(R.string.preview_expired)
        }
        countdown = Countdown(seconds, now)
        home.status.setText(R.string.timer_started)
        showCountdown()
    }

    private fun pauseOrResume() {
        countdown?.let {
            it.toggle(SystemClock.elapsedRealtime())
            reset(if (it.paused) R.string.timer_on_hold else R.string.timer_started)
        }
        showCountdown()
    }

    private fun showCountdown(): Unit = with(home) {
        root.removeCallbacks(tick)
        val timer = countdown
        val left = timer?.milliseconds(SystemClock.elapsedRealtime()) ?: 0L
        timerRow.isVisible = timer != null
        timerStatus.keepScreenOn = timer != null && left > 0 && !timer.paused
        if (timer == null) return@with
        if (left == 0L) return@with timerEnded()
        val time = durationLabel(((left + 999) / 1000).toInt())
        timerStatus.text = getString(if (timer.paused) R.string.timer_paused else R.string.timer_left, time)
        timerControl.setText(if (timer.paused) R.string.resume else R.string.pause)
        // Wake just as the shown second changes.
        if (!timer.paused) root.postDelayed(tick, (left - 1) % 1000 + 1)
    }

    private fun timerEnded() {
        countdown = null
        if (session.isTimerPreview) reset(R.string.preview_expired)
        home.timerStatus.setText(R.string.timer_done)
        home.timerControl.setText(R.string.close)
        home.celebrate()
        // An open dialog hides the page, so the news is put on it instead.
        val notice = dialogs.timerFinished() ?: home.timerStatus
        @Suppress("DEPRECATION")
        notice.announceForAccessibility(notice.text)
        if (showsTimerNews()) home.status.setText(R.string.initial_hint)
    }

    private fun showsTimerNews() = home.status.text.toString().let {
        it == getString(R.string.timer_started) || it == getString(R.string.timer_on_hold)
    }

    // --- tools and choices

    private val options by lazy { getSharedPreferences("control_options", MODE_PRIVATE) }
    // The assistant can have a second Tidepool open, and both show the same choice.
    private val directChanged = SharedPreferences.OnSharedPreferenceChangeListener { stored, key ->
        if (key == DIRECT) home.quick.isChecked = stored.getBoolean(DIRECT, true)
    }

    private fun connectTools() = with(home) {
        fun open(tool: () -> Unit) {
            reset(R.string.preview_first)
            tool()
        }
        timer.setOnClickListener { open(dialogs::timer) }
        map.setOnClickListener { open(dialogs::place) }
        day.setOnClickListener { open(dialogs::date) }
        catalog.setOnClickListener { open(dialogs::catalog) }
        apps.setOnClickListener { browseApps() }
        control.setOnClickListener {
            open { startActivity(Intent(this@MainActivity, ControlActivity::class.java)) }
        }
        timerControl.setOnClickListener { pauseOrResume() }
        choose.setOnClickListener { chooseAssistant() }
        fun showLanguage() { language.text = getString(R.string.voice_choice, dialogs.languageName()) }
        showLanguage()
        language.setOnClickListener {
            open {
                dialogs.language(voice.isAvailable()) {
                    showLanguage()
                    status.setText(if (voice.isAvailable()) R.string.language_changed else R.string.voice_absent)
                }
            }
        }

        fun nameRun(direct: Boolean) = preview.setText(if (direct) R.string.run_request else R.string.preview)
        quick.isChecked = options.getBoolean(DIRECT, true)
        nameRun(quick.isChecked)
        quick.setOnCheckedChangeListener { _, direct ->
            reset(if (direct) R.string.quick_help else R.string.preview_first)
            nameRun(direct)
        }
        // Only the user's own tap is stored.
        quick.setOnClickListener { options.edit { putBoolean(DIRECT, quick.isChecked) } }
        options.registerOnSharedPreferenceChangeListener(directChanged)
    }

    // --- voice

    internal open val voice by lazy { LocalVoice(this) }
    /** Android will not ask again, so only its own settings can turn the microphone on. */
    private var microphoneBlocked = false

    internal open fun requestMicrophone() {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
    }

    private fun listen() {
        when {
            !voice.isAvailable() -> return reset(R.string.voice_absent)
            microphoneAllowed -> Unit
            microphoneBlocked -> return reset(R.string.setup_voice_review)
            else -> {
                reset(R.string.preview_first)
                return requestMicrophone()
            }
        }
        if (!voice.cancelForRestart()) return reset(R.string.voice_error_recognition)
        session.cancel()
        dropOffers()
        home.ready(false)
        home.status.setText(R.string.voice_listening)
        voice.language = VoicePreference.language
        voice.start({ partial ->
            home.status.text = partial
        }, { words ->
            submit(words, null, home.quick.isChecked)
        }, { problem ->
            session.cancel()
            home.status.text = problem
        })
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code != MICROPHONE) return
        // An interrupted prompt comes back empty, which is not a refusal.
        val refused = permissions.firstOrNull() == Manifest.permission.RECORD_AUDIO &&
            grants.firstOrNull() == PackageManager.PERMISSION_DENIED
        microphoneBlocked = refused && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        refreshSetup(answered = true)
    }

    // --- setup

    private fun refreshSetup(answered: Boolean = false) {
        val allowed = microphoneAllowed
        if (allowed) microphoneBlocked = false
        home.showSetup(gestureAssigned(), voice.isAvailable(), allowed, microphoneBlocked)
        val shown = home.status.text.toString()
        val outdated = shown == getString(R.string.setup_voice_review) || shown == getString(R.string.microphone_denied)
        if (answered || outdated) home.status.setText(when {
            allowed -> R.string.microphone_allowed
            microphoneBlocked -> R.string.setup_voice_review
            else -> R.string.microphone_denied
        })
    }

    private fun gestureAssigned(): Boolean? = try {
        VoiceInteractionService.isActiveService(this, ComponentName(this, WorkmateService::class.java))
    } catch (_: SecurityException) {
        null
    }

    private fun chooseAssistant() {
        stop(R.string.assistant_intro)
        val opened = listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).any {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(it), ASSISTANT)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        if (!opened) home.status.setText(R.string.assistant_unavailable)
    }

    @Deprecated("Still how a plain Activity gets a result")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(request, result, data)
        if (request != ASSISTANT) return
        home.status.setText(if (gestureAssigned() == true) R.string.assistant_selected else R.string.assistant_intro)
    }

    private companion object {
        const val DIRECT = "direct_requests"
        const val MICROPHONE = 1
        const val ASSISTANT = 2
    }
}
