package com.metrolist.android.ui.menu

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** What the user picked in the download popup. */
internal data class DownloadChoice(
    val audio: Boolean,
    val video: Boolean,
    val maxHeight: Int,
    val saveToGallery: Boolean,
)

private const val PREFS = "video_download_prefs"
private val QUALITIES = listOf(2160 to "Maximum", 1080 to "1080p", 720 to "720p", 480 to "480p", 360 to "360p")

/**
 * Shown when the download button is tapped: only the song, only the video, or both, how good the
 * video should be, and whether the video also goes into the phone gallery. The choice is remembered.
 */
@Composable
internal fun DownloadChoiceDialog(
    onDismiss: () -> Unit,
    onConfirm: (DownloadChoice) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var mode by remember { mutableIntStateOf(prefs.getInt("mode", 0)) } // 0 audio, 1 video, 2 both
    var height by remember { mutableIntStateOf(prefs.getInt("height", 2160)) }
    var gallery by remember { mutableStateOf(prefs.getBoolean("gallery", true)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download") },
        text = {
            Column {
                listOf("Audio only (song)", "Video only (video file with sound)", "Both (song + video)").forEachIndexed { index, label ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { mode = index },
                    ) {
                        RadioButton(selected = mode == index, onClick = { mode = index })
                        Text(label)
                    }
                }
                if (mode != 0) {
                    Spacer(Modifier.height(12.dp))
                    Text("Video quality")
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QUALITIES.forEach { (value, label) ->
                            FilterChip(selected = height == value, onClick = { height = value }, label = { Text(label) })
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { gallery = !gallery },
                    ) {
                        Checkbox(checked = gallery, onCheckedChange = { gallery = it })
                        Text("Save video to gallery")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    prefs.edit().putInt("mode", mode).putInt("height", height).putBoolean("gallery", gallery).apply()
                    onConfirm(DownloadChoice(audio = mode != 1, video = mode != 0, maxHeight = height, saveToGallery = gallery))
                },
            ) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
