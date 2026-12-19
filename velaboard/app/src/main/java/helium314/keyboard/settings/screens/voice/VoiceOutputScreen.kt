// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens.voice

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.velavoice.sdk.tts.NeuralVoiceSources
import com.velavoice.sdk.tts.SpeakerVoice
import com.velavoice.sdk.tts.VoiceDownloader
import com.velavoice.sdk.tts.VoiceInstallResult
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.tts.VelaTtsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Voice output settings: pick a local voice, download neural voices, tune
 * speed/pitch, and reach the accessibility enablement for screen reading.
 */
@Composable
fun VoiceOutputScreen(onClickBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.prefs()
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var systemVoices by remember { mutableStateOf<List<SpeakerVoice>>(emptyList()) }
    var neuralVoices by remember { mutableStateOf(VelaTtsManager.installedNeuralVoices(context)) }
    var selected by remember { mutableStateOf(VelaTtsManager.selectedVoice(context)) }
    var rate by remember {
        mutableStateOf(prefs.getInt(Settings.PREF_VELA_TTS_RATE, Defaults.PREF_VELA_TTS_RATE))
    }
    var pitch by remember {
        mutableStateOf(prefs.getInt(Settings.PREF_VELA_TTS_PITCH, Defaults.PREF_VELA_TTS_PITCH))
    }
    var installing by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var note by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        VelaTtsManager.systemVoices(context) { voices -> systemVoices = voices }
    }

    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = "Voice Output",
        settings = emptyList(),
        content = {
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)
            ) { innerPadding ->
                Column(
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .then(Modifier.padding(innerPadding))
                ) {
                    SectionHeader("System voices")
                    if (systemVoices.isEmpty()) {
                        Hint("No offline system voices found. Install voice data in the device text-to-speech settings, or download a neural voice below.")
                    } else {
                        systemVoices.groupBy { it.locale }.forEach { (locale, voices) ->
                            Text(
                                text = locale,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 16.dp, top = 8.dp)
                            )
                            voices.forEach { voice ->
                                VoiceRow(
                                    selected = selected == voice.name,
                                    title = voice.displayName,
                                    subtitle = if (voice.requiresNetwork) "network" else "on-device",
                                    onSelect = {
                                        selected = voice.name
                                        VelaTtsManager.setSelectedVoice(context, voice.name)
                                    }
                                )
                            }
                        }
                    }

                    SectionHeader("Neural voices (sherpa-onnx)")
                    NeuralVoiceSources.ALL.forEach { source ->
                        val installed = neuralVoices.any { it.id == source.id }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected == source.id,
                                enabled = installed,
                                onClick = {
                                    selected = source.id
                                    VelaTtsManager.setSelectedVoice(context, source.id)
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(source.displayName, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "${source.language} · ${source.totalBytes / (1024 * 1024)} MB · " +
                                        if (installed) "installed" else "not installed",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (installed) {
                                TextButton(onClick = {
                                    VoiceDownloader(VelaTtsManager.voicesDir(context)).delete(source.id)
                                    neuralVoices = VelaTtsManager.installedNeuralVoices(context)
                                    if (selected == source.id) {
                                        selected = ""
                                        VelaTtsManager.setSelectedVoice(context, "")
                                    }
                                }) { Text("Delete") }
                            } else {
                                Button(
                                    enabled = installing == null,
                                    onClick = {
                                        scope.launch {
                                            installing = source.id
                                            progress = 0f
                                            note = null
                                            val downloader = VoiceDownloader(VelaTtsManager.voicesDir(context))
                                            val result = withContext(Dispatchers.IO) {
                                                downloader.install(source) { p ->
                                                    mainHandler.post { progress = p.fraction }
                                                }
                                            }
                                            installing = null
                                            when (result) {
                                                is VoiceInstallResult.Installed -> {
                                                    neuralVoices = VelaTtsManager.installedNeuralVoices(context)
                                                    selected = source.id
                                                    VelaTtsManager.setSelectedVoice(context, source.id)
                                                    note = "${source.displayName} installed"
                                                }
                                                is VoiceInstallResult.Failed ->
                                                    note = "Download failed: ${result.reason}"
                                                VoiceInstallResult.Cancelled -> note = "Download cancelled"
                                            }
                                        }
                                    }
                                ) { Text("Download") }
                            }
                        }
                        if (installing == source.id) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                            )
                        }
                    }

                    SectionHeader("Playback")
                    StepperRow("Speed", rate) { delta ->
                        rate = (rate + delta).coerceIn(50, 200)
                        prefs.edit { putInt(Settings.PREF_VELA_TTS_RATE, rate) }
                    }
                    StepperRow("Pitch", pitch) { delta ->
                        pitch = (pitch + delta).coerceIn(50, 200)
                        prefs.edit { putInt(Settings.PREF_VELA_TTS_PITCH, pitch) }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(onClick = {
                            val started = VelaTtsManager.speak(
                                context,
                                "Hello. This is the Vela voice speaking on your device."
                            )
                            note = if (started) null else "Could not start speech. Try another voice."
                        }) { Text("Test voice") }
                        OutlinedButton(onClick = { VelaTtsManager.stop() }) { Text("Stop") }
                    }

                    SectionHeader("Read screen")
                    Hint("Enable Vela Read Screen in accessibility settings. Then use the Read screen quick-settings tile to read and scroll any screen. Long-press the mic toolbar key to read the current field.")
                    Button(
                        onClick = {
                            context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        modifier = Modifier.padding(horizontal = 16.dp)
                    ) { Text("Open accessibility settings") }

                    note?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                    Spacer(Modifier.height(32.dp))
                }
            }
        }
    )
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp)
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}

@Composable
private fun VoiceRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StepperRow(label: String, value: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { onChange(-10) }) { Text("-") }
        Text("$value%", style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { onChange(10) }) { Text("+") }
    }
}
