package com.vocalload.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Back button for Vocalload v2.3 (user request 2026-12-20).
 *
 * Integration in MainActivity (stage state hoisted at root):
 *
 *     var stage by remember { mutableStateOf(Stage.Home) }
 *     val goBack = {
 *         // Cancel whatever is running, delete partial files, go home.
 *         audioProcessor.cancelSeparation()
 *         job?.cancel()            // coroutine + yt-dlp download
 *         partialFiles.forEach { it.delete() }
 *         stage = Stage.Home
 *     }
 *     VocalloadBackHandler(isHome = stage == Stage.Home, onBack = goBack)
 *     Column {
 *         VocalloadBackBar(isHome = stage == Stage.Home, onBack = goBack)
 *         // ... stage content ...
 *     }
 *
 * Behaviour: back during Downloading / Removing music cancels the job
 * and returns home (native separation throws CancellationException,
 * which the stage code must catch and treat as "Cancelled", never as
 * an error or a Ready result). Back on Ready / Premium / error just
 * returns home; saved gallery files are kept. On Home there is no
 * button and system back exits the app as usual.
 */

private val Amber = Color(0xFFF5A623)

@Composable
fun VocalloadBackHandler(isHome: Boolean, onBack: () -> Unit) {
    BackHandler(enabled = !isHome) { onBack() }
}

@Composable
fun VocalloadBackBar(isHome: Boolean, onBack: () -> Unit) {
    if (isHome) return
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        TextButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = Amber,
            )
            Text(text = " Back", color = Amber)
        }
    }
}
