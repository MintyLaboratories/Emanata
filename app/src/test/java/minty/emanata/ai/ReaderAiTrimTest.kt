package minty.emanata.ai

import android.app.Application
import android.content.ComponentCallbacks2
import minty.emanata.App
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/** Which memory trims close the AI models held for the next reader ([ReaderAi.closesHeld]), and the app's call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReaderAiTrimTest {

    @After
    fun tearDown() {
        ReaderAi.shared = null
    }

    @Suppress("DEPRECATION")
    @Test
    fun closesHeldModelsOnTheBackgroundListOrWhenMemoryRunsOut() {
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, ComponentCallbacks2.TRIM_MEMORY_COMPLETE, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)) {
            assertTrue("level $level", ReaderAi.closesHeld(level))
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun keepsHeldModelsOnceTheUiHidesOrMemoryRunsLow() {
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)) {
            assertFalse("level $level", ReaderAi.closesHeld(level))
        }
    }

    /** A model held for the next reader, in a holder shared as the readers' and closing on the calling thread. */
    private fun heldModel(): FakeModel {
        val held = HeldModels(Executor { it.run() }, { _, _ -> }, { 0L })
        ReaderAi.shared = held
        val model = FakeModel()
        held.hold(ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!, Any(), Session(model, Geometry(2, 0, 3), 48))
        return model
    }

    @Test
    fun theAppClosesHeldModelsOnTheBackgroundList() {
        val model = heldModel()
        App().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertFalse("hidden", model.closed)
        App().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertTrue(model.closed)
    }
}
