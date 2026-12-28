package com.nemoai.assistant

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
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
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ChatMessage(val text: String, val isUser: Boolean, val time: String = "")

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var speech: SpeechRecognizer? = null
    private var speechCallback: ((String) -> Unit)? = null
    private val ioScope = CoroutineScope(Dispatchers.Main)

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val name = getSharedPreferences("nemo", 0).getString("user_name", "")?.trim().orEmpty()
            val greeting = if (name.isNotEmpty()) "جی $name، میں سن رہی ہوں" else "جی فرمائیے، میں سن رہی ہوں"
            speakSmart(greeting)
            startListening { text -> handleCommand(text) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                refreshOfflineVoice = ::configureOfflineFemaleVoice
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
            val urduVoices = voices.filter { it.locale.language.equals("ur", true) }
            val femaleUrdu = urduVoices.firstOrNull {
                val tag = (it.name + " " + it.features.joinToString(" ")).lowercase(Locale.ROOT)
                tag.contains("female") || tag.contains("woman") || tag.contains("f00") || tag.contains("ur-pk-x-urm")
            }
            val selected = femaleUrdu ?: urduVoices.firstOrNull()
            if (selected != null) {
                engine.voice = selected
            } else {
                engine.language = Locale("ur", "PK")
            }
            engine.setSpeechRate(0.96f)
            engine.setPitch(1.12f)
        }.onFailure {
            engine.language = Locale("ur", "PK")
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
                Toast.makeText(this@MainActivity, "آواز واضح نہیں آئی، دوبارہ بولیں", Toast.LENGTH_SHORT).show()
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
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, getSharedPreferences("nemo", 0).getBoolean("offline_only", false))
        }
        speech?.startListening(intent)
    }

    private fun handleCommand(raw: String): String {
        val prefs = getSharedPreferences("nemo", 0)
        val savedNote = extractAndSavePersonalMemory(prefs, raw)
        val command = raw.lowercase(Locale.ROOT)
        return when {
            command.contains("alarm") || command.contains("الارم") -> {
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
                    "جی بالکل، میں نے الارم سیٹ کرنے کے لیے گھڑی کھول دی ہے۔"
                } else {
                    "براہ کرم وقت بھی بتائیں، جیسے صبح 7 بجے کا الارم۔"
                }
            }
            command.contains("wifi") || command.contains("وائی فائی") -> {
                startActivity(Intent(Settings.Panel.ACTION_WIFI))
                "وائی فائی کی سیٹنگز کھول دی ہیں۔"
            }
            command.contains("bluetooth") || command.contains("بلوٹوتھ") -> {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                "بلوٹوتھ آن کرنے کی درخواست بھیج دی ہے۔"
            }
            command.contains("volume") || command.contains("آواز") -> {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "فون کی آواز بڑھا دی ہے۔"
            }
            command.contains("whatsapp") || command.contains("واٹس ایپ") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    val digits = number.filter { it.isDigit() }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me")))
                    "واٹس ایپ چیٹ کھول دی ہے۔"
                } else {
                    "واٹس ایپ کے لیے نمبر بھی بتائیں۔"
                }
            }
            command.contains("call") || command.contains("کال") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
                    "ڈائلر کھول دیا ہے۔"
                } else {
                    "کال کرنے کے لیے نمبر بتائیں۔"
                }
            }
            command.contains("youtube") -> {
                openApp("com.google.android.youtube")
                "یوٹیوب کھول رہی ہوں۔"
            }
            command.contains("calculator") || command.contains("کیلکولیٹر") -> {
                openApp("com.google.android.calculator")
                "کیلکولیٹر کھول دیا ہے۔"
            }
            isMemoryRecallQuery(command) -> {
                val memories = loadMemories(prefs)
                if (memories.isEmpty()) "ابھی تک آپ نے مجھے اپنی کوئی خاص پسند یا ناپسند نہیں بتائی۔"
                else "مجھے آپ کے بارے میں یہ باتیں یاد ہیں:\n• " + memories.joinToString("\n• ")
            }
            savedNote != null -> "جی بالکل! میں نے یہ بات ہمیشہ کے لیے یاد رکھ لی ہے:\n\"$savedNote\""
            else -> "AI سے تفصیلی اور قدرتی گفتگو کے لیے Settings میں اپنی OpenAI API Key شامل کریں۔"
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
            speakSmart("ویک موڈ آن کر دیا ہے")
        } else {
            speakSmart("پہلے مائیکروفون کی اجازت دیں")
        }
    }

    private fun stopWake() {
        stopService(Intent(this, WakeWordService::class.java))
        speakSmart("ویک موڈ بند کر دیا ہے")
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
    refreshOfflineVoice: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("nemo", 0) }
    val chatListState = rememberLazyListState()

    var selectedTab by remember { mutableIntStateOf(0) }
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

    var messages by remember {
        mutableStateOf(
            listOf(
                ChatMessage(
                    text = "السلام علیکم! میں $aiName ہوں۔ آپ مجھ سے اردو یا انگلش میں بات کر سکتے ہیں، میں آپ کی ہر پسند اور ناپسند یاد رکھوں گی۔",
                    isUser = false
                )
            )
        )
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            speak("مائیکروفون کی اجازت مل گئی ہے")
        }
    }

    fun sendUserMessage(rawInput: String) {
        val text = rawInput.trim()
        if (text.isEmpty() || busy) return
        prompt = ""
        messages = messages + ChatMessage(text, isUser = true)
        extractAndSavePersonalMemory(prefs, text)
        memories = loadMemories(prefs)
        userName = prefs.getString("user_name", userName) ?: userName

        scope.launch {
            chatListState.animateScrollToItem(messages.size - 1)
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

    val bgDark = Color(0xFF070B14)
    val cardDark = Color(0xFF111827)
    val accentCyan = Color(0xFF00E5FF)
    val accentViolet = Color(0xFF8B5CF6)

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = accentCyan,
            secondary = accentViolet,
            background = bgDark,
            surface = cardDark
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
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(accentCyan, accentViolet))),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(aiName.uppercase(Locale.ROOT), fontWeight = FontWeight.Bold, fontSize = 17.sp, letterSpacing = 1.5.sp)
                                Text(
                                    if (apiKey.isNotBlank()) "HD Female Voice • Online AI" else "Device Mode • ${memories.size} Memories",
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
                                contentDescription = "Wake Mode",
                                tint = if (wakeOn) accentCyan else Color(0xFF94A3B8)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0B1120), titleContentColor = Color.White)
                )
            },
            bottomBar = {
                NavigationBar(containerColor = Color(0xFF0B1120), tonalElevation = 8.dp) {
                    val navItems = listOf(
                        Triple("Assistant", Icons.Default.ChatBubble, 0),
                        Triple("Controls", Icons.Default.GridView, 1),
                        Triple("Memory", Icons.Default.Psychology, 2),
                        Triple("Settings", Icons.Default.Settings, 3)
                    )
                    navItems.forEach { (label, icon, index) ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = {
                                if (index == 2) memories = loadMemories(prefs)
                                selectedTab = index
                            },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label, fontSize = 11.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Color(0xFF070B14),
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
                    .background(Brush.verticalGradient(listOf(Color(0xFF070B14), Color(0xFF0D1426))))
            ) {
                when (selectedTab) {
                    0 -> ChatHomeScreen(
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
                                    sendUserMessage(heard)
                                }
                            }
                        },
                        onSendClick = { sendUserMessage(prompt) }
                    )

                    1 -> ControlsScreen(
                        torchOn = torchOn,
                        onToggleTorch = {
                            runCatching {
                                val cm = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                                val id = cm.cameraIdList.firstOrNull {
                                    cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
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

                    2 -> MemoryScreen(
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

                    3 -> SettingsScreen(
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
                            val testLine = "السلام علیکم ${userName.ifBlank { "جناب" }}! میری آواز اب بالکل صاف اور قدرتی ہے۔ بتائیے میں آپ کی کیا مدد کر سکتی ہوں؟"
                            speak(testLine)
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
                            Toast.makeText(context, "Settings Saved Successfully", Toast.LENGTH_SHORT).show()
                            selectedTab = 0
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatHomeScreen(
    aiName: String,
    messages: List<ChatMessage>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    prompt: String,
    onPromptChange: (String) -> Unit,
    busy: Boolean,
    isListening: Boolean,
    onMicClick: () -> Unit,
    onSendClick: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "orb")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    Column(modifier = Modifier.fillMaxSize()) {
        // Complete Unclipped Glowing Orb Header
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp, bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .scale(if (isListening || busy) pulse else 1f)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(Color(0xFF00E5FF), Color(0xFF7C3AED), Color(0xFF1E1B4B))
                        )
                    )
                    .border(2.dp, Color(0x6600E5FF), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isListening) Icons.Default.Mic else Icons.Default.GraphicEq,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(42.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (isListening) "Listening..." else if (busy) "$aiName is thinking..." else "Hello, I'm $aiName",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        // Chat Messages List with Proper RTL for Urdu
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
                val isUrdu = containsUrdu(msg.text)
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
                        modifier = Modifier.widthIn(max = 310.dp)
                    ) {
                        CompositionLocalProvider(
                            LocalLayoutDirection provides if (isUrdu) LayoutDirection.Rtl else LayoutDirection.Ltr
                        ) {
                            Text(
                                text = msg.text,
                                color = Color.White,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                                textAlign = if (isUrdu) TextAlign.Right else TextAlign.Left,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }
        }

        // Bottom Fixed Professional Input Bar
        Surface(
            color = Color(0xFF0B1120),
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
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
                    Icon(Icons.Default.Mic, contentDescription = "Voice Input", tint = Color(0xFF00E5FF))
                }

                val inputIsUrdu = containsUrdu(prompt)
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (inputIsUrdu) LayoutDirection.Rtl else LayoutDirection.Ltr
                ) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = onPromptChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        shape = RoundedCornerShape(24.dp),
                        placeholder = {
                            Text("Message $aiName...", color = Color(0xFF64748B), fontSize = 14.sp)
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF00E5FF),
                            unfocusedBorderColor = Color(0xFF334155),
                            focusedContainerColor = Color(0xFF111827),
                            unfocusedContainerColor = Color(0xFF111827)
                        )
                    )
                }

                FilledIconButton(
                    onClick = onSendClick,
                    enabled = prompt.isNotBlank() && !busy,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF00E5FF)),
                    modifier = Modifier.size(48.dp)
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color(0xFF070B14))
                    } else {
                        Icon(Icons.Default.Send, contentDescription = "Send", tint = Color(0xFF070B14))
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlsScreen(
    torchOn: Boolean,
    onToggleTorch: () -> Unit,
    onCommand: (String) -> Unit,
    onOpenWifi: () -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenDisplay: () -> Unit,
    onRaiseVolume: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Device Quick Controls", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Instant shortcuts for phone tools & apps", color = Color(0xFF94A3B8), fontSize = 13.sp)
        Spacer(Modifier.height(4.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Set Alarm", "7:00 AM", Icons.Default.Alarm, Modifier.weight(1f)) { onCommand("alarm 7:00") }
            ControlTile("Wi-Fi", "Network Panel", Icons.Default.Wifi, Modifier.weight(1f)) { onOpenWifi() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Bluetooth", "Pair Devices", Icons.Default.Bluetooth, Modifier.weight(1f)) { onOpenBluetooth() }
            ControlTile(
                if (torchOn) "Torch ON" else "Torch OFF",
                "Flashlight",
                Icons.Default.FlashlightOn,
                Modifier.weight(1f),
                active = torchOn
            ) { onToggleTorch() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("Brightness", "Screen Settings", Icons.Default.Brightness6, Modifier.weight(1f)) { onOpenDisplay() }
            ControlTile("Volume Up", "Media Audio", Icons.Default.VolumeUp, Modifier.weight(1f)) { onRaiseVolume() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControlTile("YouTube", "Open App", Icons.Default.PlayCircleFilled, Modifier.weight(1f)) { onCommand("youtube") }
            ControlTile("Calculator", "Open App", Icons.Default.Calculate, Modifier.weight(1f)) { onCommand("calculator") }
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
            .height(104.dp)
            .clickable { onClick() }
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Icon(icon, contentDescription = title, tint = Color(0xFF00E5FF), modifier = Modifier.size(26.dp))
            Column {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(subtitle, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun MemoryScreen(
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
        Text("Personal Memory", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Saved likes, dislikes & habits for this device", color = Color(0xFF94A3B8), fontSize = 13.sp)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = newMemoryText,
                onValueChange = onNewMemoryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = { Text("Add a preference or fact...", color = Color(0xFF64748B)) },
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
                Text("Add", color = Color(0xFF070B14), fontWeight = FontWeight.Bold)
            }
        }

        if (memories.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No memories saved yet. Tell Nimo what you like or dislike!", color = Color(0xFF64748B), fontSize = 13.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(memories) { item ->
                    val rtl = containsUrdu(item)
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
                            CompositionLocalProvider(
                                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                            ) {
                                Text(
                                    text = item,
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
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
private fun SettingsScreen(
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
        Text("Assistant Settings", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)

        // Card 1: Identity
        SettingsCard("Assistant Identity") {
            Text("Assistant Name / Wake Word", color = Color(0xFF94A3B8), fontSize = 12.sp)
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

        // Card 2: Natural Female Voice
        SettingsCard("Natural Female Voice (HD)") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Enable Studio Female Voice", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Uses natural human-like female voice when API key is set", color = Color(0xFF94A3B8), fontSize = 11.sp)
                }
                Switch(checked = hdFemaleVoice, onCheckedChange = onHdFemaleVoiceChange)
            }

            Text("Select Female Voice Tone", color = Color(0xFF94A3B8), fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("nova" to "Nova (Warm)", "shimmer" to "Shimmer (Soft)", "alloy" to "Alloy (Clear)").forEach { (id, label) ->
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
                Text("Test Female Voice", color = Color.White)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Offline Speech Recognition", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Prefer on-device voice recognition", color = Color(0xFF94A3B8), fontSize = 11.sp)
                }
                Switch(checked = offlineOnly, onCheckedChange = onOfflineOnlyChange)
            }
        }

        // Card 3: API Connection
        SettingsCard("AI Brain & Voice Connection") {
            Text("OpenAI API Key", color = Color(0xFF94A3B8), fontSize = 12.sp)
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("sk-...") }
            )
            Text("Powers both intelligent Urdu/English chat and natural HD female voice.", color = Color(0xFF94A3B8), fontSize = 11.sp)
        }

        Button(
            onClick = onSave,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
        ) {
            Icon(Icons.Default.Check, null, tint = Color(0xFF070B14))
            Spacer(Modifier.width(8.dp))
            Text("Save Settings", color = Color(0xFF070B14), fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF111827),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            content()
        }
    }
}

private fun containsUrdu(text: String): Boolean {
    return text.any { it in '\u0600'..'\u06FF' }
}

private fun loadMemories(prefs: SharedPreferences): List<String> {
    val raw = prefs.getString("user_memories_json", "[]") ?: "[]"
    return runCatching {
        val arr = JSONArray(raw)
        List(arr.length()) { idx -> arr.getString(idx) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}

private fun addMemoryItem(prefs: SharedPreferences, item: String) {
    val clean = item.trim()
    if (clean.isBlank()) return
    val current = loadMemories(prefs).toMutableList()
    if (current.none { it.equals(clean, ignoreCase = true) }) {
        current.add(clean)
        val trimmed = if (current.size > 60) current.takeLast(60) else current
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit().putString("user_memories_json", arr.toString()).apply()
    }
}

private fun removeMemoryItem(prefs: SharedPreferences, item: String) {
    val current = loadMemories(prefs).filterNot { it == item }
    val arr = JSONArray()
    current.forEach { arr.put(it) }
    prefs.edit().putString("user_memories_json", arr.toString()).apply()
}

private fun isMemoryRecallQuery(lower: String): Boolean {
    val patterns = listOf(
        "یاد ہے", "یادداشت", "میری پسند", "میری ناپسند", "میرے بارے میں",
        "meri pasand", "meri napasand", "mere bare mein", "kya yaad hai",
        "what do you know about me", "my likes", "my dislikes", "remember about me"
    )
    return patterns.any { lower.contains(it) }
}

private fun extractAndSavePersonalMemory(prefs: SharedPreferences, raw: String): String? {
    val text = raw.trim()
    if (text.length < 4 || text.endsWith("?") || text.endsWith("؟")) return null
    val lower = text.lowercase(Locale.ROOT)
    if (isMemoryRecallQuery(lower)) return null

    val nameMatch = Regex("""(?:میرا نام|mera naam|my name is)\s+([a-zA-Z\u0600-\u06FF\s]{2,28})""", RegexOption.IGNORE_CASE).find(text)
    if (nameMatch != null) {
        val detectedName = nameMatch.groupValues[1].replace(Regex("""(ہے|hai|is)$""", RegexOption.IGNORE_CASE), "").trim()
        if (detectedName.length in 2..25) {
            prefs.edit().putString("user_name", detectedName).apply()
        }
    }

    val personalTriggers = listOf(
        "پسند", "ناپسند", "اچھا لگتا", "اچھی لگتی", "اچھے لگتے", "برا لگتا", "بری لگتی",
        "نفرت", "شوق", "عادت", "میرا نام", "میرا کام", "میرا پیشہ", "میری عمر", "میں رہتا", "میں رہتی",
        "یاد رکھنا", "یاد رکھو", "یاد رکھیں",
        "pasand", "napasand", "acha lagta", "achi lagti", "bura lagta", "nafrat", "shauq", "aadat",
        "mera naam", "mera kaam", "yaad rakhna", "yaad rakho",
        "i like", "i love", "i hate", "i dislike", "my favorite", "my favourite", "remember that", "my name is", "i am a ", "i work as"
    )

    return if (personalTriggers.any { lower.contains(it) }) {
        addMemoryItem(prefs, text)
        text
    } else null
}

private fun looksLikeDeviceCommand(q: String): Boolean {
    val s = q.lowercase()
    return listOf("alarm", "الارم", "wifi", "وائی فائی", "bluetooth", "بلوٹوتھ", "call", "کال", "whatsapp", "واٹس ایپ", "sms", "میسج", "youtube", "calculator").any { s.contains(it) }
}

private suspend fun askAI(
    apiKey: String,
    prompt: String,
    aiName: String,
    userName: String,
    memories: List<String>,
    recentChat: List<ChatMessage>
): String = withContext(Dispatchers.IO) {
    try {
        val client = OkHttpClient.Builder().callTimeout(35, TimeUnit.SECONDS).build()
        val memoryBlock = if (memories.isEmpty()) {
            "No personal likes/dislikes saved yet."
        } else {
            "Saved facts, likes, dislikes & habits of this user:\n- " + memories.joinToString("\n- ")
        }
        val systemPrompt = """
            You are $aiName, a warm, polite, intelligent female personal assistant speaking natural Urdu and English.
            The user's name is ${userName.ifBlank { "not provided" }}.
            $memoryBlock
            Use feminine Urdu grammar for yourself (e.g., میں کر رہی ہوں، میں بتاتی ہوں).
            Always remember and naturally apply the user's saved likes and dislikes.
            Reply in the same script/language the user used (Urdu script, Roman Urdu, or English). Keep replies concise and natural for voice conversation.
        """.trimIndent()

        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        recentChat.forEach { msg ->
            messages.put(JSONObject().put("role", if (msg.isUser) "user" else "assistant").put("content", msg.text))
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))

        val body = JSONObject().put("model", "gpt-4o-mini").put("messages", messages).toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url("https://openai.com")
            .header("Authorization", "Bearer $apiKey").post(body).build()
        client.newCall(request).execute().use { response ->
            val data = JSONObject(response.body?.string().orEmpty())
            if (!response.isSuccessful) "AI سروس میں مسئلہ ہے (${response.code})۔ براہ کرم Settings میں API Key چیک کریں۔"
            else data.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        }
    } catch (e: Exception) {
        "انٹرنیٹ یا AI سے رابطہ نہیں ہو سکا: ${e.localizedMessage ?: "network error"}"
    }
}
