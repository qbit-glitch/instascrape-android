package com.instaloader.mobile.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import com.instaloader.mobile.data.JobStore
import com.instaloader.mobile.runtime.SessionManager
import com.instaloader.mobile.service.ScrapeService
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember { JobStore(ctx) }
    val session = remember { SessionManager(ctx) }
    val scope = rememberCoroutineScope()

    var profile by remember { mutableStateOf(store.profile.orEmpty()) }
    var maxPosts by remember { mutableStateOf(store.maxPosts) }
    var maxPostsText by remember { mutableStateOf(store.maxPosts.toString()) }
    var postDelayMs by remember { mutableStateOf(store.postDelayMs.toFloat()) }
    var reels by remember { mutableStateOf(store.reelsOnly) }
    var outUri by remember { mutableStateOf(store.outputTreeUri) }
    var confirmLogout by remember { mutableStateOf(false) }
    var loggingOut by remember { mutableStateOf(false) }

    val rootfsReady = remember { mutableStateOf(store.rootfsReady) }
    val loggedIn = remember { mutableStateOf(session.hasValidSession()) }

    fun refreshStatus() {
        rootfsReady.value = store.rootfsReady
        loggedIn.value = session.hasValidSession()
    }

    fun validMaxPosts(): Int? {
        val parsed = maxPostsText.toIntOrNull() ?: return null
        if (parsed !in JobStore.MIN_MAX_POSTS..JobStore.MAX_MAX_POSTS) return null
        return parsed
    }

    fun logout() {
        if (loggingOut) return
        loggingOut = true
        scope.launch {
            try {
                ScrapeService.stop(ctx)
                session.clearSessionAndWait()
                loggedIn.value = false
                confirmLogout = false
            } finally {
                loggingOut = false
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshStatus()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshStatus()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val pickFolder = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
        onResult = { uri ->
            if (uri != null) {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                outUri = uri
                store.outputTreeUri = uri
            }
        },
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("InstaScrape") },
                actions = {
                    if (loggedIn.value) {
                        IconButton(onClick = {
                            confirmLogout = true
                        }) {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "Log out")
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {

            if (!rootfsReady.value) {
                StatusBanner(
                    text = "Linux runtime not yet downloaded.",
                    actionLabel = "Set up",
                    onAction = { nav.navigate(AppRoute.Setup.path) },
                )
            }
            if (!loggedIn.value) {
                StatusBanner(
                    text = "Not logged into Instagram yet.",
                    actionLabel = "Log in",
                    onAction = { nav.navigate(AppRoute.Login.path) },
                )
            }

            OutlinedTextField(
                value = profile,
                onValueChange = { profile = it.trim().removePrefix("@") },
                label = { Text("Instagram handle") },
                placeholder = { Text("e.g. _woonyyyy") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val validPosts = validMaxPosts()
                Text("Posts to download", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = maxPostsText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }
                            .take(JobStore.MAX_MAX_POSTS.toString().length)
                        maxPostsText = digits
                        digits.toIntOrNull()?.let { parsed ->
                            if (parsed in JobStore.MIN_MAX_POSTS..JobStore.MAX_MAX_POSTS) {
                                maxPosts = parsed
                                store.maxPosts = parsed
                            }
                        }
                    },
                    label = { Text("Max posts") },
                    supportingText = {
                        Text("${JobStore.MIN_MAX_POSTS}-${JobStore.MAX_MAX_POSTS} posts")
                    },
                    isError = maxPostsText.isNotBlank() && validPosts == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Slider(
                    value = maxPosts.toFloat(),
                    onValueChange = {
                        val snapped = JobStore.sanitizeMaxPosts(it.roundToInt())
                        maxPosts = snapped
                        maxPostsText = snapped.toString()
                        store.maxPosts = snapped
                    },
                    valueRange = JobStore.MIN_MAX_POSTS.toFloat()..JobStore.MAX_MAX_POSTS.toFloat(),
                    steps = 0,
                )
            }

            Column {
                val delayMs = snapPostDelayMs(postDelayMs)
                Text("Delay between posts: ${formatPostDelay(delayMs)}", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = delayMs.toFloat(),
                    onValueChange = {
                        val snapped = snapPostDelayMs(it)
                        postDelayMs = snapped.toFloat()
                        store.postDelayMs = snapped
                    },
                    valueRange = JobStore.MIN_POST_DELAY_MS.toFloat()..JobStore.MAX_POST_DELAY_MS.toFloat(),
                    steps = ((JobStore.MAX_POST_DELAY_MS - JobStore.MIN_POST_DELAY_MS) /
                        JobStore.POST_DELAY_STEP_MS) - 1,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("20 ms", style = MaterialTheme.typography.labelSmall)
                    Text("5 s", style = MaterialTheme.typography.labelSmall)
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = reels, onCheckedChange = { reels = it })
                Spacer(Modifier.width(12.dp))
                Text("Reels only (force redownload)")
            }

            OutlinedCard(
                onClick = { pickFolder.launch(null) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Folder, contentDescription = null)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Save to", style = MaterialTheme.typography.labelMedium)
                        Text(
                            outUri?.toString()?.takeLast(50)?.let { "…$it" } ?: "Tap to choose folder",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { nav.navigate(AppRoute.Gallery.path) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Gallery")
                }
                Button(
                    enabled = profile.isNotBlank() && validMaxPosts() != null &&
                        rootfsReady.value && loggedIn.value,
                    onClick = {
                        val delayMs = snapPostDelayMs(postDelayMs)
                        val posts = validMaxPosts() ?: return@Button
                        store.profile = profile
                        store.maxPosts = posts
                        store.postDelayMs = delayMs
                        store.reelsOnly = reels
                        ScrapeService.start(
                            ctx = ctx,
                            profile = profile,
                            maxPosts = posts,
                            postDelayMs = delayMs,
                            reelsOnly = reels,
                            outputBindHostPath = null,    // exports happen via SAF after the run
                        )
                        nav.navigate(AppRoute.Progress.path)
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("Start") }
            }
        }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Log out of Instagram?") },
            text = {
                Text("This deletes the saved Instagram session cookies from this device.")
            },
            confirmButton = {
                TextButton(
                    enabled = !loggingOut,
                    onClick = { logout() },
                ) {
                    Text(if (loggingOut) "Logging out..." else "Log out")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !loggingOut,
                    onClick = { confirmLogout = false },
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun StatusBanner(text: String, actionLabel: String, onAction: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text, Modifier.weight(1f))
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

private fun snapPostDelayMs(value: Float): Int {
    val min = JobStore.MIN_POST_DELAY_MS
    val step = JobStore.POST_DELAY_STEP_MS
    val offset = ((value.roundToInt() - min + step / 2) / step) * step
    return JobStore.sanitizePostDelayMs(min + offset)
}

private fun formatPostDelay(ms: Int): String {
    if (ms < 1_000) return "$ms ms"
    if (ms % 1_000 == 0) return "${ms / 1_000} s"
    return String.format(Locale.US, "%.2f s", ms / 1_000.0)
}
