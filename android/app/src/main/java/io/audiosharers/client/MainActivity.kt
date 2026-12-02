package io.audiosharers.client

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.util.Locale

/** The OS supplies its wallpaper-derived Material You palette on Android 12+. */
class MainActivity : ComponentActivity() {
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val store = SettingsStore(applicationContext)
        setContent {
            val context = LocalContext.current
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (isSystemInDarkTheme()) dynamicDarkColorScheme(context)
                else dynamicLightColorScheme(context)
            } else if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) { HomeScreen(store) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(store: SettingsStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by PlayerStateBus.state.collectAsState()

    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("65530") }
    var tcpData by remember { mutableStateOf(false) }
    var bufferMs by remember { mutableStateOf(120f) }
    var volume by remember { mutableStateOf(1f) }
    var loudness by remember { mutableStateOf(0f) }
    var scanning by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var scanResults by remember { mutableStateOf(emptyList<Discovery.Server>()) }
    var advanced by remember { mutableStateOf(false) }

    LaunchedEffect(store) {
        val saved = store.current()
        host = saved.host
        port = saved.port.toString()
        tcpData = saved.tcpData
        bufferMs = saved.bufferMs.toFloat()
        volume = saved.volume
        loudness = saved.loudnessMb.toFloat()
    }

    val connecting = state is PlayerState.Connecting || state is PlayerState.Retrying
    val active = state is PlayerState.Playing || connecting
    val validPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val addressValid = host.isNotBlank() && validPort != null

    // Debounce slider movement to avoid flooding Android's service queue.
    // Playback continues uninterrupted; gain applies to the next packets.
    LaunchedEffect(loudness, active) {
        if (active) {
            delay(90L)
            PlaybackService.updateBoost(context, loudness.toInt())
        }
    }

    fun settings(): Settings = Settings(
        host = host.trim(),
        port = validPort ?: 65530,
        tcpData = tcpData,
        bufferMs = bufferMs.toInt(),
        volume = volume,
        loudnessMb = loudness.toInt(),
    )

    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text("Audio Share", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Wireless audio · Local network", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
    }) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets)
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Spacer(Modifier.height(2.dp))
            ConnectionHero(state)

            Button(
                onClick = {
                    if (active) PlaybackService.stop(context)
                    else if (addressValid) {
                        val s = settings()
                        scope.launch { store.save(s) }
                        PlaybackService.start(context, s)
                    }
                },
                enabled = active || addressValid,
                modifier = Modifier.fillMaxWidth().height(58.dp),
                shape = RoundedCornerShape(20.dp),
                colors = if (active) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) else ButtonDefaults.buttonColors(),
            ) {
                Text(if (active) "Disconnect" else "Connect & play",
                    style = MaterialTheme.typography.titleMedium)
            }

            SectionHeading("Your computer", "Choose a nearby source or enter its address")
            Card(modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()) {
                        Text("Nearby devices", style = MaterialTheme.typography.titleMedium)
                        if (scanning) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        } else {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    scanning = true
                                    scanError = null
                                    try {
                                        scanResults = Discovery.browse(context, 3500)
                                        if (scanResults.isEmpty()) scanError = "No hosts found. Try manual connection."
                                    } catch (e: Exception) {
                                        scanError = e.localizedMessage ?: "Could not scan local network"
                                    } finally { scanning = false }
                                }
                            }) { Text("Scan Wi-Fi") }
                        }
                    }
                    if (scanResults.isNotEmpty()) {
                        scanResults.forEach { server ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    host = server.host
                                    port = server.port.toString()
                                }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(42.dp).background(
                                    MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(14.dp)),
                                    contentAlignment = Alignment.Center) {
                                    Text("♪", style = MaterialTheme.typography.titleLarge)
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(server.name, style = MaterialTheme.typography.titleSmall)
                                    Text("${server.host}:${server.port}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (host == server.host && port == server.port.toString()) {
                                    Text("Selected", color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    } else if (!scanning) {
                        Text(scanError ?: "Both devices must be on the same Wi-Fi network.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                    OutlinedTextField(
                        value = host, onValueChange = { host = it.trim() },
                        label = { Text("Host IP or hostname") },
                        placeholder = { Text("192.168.1.10") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        isError = validPort == null,
                        supportingText = { if (validPort == null) Text("Enter a port from 1 to 65535") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            SectionHeading("Sound & latency", "Tune playback to your network")
            Card(modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingSlider("Buffer", "Higher values reduce stutter on busy Wi-Fi",
                        bufferMs, 40f..400f, "${bufferMs.toInt()} ms") { bufferMs = it }
                    HorizontalDivider()
                    SettingSlider("Volume", "Software playback volume",
                        volume, 0f..1f, "${(volume * 100).toInt()}%") { volume = it }
                    TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (advanced) "Hide advanced settings" else "Show advanced settings")
                    }
                    if (advanced) {
                        HorizontalDivider()
                        Text("Transport", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilterChip(selected = !tcpData, onClick = { tcpData = false }, label = { Text("UDP · low latency") })
                            FilterChip(selected = tcpData, onClick = { tcpData = true }, label = { Text("TCP · fallback") })
                        }
                        Text("Use TCP if your network blocks UDP streaming.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SettingSlider("Loudness boost", "May add distortion at high levels",
                            loudness, 0f..3000f, "${loudness.toInt()} mB") { loudness = it }
                    }
                }
            }
            Text("ASR2 audio is not encrypted yet. Connect only on trusted Wi-Fi or through a VPN.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ConnectionHero(state: PlayerState) {
    val colors = MaterialTheme.colorScheme
    val active = state is PlayerState.Playing
    val background = if (active) colors.primaryContainer else colors.secondaryContainer
    val foreground = if (active) colors.onPrimaryContainer else colors.onSecondaryContainer
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(30.dp),
        colors = CardDefaults.cardColors(containerColor = background)) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (active) "◉  LIVE AUDIO" else "◌  AUDIO RECEIVER",
                color = foreground, style = MaterialTheme.typography.labelLarge)
            when (state) {
                is PlayerState.Playing -> {
                    Text(state.server, style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold, color = foreground)
                    Text(state.format, style = MaterialTheme.typography.bodyMedium, color = foreground)
                    Text("Transport: ${state.transport}",
                        style = MaterialTheme.typography.labelMedium, color = foreground)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Metric("Buffer", "${state.bufferedMs} ms")
                        Metric("Received", formatBytes(state.bytesReceived))
                        Metric("Loss", "${state.lostPackets}")
                    }
                    Text("Network RTT: ${state.rttMs?.let { "$it ms" } ?: "measuring…"}",
                        style = MaterialTheme.typography.bodySmall, color = foreground)
                }
                PlayerState.Connecting -> {
                    Text("Connecting…", style = MaterialTheme.typography.headlineMedium, color = foreground)
                    Text("Negotiating the stream with your computer", color = foreground)
                }
                is PlayerState.Retrying -> {
                    Text("Reconnecting…", style = MaterialTheme.typography.headlineMedium, color = foreground)
                    Text("Attempt ${state.attempt} · ${state.reason}", color = foreground)
                }
                is PlayerState.Failed -> {
                    Text("Connection failed", style = MaterialTheme.typography.headlineMedium, color = foreground)
                    Text(state.reason, color = foreground)
                }
                PlayerState.Idle -> {
                    Text("Ready to listen", style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold, color = foreground)
                    Text("Select a computer below to play its sound here.", color = foreground)
                }
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column(Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
        RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun SectionHeading(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(subtitle, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SettingSlider(label: String, description: String, value: Float,
                          range: ClosedFloatingPointRange<Float>, valueText: String,
                          onChange: (Float) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontWeight = FontWeight.Medium)
            Text(valueText, color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold)
        }
        Text(description, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

private fun formatBytes(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.getDefault(), "%.1f MB", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.getDefault(), "%.0f KB", n / 1000.0)
    else -> "$n B"
}
