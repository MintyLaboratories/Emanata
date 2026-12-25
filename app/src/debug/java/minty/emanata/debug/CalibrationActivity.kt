package minty.emanata.debug

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import minty.emanata.reader.Calibrator
import minty.emanata.reader.CpuCores
import minty.emanata.reader.JxlPages
import minty.emanata.reader.NativeResampler
import minty.emanata.reader.PlatformPages
import minty.emanata.ui.CalibrationScreenActivity
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Debug and bench builds only: what per-device calibration ([Calibrator]) chose and timed,
 * and a Recalibrate button (calibrates now, charging or not, once the app is idle). Only
 * the shell may start it:
 *
 * `adb shell am start -n <package>/minty.emanata.debug.CalibrationActivity [--es do recalibrate]
 *  [--ei burst 3] [--ez warm true] [--ez warmOnce false] [--ez early false] [--el gapMs -1] [--ez noise false]`
 *
 * `--es do screen [--ez still true]` opens the calibration screen as Settings' Recalibrate
 * does, its page held still with `still`, to compare timings with and without it moving.
 *
 * `burst` and `warm` shape a recalibration's samples (runs per sample, an untimed run before
 * them), to compare against the default (3, true); `warmOnce` warms only in the first round,
 * `early` ends the run once the winners stay the same (both off by default); `gapMs` rests
 * a fixed time before each sample instead of one scaled to the sample before (-1, the
 * default: `Calibration.restMs`; 0 for samples back to back, 300 as runs did before samples
 * were checked while they run), to tell apart what sustained load does to the device's
 * clocks; the result keeps them. `noise`
 * keeps a thread of the app busy 50 ms of every second for 30 s, outside app work
 * calibration knows of: the samples it overlaps are made again, and the result names it
 * under `disturbedBy`.
 *
 * Each run's end is logged under "Calibration" as "ended true" or "ended false: " and why
 * (shown here too), a run a Recalibrate dropped as "dropped for a new run" ([Calibrator]).
 * Recalibrate goes on under battery saver; the result is marked so.
 */
class CalibrationActivity : Activity() {
    private lateinit var text: TextView

    @SuppressLint("SetTextI18n") // Debug and bench builds only: English.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val pad = (16 * resources.displayMetrics.density).toInt()
        text = TextView(this).apply { setTextIsSelectable(true) }
        val button = Button(this).apply {
            text = "Recalibrate"
            setOnClickListener { recalibrate() }
        }
        setContentView(ScrollView(this).apply {
            addView(LinearLayout(this@CalibrationActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                addView(button)
                addView(text)
            })
        })
        Calibrator.onEnded = refresh
        if (savedInstanceState == null) act(intent)
        show()
    }

    /** What a start asks for: a recalibration, or the calibration screen. */
    private fun act(asked: Intent) {
        when (asked.getStringExtra("do")) {
            "recalibrate" -> recalibrate(asked)
            "screen" -> startActivity(
                CalibrationScreenActivity.intent(this).putExtra(CalibrationScreenActivity.EXTRA_STILL, asked.getBooleanExtra("still", false))
            )
        }
    }

    /** A start while this one is on top: recalibrate when asked. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        act(intent)
    }

    private val refresh: (Boolean) -> Unit = { runOnUiThread { show() } }

    override fun onDestroy() {
        // A newer instance may have taken over.
        if (Calibrator.onEnded === refresh) Calibrator.onEnded = null
        super.onDestroy()
    }

    private fun recalibrate(asked: Intent? = null) {
        Calibrator.recalibrate(
            asked?.getIntExtra("burst", 3) ?: 3, asked?.getBooleanExtra("warm", true) ?: true,
            warmOnce = asked?.getBooleanExtra("warmOnce", false) ?: false, early = asked?.getBooleanExtra("early", false) ?: false,
            gapMs = asked?.getLongExtra("gapMs", -1L) ?: -1L
        )
        if (asked?.getBooleanExtra("noise", false) == true) noise()
        show()
    }

    /** Spins a thread named "noise" 50 ms of every second for 30 s. */
    private fun noise() {
        thread(name = "noise", isDaemon = true) {
            val until = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < until) {
                val spin = SystemClock.elapsedRealtime() + 50
                while (SystemClock.elapsedRealtime() < spin) continue
                SystemClock.sleep(950)
            }
        }
    }

    private fun show() {
        val cores = CpuCores.device
        val kept = Calibrator.kept
        text.text = buildString {
            appendLine(if (Calibrator.running) "Calibrating…" else if (Calibrator.due()) "Due" else "Calibrated")
            Calibrator.outcome?.let { appendLine("Last run: $it") }
            appendLine("Tuning: ${Calibrator.tuning?.toJson()}")
            appendLine(
                "In effect: pixels ${NativeResampler.engine.key}${if (NativeResampler.gpuUsable) "" else " (GPU off)"} " +
                    "${NativeResampler.threads}/${NativeResampler.laterThreads} " +
                    "pinned ${NativeResampler.pinned}, GPU caller pinned ${NativeResampler.gpuPinned}; " +
                    "pages shown ${NativeResampler.screen.entries.joinToString { "${it.key.key} ${it.value}" }.ifEmpty { "as pixels" }}; " +
                    "jxl ${JxlPages.threads}/${JxlPages.laterThreads} pinned ${JxlPages.pinned}; " +
                    "platform JPEG pinned ${PlatformPages.jpegPinned}"
            )
            appendLine("Cores: large ${java.lang.Long.toBinaryString(cores.big)} little ${java.lang.Long.toBinaryString(cores.little)} prime ${java.lang.Long.toBinaryString(cores.prime)}")
            appendLine()
            if (kept == null) appendLine("No calibration kept") else {
                appendLine(
                    "Kept: ${kept.optString("fingerprint")}, ${kept.optLong("tookMs")} ms timing, ${kept.optLong("totalMs")} ms in all, " +
                        "${kept.optInt("rounds")} rounds, ${kept.optInt("redone")} redone, measured under saver by choice ${kept.optBoolean("underSaver")}, " +
                        "battery saver ${kept.optBoolean("powerSave")}, thermal ${kept.optInt("thermal", -1)}, page ${kept.optString("page", "?")} " +
                        "to ${kept.optString("target", "?")}, JPEG page ${kept.optString("jpegPage", "?")}, heat by ${kept.optString("heat", "?")}, " +
                        "burst ${kept.optInt("burst", 3)} warm ${kept.optBoolean("warm", true)} warmOnce ${kept.optBoolean("warmOnce")} early ${kept.optBoolean("early")}, " +
                        "rest ${kept.optLong("gapMs")} ms (-1: scaled; ${kept.optLong("restMs")} ms in all), " +
                        "clock caps fell in ${kept.optInt("cappedSamples")} samples"
                )
                val timings = kept.optJSONArray("timings")
                for (i in 0 until (timings?.length() ?: 0)) {
                    val t: JSONObject = timings!!.getJSONObject(i)
                    appendLine(
                        "%-16s %7.1f ms wall %7.1f ms CPU %7.1f weighed".format(t.getString("setup"), t.getDouble("wallMs"), t.getDouble("cpuMs"), t.optDouble("weightedMs"))
                    )
                }
            }
        }
    }
}
