package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The library's type icons and the Recent row are colored by their theme roles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityIconRolesTest {

    private lateinit var context: Application
    private lateinit var root: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        root = Environment.getExternalStorageDirectory()
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    @Test
    fun typeIconsAndRecentTakeTheirRoles() {
        val shelf = File(root, "Shelf").apply { mkdirs() }
        // Not a copy of the shelf's own book, which would make the shelf the recent folder.
        val read = File(shelf, "Series").apply { mkdirs() }.let { File(it, "01.cbz").apply { writeText("read") } }
        File(shelf, "manual.pdf").createNewFile()
        File(shelf, "comic.cbz").createNewFile()
        Library(context).addHistory(HistoryItem(read.absolutePath, read.name, 1, 10, System.currentTimeMillis(), bookId(read)))
        Prefs(context).lastPath = shelf.absolutePath

        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        idleUntil("the library screen quiet") { activity.quiet() }
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 3000)
        fun role(attr: Int) = MaterialColors.getColor(activity, attr, "test")

        val header = recycler.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<ImageView>(R.id.placeholder)
        assertEquals(role(R.attr.colorIconRecent), header.imageTintList!!.defaultColor)
        assertEquals(role(R.attr.colorIconRecentContainer), ((header.parent as FrameLayout).background as GradientDrawable).color!!.defaultColor)

        val adapter = recycler.adapter as BookAdapter
        val names = listOf("Series", "manual", "comic")
        val tints = (1 until adapter.itemCount).associate { i ->
            val row = recycler.findViewHolderForAdapterPosition(i)!!.itemView
            val title = row.findViewById<TitleView>(R.id.title).text.toString()
            names.first { title.startsWith(it) } to row.findViewById<ImageView>(R.id.placeholder).imageTintList!!.defaultColor
        }
        assertEquals(mapOf("Series" to role(R.attr.colorIconFolder), "manual" to role(R.attr.colorIconPdf), "comic" to role(R.attr.colorIconArchive)), tints)
    }
}
