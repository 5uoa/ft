package dev.ft.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.ft.app.ui.Bg
import dev.ft.app.ui.FtApp
import dev.ft.app.ui.FtTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            FtTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
                    FtApp(applicationContext)
                }
            }
        }
    }
}
