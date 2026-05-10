package com.instaloader.mobile.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.instaloader.mobile.data.JobStore
import com.instaloader.mobile.data.MediaIndexer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val store = remember { JobStore(ctx) }
    val indexer = remember { MediaIndexer(ctx) }
    val scope = rememberCoroutineScope()

    val profile = store.profile.orEmpty()
    val files = remember { mutableStateListOf<File>() }
    val snackbarHostState = remember { SnackbarHostState() }
    var outputTreeUri by remember { mutableStateOf(store.outputTreeUri) }
    var exportProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportAfterPick by remember { mutableStateOf(false) }

    fun startExport(uri: Uri) {
        if (exporting || files.isEmpty()) return
        exporting = true
        exportProgress = 0 to files.size
        scope.launch {
            val result = indexer.exportTo(uri, profile) { current, total ->
                withContext(Dispatchers.Main.immediate) {
                    exportProgress = current to total
                }
            }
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

    LaunchedEffect(profile) {
        files.clear()
        files.addAll(withContext(Dispatchers.IO) { indexer.listFor(profile) })
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(if (profile.isEmpty()) "Gallery" else "@$profile (${files.size})") },
                actions = {
                    val canExport = files.isNotEmpty() && !exporting
                    IconButton(
                        enabled = canExport,
                        onClick = {
                            val uri = outputTreeUri
                            if (uri == null) {
                                exportAfterPick = true
                                pickFolder.launch(null)
                            } else {
                                startExport(uri)
                            }
                        },
                    ) { Icon(Icons.Default.IosShare, contentDescription = "Export") }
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
                Text("Exporting $cur / $tot", Modifier.padding(8.dp))
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 110.dp),
                modifier = Modifier.fillMaxSize().padding(2.dp),
            ) {
                items(files, key = { it.absolutePath }) { f ->
                    Thumb(f)
                }
            }
        }
    }
}

@Composable
private fun Thumb(file: File) {
    val ctx = LocalContext.current
    Box(
        Modifier
            .padding(2.dp)
            .aspectRatio(1f)
            .background(Color(0xFF1A1A1B), shape = MaterialTheme.shapes.small),
    ) {
        AsyncImage(
            model = ImageRequest.Builder(ctx)
                .data(file)
                .videoFrameMillis(1_000)
                .build(),
            contentDescription = file.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (file.name.endsWith(".mp4")) {
            Icon(
                Icons.Default.PlayArrow,
                contentDescription = "Video",
                tint = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}
