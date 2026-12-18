package com.pixeldive.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.AgentUiState
import com.pixeldive.app.agent.BackendMode
import com.pixeldive.app.agent.StepLogEntry
import com.pixeldive.app.agent.VisionMode
import com.pixeldive.app.llm.ModelDownloader
import com.pixeldive.app.service.AgentForegroundService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDeep = Color(0xFF090D16)
private val CardSurface = Color(0xFF111827)
private val CardBorder = Color(0xFF1F2A44)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentIndigo = Color(0xFF818CF8)
private val AccentViolet = Color(0xFFC084FC)
private val AccentEmerald = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRose = Color(0xFFF43F5E)
private val TextMuted = Color(0xFF94A3B8)

private val PixelDiveColorScheme = darkColorScheme(
    primary = AccentCyan,
    secondary = AccentIndigo,
    tertiary = AccentViolet,
    background = BgDeep,
    surface = CardSurface,
    onPrimary = Color(0xFF04111E),
    onBackground = Color.White,
    onSurface = Color.White,
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = PixelDiveColorScheme) {
                PixelDiveHomeScreen()
            }
        }
    }
}

@Composable
private fun PixelDiveHomeScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by AgentStateRepository.state.collectAsStateWithLifecycle()

    var goalText by remember { mutableStateOf("") }

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var hasNotifPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasMicPermission = results[Manifest.permission.RECORD_AUDIO]
            ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        hasNotifPermission = results[Manifest.permission.POST_NOTIFICATIONS]
            ?: (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }

    val modelPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            AgentForegroundService.importModel(context, uri)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                hasNotifPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (state.modelPath == null) {
                    AgentStateRepository.discoverLocalModel(context)?.let {
                        AgentStateRepository.setModelPath(it)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = BgDeep,
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            val isWideFold = maxWidth >= 600.dp

            if (isWideFold) {
                // Two-column layout optimized for the unfolded Pixel 11 Pro Fold inner screen
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    HeaderBanner(state = state, isUnfoldedLayout = true)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            TaskCommandCard(
                                state = state,
                                goalText = goalText,
                                onGoalChange = { goalText = it },
                                onRunGoal = { goal ->
                                    AgentForegroundService.startGoal(context, goal)
                                    (context as? ComponentActivity)?.moveTaskToBack(true)
                                },
                                onLaunchOverlay = {
                                    AgentForegroundService.showOverlay(context)
                                    (context as? ComponentActivity)?.moveTaskToBack(true)
                                },
                                onStartVoice = {
                                    if (!hasMicPermission) {
                                        permissionLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.RECORD_AUDIO,
                                                Manifest.permission.POST_NOTIFICATIONS,
                                            ),
                                        )
                                    } else {
                                        AgentForegroundService.startVoice(context)
                                        (context as? ComponentActivity)?.moveTaskToBack(true)
                                    }
                                },
                                onStop = { AgentForegroundService.stop(context) },
                            )
                            LiveLogCard(logs = state.logs, onClear = { AgentStateRepository.clearLogs() })
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            SetupChecklistCard(
                                state = state,
                                hasMic = hasMicPermission,
                                hasNotif = hasNotifPermission,
                                onOpenAccessibility = {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                },
                                onRequestPermissions = {
                                    permissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.RECORD_AUDIO,
                                            Manifest.permission.POST_NOTIFICATIONS,
                                        ),
                                    )
                                },
                                onPickLocalModel = { modelPickerLauncher.launch(arrayOf("*/*")) },
                                onDownloadPreset = { preset ->
                                    AgentForegroundService.downloadPreset(context, preset.id)
                                },
                                onSelectExistingModel = { file ->
                                    AgentStateRepository.setModelPath(file.absolutePath)
                                },
                                onCancelDownload = { AgentForegroundService.cancelDownload(context) },
                                onPreloadModel = { AgentForegroundService.preloadModel(context) },
                            )
                            EngineSettingsCard(state = state)
                        }
                    }
                }
            } else {
                // Single-column layout for the folded Pixel Fold cover screen
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    HeaderBanner(state = state, isUnfoldedLayout = false)
                    TaskCommandCard(
                        state = state,
                        goalText = goalText,
                        onGoalChange = { goalText = it },
                        onRunGoal = { goal ->
                            AgentForegroundService.startGoal(context, goal)
                            (context as? ComponentActivity)?.moveTaskToBack(true)
                        },
                        onLaunchOverlay = {
                            AgentForegroundService.showOverlay(context, collapsed = false)
                            (context as? ComponentActivity)?.moveTaskToBack(true)
                        },
                        onStartVoice = {
                            if (!hasMicPermission) {
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.POST_NOTIFICATIONS,
                                    ),
                                )
                            } else {
                                AgentForegroundService.startVoice(context)
                                (context as? ComponentActivity)?.moveTaskToBack(true)
                            }
                        },
                        onStop = { AgentForegroundService.stop(context) },
                    )
                    SetupChecklistCard(
                        state = state,
                        hasMic = hasMicPermission,
                        hasNotif = hasNotifPermission,
                        onOpenAccessibility = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onRequestPermissions = {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.RECORD_AUDIO,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ),
                            )
                        },
                        onPickLocalModel = { modelPickerLauncher.launch(arrayOf("*/*")) },
                        onDownloadPreset = { preset ->
                            AgentForegroundService.downloadPreset(context, preset.id)
                        },
                        onSelectExistingModel = { file ->
                            AgentStateRepository.setModelPath(file.absolutePath)
                        },
                        onCancelDownload = { AgentForegroundService.cancelDownload(context) },
                        onPreloadModel = { AgentForegroundService.preloadModel(context) },
                    )
                    EngineSettingsCard(state = state)
                    LiveLogCard(logs = state.logs, onClear = { AgentStateRepository.clearLogs() })
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@Composable
private fun HeaderBanner(state: AgentUiState, isUnfoldedLayout: Boolean) {
    val gradient = Brush.linearGradient(listOf(AccentCyan, AccentIndigo, AccentViolet))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(CardSurface)
            .border(1.dp, gradient, RoundedCornerShape(22.dp))
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(gradient),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "PixelDive",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Text(
                text = "100% On-Device Screen Controller · Gemma 4",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
        }
        Surface(
            color = Color(0xFF1E293B),
            shape = RoundedCornerShape(50),
        ) {
            Text(
                text = if (isUnfoldedLayout) "Unfolded" else "Cover",
                color = AccentCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskCommandCard(
    state: AgentUiState,
    goalText: String,
    onGoalChange: (String) -> Unit,
    onRunGoal: (String) -> Unit,
    onLaunchOverlay: () -> Unit,
    onStartVoice: () -> Unit,
    onStop: () -> Unit,
) {
    val readyToRun = state.accessibilityConnected && !state.modelPath.isNullOrBlank()
    val presets = listOf(
        "Open Settings and turn on Dark theme",
        "Open Clock and start a 5 minute timer",
        "Open Chrome and search for weather today",
    )

    DarkCard(title = "Control Your Pixel", icon = Icons.Rounded.Layers) {
        OutlinedTextField(
            value = goalText,
            onValueChange = onGoalChange,
            placeholder = { Text("Tell PixelDive what to do...", color = TextMuted) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            maxLines = 3,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AccentCyan,
                unfocusedBorderColor = CardBorder,
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
            ),
        )
        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { if (goalText.isNotBlank()) onRunGoal(goalText.trim()) },
                enabled = readyToRun && goalText.isNotBlank() && !state.isRunning,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color(0xFF04111E)),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Run Task", fontWeight = FontWeight.Bold)
            }

            Button(
                onClick = onStartVoice,
                enabled = readyToRun,
                colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo, contentColor = Color.White),
            ) {
                Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Live Voice")
            }

            if (state.isRunning) {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRose, contentColor = Color.White),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
        }

        val context = LocalContext.current
        Spacer(Modifier.height(8.dp))

        OutlinedButton(
            onClick = onLaunchOverlay,
            enabled = state.accessibilityConnected,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Launch Gemini Live Overlay")
        }

        Spacer(Modifier.height(10.dp))
        SettingToggleRow(
            title = "Always-On Collapsible Bubble",
            subtitle = "Keep a tiny edge bubble over all apps — tap to expand, long-press to voice steer",
            checked = state.alwaysOnBubble,
            onCheckedChange = { enabled ->
                AgentStateRepository.setAlwaysOnBubble(enabled)
                if (enabled && state.accessibilityConnected) {
                    AgentForegroundService.showOverlay(context, collapsed = true)
                }
            },
        )

        Spacer(Modifier.height(10.dp))
        Text("Quick test tasks", color = TextMuted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            presets.forEach { sample ->
                Surface(
                    color = Color(0xFF1E293B),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.clickable { onGoalChange(sample) },
                ) {
                    Text(
                        text = sample,
                        color = Color(0xFFE2E8F0),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupChecklistCard(
    state: AgentUiState,
    hasMic: Boolean,
    hasNotif: Boolean,
    onOpenAccessibility: () -> Unit,
    onRequestPermissions: () -> Unit,
    onPickLocalModel: () -> Unit,
    onDownloadPreset: (com.pixeldive.app.llm.GemmaModelPreset) -> Unit,
    onSelectExistingModel: (File) -> Unit,
    onCancelDownload: () -> Unit,
    onPreloadModel: () -> Unit,
) {
    val context = LocalContext.current
    val storageDirPath = remember { ModelDownloader.modelsDir(context).absolutePath }

    DarkCard(title = "On-Device Setup", icon = Icons.Rounded.Security) {
        SetupStatusRow(
            label = "1. Accessibility Controller & Overlay",
            detail = if (state.accessibilityConnected) {
                "Connected — can see screen, draw Gemini Live aura, and tap"
            } else {
                "Enable PixelDive in Settings → Accessibility"
            },
            ok = state.accessibilityConnected,
            buttonText = if (state.accessibilityConnected) "Settings" else "Enable",
            onClick = onOpenAccessibility,
        )

        Spacer(Modifier.height(10.dp))

        val permsOk = hasMic && hasNotif
        SetupStatusRow(
            label = "2. Microphone & Foreground Service",
            detail = if (permsOk) {
                "On-device voice steering & background download service granted"
            } else {
                "Needed for voice steering, background downloads, and Gemma 4"
            },
            ok = permsOk,
            buttonText = if (permsOk) "Granted" else "Allow",
            onClick = onRequestPermissions,
        )

        Spacer(Modifier.height(10.dp))

        val modelOk = !state.modelPath.isNullOrBlank()
        val fileSizeMb = state.modelPath?.let { File(it).length() / (1024L * 1024L) } ?: 0L
        SetupStatusRow(
            label = "3. Local Gemma 4 Model (.litertlm)",
            detail = if (modelOk) {
                "${state.modelName} (${fileSizeMb} MB) · ${state.activeBackendLabel}"
            } else {
                "Downloads run in background & resume automatically if paused"
            },
            ok = modelOk,
            buttonText = "Pick File",
            onClick = onPickLocalModel,
        )

        Spacer(Modifier.height(4.dp))
        Text(
            text = "Saved in: $storageDirPath",
            color = TextMuted,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
        )

        if (modelOk) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onPreloadModel,
                enabled = !state.isRunning,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (state.modelLoaded) "Model Warm (${state.activeBackendLabel})" else "Preload Gemma 4 into Pixel GPU")
            }
        }

        if (state.downloadState.isDownloading) {
            Spacer(Modifier.height(10.dp))
            val dl = state.downloadState
            val dlMb = dl.downloadedBytes / (1024L * 1024L)
            val totalMb = if (dl.totalBytes > 0) dl.totalBytes / (1024L * 1024L) else -1L
            Text(
                text = if (totalMb > 0) "${dl.modelLabel}: $dlMb / $totalMb MB (safe to leave app)" else "${dl.modelLabel}: $dlMb MB (safe to leave app)",
                color = AccentCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(6.dp))
            if (totalMb > 0) {
                LinearProgressIndicator(
                    progress = { dl.progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = AccentCyan,
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = AccentCyan)
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onCancelDownload) {
                Text("Pause Download (Keeps Progress)")
            }
        } else {
            state.downloadState.error?.let { err ->
                Spacer(Modifier.height(6.dp))
                Text("Download paused: $err", color = AccentAmber, fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
            Text("Gemma 4 Apache 2.0 Models (background-safe & resumable):", color = TextMuted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            ModelDownloader.PRESETS.forEach { preset ->
                val existingFile = ModelDownloader.findExistingPresetFile(context, preset)
                val isSelected = existingFile != null && state.modelPath == existingFile.absolutePath
                val partialMb = if (existingFile == null) {
                    ModelDownloader.partialBytesForPreset(context, preset) / (1024L * 1024L)
                } else {
                    0L
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0F172A))
                        .border(
                            1.dp,
                            if (isSelected) AccentEmerald else CardBorder,
                            RoundedCornerShape(12.dp),
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preset.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        val sub = when {
                            isSelected -> "Downloaded (${existingFile!!.length() / (1024L * 1024L)} MB) · Active"
                            existingFile != null -> "Downloaded (${existingFile.length() / (1024L * 1024L)} MB) · Tap Use"
                            partialMb > 0L -> "Paused at $partialMb MB — tap Resume to continue"
                            else -> preset.subtitle
                        }
                        Text(
                            text = sub,
                            color = when {
                                isSelected -> AccentEmerald
                                partialMb > 0L -> AccentAmber
                                else -> TextMuted
                            },
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    when {
                        isSelected -> {
                            Surface(color = Color(0xFF064E3B), shape = RoundedCornerShape(50)) {
                                Text(
                                    text = "Active",
                                    color = AccentEmerald,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                        existingFile != null -> {
                            Button(
                                onClick = { onSelectExistingModel(existingFile) },
                                colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald, contentColor = Color(0xFF04111E)),
                            ) {
                                Text("Use", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        else -> {
                            Button(
                                onClick = { onDownloadPreset(preset) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (partialMb > 0L) AccentAmber else Color(0xFF1E3A8A),
                                    contentColor = if (partialMb > 0L) Color(0xFF04111E) else Color.White,
                                ),
                            ) {
                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (partialMb > 0L) "Resume" else "Get", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupStatusRow(
    label: String,
    detail: String,
    ok: Boolean,
    buttonText: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
            contentDescription = null,
            tint = if (ok) AccentEmerald else AccentAmber,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Text(detail, color = TextMuted, fontSize = 11.5.sp)
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onClick, shape = RoundedCornerShape(10.dp)) {
            if (buttonText == "Pick File") {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(buttonText, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EngineSettingsCard(state: AgentUiState) {
    DarkCard(title = "Vision, Hardware & Safety", icon = Icons.Rounded.AutoAwesome) {
        Text("Screen Perception Mode (100% Local)", color = TextMuted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VisionMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.visionMode == mode,
                    onClick = { AgentStateRepository.setVisionMode(mode) },
                    label = { Text(mode.label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF1D4ED8),
                        selectedLabelColor = Color.White,
                    ),
                )
            }
        }
        Text(state.visionMode.description, color = TextMuted, fontSize = 11.5.sp)

        Spacer(Modifier.height(12.dp))
        Text("LiteRT-LM Execution Backend", color = TextMuted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BackendMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.backendMode == mode,
                    onClick = { AgentStateRepository.setBackendMode(mode) },
                    label = { Text(mode.label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF1D4ED8),
                        selectedLabelColor = Color.White,
                    ),
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        SettingToggleRow(
            title = "Confirm sensitive actions on overlay",
            subtitle = "Pause and ask Allow/Cancel before Send, Delete, Pay, or banking apps",
            checked = state.safetyGateEnabled,
            onCheckedChange = { AgentStateRepository.setSafetyGateEnabled(it) },
        )
        Spacer(Modifier.height(8.dp))
        SettingToggleRow(
            title = "Speak live narration (local TTS)",
            subtitle = "Read each step aloud like Gemini Live while acting",
            checked = state.speakNarration,
            onCheckedChange = { AgentStateRepository.setSpeakNarration(it) },
        )
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextMuted, fontSize = 11.5.sp)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = AccentCyan),
        )
    }
}

@Composable
private fun LiveLogCard(logs: List<StepLogEntry>, onClear: () -> Unit) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    DarkCard(title = "Live Agent Trace (${logs.size})", icon = Icons.Rounded.Visibility) {
        if (logs.isEmpty()) {
            Text(
                text = "Run a task or launch the floating overlay to see step-by-step on-device Gemma 4 decisions and latencies here.",
                color = TextMuted,
                fontSize = 12.sp,
            )
        } else {
            logs.asReversed().take(15).forEach { entry ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1220))
                        .padding(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Step ${entry.step} · ${timeFmt.format(Date(entry.timestampMs))}",
                            color = if (entry.isError) AccentRose else AccentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.weight(1f))
                        val badge = buildString {
                            if (entry.usedVision) append("VISION · ")
                            if (entry.latencyMs > 0) append("${entry.latencyMs}ms")
                        }
                        if (badge.isNotBlank()) {
                            Text(badge, color = TextMuted, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Text(entry.narration, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(entry.actionSummary, color = TextMuted, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onClear) { Text("Clear Trace") }
        }
    }
}

@Composable
private fun DarkCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}
