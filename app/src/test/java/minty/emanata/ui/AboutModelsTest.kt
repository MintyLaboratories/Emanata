package minty.emanata.ui

import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import minty.emanata.R
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelSource
import minty.emanata.ai.ShaderCatalog
import minty.emanata.util.Notices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** About lists the AI models' sources: who made them, their license and models, and the license text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AboutModelsTest {

    @Test
    fun everyModelSourceIsListedWithItsLicense() {
        val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        val list = activity.findViewById<LinearLayout>(R.id.about_models)
        assertEquals(ModelSource.entries.size, list.childCount)
        for ((i, s) in ModelSource.entries.withIndex()) {
            val row = list.getChildAt(i)
            assertEquals(s.title, row.findViewById<TextView>(R.id.title).text.toString())
            assertEquals(s.license, row.findViewById<TextView>(R.id.subtitle).text.toString())
        }
    }

    @Test
    fun aSourceShowsItsAuthorModelsAndLicenseText() {
        val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        val list = activity.findViewById<LinearLayout>(R.id.about_models)
        list.getChildAt(0).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val note = dialog.findViewById<TextView>(R.id.notice_note)!!.text.toString()
        val s = ModelSource.entries[0]
        assertTrue(note, note.contains(s.author) && s.models.all { note.contains(it.name) })
        val text = dialog.findViewById<TextView>(R.id.notice_text)!!.text.toString()
        assertTrue(text.contains("Attribution 4.0 International"))
        assertEquals(Notices.models(activity).size, ModelSource.entries.size)
    }

    @Test
    fun aConversionSaysWhereItAndItsSourceComeFrom() {
        val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        val list = activity.findViewById<LinearLayout>(R.id.about_models)
        list.getChildAt(ModelSource.CUNNY.ordinal).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val note = dialog.findViewById<TextView>(R.id.notice_note)!!.text.toString()
        assertTrue(note, note.contains("By funnyplanter.") && note.contains("from ${ModelCatalog.HOSTED_REPOSITORY} ") && note.contains(activity.getString(ModelSource.CUNNY.conversion!!)))
        // A family with sizes is named once, with its sizes.
        assertTrue(note, note.contains("Models: CuNNy 2× (faster/fast/4x12/4x16/4x24/4x32/8x32)."))
        val artcnn = Notices.models(activity).single { it.name == ModelSource.ARTCNN.title }
        assertTrue(artcnn.note, artcnn.note!!.contains("Models: ArtCNN 2× (C4F16/C4F32)."))
        val text = dialog.findViewById<TextView>(R.id.notice_text)!!.text.toString()
        assertTrue(text.contains("Copyright (c) 2024 funnyplanter") && text.contains("GNU LESSER GENERAL PUBLIC LICENSE") && text.contains("GNU GENERAL PUBLIC LICENSE"))
        val anime4k = Notices.models(activity).single { it.name == ModelSource.ANIME4K.title }.note!!
        assertTrue(anime4k, anime4k.contains("Anime4K A (sharp) 2× (S/M/L/VL/UL)") && anime4k.endsWith("from ${ShaderCatalog.REPOSITORY} and run on this device only."))
        val vgg7 = Notices.models(activity).single { it.name == ModelSource.WAIFU2X_VGG7.title }.note!!
        assertTrue(vgg7, vgg7.contains("waifu2x vgg_7 art, noise level by JPEG quality"))
        val helaman = Notices.models(activity).single { it.name == ModelSource.HELAMAN.title }.note!!
        assertTrue(helaman, helaman.startsWith("By Philip Hofmann (Helaman). Models: NomosUni Compact Multijpg 2×, LSDIR Compact C3 4×."))
        assertTrue(helaman, helaman.contains("unchanged, from ${ModelCatalog.HOSTED_REPOSITORY} (NomosUni Compact Multijpg 2×), ${ModelCatalog.REPOSITORY} (LSDIR Compact C3 4×) and run"))
        val waifu2x = Notices.models(activity).single { it.name == ModelSource.WAIFU2X.title }
        assertTrue(waifu2x.note!!.endsWith("from ${ModelCatalog.REPOSITORY} and run on this device only."))
    }
}
