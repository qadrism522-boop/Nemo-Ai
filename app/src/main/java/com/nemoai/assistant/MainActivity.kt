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

data class ChatMessage(val text: String, val isUser: Boolean)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var speech: SpeechRecognizer? = null
    private var speechCallback: ((String) -> Unit)? = null
    private val ioScope = CoroutineScope(Dispatchers.Main)
    private var isTorchActive = false

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val name = getSharedPreferences("nemo", 0).getString("user_name", "")?.trim().orEmpty()
            val greeting = if (name.isNotEmpty()) "Yes $name, I am listening." else "Yes, how can I help you?"
            speakSmart(greeting)
            startListening { text ->
                val reply = handleCommand(text)
                speakSmart(reply)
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
            NemoApp(
                listen = ::startListening,
                command = ::handleCommand,
                speak = ::speakSmart,
                startWake = ::startWake,
                stopWake = ::stopWake,
                refreshOfflineVoice = ::configureOfflineFemaleVoice,
                getBatteryPercent = ::getBatteryPercentage
            )
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            configureOfflineFemaleVoice()
        }
    }

    private fun configureOfflineFemaleVoice() {
        val engine = tts ?: return
        runCatching {
            val voices = engine.voices.orEmpty()
            val enVoices = voices.filter { it.locale.language.equals("en", true) }
            val femaleVoice = enVoices.firstOrNull {
                val tag = (it.name + " " + it.features.joinToString(" ")).lowercase(Locale.ROOT)
                tag.contains("female") || tag.contains("woman") || tag.contains("sfg") || tag.contains("tpf") || tag.contains("en-us-x-sfg")
            }
            val selected = femaleVoice ?: enVoices.firstOrNull()
            if (selected != null) {
                engine.voice = selected
            } else {
                engine.language = Locale.US
            }
            engine.setSpeechRate(0.98f)
            engine.setPitch(1.10f)
        }.onFailure {
            engine.language = Locale.US
        }
    }

    private fun speakSmart(message: String) {
        val cleanText = message.replace("*", "").replace("#", "").trim()
        if (cleanText.isBlank()) return
        val prefs = getSharedPreferences("nemo", 0)
        val apiKey = prefs.getString("api_key", "")?.trim().orEmpty()
        val useHdVoice = prefs.getBoolean("hd_female_voice", true)
        val voiceModel = prefs.getString("hd_voice_name", "nova") ?: "nova"

        if (apiKey.isNotEmpty() && useHdVoice) {
            ioScope.launch {
                val audioFile = synthesizeNaturalFemaleAudio(apiKey, cleanText, voiceModel)
                if (audioFile != null && audioFile.exists()) {
                    playAudioFile(audioFile)
                } else {
                    speakOfflineFallback(cleanText)
                }
            }
        } else {
            speakOfflineFallback(cleanText)
        }
    }

    private suspend fun synthesizeNaturalFemaleAudio(apiKey: String, text: String, voice: String): File? =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS).build()
                val json = JSONObject()
                    .put("model", "tts-1")
                    .put("input", text.take(600))
                    .put("voice", voice)
                    .put("speed", 1.0)
                val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url("https://openai.com")
                    .header("Authorization", "Bearer $apiKey")
                    .post(body)
                    .build()
                client.newCall(request).execute().use { res ->
                    if (!res.isSuccessful) return@withContext null
                    val bytes = res.body?.bytes() ?: return@withContext null
                    val file = File(cacheDir, "nemo_voice_${System.currentTimeMillis()}.mp3")
                    file.writeBytes(bytes)
                    file
                }
            }.getOrNull()
        }

    private fun playAudioFile(file: File) {
        runOnUiThread {
            runCatching {
                tts?.stop()
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        it.release()
                        mediaPlayer = null
                        file.delete()
                    }
                    prepare()
                    start()
                }
            }.onFailure {
                speakOfflineFallback("")
            }
        }
    }

    private fun speakOfflineFallback(message: String) {
        if (message.isBlank()) return
        runOnUiThread {
            mediaPlayer?.stop()
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "nemo-${System.currentTimeMillis()}")
        }
    }

    private fun startListening(onResult: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech service unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Please allow microphone permission", Toast.LENGTH_SHORT).show()
            return
        }
        speechCallback = onResult
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this)
        speech?.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                Toast.makeText(this@MainActivity, "Could not hear clearly, please try again", Toast.LENGTH_SHORT).show()
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) speechCallback?.invoke(text)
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

    private fun sendMediaKey(keyCode: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun setTorchState(turnOn: Boolean): Boolean {
        return runCatching {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (id != null) {
                cm.setTorchMode(id, turnOn)
                isTorchActive = turnOn
                true
            } else false
        }.getOrDefault(false)
    }

    private fun getBatteryPercentage(): Int {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    }

    private fun isCharging(): Boolean {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun handleCommand(raw: String): String {
        val prefs = getSharedPreferences("nemo", 0)
        val savedNote = extractAndSavePersonalMemory(prefs, raw)
        val command = raw.lowercase(Locale.ROOT)
        return when {
            // 1. Morning Briefing / Status Summary
            command.contains("briefing") || command.contains("status") || command.contains("report") -> {
                val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
                val date = SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(Date())
                val bat = getBatteryPercentage()
                val net = if (isOnline()) "connected to internet" else "offline"
                val memCount = loadMemories(prefs).size
                "Here is your status report: It is $time on $date. Your battery is at $bat percent, phone is $net, and I have $memCount personal notes saved for you."
            }

            // 2. Voice Flashlight (Works even when locked)
            (command.contains("torch") || command.contains("flashlight") || command.contains("flash")) &&
                (command.contains("off") || command.contains("band") || command.contains("close")) -> {
                setTorchState(false)
                "Flashlight turned off."
            }
            command.contains("torch") || command.contains("flashlight") || command.contains("flash") -> {
                val ok = setTorchState(true)
                if (ok) "Flashlight turned on." else "Flashlight is not available on this device."
            }

            // 3. Battery Status (Works even when locked)
            command.contains("battery") || command.contains("charging") -> {
                val pct = getBatteryPercentage()
                val state = if (isCharging()) "and currently charging" else "and not charging"
                "Your battery level is $pct percent $state."
            }

            // 4. Time & Date (Works even when locked)
            command.contains("time") || command.contains("baje") || command.contains("waqt") -> {
                val now = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
                "The current time is $now."
            }
            command.contains("date") || command.contains("tarikh") || command.contains("today") -> {
                val today = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
                "Today is $today."
            }

            // 5. Sound & Volume Profiles
            command.contains("silent") || command.contains("mute") -> {
                runCatching {
                    val am = getSystemService(AUDIO_SERVICE) as AudioManager
                    am.ringerMode = AudioManager.RINGER_MODE_SILENT
                }
                "Phone set to silent mode."
            }
            command.contains("vibrate") -> {
                runCatching {
                    val am = getSystemService(AUDIO_SERVICE) as AudioManager
                    am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                }
                "Phone set to vibrate mode."
            }
            command.contains("ring mode") || command.contains("normal mode") || command.contains("unmute") -> {
                runCatching {
                    val am = getSystemService(AUDIO_SERVICE) as AudioManager
                    am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
                "Phone ringer turned back on."
            }
            command.contains("volume down") || command.contains("awaz kam") -> {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Volume lowered."
            }
            command.contains("volume") || command.contains("awaz") -> {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Media volume increased."
            }

            // 6. Music Controls (Works even when locked)
            command.contains("next song") || command.contains("agla gana") || command.contains("next track") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                "Playing next song."
            }
            command.contains("previous song") || command.contains("pichla gana") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "Playing previous song."
            }
            command.contains("pause") || command.contains("stop music") || command.contains("gana band") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                "Music paused."
            }
            command.contains("play music") || command.contains("play song") || command.contains("gana chalao") || command.contains("song play") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                runCatching {
                    val intent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_APP_MUSIC)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    startActivity(intent)
                }
                "Playing music from your player."
            }

            // 7. Quick Notes / Tasks
            command.startsWith("note ") || command.startsWith("add task ") || command.startsWith("note likho ") -> {
                val taskText = raw.substringAfter(" ").trim()
                if (taskText.isNotEmpty()) {
                    addMemoryItem(prefs, "Task: $taskText")
                    "Saved to your tasks: $taskText"
                } else "Please tell me what note to save."
            }

            // 8. Alarms
            command.contains("dismiss alarm") || command.contains("alarm band") || command.contains("off alarm") -> {
                runCatching { startActivity(Intent(AlarmClock.ACTION_DISMISS_ALARM)) }
                "Opening alarms so you can dismiss it."
            }
            command.contains("alarm") -> {
                val hourMatch = Regex("""(\d{1,2})(?::(\d{2}))?""").find(command)
                val hour = hourMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                val minute = hourMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                if (hour != null && hour in 0..23 && minute in 0..59) {
                    val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, hour)
                        putExtra(AlarmClock.EXTRA_MINUTES, minute)
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Nemo AI")
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    runCatching { startActivity(i) }
                    "Setting alarm for $hour:${minute.toString().padStart(2, '0')}."
                } else {
                    "Please specify the time, for example: Set alarm for 7:00."
                }
            }

            // 9. System Settings & Apps
            command.contains("wifi") || command.contains("wi-fi") -> {
                startActivity(Intent(Settings.Panel.ACTION_WIFI))
                "Opening Wi-Fi settings panel."
            }
            command.contains("bluetooth") -> {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                "Requesting to turn on Bluetooth."
            }
            command.contains("whatsapp") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    val digits = number.filter { it.isDigit() }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me")))
                    "Opening WhatsApp chat."
                } else {
                    openApp("com.whatsapp")
                    "Opening WhatsApp."
                }
            }
            command.contains("call") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
                    "Opening phone dialer."
                } else {
                    "Please specify a phone number to call."
                }
            }
            command.contains("youtube") -> {
                openApp("com.google.android.youtube")
                "Launching YouTube."
            }
            command.contains("calculator") -> {
                openApp("com.google.android.calculator")
                "Opening Calculator."
            }

            // 10. Personal Memory
            isMemoryRecallQuery(command) -> {
                val memories = loadMemories(prefs)
                if (memories.isEmpty()) "You haven't shared any personal preferences yet. Tell me what you like or dislike!"
                else "Here is what I remember about you:\n• " + memories.joinToString("\n• ")
            }
            savedNote != null -> "Got it! I have saved this to your personal memory:\n\"$savedNote\""
            else -> "Add your OpenAI API Key in Settings to unlock full intelligent AI chat and natural studio voice."
        }
    }

    private fun openApp(packageName: String) {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) startActivity(launch)
    }

    private fun startWake() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val i = Intent(this, WakeWordService::class.java)
            ContextCompat.startForegroundService(this, i)
            speakSmart("Wake word listener activated.")
        } else {
            speakSmart("Please grant microphone permission first.")
        }
    }

    private fun stopWake() {
        stopService(Intent(this, WakeWordService::class.java))
        speakSmart("Wake word listener turned off.")
    }

    override fun onDestroy() {
        unregisterReceiver(wakeReceiver)
        speech?.destroy()
        mediaPlayer?.release()
        tts?.shutdown()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NemoApp(
    listen: ((String) -> Unit) -> Unit,
    command: (String) -> String,
    speak: (String) -> Unit,
    startWake: () -> Unit,
    stopWake: () -> Unit,
    refreshOfflineVoice: () -> Unit,
    getBatteryPercent: () -> Int
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("nemo", 0) }
    val chatListState = rememberLazyListState()

    var currentPage by remember { mutableIntStateOf(0) }
    var prompt by remember { mutableStateOf("") }
    var aiName by remember { mutableStateOf(prefs.getString("ai_name", "Nimo") ?: "Nimo") }
    var userName by remember { mutableStateOf(prefs.getString("user_name", "") ?: "") }
    var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
    var hdFemaleVoice by remember { mutableStateOf(prefs.getBoolean("hd_female_voice", true)) }
    var hdVoiceName by remember { mutableStateOf(prefs.getString("hd_voice_name", "nova") ?: "nova") }
    var offlineOnly by remember { mutableStateOf(prefs.getBoolean("offline_only", false)) }
    var wakeOn by remember { mutableStateOf(false) }
    var isListening by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var memories by remember { mutableStateOf(loadMemories(prefs)) }
    var newMemoryText by remember { mutableStateOf("") }
    val batteryPercent = remember { getBatteryPercent() }

    var messages by remember {
        mutableStateOf(
            listOf(
                ChatMessage(
                    text = "Hi! I'm $aiName, your personal AI assistant. Ask for a morning briefing, control flashlight & music hands-free, or chat in English & Roman Urdu.",
                    isUser = false
                )
            )
        )
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            speak("Microphone permission granted.")
        }
    }

    fun sendUserMessage(rawInput: String, switchToChat: Boolean = true) {
        val text = rawInput.trim()
        if (text.isEmpty() || busy) return
        if (switchToChat) currentPage = 1
        prompt = ""
        messages = messages + ChatMessage(text, isUser = true)
        extractAndSavePersonalMemory(prefs, text)
        memories = loadMemories(prefs)
        userName = prefs.getString("user_name", userName) ?: userName

        scope.launch {
            if (messages.isNotEmpty()) chatListState.animateScrollToItem(messages.size - 1)
        }

        if (looksLikeDeviceCommand(text) || isMemoryRecallQuery(text.lowercase(Locale.ROOT))) {
            val reply = command(text)
            messages = messages + ChatMessage(reply, isUser = false)
            speak(reply)
            scope.launch { chatListState.animateScrollToItem(messages.size - 1) }
        } else if (apiKey.isNotBlank()) {
            busy = true
            scope.launch {
                val reply = askAI(apiKey, text, aiName, userName, memories, messages.takeLast(6))
                messages = messages + ChatMessage(reply, isUser = false)
                speak(reply)
                busy = false
                chatListState.animateScrollToItem(messages.size - 1)
            }
        } else {
            val fallbackReply = command(text)
            messages = messages + ChatMessage(fallbackReply, isUser = false)
            speak(fallbackReply)
            scope.launch { chatListState.animateScrollToItem(messages.size - 1) }
        }
    }

    val bgDark = Color(0xFF070A12)
    val navDark = Color(0xFF0C1220)
    val accentCyan = Color(0xFF00E5FF)
    val accentPurple = Color(0xFF7C3AED)

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = accentCyan,
            secondary = accentPurple,
            background = bgDark,
            surface = Color(0xFF111827)
        )
    ) {
        Scaffold(
            containerColor = bgDark,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(accentCyan, accentPurple))),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = when (currentPage) {
                                        0 -> aiName.uppercase(Locale.ROOT)
                                        1 -> "AI CHAT"
                                        2 -> "SMART HUB"
                                        3 -> "MEMORY VAULT"
                                        else -> "SETTINGS"
                                    },
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    letterSpacing = 1.5.sp
                                )
                                Text(
                                    text = if (apiKey.isNotBlank()) "Studio Female Voice • Ready" else "Offline Mode • ${memories.size} Memories",
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = {
                            if (!wakeOn) {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                                } else {
                                    startWake()
                                    wakeOn = true
                                }
                            } else {
                                stopWake()
                                wakeOn = false
                            }
                        }) {
                            Icon(
                                if (wakeOn) Icons.Default.RecordVoiceOver else Icons.Outlined.VoiceOverOff,
                                contentDescription = "Wake Word",
                                tint = if (wakeOn) accentCyan else Color(0xFF64748B)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = navDark, titleContentColor = Color.White)
                )
            },
            bottomBar = {
                NavigationBar(containerColor = navDark, tonalElevation = 8.dp) {
                    val pages = listOf(
                        Triple("Home", Icons.Default.Home, 0),
                        Triple("Chat", Icons.Default.ChatBubble, 1),
                        Triple("Hub", Icons.Default.Widgets, 2),
                        Triple("Memory", Icons.Default.Psychology, 3),
                        Triple("Settings", Icons.Default.Settings, 4)
                    )
                    pages.forEach { (label, icon, index) ->
                        NavigationBarItem(
                            selected = currentPage == index,
                            onClick = {
                                if (index == 3) memories = loadMemories(prefs)
                                currentPage = index
                            },
                            icon = { Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp)) },
                            label = { Text(label, fontSize = 10.sp, maxLines = 1) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Color(0xFF070A12),
                                selectedTextColor = accentCyan,
                                indicatorColor = accentCyan,
                                unselectedIconColor = Color(0xFF94A3B8),
                                unselectedTextColor = Color(0xFF94A3B8)
                            )
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(Brush.verticalGradient(listOf(Color(0xFF070A12), Color(0xFF0D1426))))
            ) {
                when (currentPage) {
                    0 -> HomeDashboardPage(
                        aiName = aiName,
                        userName = userName,
                        memoryCount = memories.size,
                        batteryPercent = batteryPercent,
                        isListening = isListening,
                        wakeOn = wakeOn,
                        onStartVoice = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                            } else {
                                isListening = true
                                listen { heard ->
                                    isListening = false
                                    sendUserMessage(heard, switchToChat = true)
                                }
                            }
                        },
                        onQuickPrompt = { q -> sendUserMessage(q, switchToChat = true) },
                        onNavigate = { page -> currentPage = page }
                    )

                    1 -> ChatPage(
                        aiName = aiName,
                        messages = messages,
                        listState = chatListState,
                        prompt = prompt,
                        onPromptChange = { prompt = it },
                        busy = busy,
                        isListening = isListening,
                        onMicClick = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                            } else {
                                isListening = true
                                listen { heard ->
                                    isListening = false
                                    sendUserMessage(heard, switchToChat = false)
                                }
                            }
                        },
                        onSendClick = { sendUserMessage(prompt, switchToChat = false) },
                        onClearChat = {
                            messages = listOf(ChatMessage("Chat cleared. How can I assist you now?", isUser = false))
                        }
                    )

                    2 -> SmartHubPage(
                        torchOn = torchOn,
                        onToggleTorch = {
                            runCatching {
                                val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                                val id = cm.cameraIdList.firstOrNull {
                                    cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                                }
                                if (id != null) {
                                    torchOn = !torchOn
                                    cm.setTorchMode(id, torchOn)
                                }
                            }.onFailure { Toast.makeText(context, "Flashlight unavailable", Toast.LENGTH_SHORT).show() }
                        },
                        onCommand = { cmd ->
                            val res = command(cmd)
                            speak(res)
                        },
                        onOpenWifi = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
                        onOpenBluetooth = { context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                        onOpenDisplay = { context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS)) },
                        onRaiseVolume = {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                        }
                    )

                    3 -> MemoryVaultPage(
                        memories = memories,
                        newMemoryText = newMemoryText,
                        onNewMemoryChange = { newMemoryText = it },
                        onAddMemory = {
                            if (newMemoryText.trim().isNotEmpty()) {
                                addMemoryItem(prefs, newMemoryText.trim())
                                memories = loadMemories(prefs)
                                newMemoryText = ""
                            }
                        },
                        onDeleteMemory = { item ->
                            removeMemoryItem(prefs, item)
                            memories = loadMemories(prefs)
                        },
                        onClearAll = {
                            prefs.edit().remove("user_memories_json").apply()
                            memories = emptyList()
                        }
                    )

                    4 -> SettingsPage(
                        aiName = aiName,
                        onAiNameChange = { aiName = it },
                        userName = userName,
                        onUserNameChange = { userName = it },
                        apiKey = apiKey,
                        onApiKeyChange = { apiKey = it },
                        hdFemaleVoice = hdFemaleVoice,
                        onHdFemaleVoiceChange = { hdFemaleVoice = it },
                        hdVoiceName = hdVoiceName,
                        onHdVoiceNameChange = { hdVoiceName = it },
                        offlineOnly = offlineOnly,
                        onOfflineOnlyChange = { offlineOnly = it },
                        onTestVoice = {
                            val namePart = if (userName.isNotBlank()) userName else "there"
                            speak("Hello $namePart! My studio female voice is active and ready. How can I assist you today?")
                        },
                        onSave = {
                            val safeAi = aiName.trim().ifBlank { "Nimo" }
                            aiName = safeAi
                            prefs.edit()
                                .putString("ai_name", safeAi)
                                .putString("user_name", userName.trim())
                                .putString("api_key", apiKey.trim())
                                .putBoolean("hd_female_voice", hdFemaleVoice)
                                .putString("hd_voice_name", hdVoiceName)
                                .putBoolean("offline_only", offlineOnly)
                                .apply()
                            refreshOfflineVoice()
                            Toast.makeText(context, "Settings Saved", Toast.LENGTH_SHORT).show()
                            currentPage = 0
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeDashboardPage(
    aiName: String,
    userName: String,
    memoryCount: Int,
    batteryPercent: Int,
    isListening: Boolean,
    wakeOn: Boolean,
    onStartVoice: () -> Unit,
    onQuickPrompt: (String) -> Unit,
    onNavigate: (Int) -> Unit
) {
    val hour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val greeting = when {
        hour < 12 -> "Good Morning"
        hour < 17 -> "Good Afternoon"
        else -> "Good Evening"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "home_orb")
    val scale by infiniteTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "scale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Greeting + Live Status Pills
        Column {
            Text(
                text = if (userName.isNotBlank()) "$greeting, $userName" else greeting,
                color = Color.White,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusBadge("Battery $batteryPercent%", Color(0xFF10B981))
                StatusBadge(if (wakeOn) "Lock-Wake ON" else "Lock-Wake OFF", if (wakeOn) Color(0xFF00E5FF) else Color(0xFF94A3B8))
                StatusBadge("$memoryCount Memories", Color(0xFFA855F7))
            }
        }

        // Hero Voice Orb Card
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFF111827),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(130.dp)
                        .scale(if (isListening) scale else 1f)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                listOf(Color(0xFF00E5FF), Color(0xFF7C3AED), Color(0xFF17153B))
                            )
                        )
                        .border(2.dp, Color(0x8800E5FF), CircleShape)
                        .clickable { onStartVoice() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isListening) Icons.Default.GraphicEq else Icons.Default.Mic,
                        contentDescription = "Speak",
                        tint = Color.White,
                        modifier = Modifier.size(52.dp)
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text(
                    text = if (isListening) "Listening to your voice..." else "Tap Orb to Speak with $aiName",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (wakeOn) "Say '$aiName' anytime—even when phone is locked" else "Tap top-right voice icon to enable lock-screen wake",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Smart Voice Prompts
        Text("One-Tap Voice Commands", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val suggestions = listOf(
                "Morning briefing",
                "What is the time?",
                "Turn on torch",
                "Play music",
                "Check battery",
                "What do you know about me?"
            )
            suggestions.forEach { text ->
                AssistChip(
                    onClick = { onQuickPrompt(text) },
                    label = { Text(text, color = Color.White, fontSize = 12.sp) },
                    colors = AssistChipDefaults.assistChipColors(containerColor = Color(0xFF161F33)),
                    border = BorderStroke(1.dp, Color(0xFF28354F))
                )
            }
        }

        // Explore Modules
        Text("Explore Modules", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DashboardNavCard("AI Chat", "Text & voice chat", Icons.Default.ChatBubble, Color(0xFF00E5FF), Modifier.weight(1f)) { onNavigate(1) }
            DashboardNavCard("Smart Hub", "Torch, music & alarm", Icons.Default.Widgets, Color(0xFFA855F7), Modifier.weight(1f)) { onNavigate(2) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DashboardNavCard("Memory Vault", "$memoryCount saved notes", Icons.Default.Psychology, Color(0xFF10B981), Modifier.weight(1f)) { onNavigate(3) }
            DashboardNavCard("Voice & AI", "Studio voice setup", Icons.Default.Tune, Color(0xFFF59E0B), Modifier.weight(1f)) { onNavigate(4) }
        }
    }
}

@Composable
private fun StatusBadge(label: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.4f))
    ) {
        Text(
            text = label,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun DashboardNavCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xFF111827),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = modifier
            .height(102.dp)
            .clickable { onClick() }
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(accent.copy(alpha = 0.15f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = title, tint = accent, modifier = Modifier.size(20.dp))
            }
            Column {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(subtitle, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ChatPage(
    aiName: String,
    messages: List<ChatMessage>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    prompt: String,
    onPromptChange: (String) -> Unit,
    busy: Boolean,
    isListening: Boolean,
    onMicClick: () -> Unit,
    onSendClick: () -> Unit,
    onClearChat: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Conversation with $aiName", color = Color(0xFF94A3B8), fontSize = 12.sp)
            TextButton(onClick = onClearChat) {
                Text("Clear Chat", color = Color(0xFF00E5FF), fontSize = 12.sp)
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            items(messages) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.isUser) Arrangement.End else Arrangement.Start
                ) {
                    Surface(
                        shape = RoundedCornerShape(
                            topStart = 18.dp,
                            topEnd = 18.dp,
                            bottomStart = if (msg.isUser) 18.dp else 4.dp,
                            bottomEnd = if (msg.isUser) 4.dp else 18.dp
                        ),
                        color = if (msg.isUser) Color(0xFF2563EB) else Color(0xFF161F33),
                        border = if (msg.isUser) null else BorderStroke(1.dp, Color(0xFF26334D)),
                        modifier = Modifier.widthIn(max = 305.dp)
                    ) {
                        Text(
                            text = msg.text,
                            color = Color.White,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }

        Surface(color = Color(0xFF0C1220), tonalElevation = 6.dp, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledIconButton(
                    onClick = onMicClick,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (isListening) Color(0xFFEF4444) else Color(0xFF1E293B)
                    ),
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(Icons.Default.Mic, contentDescription = "Voice", tint = Color(0xFF00E5FF))
                }

                OutlinedTextField(
                    value = prompt,
                    onValueChange = onPromptChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    placeholder = { Text("Ask $aiName anything...", color = Color(0xFF64748B), fontSize = 14.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF00E5FF),
                        unfocusedBorderColor = Color(0xFF334155),
                        focusedContainerColor = Color(0xFF111827),
                        unfocusedContainerColor = Color(0xFF111827)
                    )
                )

                FilledIconButton(
                    onClick = onSendClick,
                    enabled = prompt.isNotBlank() && !busy,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF00E5FF)),
                    modifier = Modifier.size(48.dp)
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color(0xFF070A12))
                    } else {
                        Icon(Icons.Default.Send, contentDescription = "Send", tint = Color(0xFF070A12))
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartHubPage(
    torchOn: Boolean,
    onToggleTorch: () -> Unit,
    onCommand: (String) -> Unit,
    onOpenWifi: () -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenDisplay: () -> Unit,
    onRaiseVolume: () -> Unit
) {
    val context = LocalContext.current
    var quickPhone by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Device Automation Hub", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Hands-free music, torch, sound profiles, alarms & calls", color = Color(0xFF94A3B8), fontSize = 13.sp)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Play Music", "Start Playlist", Icons.Default.PlayArrow, Modifier.weight(1f)) { onCommand("play music") }
            ControlTile("Next Song", "Skip Track", Icons.Default.SkipNext, Modifier.weight(1f)) { onCommand("next song") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Set Alarm", "7:00 AM", Icons.Default.Alarm, Modifier.weight(1f)) { onCommand("alarm 7:00") }
            ControlTile("Dismiss Alarm", "Turn Off", Icons.Default.AlarmOff, Modifier.weight(1f)) { onCommand("dismiss alarm") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile(
                if (torchOn) "Torch ON" else "Torch OFF",
                "Camera Flash",
                Icons.Default.FlashlightOn,
                Modifier.weight(1f),
                active = torchOn
            ) { onToggleTorch() }
            ControlTile("Briefing", "Time & Battery", Icons.Default.Summarize, Modifier.weight(1f)) { onCommand("morning briefing") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Silent Mode", "Mute Ringer", Icons.Default.NotificationsOff, Modifier.weight(1f)) { onCommand("silent") }
            ControlTile("Ring Mode", "Unmute Phone", Icons.Default.NotificationsActive, Modifier.weight(1f)) { onCommand("ring mode") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Wi-Fi", "Network Panel", Icons.Default.Wifi, Modifier.weight(1f)) { onOpenWifi() }
            ControlTile("Bluetooth", "Device Pairing", Icons.Default.Bluetooth, Modifier.weight(1f)) { onOpenBluetooth() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Brightness", "Display Panel", Icons.Default.Brightness6, Modifier.weight(1f)) { onOpenDisplay() }
            ControlTile("Volume Up", "Boost Media", Icons.Default.VolumeUp, Modifier.weight(1f)) { onRaiseVolume() }
        }

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF111827),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Quick Call & WhatsApp", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                OutlinedTextField(
                    value = quickPhone,
                    onValueChange = { quickPhone = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    placeholder = { Text("Enter number e.g. +923001234567", color = Color(0xFF64748B), fontSize = 13.sp) }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            val num = quickPhone.trim()
                            if (num.isNotEmpty()) context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB))
                    ) {
                        Icon(Icons.Default.Call, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Call")
                    }
                    Button(
                        onClick = {
                            val digits = quickPhone.filter { it.isDigit() }
                            if (digits.isNotEmpty()) context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me")))
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
                    ) {
                        Icon(Icons.Default.Chat, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("WhatsApp")
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (active) Color(0xFF1E3A5F) else Color(0xFF111827),
        border = BorderStroke(1.dp, if (active) Color(0xFF00E5FF) else Color(0xFF1E293B)),
        modifier = modifier
            .height(96.dp)
            .clickable { onClick() }
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(icon, contentDescription = title, tint = Color(0xFF00E5FF), modifier = Modifier.size(24.dp))
            Column {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(subtitle, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun MemoryVaultPage(
    memories: List<String>,
    newMemoryText: String,
    onNewMemoryChange: (String) -> Unit,
    onAddMemory: () -> Unit,
    onDeleteMemory: (String) -> Unit,
    onClearAll: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Personal Memory & Tasks", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Saves your preferences, habits & voice notes automatically", color = Color(0xFF94A3B8), fontSize = 13.sp)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = newMemoryText,
                onValueChange = onNewMemoryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = { Text("Add preference or task...", color = Color(0xFF64748B), fontSize = 13.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFF00E5FF),
                    unfocusedBorderColor = Color(0xFF334155)
                )
            )
            Button(
                onClick = onAddMemory,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                modifier = Modifier.height(54.dp)
            ) {
                Text("Save", color = Color(0xFF070A12), fontWeight = FontWeight.Bold)
            }
        }

        if (memories.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "No memories or tasks yet.\nSay 'I love strong coffee' or 'Note buy groceries' to save here.",
                    color = Color(0xFF64748B),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(memories) { item ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFF111827),
                        border = BorderStroke(1.dp, Color(0xFF1E293B))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.BookmarkAdded, null, tint = Color(0xFF10B981), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(text = item, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            IconButton(onClick = { onDeleteMemory(item) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = Color(0xFFF87171))
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = onClearAll,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, Color(0xFFEF4444))
            ) {
                Text("Clear All Memories", color = Color(0xFFF87171))
            }
        }
    }
}

@Composable
private fun SettingsPage(
    aiName: String,
    onAiNameChange: (String) -> Unit,
    userName: String,
    onUserNameChange: (String) -> Unit,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    hdFemaleVoice: Boolean,
    onHdFemaleVoiceChange: (Boolean) -> Unit,
    hdVoiceName: String,
    onHdVoiceNameChange: (String) -> Unit,
    offlineOnly: Boolean,
    onOfflineOnlyChange: (Boolean) -> Unit,
    onTestVoice: () -> Unit,
    onSave: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Settings & Voice Studio", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)

        SettingsCard("Assistant Identity") {
            Text("Assistant Name & Wake Word", color = Color(0xFF94A3B8), fontSize = 12.sp)
            OutlinedTextField(
                value = aiName,
                onValueChange = onAiNameChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp)
            )
            Text("Your Name", color = Color(0xFF94A3B8), fontSize = 12.sp)
            OutlinedTextField(
                value = userName,
                onValueChange = onUserNameChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("Enter your name") }
            )
        }

        SettingsCard("Natural Studio Female Voice") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("HD Human-Like Female Voice", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Crystal clear natural voice when API Key is active", color = Color(0xFF94A3B8), fontSize = 11.sp)
                }
                Switch(checked = hdFemaleVoice, onCheckedChange = onHdFemaleVoiceChange)
            }

            Text("Voice Personality", color = Color(0xFF94A3B8), fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("nova" to "Nova (Warm)", "shimmer" to "Shimmer (Soft)", "alloy" to "Alloy (Crisp)").forEach { (id, label) ->
                    FilterChip(
                        selected = hdVoiceName == id,
                        onClick = { onHdVoiceNameChange(id) },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }

            OutlinedButton(
                onClick = onTestVoice,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.VolumeUp, null, tint = Color(0xFF00E5FF))
                Spacer(Modifier.width(8.dp))
                Text("Preview Studio Voice", color = Color.White)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Prefer Offline Speech Input", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("
