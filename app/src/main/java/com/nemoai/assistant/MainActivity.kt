package com.nemoai.assistant

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ChatMsg(val text: String, val isUser: Boolean)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var player: MediaPlayer? = null
    private var speech: SpeechRecognizer? = null
    private var onSpeechDone: ((String) -> Unit)? = null
    private val uiScope = CoroutineScope(Dispatchers.Main)

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val uName = getSharedPreferences("nemo", 0).getString("user_name", "")?.trim().orEmpty()
            speakVoice(if (uName.isNotEmpty()) "Yes $uName, I am listening." else "Yes, how can I help you?")
            startVoiceInput { heard ->
                val res = executeCommand(heard)
                speakVoice(res)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        tts = TextToSpeech(this, this)
        ContextCompat.registerReceiver(
            this,
            wakeReceiver,
            IntentFilter(WakeWordService.ACTION_WAKE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        setContent {
            NemoAppRoot(
                onListen = ::startVoiceInput,
                onCommand = ::executeCommand,
                onSpeak = ::speakVoice,
                onStartWake = ::enableWakeService,
                onStopWake = ::disableWakeService,
                onRefreshTts = ::setupOfflineVoice,
                batteryLevel = ::readBattery
            )
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) setupOfflineVoice()
    }

    private fun setupOfflineVoice() {
        val engine = tts ?: return
        runCatching {
            val allVoices = engine.voices.orEmpty()
            val preferredNames = listOf(
                "en-in-x-ena", "en-in-x-enc", "en-us-x-sfg", "en-us-x-tpf",
                "en-gb-x-gba", "en-gb-x-gbc", "female", "woman"
            )
            val bestFemale = preferredNames.firstNotNullOfOrNull { target ->
                allVoices.firstOrNull { v ->
                    v.name.lowercase(Locale.ROOT).contains(target) && !v.isNetworkConnectionRequired
                } ?: allVoices.firstOrNull { v ->
                    v.name.lowercase(Locale.ROOT).contains(target)
                }
            }
            if (bestFemale != null) {
                engine.voice = bestFemale
            } else {
                engine.language = Locale("en", "IN")
            }
            engine.setSpeechRate(0.95f)
            engine.setPitch(1.15f)
        }.onFailure {
            engine.language = Locale.US
        }
    }

    private fun speakVoice(rawText: String) {
        val clean = rawText.replace("*", "").replace("#", "").trim()
        if (clean.isBlank()) return
        val prefs = getSharedPreferences("nemo", 0)
        val key = prefs.getString("api_key", "")?.trim().orEmpty()
        val hdOn = prefs.getBoolean("hd_female_voice", true)
        val voiceId = prefs.getString("hd_voice_name", "nova") ?: "nova"

        if (key.isNotEmpty() && hdOn) {
            uiScope.launch {
                val mp3 = fetchStudioAudio(key, clean, voiceId)
                if (mp3 != null && mp3.exists()) {
                    playMp3(mp3)
                } else {
                    speakTts(clean)
                }
            }
        } else {
            speakTts(clean)
        }
    }

    private suspend fun fetchStudioAudio(apiKey: String, text: String, voice: String): File? =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS).build()
                val payload = JSONObject()
                    .put("model", "tts-1")
                    .put("input", text.take(600))
                    .put("voice", voice)
                    .put("speed", 1.0)
                    .toString()
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder()
                    .url("https://openai.com")
                    .header("Authorization", "Bearer $apiKey")
                    .post(payload)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    File(cacheDir, "voice_${System.currentTimeMillis()}.mp3").apply { writeBytes(bytes) }
                }
            }.getOrNull()
        }

    private fun playMp3(file: File) {
        runOnUiThread {
            runCatching {
                tts?.stop()
                player?.release()
                player = MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        it.release()
                        player = null
                        file.delete()
                    }
                    prepare()
                    start()
                }
            }
        }
    }

    private fun speakTts(msg: String) {
        runOnUiThread {
            player?.stop()
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "id-${System.currentTimeMillis()}")
        }
    }

    private fun startVoiceInput(callback: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech service unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Microphone permission required", Toast.LENGTH_SHORT).show()
            return
        }
        onSpeechDone = callback
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this)
        speech?.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                Toast.makeText(this@MainActivity, "Could not hear clearly, try again", Toast.LENGTH_SHORT).show()
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) onSpeechDone?.invoke(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, getSharedPreferences("nemo", 0).getBoolean("offline_only", false))
        }
        speech?.startListening(intent)
    }

    private fun sendMediaButton(keyCode: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun toggleFlashlight(enable: Boolean): Boolean = runCatching {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (camId != null) {
            cm.setTorchMode(camId, enable)
            true
        } else false
    }.getOrDefault(false)

    private fun readBattery(): Int {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    }

    private fun isPhoneCharging(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun hasInternet(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun executeCommand(raw: String): String {
        val prefs = getSharedPreferences("nemo", 0)
        val savedMem = detectAndSaveMemory(prefs, raw)
        val cmd = raw.lowercase(Locale.ROOT)
        return when {
            cmd.contains("briefing") || cmd.contains("status") || cmd.contains("report") -> {
                val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
                val date = SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(Date())
                val bat = readBattery()
                val net = if (hasInternet()) "online" else "offline"
                val count = getMemories(prefs).size
                "Morning briefing: It is $time on $date. Battery is at $bat percent, phone is $net, and you have $count saved memories."
            }
            (cmd.contains("torch") || cmd.contains("flashlight")) && (cmd.contains("off") || cmd.contains("band")) -> {
                toggleFlashlight(false)
                "Flashlight turned off."
            }
            cmd.contains("torch") || cmd.contains("flashlight") -> {
                if (toggleFlashlight(true)) "Flashlight turned on." else "Flashlight unavailable."
            }
            cmd.contains("battery") || cmd.contains("charging") -> {
                val bat = readBattery()
                val ch = if (isPhoneCharging()) "and charging" else "and not charging"
                "Battery level is $bat percent $ch."
            }
            cmd.contains("time") || cmd.contains("baje") || cmd.contains("waqt") -> {
                "The current time is ${SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())}."
            }
            cmd.contains("date") || cmd.contains("tarikh") || cmd.contains("today") -> {
                "Today is ${SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())}."
            }
            cmd.contains("silent") || cmd.contains("mute") -> {
                runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode = AudioManager.RINGER_MODE_SILENT }
                "Phone set to silent mode."
            }
            cmd.contains("vibrate") -> {
                runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode = AudioManager.RINGER_MODE_VIBRATE }
                "Phone set to vibrate mode."
            }
            cmd.contains("ring mode") || cmd.contains("normal mode") || cmd.contains("unmute") -> {
                runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode = AudioManager.RINGER_MODE_NORMAL }
                "Ringer turned back on."
            }
            cmd.contains("volume down") || cmd.contains("awaz kam") -> {
                (getSystemService(AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Volume lowered."
            }
            cmd.contains("volume") || cmd.contains("awaz") -> {
                (getSystemService(AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Volume increased."
            }
            cmd.contains("next song") || cmd.contains("agla gana") -> {
                sendMediaButton(KeyEvent.KEYCODE_MEDIA_NEXT)
                "Playing next song."
            }
            cmd.contains("previous song") || cmd.contains("pichla gana") -> {
                sendMediaButton(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "Playing previous song."
            }
            cmd.contains("pause") || cmd.contains("stop music") || cmd.contains("gana band") -> {
                sendMediaButton(KeyEvent.KEYCODE_MEDIA_PAUSE)
                "Music paused."
            }
            cmd.contains("play music") || cmd.contains("play song") || cmd.contains("gana chalao") -> {
                sendMediaButton(KeyEvent.KEYCODE_MEDIA_PLAY)
                runCatching {
                    startActivity(Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_APP_MUSIC)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    })
                }
                "Playing music from your playlist."
            }
            cmd.startsWith("note ") || cmd.startsWith("add task ") -> {
                val note = raw.substringAfter(" ").trim()
                if (note.isNotEmpty()) {
                    saveMemory(prefs, "Task: $note")
                    "Saved task: $note"
                } else "Please say the task you want to save."
            }
            cmd.contains("dismiss alarm") || cmd.contains("alarm band") -> {
                runCatching { startActivity(Intent(AlarmClock.ACTION_DISMISS_ALARM)) }
                "Opening alarms to turn off."
            }
            cmd.contains("alarm") -> {
                val m = Regex("""(\d{1,2})(?::(\d{2}))?""").find(cmd)
                val h = m?.groupValues?.getOrNull(1)?.toIntOrNull()
                val min = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                if (h != null && h in 0..23 && min in 0..59) {
                    runCatching {
                        startActivity(Intent(AlarmClock.ACTION_SET_ALARM).apply {
                            putExtra(AlarmClock.EXTRA_HOUR, h)
                            putExtra(AlarmClock.EXTRA_MINUTES, min)
                            putExtra(AlarmClock.EXTRA_MESSAGE, "Nemo AI")
                        })
                    }
                    "Setting alarm for $h:${min.toString().padStart(2, '0')}."
                } else "Please tell the time, e.g., Set alarm for 7:00."
            }
            cmd.contains("wifi") || cmd.contains("wi-fi") -> {
                startActivity(Intent(Settings.Panel.ACTION_WIFI))
                "Opening Wi-Fi settings."
            }
            cmd.contains("bluetooth") -> {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                "Requesting Bluetooth enable."
            }
            cmd.contains("whatsapp") -> {
                val num = Regex("""\+?\d{10,13}""").find(cmd)?.value
                if (num != null) {
                    val digits = num.filter { it.isDigit() }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me")))
                    "Opening WhatsApp chat."
                } else {
                    launchPackage("com.whatsapp")
                    "Opening WhatsApp."
                }
            }
            cmd.contains("call") -> {
                val num = Regex("""\+?\d{10,13}""").find(cmd)?.value
                if (num != null) {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
                    "Opening dialer."
                } else "Please specify a phone number to call."
            }
            cmd.contains("youtube") -> {
                launchPackage("com.google.android.youtube")
                "Opening YouTube."
            }
            cmd.contains("calculator") -> {
                launchPackage("com.google.android.calculator")
                "Opening Calculator."
            }
            isMemoryQuery(cmd) -> {
                val list = getMemories(prefs)
                if (list.isEmpty()) "No personal preferences saved yet. Tell me what you like or dislike!"
                else "Here is what I remember:\n• " + list.joinToString("\n• ")
            }
            savedMem != null -> "Saved to your personal memory:\n\"$savedMem\""
            else -> "Tap 'Get API Key' in Settings to generate your key and unlock natural studio female voice."
        }
    }

    private fun launchPackage(pkg: String) {
        packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it) }
    }

    private fun enableWakeService() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
            speakVoice("Lock-screen wake word activated.")
        } else speakVoice("Please allow microphone permission first.")
    }

    private fun disableWakeService() {
        stopService(Intent(this, WakeWordService::class.java))
        speakVoice("Wake word turned off.")
    }

    override fun onDestroy() {
        unregisterReceiver(wakeReceiver)
        speech?.destroy()
        player?.release()
        tts?.shutdown()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NemoAppRoot(
    onListen: ((String) -> Unit) -> Unit,
    onCommand: (String) -> String,
    onSpeak: (String) -> Unit,
    onStartWake: () -> Unit,
    onStopWake: () -> Unit,
    onRefreshTts: () -> Unit,
    batteryLevel: () -> Int
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("nemo", 0) }
    val chatState = rememberLazyListState()

    var tab by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var aiName by remember { mutableStateOf(prefs.getString("ai_name", "Nimo") ?: "Nimo") }
    var userName by remember { mutableStateOf(prefs.getString("user_name", "") ?: "") }
    var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
    var hdVoice by remember { mutableStateOf(prefs.getBoolean("hd_female_voice", true)) }
    var voiceModel by remember { mutableStateOf(prefs.getString("hd_voice_name", "nova") ?: "nova") }
    var offline by remember { mutableStateOf(prefs.getBoolean("offline_only", false)) }
    var wakeActive by remember { mutableStateOf(false) }
    var listening by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var torchState by remember { mutableStateOf(false) }
    var memList by remember { mutableStateOf(getMemories(prefs)) }
    var newMem by remember { mutableStateOf("") }
    val battery = remember { batteryLevel() }

    var chatLog by remember {
        mutableStateOf(listOf(ChatMsg("Hi! I'm $aiName. Ask for a morning briefing, control torch & music, or chat in English & Roman Urdu.", false)))
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.RECORD_AUDIO] == true) onSpeak("Microphone permission granted.")
    }

    fun submitText(raw: String, jumpToChat: Boolean = true) {
        val text = raw.trim()
        if (text.isEmpty() || loading) return
        if (jumpToChat) tab = 1
        input = ""
        chatLog = chatLog + ChatMsg(text, true)
        detectAndSaveMemory(prefs, text)
        memList = getMemories(prefs)
        userName = prefs.getString("user_name", userName) ?: userName

        scope.launch { if (chatLog.isNotEmpty()) chatState.animateScrollToItem(chatLog.size - 1) }

        if (isDeviceAction(text) || isMemoryQuery(text.lowercase(Locale.ROOT))) {
            val reply = onCommand(text)
            chatLog = chatLog + ChatMsg(reply, false)
            onSpeak(reply)
            scope.launch { chatState.animateScrollToItem(chatLog.size - 1) }
        } else if (apiKey.isNotBlank()) {
            loading = true
            scope.launch {
                val reply = queryOpenAi(apiKey, text, aiName, userName, memList, chatLog.takeLast(6))
                chatLog = chatLog + ChatMsg(reply, false)
                onSpeak(reply)
                loading = false
                chatState.animateScrollToItem(chatLog.size - 1)
            }
        } else {
            val reply = onCommand(text)
            chatLog = chatLog + ChatMsg(reply, false)
            onSpeak(reply)
            scope.launch { chatState.animateScrollToItem(chatLog.size - 1) }
        }
    }

    val bg = Color(0xFF070A12)
    val barBg = Color(0xFF0C1220)
    val cyan = Color(0xFF00E5FF)
    val purple = Color(0xFF7C3AED)

    MaterialTheme(colorScheme = darkColorScheme(primary = cyan, secondary = purple, background = bg, surface = Color(0xFF111827))) {
        Scaffold(
            containerColor = bg,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier.size(32.dp).clip(CircleShape).background(Brush.linearGradient(listOf(cyan, purple))),
                                contentAlignment = Alignment.Center
                            ) { Icon(Icons.Default.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(16.dp)) }
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = listOf(aiName.uppercase(Locale.ROOT), "AI CHAT", "SMART HUB", "MEMORY VAULT", "SETTINGS")[tab],
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    letterSpacing = 1.5.sp
                                )
                                Text(
                                    text = if (apiKey.isNotBlank()) "Studio Female Voice • Ready" else "Female Voice • ${memList.size} Memories",
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = {
                            if (!wakeActive) {
                                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                                } else {
                                    onStartWake()
                                    wakeActive = true
                                }
                            } else {
                                onStopWake()
                                wakeActive = false
                            }
                        }) {
                            Icon(
                                if (wakeActive) Icons.Default.RecordVoiceOver else Icons.Outlined.VoiceOverOff,
                                contentDescription = "Wake",
                                tint = if (wakeActive) cyan else Color(0xFF64748B)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = barBg, titleContentColor = Color.White)
                )
            },
            bottomBar = {
                NavigationBar(containerColor = barBg) {
                    val items = listOf(
                        Triple("Home", Icons.Default.Home, 0),
                        Triple("Chat", Icons.Default.ChatBubble, 1),
                        Triple("Hub", Icons.Default.Widgets, 2),
                        Triple("Memory", Icons.Default.Psychology, 3),
                        Triple("Settings", Icons.Default.Settings, 4)
                    )
                    items.forEach { (label, icon, idx) ->
                        NavigationBarItem(
                            selected = tab == idx,
                            onClick = {
                                if (idx == 3) memList = getMemories(prefs)
                                tab = idx
                            },
                            icon = { Icon(icon, label, modifier = Modifier.size(22.dp)) },
                            label = { Text(label, fontSize = 10.sp, maxLines = 1) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = bg,
                                selectedTextColor = cyan,
                                indicatorColor = cyan,
                                unselectedIconColor = Color(0xFF94A3B8),
                                unselectedTextColor = Color(0xFF94A3B8)
                            )
                        )
                    }
                }
            }
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(pad).background(Brush.verticalGradient(listOf(bg, Color(0xFF0D1426))))) {
                when (tab) {
                    0 -> HomeTab(
                        aiName = aiName,
                        userName = userName,
                        memCount = memList.size,
                        battery = battery,
                        listening = listening,
                        wakeOn = wakeActive,
                        onOrbTap = {
                            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                            } else {
                                listening = true
                                onListen { heard ->
                                    listening = false
                                    submitText(heard, true)
                                }
                            }
                        },
                        onPrompt = { submitText(it, true) },
                        onGo = { tab = it }
                    )
                    1 -> ChatTab(
                        aiName = aiName,
                        messages = chatLog,
                        state = chatState,
                        input = input,
                        onInput = { input = it },
                        busy = loading,
                        listening = listening,
                        onMic = {
                            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                            } else {
                                listening = true
                                onListen { heard ->
                                    listening = false
                                    submitText(heard, false)
                                }
                            }
                        },
                        onSend = { submitText(input, false) },
                        onClear = { chatLog = listOf(ChatMsg("Chat cleared. How can I help?", false)) }
                    )
                    2 -> HubTab(
                        torchOn = torchState,
                        onTorch = {
                            val next = !torchState
                            val res = onCommand(if (next) "turn on torch" else "turn off torch")
                            if (res.contains("on") || res.contains("off")) torchState = next
                            onSpeak(res)
                        },
                        onCmd = { c -> onSpeak(onCommand(c)) },
                        onWifi = { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
                        onBt = { ctx.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                        onDisplay = { ctx.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS)) },
                        onVolUp = {
                            (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                                .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                        }
                    )
                    3 -> MemoryTab(
                        list = memList,
                        draft = newMem,
                        onDraft = { newMem = it },
                        onAdd = {
                            if (newMem.trim().isNotEmpty()) {
                                saveMemory(prefs, newMem.trim())
                                memList = getMemories(prefs)
                                newMem = ""
                            }
                        },
                        onDelete = {
                            deleteMemory(prefs, it)
                            memList = getMemories(prefs)
                        },
                        onClear = {
                            prefs.edit().remove("user_memories_json").apply()
                            memList = emptyList()
                        }
                    )
                    4 -> SettingsTab(
                        aiName = aiName,
                        onAiName = { aiName = it },
                        userName = userName,
                        onUserName = { userName = it },
                        apiKey = apiKey,
                        onApiKey = { apiKey = it },
                        hdVoice = hdVoice,
                        onHdVoice = { hdVoice = it },
                        voiceModel = voiceModel,
                        onVoiceModel = { voiceModel = it },
                        offline = offline,
                        onOffline = { offline = it },
                        onPreview = {
                            val who = if (userName.isNotBlank()) userName else "there"
                            onSpeak("Hello $who! My natural female voice is active and ready. How can I help you today?")
                        },
                        onSave = {
                            val safe = aiName.trim().ifBlank { "Nimo" }
                            aiName = safe
                            prefs.edit()
                                .putString("ai_name", safe)
                                .putString("user_name", userName.trim())
                                .putString("api_key", apiKey.trim())
                                .putBoolean("hd_female_voice", hdVoice)
                                .putString("hd_voice_name", voiceModel)
                                .putBoolean("offline_only", offline)
                                .apply()
                            onRefreshTts()
                            Toast.makeText(ctx, "Settings Saved", Toast.LENGTH_SHORT).show()
                            tab = 0
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeTab(
    aiName: String,
    userName: String,
    memCount: Int,
    battery: Int,
    listening: Boolean,
    wakeOn: Boolean,
    onOrbTap: () -> Unit,
    onPrompt: (String) -> Unit,
    onGo: (Int) -> Unit
) {
    val hr = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val greet = when {
        hr < 12 -> "Good Morning"
        hr < 17 -> "Good Afternoon"
        else -> "Good Evening"
    }
    val pulse by rememberInfiniteTransition(label = "p").animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
        label = "s"
    )

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column {
            Text(if (userName.isNotBlank()) "$greet, $userName" else greet, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillBadge("Battery $battery%", Color(0xFF10B981))
                PillBadge(if (wakeOn) "Lock-Wake ON" else "Lock-Wake OFF", if (wakeOn) Color(0xFF00E5FF) else Color(0xFF94A3B8))
                PillBadge("$memCount Memories", Color(0xFFA855F7))
            }
        }

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFF111827),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(128.dp)
                        .scale(if (listening) pulse else 1f)
                        .clip(CircleShape)
                        .background(Brush.radialGradient(listOf(Color(0xFF00E5FF), Color(0xFF7C3AED), Color(0xFF17153B))))
                        .border(2.dp, Color(0x8800E5FF), CircleShape)
                        .clickable { onOrbTap() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (listening) Icons.Default.GraphicEq else Icons.Default.Mic, null, tint = Color.White, modifier = Modifier.size(50.dp))
                }
                Spacer(Modifier.height(14.dp))
                Text(if (listening) "Listening..." else "Tap Orb to Speak with $aiName", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (wakeOn) "Say '$aiName' anytime—even when locked" else "Tap top-right voice icon for lock-screen wake",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        Text("Quick Voice Commands", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf("Morning briefing", "What is the time?", "Turn on torch", "Play music", "Check battery", "What do you know about me?").forEach { q ->
                AssistChip(
                    onClick = { onPrompt(q) },
                    label = { Text(q, color = Color.White, fontSize = 12.sp) },
                    colors = AssistChipDefaults.assistChipColors(containerColor = Color(0xFF161F33)),
                    border = BorderStroke(1.dp, Color(0xFF28354F))
                )
            }
        }

        Text("Explore Modules", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ModuleTile("AI Chat", "Text & voice chat", Icons.Default.ChatBubble, Color(0xFF00E5FF), Modifier.weight(1f)) { onGo(1) }
            ModuleTile("Smart Hub", "Torch, music & alarm", Icons.Default.Widgets, Color(0xFFA855F7), Modifier.weight(1f)) { onGo(2) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ModuleTile("Memory Vault", "$memCount saved notes", Icons.Default.Psychology, Color(0xFF10B981), Modifier.weight(1f)) { onGo(3) }
            ModuleTile("Voice & AI", "Studio voice setup", Icons.Default.Tune, Color(0xFFF59E0B), Modifier.weight(1f)) { onGo(4) }
        }
    }
}

@Composable
private fun PillBadge(text: String, color: Color) {
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f), border = BorderStroke(1.dp, color.copy(alpha = 0.4f))) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
private fun ModuleTile(title: String, sub: String, icon: ImageVector, color: Color, mod: Modifier, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xFF111827),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = mod.height(100.dp).clickable { onClick() }
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.size(34.dp).background(color.copy(alpha = 0.15f), RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
            }
            Column {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(sub, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ChatTab(
    aiName: String,
    messages: List<ChatMsg>,
    state: androidx.compose.foundation.lazy.LazyListState,
    input: String,
    onInput: (String) -> Unit,
    busy: Boolean,
    listening: Boolean,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onClear: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Chat with $aiName", color = Color(0xFF94A3B8), fontSize = 12.sp)
            TextButton(onClick = onClear) { Text("Clear", color = Color(0xFF00E5FF), fontSize = 12.sp) }
        }
        LazyColumn(state = state, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(messages) { m ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.isUser) Arrangement.End else Arrangement.Start) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = if (m.isUser) Color(0xFF2563EB) else Color(0xFF161F33),
                        border = if (m.isUser) null else BorderStroke(1.dp, Color(0xFF26334D)),
                        modifier = Modifier.widthIn(max = 300.dp)
                    ) {
                        Text(m.text, color = Color.White, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }
        Surface(color = Color(0xFF0C1220), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledIconButton(
                    onClick = onMic,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (listening) Color(0xFFEF4444) else Color(0xFF1E293B)),
                    modifier = Modifier.size(48.dp)
                ) { Icon(Icons.Default.Mic, null, tint = Color(0xFF00E5FF)) }
                OutlinedTextField(
                    value = input,
                    onValueChange = onInput,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    placeholder = { Text("Ask $aiName...", color = Color(0xFF64748B), fontSize = 14.sp) },
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFF00E5FF), unfocusedBorderColor = Color(0xFF334155))
                )
                FilledIconButton(
                    onClick = onSend,
                    enabled = input.isNotBlank() && !busy,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF00E5FF)),
                    modifier = Modifier.size(48.dp)
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Color(0xFF070A12))
                    else Icon(Icons.Default.Send, null, tint = Color(0xFF070A12))
                }
            }
        }
    }
}

@Composable
private fun HubTab(
    torchOn: Boolean,
    onTorch: () -> Unit,
    onCmd: (String) -> Unit,
    onWifi: () -> Unit,
    onBt: () -> Unit,
    onDisplay: () -> Unit,
    onVolUp: () -> Unit
) {
    val ctx = LocalContext.current
    var phone by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Smart Device Hub", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile("Play Music", "Start Playlist", Icons.Default.PlayArrow, Modifier.weight(1f)) { onCmd("play music") }
            HubTile("Next Song", "Skip Track", Icons.Default.SkipNext, Modifier.weight(1f)) { onCmd("next song") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile("Set Alarm", "7:00 AM", Icons.Default.Alarm, Modifier.weight(1f)) { onCmd("alarm 7:00") }
            HubTile("Dismiss Alarm", "Turn Off", Icons.Default.AlarmOff, Modifier.weight(1f)) { onCmd("dismiss alarm") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile(if (torchOn) "Torch ON" else "Torch OFF", "Flashlight", Icons.Default.FlashlightOn, Modifier.weight(1f), torchOn) { onTorch() }
            HubTile("Briefing", "Time & Battery", Icons.Default.Summarize, Modifier.weight(1f)) { onCmd("morning briefing") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile("Silent Mode", "Mute Phone", Icons.Default.NotificationsOff, Modifier.weight(1f)) { onCmd("silent") }
            HubTile("Ring Mode", "Unmute Phone", Icons.Default.NotificationsActive, Modifier.weight(1f)) { onCmd("ring mode") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile("Wi-Fi", "Network Panel", Icons.Default.Wifi, Modifier.weight(1f)) { onWifi() }
            HubTile("Bluetooth", "Pair Devices", Icons.Default.Bluetooth, Modifier.weight(1f)) { onBt() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HubTile("Brightness", "Display Panel", Icons.Default.Brightness6, Modifier.weight(1f)) { onDisplay() }
            HubTile("Volume Up", "Boost Media", Icons.Default.VolumeUp, Modifier.weight(1f)) { onVolUp() }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = Color(0xFF111827), border = BorderStroke(1.dp, Color(0xFF1E293B)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Quick Call & WhatsApp", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    placeholder = { Text("+923001234567", color = Color(0xFF64748B)) }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { if (phone.isNotBlank()) ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${phone.trim()}"))) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Call, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Call")
                    }
                    Button(
                        onClick = {
                            val d = phone.filter { it.isDigit() }
                            if (d.isNotEmpty()) ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me")))
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
                    ) { Icon(Icons.Default.Chat, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("WhatsApp") }
                }
            }
        }
    }
}

@Composable
private fun HubTile(title: String, sub: String, icon: ImageVector, mod: Modifier, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (active) Color(0xFF1E3A5F) else Color(0xFF111827),
        border = BorderStroke(1.dp, if (active) Color(0xFF00E5FF) else Color(0xFF1E293B)),
        modifier = mod.height(92.dp).clickable { onClick() }
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(icon, null, tint = Color(0xFF00E5FF), modifier = Modifier.size(22.dp))
            Column {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(sub, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun MemoryTab(
    list: List<String>,
    draft: String,
    onDraft: (String) -> Unit,
    onAdd: () -> Unit,
    onDelete: (String) -> Unit,
    onClear: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Personal Memory & Tasks", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = { Text("Add preference or task...", color = Color(0xFF64748B)) },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFF00E5FF), unfocusedBorderColor = Color(0xFF334155))
            )
            Button(onClick = onAdd, shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)), modifier = Modifier.height(54.dp)) {
                Text("Save", color = Color(0xFF070A12), fontWeight = FontWeight.Bold)
            }
        }
        if (list.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No memories saved yet. Tell Nimo what you like or dislike!", color = Color(0xFF64748B), textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(list) { item ->
                    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFF111827), border = BorderStroke(1.dp, Color(0xFF1E293B))) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.BookmarkAdded, null, tint = Color(0xFF10B981), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(item, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            IconButton(onClick = { onDelete(item) }) { Icon(Icons.Default.DeleteOutline, null, tint = Color(0xFFF87171)) }
                        }
                    }
                }
            }
            OutlinedButton(onClick = onClear, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, Color(0xFFEF4444))) {
                Text("Clear All Memories", color = Color(0xFFF87171))
            }
        }
    }
}

@Composable
private fun SettingsTab(
    aiName: String,
    onAiName: (String) -> Unit,
    userName: String,
    onUserName: (String) -> Unit,
    apiKey: String,
    onApiKey: (String) -> Unit,
    hdVoice: Boolean,
    onHdVoice: (Boolean) -> Unit,
    voiceModel: String,
    onVoiceModel: (String) -> Unit,
    offline: Boolean,
    onOffline: (Boolean) -> Unit,
    onPreview: () -> Unit,
    onSave: () -> Unit
) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Settings & Voice Studio", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Surface(shape = RoundedCornerShape(18.dp), color = Color(0xFF111827), border = BorderStroke(1.dp, Color(0xFF1E293B)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Identity", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                OutlinedTextField(value = aiName, onValueChange = onAiName, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Assistant Name") })
                OutlinedTextField(value = userName, onValueChange = onUserName, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Your Name") })
            }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = Color(0xFF111827), border = BorderStroke(1.dp, Color(0xFF1E293B)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Studio Female Voice", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("HD Human-Like Female Voice", color = Color.White, modifier = Modifier.weight(1f))
                    Switch(checked = hdVoice, onCheckedChange = onHdVoice)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("nova" to "Nova (Warm)", "shimmer" to "Shimmer (Soft)", "alloy" to "Alloy (Clear)").forEach { (id, lbl) ->
                        FilterChip(selected = voiceModel == id, onClick = { onVoiceModel(id) }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                OutlinedButton(onClick = onPreview, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.VolumeUp, null, tint = Color(0xFF00E5FF)); Spacer(Modifier.width(8.dp)); Text("Preview Female Voice", color = Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Prefer Offline Speech", color = Color.White, modifier = Modifier.weight(1f))
                    Switch(checked = offline, onCheckedChange = onOffline)
                }
            }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = Color(0xFF111827), border = BorderStroke(1.dp, Color(0xFF1E293B)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("API Key Connection", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = onApiKey,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    placeholder = { Text("Paste API Key (sk-...)") }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openai.com")))
                            }.onFailure {
                                Toast.makeText(ctx, "Browser unavailable", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, Color(0xFF00E5FF))
                    ) {
                        Icon(Icons.Default.OpenInBrowser, null, tint = Color(0xFF00E5FF), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Get API Key", color = Color(0xFF00E5FF), fontSize = 12.sp)
                    }
                    FilledTonalButton(
                        onClick = {
                            val clipText = clipboard.getText()?.text?.trim().orEmpty()
                            if (clipText.isNotEmpty()) {
                                onApiKey(clipText)
                                Toast.makeText(ctx, "API Key Pasted!", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(ctx, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.ContentPaste, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Paste Key", fontSize = 12.sp)
                    }
                }
                Text(
                    "Tap 'Get API Key' to open browser, create & copy your key, then tap 'Paste Key' here.",
                    color = Color(0xFF94A3B8),
                    fontSize = 11.sp
                )
            }
        }
        Button(
            onClick = onSave,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
        ) {
            Icon(Icons.Default.Check, null, tint = Color(0xFF070A12)); Spacer(Modifier.width(8.dp))
            Text("Save All Changes", color = Color(0xFF070A12), fontWeight = FontWeight.Bold)
        }
    }
}

private fun getMemories(prefs: SharedPreferences): List<String> = runCatching {
    val arr = JSONArray(prefs.getString("user_memories_json", "[]") ?: "[]")
    List(arr.length()) { arr.getString(it) }.filter { it.isNotBlank() }
}.getOrDefault(emptyList())

private fun saveMemory(prefs: SharedPreferences, item: String) {
    val clean = item.trim()
    if (clean.isBlank()) return
    val list = getMemories(prefs).toMutableList()
    if (list.none { it.equals(clean, true) }) {
        list.add(clean)
        val arr = JSONArray()
        list.takeLast(60).forEach { arr.put(it) }
        prefs.edit().putString("user_memories_json", arr.toString()).apply()
    }
}

private fun deleteMemory(prefs: SharedPreferences, item: String) {
    val arr = JSONArray()
    getMemories(prefs).filterNot { it == item }.forEach { arr.put(it) }
    prefs.edit().putString("user_memories_json", arr.toString()).apply()
}

private fun isMemoryQuery(low: String): Boolean =
    listOf("what do you know about me", "my likes", "my dislikes", "remember about me", "meri pasand", "mere bare mein").any { low.contains(it) }

private fun detectAndSaveMemory(prefs: SharedPreferences, raw: String): String? {
    val text = raw.trim()
    if (text.length < 4 || text.endsWith("?")) return null
    val low = text.lowercase(Locale.ROOT)
    if (isMemoryQuery(low)) return null
    val nm = Regex("""(?:my name is|mera naam)\s+([a-zA-Z\s]{2,28})""", RegexOption.IGNORE_CASE).find(text)
    if (nm != null) {
        val n = nm.groupValues[1].replace(Regex("""(hai|is)$""", RegexOption.IGNORE_CASE), "").trim()
        if (n.length in 2..25) prefs.edit().putString("user_name", n).apply()
    }
    val triggers = listOf("i like", "i love", "i hate", "i dislike", "my favorite", "remember that", "my name is", "pasand", "napasand", "mera naam", "yaad rakhna")
    return if (triggers.any { low.contains(it) }) { saveMemory(prefs, text); text } else null
}

private fun isDeviceAction(q: String): Boolean {
    val s = q.lowercase()
    return listOf("briefing", "status", "torch", "flashlight", "battery", "silent", "vibrate", "ring mode", "volume", "alarm", "wifi", "bluetooth", "call", "whatsapp", "youtube", "calculator", "time", "date", "play music", "next song", "pause", "note ").any { s.contains(it) }
}

private suspend fun queryOpenAi(apiKey: String, prompt: String, aiName: String, userName: String, mems: List<String>, chat: List<ChatMsg>): String =
    withContext(Dispatchers.IO) {
        try {
            val client = OkHttpClient.Builder().callTimeout(35, TimeUnit.SECONDS).build()
            val memStr = if (mems.isEmpty()) "None yet." else mems.joinToString("; ")
            val sys = "You are $aiName, a modern female personal AI assistant. User name: ${userName.ifBlank { "Friend" }}. Saved user preferences: $memStr. Reply concisely in clean English or Roman Urdu matching the user."
            val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
            chat.forEach { msgs.put(JSONObject().put("role", if (it.isUser) "user" else "assistant").put("content", it.text)) }
            msgs.put(JSONObject().put("role", "user").put("content", prompt))
            val body = JSONObject().put("model", "gpt-4o-mini").put("messages", msgs).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url("https://openai.com").header("Authorization", "Bearer $apiKey").post(body).build()
            client.newCall(req).execute().use { r ->
                val obj = JSONObject(r.body?.string().orEmpty())
                if (!r.isSuccessful) "API Error (${r.code}). Check API Key in Settings."
                else obj.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            }
        } catch (e: Exception) {
            "Network error: ${e.localizedMessage ?: "Failed"}"
        }
    }
