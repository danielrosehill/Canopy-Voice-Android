package com.danielrosehill.canopyvoice

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.provider.Settings as AndroidSettings

/** A setup link (yossi://setup?...) waiting for the user to confirm it. */
data class SetupLink(val server: String, val fallback: String, val token: String, val name: String,
                     val cfId: String, val cfSecret: String)

class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    private var showSettings by mutableStateOf(false)
    private var permTick by mutableIntStateOf(0) // bumps on resume so permission rows refresh
    private var pendingSetup by mutableStateOf<SetupLink?>(null)

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) afterMicGranted?.invoke() else Assistant.error.value = "Yossi needs the microphone to hear you"
        afterMicGranted = null
    }
    private var afterMicGranted: (() -> Unit)? = null
    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = Settings(this)
        showSettings = !settings.configured
        setContent { YossiTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Root() } } }
        Assistant.syncPaused(this)
        if (settings.wakeWordEnabled && !settings.listeningPaused) withMic { WakeWordService.start(this) }
        // Not again after a rotation or a process restore: the launch intent has already been acted on.
        if (savedInstanceState == null) onIntent(intent, firstLaunch = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        onIntent(intent, firstLaunch = false)
    }

    override fun onResume() {
        super.onResume()
        permTick++
        Assistant.syncPaused(this)
        Assistant.dropExpiredThread() // back after a while: start clean rather than mid-way through an old exchange
        // Resuming from the Quick Settings tile opens the app so the wake word service may start (foreground only).
        if (settings.wakeWordEnabled && !settings.listeningPaused && !Assistant.wakeRunning.value &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) WakeWordService.start(this)
    }

    private fun onIntent(intent: Intent?, firstLaunch: Boolean) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.scheme == "yossi") { readSetupLink(intent.data!!); return }
        if (intent?.getBooleanExtra(EXTRA_FROM_WAKE, false) == true) return // the turn is already running
        if (intent?.getBooleanExtra(EXTRA_NO_LISTEN, false) == true) return // opened by the tile to resume
        // Reopened from Recents: Android replays the old intent, which is not a new request.
        val replayed = ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val explicit = !replayed && (intent?.getBooleanExtra(EXTRA_LISTEN, false) == true ||
            intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND)
        if (explicit && settings.configured) showSettings = false
        Assistant.dropExpiredThread()
        // Paused: no listening on open; an explicit request (assist gesture, headset button) still listens.
        val onOpen = firstLaunch && settings.listenOnOpen && !settings.listeningPaused
        if (settings.configured && (explicit || onOpen) && Assistant.phase.value == Phase.Idle) listen()
    }

    /** yossi://setup?server=...&fallback=...&token=...&name=...&cf_id=...&cf_secret=... (shown for confirmation first). */
    private fun readSetupLink(uri: Uri) {
        if (uri.host != "setup") return
        fun q(k: String) = uri.getQueryParameter(k)?.trim().orEmpty()
        val link = SetupLink(q("server"), q("fallback"), q("token"), q("name"), q("cf_id"), q("cf_secret"))
        if (link.server.isEmpty() || link.token.isEmpty()) { Assistant.error.value = "That setup link is missing the server or the token"; return }
        pendingSetup = link
    }

    private fun applySetup(link: SetupLink) {
        settings.serverUrl = link.server
        settings.fallbackUrl = link.fallback
        settings.token = link.token
        if (link.name.isNotEmpty()) settings.speakerName = link.name
        if (link.cfId.isNotEmpty()) { settings.cfClientId = link.cfId; settings.cfClientSecret = link.cfSecret }
        Assistant.syncPaused(this)
        Assistant.newConversation()
        showSettings = true
    }

    private fun withMic(then: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) then()
        else { afterMicGranted = then; askMic.launch(Manifest.permission.RECORD_AUDIO) }
    }

    private fun listen() {
        if (!settings.configured) { showSettings = true; return }
        withMic { Assistant.listen(this) }
    }

    @Composable
    private fun YossiTheme(content: @Composable () -> Unit) {
        val dark = isSystemInDarkTheme()
        val context = LocalContext.current
        val scheme = when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dark -> darkColorScheme(primary = Color(0xFF7FD6C6), primaryContainer = Color(0xFF00504A))
            else -> lightColorScheme(primary = Color(0xFF1F7A6D), primaryContainer = Color(0xFFA6F1E2))
        }
        MaterialTheme(colorScheme = scheme, content = content)
    }

    @Composable
    private fun Root() {
        pendingSetup?.let { link ->
            AlertDialog(
                onDismissRequest = { pendingSetup = null },
                title = { Text(if (link.name.isNotEmpty()) "Set up Yossi for ${link.name}?" else "Set up Yossi?") },
                text = {
                    Text("Server: ${link.server}" + (if (link.fallback.isNotEmpty()) "\nFallback: ${link.fallback}" else "") +
                        "\n\nThis replaces the current server and speaker token.")
                },
                confirmButton = { TextButton(onClick = { applySetup(link); pendingSetup = null }) { Text("Set up") } },
                dismissButton = { TextButton(onClick = { pendingSetup = null }) { Text("Cancel") } },
            )
        }
        BackHandler(enabled = showSettings && settings.configured) { showSettings = false }
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
            if (showSettings) SettingsScreen() else ChatScreen()
        }
    }

    // ---- Chat ----

    @Composable
    private fun ColumnScope.ChatScreen() {
        val phase by Assistant.phase.collectAsState()
        val level by Assistant.level.collectAsState()
        val thread by Assistant.thread.collectAsState()
        val error by Assistant.error.collectAsState()
        val wakeOn by Assistant.wakeRunning.collectAsState()
        val wakeEnabled by Assistant.wakeEnabled.collectAsState()
        val paused by Assistant.paused.collectAsState()
        val speaker by Assistant.speaker.collectAsState()

        // An idle conversation expires while the screen is open, too.
        LaunchedEffect(Unit) { while (true) { delay(30_000); Assistant.dropExpiredThread() } }

        val status = when {
            paused -> "Listening paused"
            wakeOn -> "Listening for “Hey Yossi”"
            else -> "Tap the mic to talk"
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.yossi_mascot), contentDescription = null,
                modifier = Modifier.size(40.dp).clip(CircleShape))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Yossi", style = MaterialTheme.typography.titleLarge)
                Text(if (speaker.isNotEmpty()) "${speaker.replaceFirstChar { it.uppercase() }} · $status" else status,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (thread.isNotEmpty() && phase == Phase.Idle) {
                IconButton(onClick = { Assistant.newConversation() }) {
                    Icon(painterResource(R.drawable.ic_new_chat), contentDescription = "New conversation")
                }
            }
            IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.Settings, contentDescription = "Settings") }
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            if (thread.isEmpty()) EmptyState(speaker, wakeEnabled && !paused) else ChatThread(thread, Modifier.fillMaxSize())
        }

        if (error.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                    Spacer(Modifier.width(10.dp))
                    Text(error, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        TalkButton(phase, level)

        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = wakeEnabled, onClick = { setWakeWord(!wakeEnabled) },
                label = { Text("Hey Yossi") },
                leadingIcon = if (wakeEnabled) { { Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp)) } } else null)
        }

        var typed by remember { mutableStateOf("") }
        val send = { if (typed.isNotBlank() && phase == Phase.Idle) { Assistant.sendText(this@MainActivity, typed); typed = "" } }
        OutlinedTextField(
            typed, { typed = it },
            placeholder = { Text("Message Yossi") },
            shape = RoundedCornerShape(28.dp),
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            trailingIcon = {
                IconButton(onClick = { send() }, enabled = typed.isNotBlank() && phase == Phase.Idle) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                }
            },
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
        )
    }

    @Composable
    private fun EmptyState(speaker: String, wake: Boolean) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.yossi_mascot), contentDescription = null, modifier = Modifier.size(96.dp).clip(CircleShape))
            Spacer(Modifier.height(16.dp))
            Text(if (speaker.isNotEmpty()) "Hi ${speaker.replaceFirstChar { it.uppercase() }}" else "Hi",
                style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(6.dp))
            Text(if (wake) "Say “Hey Yossi”, tap the mic, or type below." else "Tap the mic or type below.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
        }
    }

    @Composable
    private fun TalkButton(phase: Phase, level: Int) {
        val grow = if (phase == Phase.Listening) (level / 32767f).coerceIn(0f, 1f) * 20 else 0f
        Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(112.dp), contentAlignment = Alignment.Center) {
                if (phase == Phase.Thinking) CircularProgressIndicator(Modifier.size(96.dp), strokeWidth = 3.dp)
                FilledIconButton(
                    onClick = {
                        when (phase) {
                            Phase.Idle -> listen()
                            Phase.Listening -> Assistant.stopRecording()
                            else -> Assistant.cancel()
                        }
                    },
                    shape = CircleShape,
                    colors = if (phase == Phase.Listening) IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary) else IconButtonDefaults.filledIconButtonColors(),
                    modifier = Modifier.size((80 + grow).dp),
                ) {
                    Icon(painterResource(if (phase == Phase.Idle || phase == Phase.Listening) R.drawable.ic_mic else R.drawable.ic_stop),
                        contentDescription = when (phase) {
                            Phase.Idle -> "Talk"; Phase.Listening -> "Send"; else -> "Stop"
                        }, modifier = Modifier.size(36.dp))
                }
            }
            Text(
                when (phase) {
                    Phase.Idle -> "Tap to talk"
                    Phase.Listening -> "Listening… tap when done"
                    Phase.Thinking -> "Thinking… tap to cancel"
                    Phase.Speaking -> "Speaking… tap to stop"
                },
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** The conversation as chat bubbles, newest at the bottom and kept in view. */
    @Composable
    private fun ChatThread(thread: List<ChatMessage>, modifier: Modifier) {
        val state = rememberLazyListState()
        LaunchedEffect(thread.size) { if (thread.isNotEmpty()) state.animateScrollToItem(thread.size - 1) }
        LazyColumn(modifier, state = state, verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(thread) { m ->
                Box(Modifier.fillMaxWidth(), contentAlignment = if (m.fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
                    Surface(
                        shape = if (m.fromUser) RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp) else RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp),
                        color = if (m.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.widthIn(max = 300.dp),
                    ) { Text(m.text, fontSize = 16.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) }
                }
            }
        }
    }

    /** Turning it on also lifts a pause, otherwise the switch would be on with nothing listening. */
    private fun setWakeWord(on: Boolean) {
        if (!on) { Assistant.setWakeWord(this, false); return }
        withMic {
            Assistant.setWakeWord(this, true)
            if (settings.listeningPaused) Assistant.setPaused(this, false)
        }
    }

    private fun addWidget() {
        val manager = AppWidgetManager.getInstance(this)
        if (manager.isRequestPinAppWidgetSupported)
            manager.requestPinAppWidget(ComponentName(this, YossiWidget::class.java), null, null)
        else Assistant.error.value = "Add the Yossi widget from your launcher's widget list"
    }

    // ---- Settings ----

    @Composable
    private fun SettingsScreen() {
        val paused by Assistant.paused.collectAsState()
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (settings.configured) showSettings = false }, enabled = settings.configured) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ConnectionSection()
            ConversationSection()
            Section("Listening") {
                ListeningToggle(paused)
                TextButton(onClick = { addWidget() }) { Text("Add the Yossi widget to the home screen") }
            }
            PermissionsSection()
            AdvancedSection()
            Text("Yossi ${versionName()} · ${packageName}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 24.dp))
        }
    }

    @Composable
    private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }
        }
    }

    @Composable
    private fun ConnectionSection() {
        var url by remember { mutableStateOf(settings.serverUrl) }
        var fallback by remember { mutableStateOf(settings.fallbackUrl) }
        var token by remember { mutableStateOf(settings.token) }
        var cfId by remember { mutableStateOf(settings.cfClientId) }
        var cfSecret by remember { mutableStateOf(settings.cfClientSecret) }
        var showCf by remember { mutableStateOf(settings.cfClientId.isNotEmpty()) }
        var testing by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        val speaker by Assistant.speaker.collectAsState()
        val scope = rememberCoroutineScope()

        Section("Connection") {
            if (speaker.isNotEmpty()) Text("Speaking as ${speaker.replaceFirstChar { it.uppercase() }}",
                style = MaterialTheme.typography.bodyLarge)
            OutlinedTextField(url, { url = it; settings.serverUrl = it; result = null }, label = { Text("Server address") },
                supportingText = { Text("Use the Tailscale address so Yossi works at home and away, e.g. http://my-server.my-tailnet.ts.net:8797") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(fallback, { fallback = it; settings.fallbackUrl = it; result = null }, label = { Text("Fallback address (optional)") },
                supportingText = { Text("Tried when the first can't be reached, e.g. the server's home network address") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it; settings.token = it; result = null; Assistant.syncPaused(this@MainActivity) },
                label = { Text("Speaker token") }, supportingText = { Text("Tells the server who you are") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = !testing && settings.configured, onClick = {
                    testing = true; result = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { settings.client().probe() } }
                        result = r.fold({ p ->
                            if (p.tokenOk) settings.rememberGoodUrl(p.url)
                            p.tokenOk to (if (p.tokenOk) "Connected via ${p.url}" else p.message)
                        }, { e -> false to Assistant.describe(e) })
                        testing = false
                    }
                }) { Text(if (testing) "Testing…" else "Test connection") }
                Spacer(Modifier.width(12.dp))
                result?.let { (ok, msg) ->
                    Icon(if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null,
                        tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(msg, style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton(onClick = { showCf = !showCf }) { Text(if (showCf) "Hide Cloudflare Access" else "Cloudflare Access (optional)") }
            if (showCf) {
                Text("Only for an https server published behind Cloudflare Access.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(cfId, { cfId = it; settings.cfClientId = it }, label = { Text("CF-Access-Client-Id") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(cfSecret, { cfSecret = it; settings.cfClientSecret = it }, label = { Text("CF-Access-Client-Secret") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            }
        }
    }

    @Composable
    private fun ConversationSection() {
        var minutes by remember { mutableIntStateOf(settings.sessionMinutes) }
        var onOpen by remember { mutableStateOf(settings.listenOnOpen) }
        var afterQ by remember { mutableStateOf(settings.listenAfterQuestion) }
        Section("Conversation") {
            Text("Start a new conversation after", style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2, 5, 10, 15, 30).forEach { m ->
                    FilterChip(selected = minutes == m, onClick = { minutes = m; Assistant.setSessionMinutes(this@MainActivity, m) },
                        label = { Text("$m min") })
                }
            }
            Text("of quiet. The old thread is cleared, so a new request starts fresh.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SwitchRow("Listen when opened", "Start listening as soon as Yossi opens", onOpen) { onOpen = it; settings.listenOnOpen = it }
            SwitchRow("Listen again after a question", "Answer Yossi's follow-ups without tapping", afterQ) {
                afterQ = it; settings.listenAfterQuestion = it
            }
        }
    }

    @Composable
    private fun PermissionsSection() {
        Section("Permissions") {
            permTick // read so the rows recompose on resume
            PermissionRow("Microphone", granted(Manifest.permission.RECORD_AUDIO)) { withMic { permTick++ } }
            // Android 17: reaching a server on the home network (a 10.x / 192.168.x address) needs this per-app grant.
            if (Build.VERSION.SDK_INT >= 37) PermissionRow("Local network (reach the server on home Wi-Fi)", granted(LOCAL_NETWORK)) {
                askPermission.launch(LOCAL_NETWORK)
            }
            if (Build.VERSION.SDK_INT >= 33) PermissionRow("Notifications (wake word status)", granted(Manifest.permission.POST_NOTIFICATIONS)) {
                askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            PermissionRow("Display over other apps (wake word opens Yossi)", AndroidSettings.canDrawOverlays(this@MainActivity)) {
                startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            val pm = getSystemService(PowerManager::class.java)
            PermissionRow("Unrestricted battery (keeps the wake word alive)", pm.isIgnoringBatteryOptimizations(packageName)) {
                @Suppress("BatteryLife")
                startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
            PermissionRow("Default digital assistant (assist gesture opens Yossi)", isDefaultAssistant()) {
                startActivity(Intent(AndroidSettings.ACTION_VOICE_INPUT_SETTINGS))
            }
        }
    }

    @Composable
    private fun AdvancedSection() {
        var advanced by remember { mutableStateOf(false) }
        val wake by Assistant.wakeEnabled.collectAsState()
        val wakeLevel by Assistant.wakeLevel.collectAsState()
        Section("Advanced") {
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide wake word tuning" else "Wake word tuning and clips") }
            if (advanced) {
                AdvancedWake(wake, wakeLevel)
                permTick
                PermissionRow("All files access (custom wake word folder)", Environment.isExternalStorageManager()) {
                    startActivity(Intent(AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun versionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()

    /** Wake word tuning, false-wake check and wake clips: kept out of the way of the everyday settings. */
    @Composable
    private fun AdvancedWake(wake: Boolean, wakeLevel: Float) {
        var cutoff by remember { mutableFloatStateOf(settings.wakeCutoff.takeIf { it > 0f } ?: 0.97f) }
        var folder by remember { mutableStateOf(settings.wakeModelFolder) }
        var mode by remember { mutableStateOf(settings.verifyMode) }
        var threshold by remember { mutableStateOf("%.3f".format(settings.verifyThreshold)) }
        var saveClips by remember { mutableStateOf(settings.saveWakeClips) }
        var speaker by remember { mutableStateOf(settings.clipSpeaker) }
        val clips = remember(permTick) { WakeClips.count(this@MainActivity) }
        val restart = {
            if (wake && !settings.listeningPaused) { WakeWordService.stop(this@MainActivity); WakeWordService.start(this@MainActivity) }
        }
        Column(Modifier.fillMaxWidth()) {
            Text("Strictness ${"%.3f".format(cutoff)} (higher means fewer false wakes) · now ${"%.2f".format(wakeLevel)}",
                style = MaterialTheme.typography.bodySmall)
            Slider(cutoff, { cutoff = it }, valueRange = 0.80f..0.995f,
                onValueChangeFinished = { settings.wakeCutoff = cutoff; restart() })
            Text("False-wake check (a second model must agree)", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                listOf(Settings.VERIFY_ENFORCE to "On", Settings.VERIFY_SHADOW to "Log only", Settings.VERIFY_OFF to "Off")
                    .forEach { (value, label) ->
                        FilterChip(selected = mode == value, onClick = { mode = value; settings.verifyMode = value; restart() },
                            label = { Text(label) }, modifier = Modifier.padding(end = 6.dp))
                    }
            }
            OutlinedTextField(threshold, { v ->
                threshold = v
                v.toFloatOrNull()?.takeIf { it in 0f..1f }?.let { settings.verifyThreshold = it }
            }, label = { Text("Check threshold (default 0.05)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            SwitchRow("Save wake clips for retraining", null, saveClips) { saveClips = it; settings.saveWakeClips = it }
            OutlinedTextField(speaker, { speaker = it; settings.clipSpeaker = it },
                label = { Text("Speaker on clips (e.g. daniel)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            TextButton(enabled = clips > 0, onClick = { shareClips() }) { Text("Share wake clips ($clips)") }
            OutlinedTextField(folder, { folder = it; settings.wakeModelFolder = it },
                label = { Text("Custom wake word folder (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }

    private fun shareClips() {
        Thread {
            val zip = runCatching { WakeClips.zip(this, settings.clipSpeakerLabel) }.getOrNull() ?: return@Thread
            val uri = FileProvider.getUriForFile(this, "$packageName.files", zip)
            runOnUiThread {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share wake clips"))
            }
        }.start()
    }

    /** The one listening on/off: pauses listen-on-open, listening again after a question and the wake word. */
    @Composable
    private fun ListeningToggle(paused: Boolean) {
        val toggle = { pause: Boolean ->
            if (pause) Assistant.setPaused(this, true) else withMic { Assistant.setPaused(this, false) }
        }
        SwitchRow(
            if (paused) "Listening paused" else "Hands-free listening",
            if (paused) "Yossi only listens when you tap the mic" else "On open, after questions, and the wake word",
            !paused,
        ) { on -> toggle(!on) }
    }

    private fun isDefaultAssistant(): Boolean =
        AndroidSettings.Secure.getString(contentResolver, "assistant")?.startsWith("$packageName/") == true

    @Composable
    private fun SwitchRow(label: String, description: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (description != null) Text(description, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked, onChange)
        }
    }

    @Composable
    private fun PermissionRow(label: String, granted: Boolean, grant: () -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (granted) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (!granted) TextButton(onClick = grant) { Text("Grant") }
        }
    }

    companion object {
        const val EXTRA_LISTEN = "listen"
        const val EXTRA_FROM_WAKE = "from_wake"
        const val EXTRA_NO_LISTEN = "no_listen"
        /** Android 17's per-app "Local network" permission; a string so it compiles against SDK 35. */
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
