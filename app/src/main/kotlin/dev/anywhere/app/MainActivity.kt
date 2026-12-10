package dev.anywhere.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.anywhere.app.ui.AnywhereApp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = (application as AnywhereApplication).repository

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        setContent {
            val darkTheme by remember(repository) {
                repository.state.map { it.darkTheme }.distinctUntilChanged()
            }.collectAsState(initial = repository.state.value.darkTheme)

            LaunchedEffect(darkTheme) {
                val style = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            AnywhereApp(repository = repository)
        }
    }

    override fun onResume() {
        super.onResume()
        (application as AnywhereApplication).repository.onAppForegroundResumed()
    }

    override fun onStop() {
        (application as AnywhereApplication).repository.onAppBackgrounded()
        super.onStop()
    }
}
