package minty.emanata.ui

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import minty.emanata.theme.LiveTheme

/** Every screen's base: its resources carry the chosen theme preset's colors ([LiveTheme]) before its theme is made. */
abstract class ThemedActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LiveTheme.attach(newBase))
    }
}
