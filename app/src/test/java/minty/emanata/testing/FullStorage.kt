package minty.emanata.testing

import android.content.Context
import java.io.File

/** Runs [block] while nothing can be stored in the preferences called [name], as with no space left. */
fun <T> whileNotStored(context: Context, name: String, block: () -> T): T {
    // Read before, so what is stored now is known.
    context.getSharedPreferences(name, Context.MODE_PRIVATE).all
    val file = File(context.dataDir, "shared_prefs/$name.xml")
    val stored = file.takeIf { it.isFile }?.readBytes()
    // Folders that hold something can be neither replaced nor written to.
    val taken = listOf(file, File(file.path + ".bak"))
    for (t in taken) {
        t.delete()
        File(t, "in-the-way").mkdirs()
    }
    try {
        return block()
    } finally {
        taken.forEach { it.deleteRecursively() }
        stored?.let(file::writeBytes)
    }
}
