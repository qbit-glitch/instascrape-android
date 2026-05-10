package com.instaloader.mobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.instaloader.mobile.R
import com.instaloader.mobile.data.JobStore
import com.instaloader.mobile.runtime.BootstrapEvent
import com.instaloader.mobile.runtime.RootfsBootstrap

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val store = remember { JobStore(ctx) }
    val boot = remember { RootfsBootstrap(ctx) }

    var bytesRead by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(-1L) }
    var phase by remember { mutableStateOf("Preparing…") }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        boot.run().collect { e ->
            when (e) {
                is BootstrapEvent.Downloading -> {
                    bytesRead = e.bytesRead
                    totalBytes = e.totalBytes
                    phase = "Downloading runtime"
                }
                is BootstrapEvent.Extracting -> phase = "Extracting (${e.entries} files)"
                BootstrapEvent.PayloadStaged -> phase = "Staging scraper payload"
                BootstrapEvent.Done -> {
                    store.rootfsReady = true
                    done = true
                    phase = "Ready"
                }
                is BootstrapEvent.Failed -> error = e.cause.message
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.setup_title)) }) },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.setup_subtitle), style = MaterialTheme.typography.bodyMedium)

            val pct = if (totalBytes > 0) (bytesRead.toFloat() / totalBytes.toFloat()) else null
            if (pct != null) LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            Text(phase, style = MaterialTheme.typography.labelMedium)
            if (totalBytes > 0) {
                Text(
                    "${bytesRead.toMib()} / ${totalBytes.toMib()} MiB",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            error?.let {
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Text(
                        "Setup failed: $it",
                        Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            if (done) {
                Button(
                    onClick = { nav.popBackStack() },
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Continue") }
            }
        }
    }
}

private fun Long.toMib() = "%.1f".format(this / 1024.0 / 1024.0)
