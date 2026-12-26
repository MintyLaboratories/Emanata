package minty.emanata.ui

import android.app.Application
import android.content.res.Configuration
import android.os.Environment
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.reader.Calibration
import minty.emanata.reader.CalibrationEnd
import minty.emanata.reader.Calibrator
import minty.emanata.reader.DeviceReadings
import minty.emanata.testing.FakeCalibration
import minty.emanata.testing.idleUntil
import minty.emanata.ui.CalibrationScreenActivity.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** The first launch's questions beside the first calibration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnboardingFormTest {
    private lateinit var context: Application
    private lateinit var fake: FakeCalibration
    private lateinit var prefs: Prefs
    private lateinit var device: File
    private var now = DeviceReadings(saverOn = false, thermalStatus = 0, batteryPercent = 80)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        fake = FakeCalibration()
        CalibrationScreenActivity.control = fake
        CalibrationScreenActivity.readings = { now }
        prefs = Prefs(context)
        device = Environment.getExternalStorageDirectory()
        File(device, "Comics/Series").mkdirs()
    }

    /** The screens opened. Nothing closes them after a test without the app, and a later test's app would make them again. */
    private val screens = ArrayList<ActivityController<CalibrationScreenActivity>>()

    @After
    fun tearDown() {
        screens.forEach { it.close() }
        CalibrationScreenActivity.control = Calibrator
        CalibrationScreenActivity.readings = Calibrator::readings
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(): ActivityController<CalibrationScreenActivity> =
        Robolectric.buildActivity(CalibrationScreenActivity::class.java).also(screens::add).setup().also { idle() }

    private fun CalibrationScreenActivity.shows(id: Int) = findViewById<View>(id).visibility == View.VISIBLE
    private fun CalibrationScreenActivity.text(id: Int) = findViewById<TextView>(id).text.toString()
    private fun CalibrationScreenActivity.checked(id: Int) = findViewById<CompoundButton>(id).isChecked
    private fun CalibrationScreenActivity.asks() = shows(R.id.calibration_onboarding)
    private fun CalibrationScreenActivity.tap(id: Int) {
        findViewById<View>(id).performClick()
        idle()
    }

    private fun endWell() {
        fake.calibrated = true
        fake.end(CalibrationEnd(ok = true, why = null))
        idle()
    }

    /** The picker open now, at the folder its crumbs name. */
    private fun pickerAt(vararg crumbs: String): AlertDialog {
        idleUntil("the picker at ${crumbs.last()}") {
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.findViewById<CrumbBar>(R.id.picker_crumbs)?.crumbs?.map { it.label } == crumbs.toList()
        }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test
    fun itShowsOnTheFirstRunOnly() {
        val first = launch().get()
        assertTrue(first.asks())
        assertEquals(State.RUNNING, first.state)
        first.tap(R.id.calibration_background)
        assertTrue(prefs.onboarded)
        assertFalse("asked", launch().get().asks())
        // Nor on a later calibration, asked before or not.
        prefs.onboarded = false
        fake.calibrated = true
        assertFalse(launch().get().asks())
    }

    @Test
    fun theAnswersStartFromTheDefaultsAndAreStoredAtOnce() {
        val a = launch().get()
        assertEquals("Device", a.text(R.id.onboarding_folder))
        assertEquals("Ask before each download", a.text(R.id.onboarding_models_ask))
        assertEquals("Never ask", a.text(R.id.onboarding_models_never))
        assertTrue(a.checked(R.id.onboarding_models_ask))
        assertTrue(a.checked(R.id.onboarding_metered_limited))
        assertTrue(a.checked(R.id.onboarding_metered_ask))
        a.tap(R.id.onboarding_models_never)
        assertFalse(prefs.modelAsk)
        a.tap(R.id.onboarding_models_ask)
        assertTrue(prefs.modelAsk)
        a.tap(R.id.onboarding_metered_full)
        assertEquals(MeteredUse.FULL, prefs.meteredUse)
        a.tap(R.id.onboarding_metered_ask)
        assertEquals(MeteredStart.ALLOW, prefs.meteredStart)
        a.tap(R.id.onboarding_metered_ask)
        assertEquals(MeteredStart.ASK, prefs.meteredStart)
        a.tap(R.id.onboarding_metered_limited)
        assertEquals(MeteredUse.LIMITED, prefs.meteredUse)
        assertTrue(a.findViewById<View>(R.id.onboarding_metered_ask).isEnabled)
        // None blocks what the user starts too: nothing to ask.
        a.tap(R.id.onboarding_metered_none)
        assertEquals(MeteredUse.NONE, prefs.meteredUse)
        assertFalse(a.findViewById<View>(R.id.onboarding_metered_ask).isEnabled)
        assertEquals("the run goes on", 1, fake.starts.size)
        assertEquals(0, fake.canceled)
    }

    @Test
    fun theLocationIsPickedOnTheDeviceForTheLibraryToOpen() {
        val a = launch().get()
        a.tap(R.id.onboarding_choose)
        val picker = pickerAt("Storage")
        a.form!!.picker!!.browser!!.open(File(device, "Comics"))
        pickerAt("Storage", "Comics")
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(File(device, "Comics").absolutePath, prefs.deviceLocation)
        assertEquals("Device / Comics", a.text(R.id.onboarding_folder))
        assertTrue(prefs.locationPicked)
        a.tap(R.id.calibration_background)
        assertTrue(a.isFinishing)
    }

    @Test
    fun withNoLocationPickedTheLibraryIsToldNothing() {
        val a = launch().get()
        a.tap(R.id.calibration_cancel)
        assertFalse(prefs.locationPicked)
        assertTrue(prefs.onboarded)
        assertEquals(1, fake.canceled)
    }

    @Test
    fun theScreenStaysAfterTheRunUntilDone() {
        val c = launch()
        val a = c.get()
        a.onBackPressedDispatcher.onBackPressed()
        assertFalse("no leaving while it runs", a.isFinishing)
        assertFalse(prefs.onboarded)
        endWell()
        assertFalse(a.isFinishing)
        assertEquals(State.DONE, a.state)
        assertEquals("Optimized for this device", a.text(R.id.calibration_title))
        assertEquals("Done", a.text(R.id.calibration_close))
        assertTrue(a.shows(R.id.calibration_close))
        assertFalse(a.shows(R.id.calibration_cancel))
        assertFalse(a.shows(R.id.calibration_background))
        assertFalse(a.shows(R.id.calibration_progress))
        assertTrue(a.asks())
        c.pause().resume()
        idle()
        assertEquals(State.DONE, a.state)
        a.tap(R.id.calibration_close)
        assertTrue(a.isFinishing)
        assertTrue(prefs.onboarded)
        assertEquals("not a refusal", 0, fake.declined)
        assertEquals(1, fake.starts.size)
    }

    @Test
    fun backLeavesOnceTheRunEnded() {
        val a = launch().get()
        endWell()
        a.onBackPressedDispatcher.onBackPressed()
        assertTrue(a.isFinishing)
        assertTrue(prefs.onboarded)
    }

    @Test
    fun itShowsWhereNoRunCanStartOrOneFailed() {
        fun check(state: State, readings: DeviceReadings) {
            now = readings
            val a = launch().get()
            assertEquals(state, a.state)
            assertTrue(state.name, a.asks())
            if (state != State.SAVER) assertEquals("Done", a.text(R.id.calibration_close))
        }
        val fine = now
        check(State.SAVER, fine.copy(saverOn = true))
        check(State.HOT, fine.copy(thermalStatus = Calibration.HOT))
        check(State.LOW_BATTERY, fine.copy(batteryPercent = 5))
        now = fine
        val a = launch().get()
        fake.end(CalibrationEnd(ok = false, why = "disturbed 31 times"))
        idle()
        assertEquals(State.FAILED, a.state)
        assertTrue(a.asks())
        a.tap(R.id.calibration_close)
        assertEquals(1, fake.declined)
        assertTrue(prefs.onboarded)
    }

    @Test
    fun aScreenMadeAgainKeepsTheQuestionsAnswersAndTheOpenPicker() {
        val c = launch()
        c.get().tap(R.id.onboarding_metered_none)
        c.get().tap(R.id.onboarding_choose)
        pickerAt("Storage")
        c.get().form!!.picker!!.browser!!.open(File(device, "Comics"))
        val before = pickerAt("Storage", "Comics")
        // The run ends behind the picker.
        endWell()
        c.recreate()
        idle()
        assertFalse("closed with its screen", before.isShowing)
        val after = pickerAt("Storage", "Comics")
        assertTrue(after !== before)
        val a = c.get()
        assertEquals(State.DONE, a.state)
        assertTrue(a.asks())
        assertTrue(a.checked(R.id.onboarding_metered_none))
        after.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("Device / Comics", a.text(R.id.onboarding_folder))
        // Made again once more: no picker, and the pick still stands.
        c.recreate()
        idle()
        assertNull(c.get().form!!.picker)
        assertEquals("Device / Comics", c.get().text(R.id.onboarding_folder))
        assertTrue(prefs.locationPicked)
        assertEquals(1, fake.starts.size)
    }

    @Test
    fun aFinishedRunIsNotStartedAgainWhenTheAppWasLetGo() {
        val c = launch()
        endWell()
        // The process went and came back: nothing is known of the run, only what is kept.
        val state = android.os.Bundle()
        c.pause().stop().saveInstanceState(state)
        fake.lastEnd = null
        val again = Robolectric.buildActivity(CalibrationScreenActivity::class.java).also(screens::add).create(state).start().restoreInstanceState(state).resume().visible().get()
        idle()
        assertNotNull(again.form)
        assertEquals(State.DONE, again.state)
        assertEquals(1, fake.starts.size)
    }

    @Test
    fun onATallScreenThePageKeepsRoomBesideTheQuestions() {
        RuntimeEnvironment.setQualifiers("w400dp-h800dp-port")
        val a = launch().get()
        assertEquals(Configuration.ORIENTATION_PORTRAIT, a.resources.configuration.orientation)
        val page = a.findViewById<View>(R.id.calibration_page).layoutParams as LinearLayout.LayoutParams
        val rest = a.findViewById<View>(R.id.calibration_scroll).layoutParams as LinearLayout.LayoutParams
        assertEquals(1f, page.weight)
        assertEquals(0, rest.height)
        assertEquals(2f, rest.weight)
    }
}
