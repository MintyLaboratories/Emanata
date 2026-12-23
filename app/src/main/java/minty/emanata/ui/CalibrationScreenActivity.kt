package minty.emanata.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import com.google.android.material.progressindicator.LinearProgressIndicator
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.reader.Calibration
import minty.emanata.reader.CalibrationControl
import minty.emanata.reader.CalibrationEnd
import minty.emanata.reader.CalibrationGate
import minty.emanata.reader.CalibrationPrompts
import minty.emanata.reader.Calibrator
import minty.emanata.reader.Candidate
import minty.emanata.reader.DeviceReadings

/**
 * The calibration screen: while calibration runs, the app stays behind it, the screen kept
 * on, with the Panel Tuner page ([PanelTunerView]) moving, what is being timed and the choices:
 * Cancel (this run only: what is in effect stays, and the offer comes again at the next
 * launch), Keep old calibration (until the system build changes or the user recalibrates;
 * only when there is an old one) and Continue in background. Before a run, heat and a low
 * battery stop it with a plain word ([CalibrationPrompts.gate]); battery saver asks whether
 * to switch it off (the run starts once it is off) or to measure anyway. A run the reader or
 * another app stopped starts again when this screen is back; one that failed says so. Out
 * of a run the page holds still and the screen may turn off.
 *
 * On the first run the first launch's questions ([OnboardingForm]) show too: the screen then
 * stays after the run until Done, and any way out of it but the system's counts them as asked.
 * The result is OK once a Location was picked, for the library to open there.
 */
class CalibrationScreenActivity : ThemedActivity() {
    enum class State { RUNNING, SAVER, HOT, LOW_BATTERY, FAILED, DONE }

    var state: State? = null
        private set

    private val control get() = Companion.control

    /** True once the user chose to measure under battery saver. */
    private var saverAccepted = false

    /** True once this screen started a run or found one running. */
    private var started = false

    private lateinit var page: PanelTunerView
    private lateinit var title: TextView
    private lateinit var text: TextView
    private lateinit var progressBox: View
    private lateinit var bar: LinearProgressIndicator
    private lateinit var step: TextView
    private lateinit var round: TextView
    private lateinit var cancel: View
    private lateinit var keep: View
    private lateinit var anyway: View
    private lateinit var background: View
    private lateinit var saverSettings: View
    private lateinit var close: TextView

    /** The first launch's questions; null once they were asked. */
    @VisibleForTesting
    internal var form: OnboardingForm? = null
        private set

    /** True once a Location was picked in [form]. */
    private var located = false

    /** The page holds still for a bias check (debuggable builds: `--ez still true`). */
    private var still = false

    private val listener: () -> Unit = { runOnUiThread { if (!isFinishing && !isDestroyed) changed() } }

    private val saverChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (state == State.SAVER) evaluate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        saverAccepted = savedInstanceState?.getBoolean(STATE_SAVER_ACCEPTED) ?: false
        started = savedInstanceState?.getBoolean(STATE_STARTED) ?: false
        still = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && intent.getBooleanExtra(EXTRA_STILL, false)
        setContentView(R.layout.activity_calibration)
        page = findViewById(R.id.calibration_page)
        title = findViewById(R.id.calibration_title)
        text = findViewById(R.id.calibration_text)
        progressBox = findViewById(R.id.calibration_progress)
        bar = findViewById(R.id.calibration_bar)
        step = findViewById(R.id.calibration_step)
        round = findViewById(R.id.calibration_round)
        cancel = findViewById(R.id.calibration_cancel)
        keep = findViewById(R.id.calibration_keep)
        anyway = findViewById(R.id.calibration_anyway)
        background = findViewById(R.id.calibration_background)
        saverSettings = findViewById(R.id.calibration_saver_settings)
        close = findViewById(R.id.calibration_close)
        if (savedInstanceState?.getBoolean(STATE_FORM) ?: (!Prefs(this).onboarded && !control.calibrated)) {
            form = OnboardingForm(this, findViewById(R.id.calibration_onboarding), savedInstanceState, ::located)
            if (savedInstanceState?.getBoolean(STATE_LOCATED) == true) located()
            if (savedInstanceState?.getBoolean(STATE_DONE) == true) state = State.DONE
        }
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) wide() else if (form != null) shareHeight()
        page.held = true

        cancel.setOnClickListener {
            control.cancel()
            control.decline()
            leave()
        }
        keep.setOnClickListener {
            control.cancel()
            control.skip()
            leave()
        }
        background.setOnClickListener {
            control.background()
            leave()
        }
        anyway.setOnClickListener {
            saverAccepted = true
            evaluate()
        }
        saverSettings.setOnClickListener { openSaverSettings() }
        close.setOnClickListener { close() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            // While it runs, the app stays locked behind this screen; otherwise Back cancels.
            override fun handleOnBackPressed() {
                if (state != State.RUNNING) close()
            }
        })
    }

    private fun located() {
        located = true
        setResult(RESULT_OK)
    }

    /** Closes the screen out of a run; unless one just ended well, nothing more is offered this launch. */
    private fun close() {
        if (state != State.DONE) control.decline()
        leave()
    }

    /** Closes the screen as the user asked: the questions shown count as asked. */
    private fun leave() {
        if (form != null) Prefs(this).onboarded = true
        finish()
    }

    /** Tall screens with the questions: the page keeps its share of the height, the rest scrolls. */
    private fun shareHeight() {
        findViewById<View>(R.id.calibration_scroll).updateLayoutParams<LinearLayout.LayoutParams> {
            height = 0
            weight = FORM_WEIGHT
        }
    }

    /** Side by side on a wide screen: the page on the start side, the rest beside it. */
    private fun wide() {
        val root = findViewById<LinearLayout>(R.id.calibration_root)
        root.orientation = LinearLayout.HORIZONTAL
        page.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        val scroll = findViewById<View>(R.id.calibration_scroll)
        scroll.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (24 * resources.displayMetrics.density).toInt()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SAVER_ACCEPTED, saverAccepted)
        outState.putBoolean(STATE_STARTED, started)
        outState.putBoolean(STATE_FORM, form != null)
        outState.putBoolean(STATE_LOCATED, located)
        outState.putBoolean(STATE_DONE, state == State.DONE)
        form?.save(outState)
    }

    override fun onDestroy() {
        form?.release()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        control.listen(listener)
        ContextCompat.registerReceiver(this, saverChanged, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        control.unlisten(listener)
        unregisterReceiver(saverChanged)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        form?.show()
        evaluate()
    }

    /** Shows the run in progress, or starts one when nothing stops it, or says what does. */
    private fun evaluate() {
        // A run being canceled is not shown: a new one follows it ([CalibrationControl.start]).
        if (control.running && !control.canceling) {
            started = true
            show(State.RUNNING)
            return
        }
        if (state == State.FAILED) return
        if (state == State.DONE) {
            show(State.DONE)
            return
        }
        // The run this screen started ended for good, also as seen by a screen made again (rotated, restored).
        val end = control.lastEnd
        if (started && end != null && !end.away) {
            ended(end)
            return
        }
        val r = readings(this)
        when (CalibrationPrompts.gate(r.saverOn, r.thermalStatus, r.batteryPercent, saverAccepted)) {
            CalibrationGate.GO -> {
                started = true
                show(State.RUNNING)
                control.start(underSaver = saverAccepted)
            }
            CalibrationGate.SAVER -> show(State.SAVER)
            CalibrationGate.HOT -> show(State.HOT)
            CalibrationGate.LOW_BATTERY -> show(State.LOW_BATTERY)
        }
    }

    /** The run moved on or ended: progress, or the screen closes once it finished, or says why it could not. */
    private fun changed() {
        if (control.running) {
            if (started) show(State.RUNNING)
            return
        }
        if (!started) return
        val end = control.lastEnd ?: return
        when {
            // Left or a book opened: it starts again once this screen is back.
            end.away -> if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) evaluate()
            else -> ended(end)
        }
    }

    /** The run ended for good as [end]: the screen closes, unless it says why it could not finish or the questions are still open. */
    private fun ended(end: CalibrationEnd) = when {
        end.ok && form != null -> show(State.DONE)
        end.ok || end.canceled -> finish()
        else -> show(State.FAILED)
    }

    private fun show(s: State) {
        state = s
        val running = s == State.RUNNING
        if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressBox.visibility = if (running) View.VISIBLE else View.GONE
        cancel.visibility = if (running || s == State.SAVER) View.VISIBLE else View.GONE
        keep.visibility = if (running && control.calibrated) View.VISIBLE else View.GONE
        background.visibility = if (running) View.VISIBLE else View.GONE
        anyway.visibility = if (s == State.SAVER) View.VISIBLE else View.GONE
        saverSettings.visibility = if (s == State.SAVER) View.VISIBLE else View.GONE
        close.visibility = if (s == State.HOT || s == State.LOW_BATTERY || s == State.FAILED || s == State.DONE) View.VISIBLE else View.GONE
        close.setText(if (form != null) R.string.done else R.string.close)
        when (s) {
            State.RUNNING -> {
                title.setText(R.string.calibration_title)
                text.text = control.estimateSeconds().let { resources.getQuantityString(R.plurals.calibration_text, it, it) }
                showProgress()
            }
            State.SAVER -> {
                title.setText(R.string.calibration_saver_title)
                text.setText(R.string.calibration_saver_text)
            }
            State.HOT -> {
                title.setText(R.string.calibration_hot_title)
                text.setText(R.string.calibration_hot_text)
            }
            State.LOW_BATTERY -> {
                title.setText(R.string.calibration_low_title)
                text.text = getString(R.string.calibration_low_text, CalibrationPrompts.LOW_BATTERY_PERCENT)
            }
            State.FAILED -> {
                title.setText(R.string.calibration_failed_title)
                val why = getString(if (control.lastEnd?.hot == true) R.string.calibration_failed_hot else R.string.calibration_failed_busy)
                val after = getString(if (control.calibrated) R.string.calibration_kept_previous else R.string.calibration_kept_defaults)
                text.text = "$why $after"
            }
            State.DONE -> {
                title.setText(R.string.calibration_done_title)
                text.setText(R.string.calibration_done_text)
            }
        }
        holdPage()
    }

    /** The page moves only during a run, and holds still while a setup it may skew is timed ([holdsFor]). */
    private fun holdPage() {
        page.held = still || state != State.RUNNING || control.progress.candidate?.let(::holdsFor) == true
    }

    private fun showProgress() {
        val p = control.progress
        val c = p.candidate
        if (!p.timing || p.total <= 0) {
            bar.setProgressCompat(0, false)
            step.setText(R.string.calibration_getting_ready)
            round.text = ""
        } else {
            // Steps without an animation: one would draw at the display's full rate beside the page's 20 fps.
            bar.setProgressCompat((p.done * 1000L / p.total).toInt(), false)
            step.text = c?.let { SetupNames.of(resources, it) } ?: ""
            round.text = getString(R.string.calibration_round, p.round, Calibration.ROUNDS)
        }
    }

    /** Battery saver's own settings, or the system's where there are none. */
    private fun openSaverSettings() {
        val saver = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
        runCatching { startActivity(saver) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    companion object {
        /** What the screen drives: [Calibrator]; tests put a fake in. */
        var control: CalibrationControl = Calibrator

        /** Battery saver, heat and battery level now; tests put fakes in. */
        var readings: (Context) -> DeviceReadings = Calibrator::readings

        /** Debuggable builds: hold the page still, to compare timings with and without it moving. */
        const val EXTRA_STILL = "still"

        /**
         * Whether the page holds still while setups it skews ([skewed]) are timed: no. On the
         * reference tablet (4 large and 4 little cores), 7
         * calibrations with the page moving against 7 with it still (alternating, thermal
         * status 0) timed JPEG XL decodes at 1.02-1.05x, slower in 6-7 of the 7 moving runs than
         * the median still one, and resizing on all cores at 0.92x, faster in all 7; the other
         * resizing setups at 1.00-1.02x and JPEG at 0.98-0.99x. All picked the same setups but
         * one still run. Holding the page for the skewed setups (3 runs) left JPEG XL at
         * 1.01-1.03x.
         *
         * The GPU setups (pixels/gpu/any and pixels/gpu/big) took about 1.27x as long behind
         * this screen as in a calibration started from the debug calibration activity: 6
         * calibrations here at 33.9-36.9 ms per 2000x3000 page (medians 36.1 and 35.4 ms)
         * against 3 there at 27.8-28.5 ms (medians 27.8 and 28.3 ms), the page moving or still
         * alike (0.98-0.99x). Resizing on the CPU and JPEG took the same; JPEG XL about 1.02-1.03x.
         * The cause is unknown: the page, the screen's other UI or composition; a still page
         * draws no frames of its own. So holding the page does not remove that bias, and
         * [skewed] leaves the GPU setups out. It counts for the CPU within the bar it must
         * clear ([Calibration.cpuWins]). Open: whether calibration should match the reader,
         * which also draws while it resamples (as now), or time the GPU setups without this
         * screen's page (hidden), pending a comparison of the page shown against hidden.
         */
        const val HOLD_SKEWED = false

        /**
         * JPEG XL decodes and resizing on all [processors] cores: the setups the moving page
         * skews ([HOLD_SKEWED]). Not the GPU setups: they are as slow behind this screen with the
         * page still.
         */
        fun skewed(c: Candidate, processors: Int = Runtime.getRuntime().availableProcessors()): Boolean =
            c.kind == Candidate.Kind.JXL || (c.kind == Candidate.Kind.PIXELS && !c.gpu && c.threads >= processors)

        /** Whether the page holds still while [c] is timed. */
        fun holdsFor(c: Candidate): Boolean = HOLD_SKEWED && skewed(c)

        private const val STATE_SAVER_ACCEPTED = "saver_accepted"
        private const val STATE_STARTED = "started"
        private const val STATE_FORM = "form"
        private const val STATE_LOCATED = "located"
        private const val STATE_DONE = "done"

        /** How much of a tall screen's height the text and questions take, against 1 for the page. */
        private const val FORM_WEIGHT = 2f

        fun intent(context: Context): Intent = Intent(context, CalibrationScreenActivity::class.java)
    }
}
