package com.jemcik.jemrec.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.jemcik.jemrec.audio.MeetChannels
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.jemcik.jemrec.R
import com.jemcik.jemrec.text.words

/**
 * How to share a recording, and the wait while it converts - for a Share
 * tapped on either tab: drawn by AppScaffold, over whichever is showing. It
 * was HomeScreen's, from when only the Recordings tab had Share; the Calls
 * tab's recorded rows got Share buttons, and a tap there set the choice and
 * showed nothing - until the Recordings tab was next opened.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareSheets(state: UiState, vm: MainViewModel) {
    val haptics = LocalHapticFeedback.current
    // Share asks HOW first: the original Opus is instant and fine for Android
    // and desktop; the .m4a plays on Apple's stock apps too but has to be
    // converted. A bottom sheet, not a dialog: a short menu of ways to do one
    // thing, with room to say what each costs.
    state.shareChoice?.let { recording ->
        var choosingChannel by remember(recording.uri) { mutableStateOf(false) }
        if (choosingChannel) {
            AlertDialog(
                onDismissRequest = { choosingChannel = false },
                title = { Text(words(R.string.meet_channel_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(words(R.string.meet_channel_help))
                        TextButton(onClick = { vm.exportMeet(recording, MeetChannels.RIGHT) }) {
                            Text(words(R.string.meet_right))
                        }
                        TextButton(onClick = { vm.exportMeet(recording, MeetChannels.LEFT) }) {
                            Text(words(R.string.meet_left))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { choosingChannel = false }) {
                        Text(words(R.string.share_cancel))
                    }
                },
            )
        } else ModalBottomSheet(onDismissRequest = { vm.dismissShareChoice() }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                Text(
                    words(if (recording.isGoogleMeet) R.string.share_meet_title else R.string.share_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
                )
                // Material 3's current list item, the headline its content and
                // the tap its own (material3 1.5 deprecated the headline
                // overload): 10 dp above and below where that had 12 for three
                // lines, and 12 beside the icon where it had 16 (material3
                // 1.5's ListItem; the screen test drew the text 2 dp up and 4
                // dp in, the rows as tall).
                ListItem(
                    onClick = { haptics.tap(); vm.shareUniversal(recording) },
                    supportingContent = {
                        Text(words(R.string.share_m4a_text))
                    },
                    leadingContent = {
                        Icon(Icons.Filled.Share, contentDescription = null)
                    },
                ) { Text(words(R.string.share_m4a)) }
                ListItem(
                    onClick = { haptics.tap(); vm.shareOriginal(recording) },
                    supportingContent = {
                        Text(words(R.string.share_ogg_text))
                    },
                    leadingContent = {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    },
                ) { Text(words(R.string.share_ogg)) }
                if (recording.isGoogleMeet) {
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val channels by androidx.compose.runtime.produceState<Int?>(null, recording.uri) {
                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val extractor = android.media.MediaExtractor()
                            try {
                                extractor.setDataSource(context, recording.uri, null)
                                extractor.getTrackFormat(0).getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                            } catch (_: Exception) { 0 } finally { extractor.release() }
                        }
                    }
                    if (channels == 1) ListItem(
                        onClick = { haptics.tap(); vm.exportMeet(recording, MeetChannels.RIGHT) },
                        supportingContent = { Text("Mono original. No microphone track.") },
                        leadingContent = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    ) { Text("Remote audio (.wav)") }
                    else if (channels == 2) {
                    ListItem(
                        onClick = { haptics.tap(); choosingChannel = true },
                        supportingContent = { Text(words(R.string.share_meet_remote_text)) },
                        leadingContent = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    ) { Text(words(R.string.share_meet_remote)) }
                    ListItem(
                        onClick = { haptics.tap(); vm.exportMeet(recording, MeetChannels.BOTH) },
                        supportingContent = { Text(words(R.string.share_meet_both_text)) },
                        leadingContent = { Icon(Icons.Filled.Share, contentDescription = null) },
                    ) { Text(words(R.string.share_meet_both)) }
                    } else Text(if (channels == null) "Checking audio..." else "Cannot read the original recording.")
                }
            }
        }
    }

    // While the .m4a is being made. Indeterminate - the wait is the length of
    // the call, not a known number of steps - and not dismissible: cancelling
    // half a transcode just leaves nothing to share. A short blocking wait, so
    // a spinner with a word, not a whole screen.
    if (state.converting) {
        AlertDialog(
            // Back or a tap outside cancels too - the same as the button, so the
            // dialog is never a trap while it works.
            onDismissRequest = { vm.cancelConversion() },
            confirmButton = {
                TextButton(onClick = { haptics.tap(); vm.cancelConversion() }) {
                    Text(words(R.string.share_cancel))
                }
            },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator()
                    Text(words(if (state.exportingWav) R.string.share_preparing else R.string.share_converting))
                }
            },
        )
    }
}
