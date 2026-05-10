package com.instaloader.mobile.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.instaloader.mobile.data.JobStore
import com.instaloader.mobile.data.MediaIndexer
import com.instaloader.mobile.runtime.ScrapeEvent
import com.instaloader.mobile.runtime.ScraperRunner
import com.instaloader.mobile.service.ScrapeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProgressScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val store = remember { JobStore(ctx) }
    val indexer = remember { MediaIndexer(ctx) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val log = remember { mutableStateListOf<String>() }
    val files = remember { mutableStateListOf<File>() }
    var profile by remember { mutableStateOf(store.profile.orEmpty()) }
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var current by remember { mutableStateOf<String?>(null) }
    var completedCode by remember { mutableStateOf<Int?>(null) }
    var authExpired by remember { mutableStateOf(false) }
    var cancelled by remember { mutableStateOf(false) }
    var outputTreeUri by remember { mutableStateOf(store.outputTreeUri) }
    var exportProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportAfterPick by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    suspend fun refreshDownloadedFiles() {
        val activeProfile = profile.ifBlank { store.profile.orEmpty() }
        files.clear()
        if (activeProfile.isNotBlank()) {
            files.addAll(withContext(Dispatchers.IO) { indexer.listFor(activeProfile) })
        }
    }

    fun startExport(uri: Uri) {
        val activeProfile = profile.ifBlank { store.profile.orEmpty() }
        if (exporting || activeProfile.isBlank()) return
        exporting = true
        exportProgress = 0 to files.size
        scope.launch {
            refreshDownloadedFiles()
            val result = indexer.exportTo(uri, activeProfile) { current, total ->
                withContext(Dispatchers.Main.immediate) {
                    exportProgress = current to total
                }
            }
            refreshDownloadedFiles()
            exportProgress = null
            exporting = false
            snackbarHostState.showSnackbar(result.summary())
        }
    }

    val pickFolder = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
        onResult = { uri ->
            if (uri != null) {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                outputTreeUri = uri
                store.outputTreeUri = uri
                if (exportAfterPick) startExport(uri)
            }
            exportAfterPick = false
        },
    )

    LaunchedEffect(Unit) {
        ScrapeService.events.collect { ev ->
            when (ev) {
                is ScrapeEvent.Started -> {
                    profile = ev.profile
                    store.profile = ev.profile
                    files.clear()
                    log.clear()
                    done = 0
                    total = ev.maxPosts
                    current = null
                    completedCode = null
                    authExpired = false
                    cancelled = false
                    log += "[scrape] starting @${ev.profile}"
                }
                is ScrapeEvent.PostsFound -> total = ev.count
                is ScrapeEvent.PostStarted -> {
                    done = ev.index
                    current = ev.shortcode
                    log += "[${ev.index}/${ev.total}] ${ev.shortcode}"
                }
                is ScrapeEvent.MediaSaved -> log += "  saved ${ev.filename}"
                is ScrapeEvent.AuthExpired -> {
                    authExpired = true
                    log += "LOGIN: ${ev.message}"
                }
                is ScrapeEvent.Cancelled -> {
                    cancelled = true
                    completedCode = ScraperRunner.CANCEL_EXIT_CODE
                    log += "[scrape] cancelled"
                    refreshDownloadedFiles()
                }
                is ScrapeEvent.Failed -> log += "FAIL: ${ev.message}"
                is ScrapeEvent.Log -> log += ev.line
                is ScrapeEvent.Completed -> {
                    completedCode = ev.exitCode
                    if (ev.exitCode == ScraperRunner.CANCEL_EXIT_CODE) cancelled = true
                    refreshDownloadedFiles()
                }
            }
            if (log.size > 0) listState.animateScrollToItem(log.size - 1)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            cancelled -> "Cancelled"
                            authExpired -> "Login expired"
                            completedCode == 0 -> "Done"
                            completedCode != null -> "Failed (exit $completedCode)"
                            current != null -> "Scraping $current"
                            else -> "Starting…"
                        }
                    )
                },
                actions = {
                    if (completedCode == null) {
                        IconButton(onClick = { ScrapeService.stop(ctx) }) {
                            Icon(Icons.Default.Stop, contentDescription = "Cancel")
                        }
                    } else if (authExpired) {
                        TextButton(onClick = { nav.navigate(AppRoute.Login.path) }) {
                            Text("Log in")
                        }
                    } else {
                        if (files.isNotEmpty()) {
                            IconButton(
                                enabled = !exporting,
                                onClick = {
                                    val uri = outputTreeUri
                                    if (uri == null) {
                                        exportAfterPick = true
                                        pickFolder.launch(null)
                                    } else {
                                        startExport(uri)
                                    }
                                },
                            ) {
                                Icon(Icons.Default.IosShare, contentDescription = "Save downloaded files")
                            }
                            IconButton(onClick = { nav.navigate(AppRoute.Gallery.path) }) {
                                Icon(Icons.Default.PhotoLibrary, contentDescription = "View downloaded files")
                            }
                        }
                        IconButton(onClick = { nav.navigate(AppRoute.Home.path) }) {
                            Icon(Icons.Default.Home, contentDescription = "Home")
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            exportProgress?.let { (cur, tot) ->
                LinearProgressIndicator(
                    progress = { if (tot > 0) cur.toFloat() / tot.toFloat() else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Saving $cur / $tot", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }

            val pct = if (total > 0) done.toFloat() / total.toFloat() else null
            if (pct != null) LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("$done / $total posts", style = MaterialTheme.typography.titleMedium)
            }

            HorizontalDivider()

            // Log tail (monospace)
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0A0A0A))
                    .padding(8.dp),
            ) {
                items(log) { line ->
                    Text(
                        line,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = Color(0xFFB0FFB0),
                    )
                }
            }
        }
    }
}
