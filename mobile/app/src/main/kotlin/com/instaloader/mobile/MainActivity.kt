package com.instaloader.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.instaloader.mobile.ui.AppRoute
import com.instaloader.mobile.ui.GalleryScreen
import com.instaloader.mobile.ui.HomeScreen
import com.instaloader.mobile.ui.InstaScrapeTheme
import com.instaloader.mobile.ui.LoginScreen
import com.instaloader.mobile.ui.ProgressScreen
import com.instaloader.mobile.ui.SetupScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { InstaScrapeTheme { App() } }
    }
}

@Composable
private fun App() {
    val nav = rememberNavController()
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = AppRoute.Home.path,
            modifier = Modifier.padding(padding),
        ) {
            composable(AppRoute.Home.path) { HomeScreen(nav) }
            composable(AppRoute.Setup.path) { SetupScreen(nav) }
            composable(AppRoute.Login.path) { LoginScreen(nav) }
            composable(AppRoute.Progress.path) { ProgressScreen(nav) }
            composable(AppRoute.Gallery.path) { GalleryScreen(nav) }
        }
    }
}
