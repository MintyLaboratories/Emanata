package minty.emanata.testing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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

/** Has [table] of the app's database [name] take no row and let none go from now on, as with no space left. */
fun refuseRows(context: Context, name: String, table: String) {
    SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
        for (change in listOf("INSERT", "DELETE")) {
            it.execSQL("CREATE TRIGGER no_room_$change BEFORE $change ON $table BEGIN SELECT RAISE(FAIL, 'database or disk is full'); END")
        }
    }
}

/** Has the app's database [name], not made yet, fail to open, as when there is no space to make it. */
fun refuseDatabase(context: Context, name: String) {
    check(context.getDatabasePath(name).mkdirs())
}
