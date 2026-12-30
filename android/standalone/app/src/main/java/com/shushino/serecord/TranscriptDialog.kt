package com.shushino.serecord

import android.content.*
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun TranscriptDialog(uri: Uri, duration: Long, busy: Boolean, close: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var fast by remember { mutableStateOf(true) }
    val task by SpeechJobs.state.collectAsState()
    val current = task?.takeIf { it.uri == uri }
    val running = current?.running == true
    val manager = ctx.getSystemService(android.app.NotificationManager::class.java)
    var notifications by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = it
        SpeechJobs.start(ctx, uri, duration, fast = fast)
    }
    var transcript by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val localText = remember {
        object : ActivityResultContracts.CreateDocument("text/plain") {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val export = rememberLauncherForActivityResult(localText) { dest ->
        if (dest != null && dest != uri) scope.launch {
            status = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(ctx.contentResolver.openOutputStream(dest, "wt")).bufferedWriter().use { it.write(transcript) }
                }
                "Text file saved."
            } catch (e: Exception) { "Could not save the text file." }
        }
    }
    var loaded by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri, running, current?.id) {
        if (!running) {
            transcript = withContext(Dispatchers.IO) {
                runCatching { SpeechJobs.file(ctx, uri).openRead().bufferedReader().use { it.readText() } }.getOrDefault("")
            }
            loaded = true
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (running) "Transcribing offline" else "Offline transcript") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!notifications) Text("Enable notifications in Android settings to see progress outside SE Record.")
                if (running) {
                    val progress = requireNotNull(current).progress
                    val percent = progress.percent
                    if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text(progress.text)
                    Text("You can leave the app or lock your phone. Starting a recording cancels transcription.")
                    OutlinedButton({ SpeechJobs.cancel(ctx, current) }) { Text("Cancel transcription") }
                } else if (loaded) {
                    if (current != null && transcript.isEmpty()) Text(current.progress.text)
                    if (task?.running == true) Text("Another file is being transcribed. Check Library for progress.")
                    else {
                        Text("English (US) / On this device")
                        Text("No microphone or internet needed. Completed text stays in SE Record until deleted or replaced.")
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Switch(checked = fast, onCheckedChange = { fast = it })
                            Text("Fast mode", Modifier.padding(start = 12.dp))
                        }
                        Text(if (fast) "Faster processing may miss words." else "Continuous context for difficult speech.")
                        Button(enabled = !busy, onClick = {
                            status = ""
                            if (!notifications && android.os.Build.VERSION.SDK_INT >= 33)
                                permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            else SpeechJobs.start(ctx, uri, duration, fast)
                        }) { Text(if (transcript.isEmpty()) "Start transcription" else "Transcribe again") }
                    }
                }
                if (status.isNotEmpty()) Text(status)
                if (!running && transcript.isNotEmpty()) {
                    Row {
                        TextButton({
                            ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                                ClipData.newPlainText("Transcript", transcript))
                            status = "Copied. Export to keep a text file."
                        }) { Text("Copy") }
                        TextButton({ export.launch("SE-Record-" + uri.lastPathSegment + ".txt") }) { Text("Export TXT") }
                    }
                    TextButton({
                        SpeechJobs.forget(ctx, uri)
                        transcript = ""
                        status = "Transcript removed. Audio kept."
                    }) { Text("Delete transcript") }
                    SelectionContainer { Text(transcript) }
                }
            }
        },
        confirmButton = {
            TextButton(close) { Text(if (running) "Run in background" else "Close") }
        }
    )
}
