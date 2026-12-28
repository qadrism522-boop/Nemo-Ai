package com.nemoai.assistant

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var speech: SpeechRecognizer? = null
    private var speechCallback: ((String) -> Unit)? = null
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            speak("جی ${getSharedPreferences("nemo", 0).getString("user_name", "صاحب")?.ifBlank { "صاحب" }}، میں سن رہا ہوں")
            startListening { text -> handleCommand(text) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        ContextCompat.registerReceiver(this, wakeReceiver, IntentFilter(WakeWordService.ACTION_WAKE), ContextCompat.RECEIVER_NOT_EXPORTED)
        setContent { NemoApp(::startListening, ::handleCommand, ::speak, ::startWake, ::stopWake, ::setPakistaniFemaleVoicePreference) }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            setPakistaniFemaleVoicePreference(getSharedPreferences("nemo", 0).getBoolean("female_voice_preferred", true))
        }
    }

    private fun setPakistaniFemaleVoicePreference(enabled: Boolean) {
        getSharedPreferences("nemo", 0).edit().putBoolean("female_voice_preferred", enabled).apply()
        val engine = tts ?: return
        runCatching {
            val voices = engine.voices.orEmpty()
            val urduVoices = voices.filter { it.locale.language.equals("ur", true) }
            val pakistaniVoices = urduVoices.filter { it.locale.country.equals("PK", true) }
            val candidates = if (pakistaniVoices.isNotEmpty()) pakistaniVoices else urduVoices
            val femaleNamed = candidates.firstOrNull {
                val identity = (it.name + " " + it.features.joinToString(" ")).lowercase(Locale.ROOT)
                identity.contains("female") || identity.contains("woman")
            }
            val selected = if (enabled) femaleNamed ?: candidates.firstOrNull() else candidates.firstOrNull()
            if (selected != null) engine.voice = selected else engine.language = Locale("ur", "PK")
            // A slightly softer, gentler delivery; the actual gender/accent depends on installed TTS voices.
            engine.setSpeechRate(if (enabled) 0.94f else 1.0f)
            engine.setPitch(if (enabled) 1.08f else 1.0f)
        }.onFailure { engine.language = Locale("ur", "PK") }
    }

    private fun speak(message: String) {
        runOnUiThread { tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "nemo-${System.currentTimeMillis()}") }
    }

    private fun startListening(onResult: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition is not available", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Please allow microphone permission first", Toast.LENGTH_LONG).show()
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
            override fun onError(error: Int) { Toast.makeText(this@MainActivity, "آواز واضح نہیں آئی، دوبارہ کوشش کریں", Toast.LENGTH_SHORT).show() }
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
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, prefsBooleanOffline())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "${getSharedPreferences("nemo", 0).getString("ai_name", "Nimo")} کو اپنا حکم بتائیں")
        }
        speech?.startListening(intent)
    }

    private fun prefsBooleanOffline(): Boolean = getSharedPreferences("nemo", 0).getBoolean("offline_only", true)

    private fun handleCommand(raw: String) {
        val command = raw.lowercase(Locale.ROOT)
        when {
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
                    runCatching { startActivity(i); speak("جی سر، الارم سیٹ کرنے کے لیے گھڑی کھول دی ہے") }
                        .onFailure { speak("معذرت، الارم ایپ دستیاب نہیں") }
                } else speak("براہ کرم وقت بتائیں، مثال کے طور پر صبح سات بجے")
            }
            command.contains("wifi") || command.contains("وائی فائی") -> {
                startActivity(Intent(Settings.Panel.ACTION_WIFI)); speak("وائی فائی کی سیٹنگ کھول دی ہے")
            }
            command.contains("bluetooth") || command.contains("بلوٹوتھ") -> {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); speak("بلوٹوتھ کی اجازت مانگی گئی ہے")
            }
            command.contains("flash") || command.contains("ٹارچ") || command.contains("flashlight") -> {
                speak("ٹارچ کنٹرول کے لیے نیچے ٹارچ بٹن استعمال کریں")
            }
            command.contains("volume") || command.contains("آواز") -> {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                speak("آواز بڑھا دی ہے")
            }
            command.contains("whatsapp") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    val digits = number.filter { it.isDigit() }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")))
                    speak("واٹس ایپ چیٹ کھول دی ہے، میسج بھیجنے سے پہلے تصدیق کر لیں")
                } else speak("براہ کرم نمبر بھی بتائیں یا کانٹیکٹ منتخب کریں")
            }
            command.contains("call") || command.contains("کال") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
                    speak("کال کرنے کے لیے ڈائلر کھول دیا ہے")
                } else speak("کال کے لیے رابطے کا نمبر بتائیں یا فون بک سے منتخب کریں")
            }
            command.contains("message") || command.contains("sms") || command.contains("میسج") -> {
                val number = Regex("""\+?\d{10,13}""").find(command)?.value
                if (number != null) startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")))
                else speak("SMS کے لیے نمبر بتائیں")
            }
            command.contains("youtube") -> {
                openApp("com.google.android.youtube")
            }
            command.contains("calculator") || command.contains("کیلکولیٹر") -> openApp("com.google.android.calculator")
            else -> speak("میں نے آپ کا حکم سنا ہے۔ مزید ذہین جواب کے لیے AI API key سیٹنگ میں شامل کریں۔")
        }
    }

    private fun openApp(packageName: String) {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) startActivity(launch) else speak("یہ ایپ فون میں انسٹال نہیں ہے")
    }

    private fun startWake() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val i = Intent(this, WakeWordService::class.java)
            ContextCompat.startForegroundService(this, i)
            speak("${getSharedPreferences("nemo", 0).getString("ai_name", "Nimo")} ویک موڈ شروع کیا جا رہا ہے")
        } else speak("پہلے مائیکروفون کی اجازت دیں")
    }

    private fun stopWake() {
        stopService(Intent(this, WakeWordService::class.java))
        speak("ویک موڈ بند کر دیا ہے")
    }

    override fun onDestroy() {
        unregisterReceiver(wakeReceiver)
        speech?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NemoApp(
    listen: ((String) -> Unit) -> Unit,
    command: (String) -> Unit,
    speak: (String) -> Unit,
    startWake: () -> Unit,
    stopWake: () -> Unit,
    setFemaleVoicePreference: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val activity = context as Activity
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("nemo", 0) }
    var prompt by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("السلام علیکم! میں ${prefs.getString("ai_name", "Nimo") ?: "Nimo"} ہوں۔ آپ کا حکم؟") }
    var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
    var aiName by remember { mutableStateOf(prefs.getString("ai_name", "Nimo") ?: "Nimo") }
    var userName by remember { mutableStateOf(prefs.getString("user_name", "") ?: "") }
    var showSettings by remember { mutableStateOf(false) }
    var wakeOn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var offlineOnly by remember { mutableStateOf(prefs.getBoolean("offline_only", true)) }
    var femaleVoicePreferred by remember { mutableStateOf(prefs.getBoolean("female_voice_preferred", true)) }
    var wakeOnLaunch by remember { mutableStateOf(prefs.getBoolean("wake_on_launch", false)) }
    var voiceProfileReady by remember { mutableStateOf(prefs.getBoolean("voice_profile_ready", false)) }
    var torchOn by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(listOf("${prefs.getString("ai_name", "Nimo") ?: "Nimo"}: السلام علیکم!")) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) speak("مائیکروفون کی اجازت مل گئی")
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFFB69CFF), secondary = Color(0xFF8D72E8),
        background = Color(0xFF0B0914), surface = Color(0xFF171326)
    )) {
        Scaffold(containerColor = Color(0xFF090719), topBar = {
            TopAppBar(
                title = { Column { Text("NEMO AI", fontWeight = FontWeight.Black, letterSpacing = 3.sp); Text("Your personal voice assistant", fontSize = 11.sp, color = Color.LightGray) } },
                actions = { IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Settings", tint = Color.White) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF171326), titleContentColor = Color.White)
            )
        }) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                contentPadding = PaddingValues(vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    Card(shape = RoundedCornerShape(30.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1B1640)), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(132.dp).background(Brush.linearGradient(listOf(Color(0xFF00D8FF), Color(0xFF8D36FF), Color(0xFF34205F))), RoundedCornerShape(70.dp)), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.GraphicEq, null, tint = Color.White, modifier = Modifier.size(62.dp))
                            }
                            Spacer(Modifier.height(12.dp))
                            Text("Hello, I'm $aiName", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                            Text("اردو، رومن اردو اور انگلش میں بات کریں", color = Color.LightGray, fontSize = 13.sp)
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                                } else listen { heard -> prompt = heard; command(heard); history = history + "You: $heard" }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Mic, null); Spacer(Modifier.width(8.dp)); Text("TAP TO TALK")
                            }
                            OutlinedButton(onClick = {
                                if (!wakeOn) {
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                                        permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                                    else { startWake(); wakeOn = true }
                                } else { stopWake(); wakeOn = false }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Icon(if (wakeOn) Icons.Default.MicOff else Icons.Default.RecordVoiceOver, null)
                                Spacer(Modifier.width(8.dp)); Text(if (wakeOn) "STOP NIMO WAKE MODE" else "ENABLE NIMO WAKE WORD")
                            }
                            Text(if (wakeOn) "Wake listener active (experimental)" else "Wake word: $aiName", color = Color(0xFFB9A8E8), fontSize = 12.sp)
                        }
                    }
                }
                item { Text("QUICK CONTROLS", color = Color.White, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp) }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            QuickButton("Alarm", Icons.Default.Alarm, Modifier.weight(1f)) { command("alarm 7:00") }
                            QuickButton("Wi-Fi", Icons.Default.Wifi, Modifier.weight(1f)) { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
                            QuickButton("Bluetooth", Icons.Default.Bluetooth, Modifier.weight(1f)) { context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            QuickButton("Torch", Icons.Default.FlashlightOn, Modifier.weight(1f)) {
                                runCatching {
                                    val cm = context.getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                                    val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                                    if (id != null) { torchOn = !torchOn; cm.setTorchMode(id, torchOn) }
                                }.onFailure { Toast.makeText(context, "Flashlight unavailable", Toast.LENGTH_SHORT).show() }
                            }
                            QuickButton("Brightness", Icons.Default.Brightness6, Modifier.weight(1f)) { context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS)) }
                            QuickButton("Volume", Icons.Default.VolumeUp, Modifier.weight(1f)) {
                                val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
                                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                            }
                        }
                    }
                }
                item { Text("ASK $aiName", color = Color.White, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp) }
                item {
                    OutlinedTextField(value = prompt, onValueChange = { prompt = it }, modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("مثلاً: مجھے موسم بتاؤ یا صبح 6 بجے الارم لگاؤ") },
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedBorderColor = Color(0xFF9C82E8), unfocusedBorderColor = Color.Gray))
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        val q = prompt.trim()
                        if (q.isNotEmpty()) {
                            history = history + "You: $q"
                            if (looksLikeDeviceCommand(q)) { command(q); answer = "آپ کا حکم پراسیس کیا جا رہا ہے۔" }
                            else if (apiKey.isNotBlank()) {
                                busy = true
                                scope.launch {
                                    answer = askAI(apiKey, q, aiName, userName)
                                    history = history + "$aiName: $answer"
                                    speak(answer)
                                    busy = false
                                }
                            } else { answer = "AI چیٹ کے لیے Settings میں اپنی OpenAI API key شامل کریں۔ فون کے مقامی کمانڈز بغیر API key کے بھی چلتے ہیں۔"; speak(answer) }
                        }
                    }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Send, null)
                        Spacer(Modifier.width(8.dp)); Text(if (busy) "THINKING..." else "SEND TO $aiName")
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF171326)), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text("${aiName.uppercase(Locale.ROOT)} REPLY", color = Color(0xFFB9A8E8), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Spacer(Modifier.height(6.dp)); Text(answer, color = Color.White)
                        }
                    }
                }
                item { Text("RECENT ACTIVITY", color = Color.White, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp) }
                items(history.takeLast(8).reversed()) { line ->
                    Text(line, color = Color.LightGray, modifier = Modifier.fillMaxWidth().background(Color(0xFF171326), RoundedCornerShape(12.dp)).padding(12.dp), fontSize = 13.sp)
                }
                item {
                    Text("Privacy: microphone wake mode stays active only while its foreground notification is running. Android may stop it due to battery or system restrictions.", color = Color.Gray, fontSize = 11.sp)
                }
            }
        }

        if (showSettings) {
            Dialog(
                onDismissRequest = { showSettings = false },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color(0xFF090719), Color(0xFF171039), Color(0xFF090719)))
                    ).statusBarsPadding().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        IconButton(onClick = { showSettings = false }) { Icon(Icons.Default.ArrowBack, "Back", tint = Color.White) }
                        Column(Modifier.weight(1f)) {
                            Text("NEMO AI", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black, letterSpacing = 2.sp)
                            Text("Personal control center", color = Color(0xFFB8A8F0), fontSize = 11.sp)
                        }
                        Icon(Icons.Default.Settings, null, tint = Color(0xFFB58CFF), modifier = Modifier.size(26.dp))
                    }
                    Spacer(Modifier.height(14.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.Transparent)
                    ) {
                        Box(Modifier.background(Brush.horizontalGradient(listOf(Color(0xFF5124A8), Color(0xFF182D78)))).padding(18.dp)) {
                            Column {
                                Text("YOUR ASSISTANT, YOUR RULES", color = Color.White, fontSize = 11.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(5.dp))
                                Text("Personalize Nemo", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                                Text("Names, voice, privacy and AI connection", color = Color(0xFFE2DAFF), fontSize = 12.sp)
                            }
                        }
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        SettingsSection("PERSONALIZATION", "Set how Nemo talks to you", Icons.Default.Person) {
                            SettingsFieldLabel("AI NAME / WAKE WORD")
                            OutlinedTextField(value = aiName, onValueChange = { aiName = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Nimo, Jarvis...") })
                            SettingsFieldLabel("YOUR NAME")
                            OutlinedTextField(value = userName, onValueChange = { userName = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Sadaqat Ali Qadri") })
                            Text("Nemo will use this name naturally when replying.", color = Color(0xFFAAA2C5), fontSize = 11.sp)
                        }
                        SettingsSection("VOICE & WAKE", "Pakistani Urdu voice and listening preferences", Icons.Default.Mic) {
                            SettingsSwitchRow("Pakistani female voice (preferred)", "Prefers a soft feminine Urdu voice if your phone's installed Text-to-Speech engine provides one. Voice availability varies by device.", femaleVoicePreferred) { femaleVoicePreferred = it }
                            OutlinedButton(onClick = { speak("السلام علیکم ${userName.ifBlank { "صاحب" }}! جی بتائیے، میں آپ کی کیا مدد کر سکتی ہوں؟") }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.VolumeUp, null); Spacer(Modifier.width(8.dp)); Text("TEST NEMO'S VOICE")
                            }
                            HorizontalDivider(color = Color(0xFF393052))
                            SettingsSwitchRow("Prefer offline speech", "Uses on-device recognition only when the phone's speech service supports it.", offlineOnly) { offlineOnly = it }
                            HorizontalDivider(color = Color(0xFF393052))
                            SettingsSwitchRow("Start wake listener on launch", "Android may limit background microphone access.", wakeOnLaunch) { wakeOnLaunch = it }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Wake phrase", color = Color.White, fontWeight = FontWeight.SemiBold)
                                    Text("Currently: ${aiName.ifBlank { "Nimo" }}", color = Color(0xFFBBAAFF), fontSize = 12.sp)
                                }
                                Icon(Icons.Default.RecordVoiceOver, null, tint = Color(0xFF9B7BFF))
                            }
                        }
                        SettingsSection("OWNER VOICE SECURITY", "Offline speaker verification", Icons.Default.Security) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Lock, null, tint = Color(0xFFFFC66D), modifier = Modifier.size(28.dp))
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text("Owner-only voice unlock", color = Color.White, fontWeight = FontWeight.Bold)
                                    Text("Not yet active in this build", color = Color(0xFFFFC66D), fontSize = 12.sp)
                                }
                            }
                            Text("This project currently detects the wake phrase; it does not yet verify the speaker's identity. Do not rely on it as a security lock. A tested on-device speaker-verification model and model files are still required.", color = Color(0xFFC9C2DC), fontSize = 11.sp)
                            Text("Your voice data is not uploaded by this prototype.", color = Color(0xFF83E6C2), fontSize = 11.sp)
                        }
                        SettingsSection("AI CONNECTION", "Optional advanced cloud chat", Icons.Default.AutoAwesome) {
                            SettingsFieldLabel("OPENAI API KEY")
                            OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), placeholder = { Text("Paste your API key") })
                            Text("Cloud AI requires internet and your own API key. Device shortcuts work without it.", color = Color(0xFFAAA2C5), fontSize = 11.sp)
                        }
                        SettingsSection("APP, PERMISSIONS & PRIVACY", "About this installation", Icons.Default.Shield) {
                            Text("Microphone permission is needed for voice features. The wake listener shows an ongoing Android notification. Calls and messages open the phone's confirmation screen.", color = Color(0xFFC9C2DC), fontSize = 11.sp)
                            Text("Android 8.0+ • Universal Android project target", color = Color(0xFFBBAAFF), fontSize = 11.sp)
                            Text("Developer: Sadaqat Ali Qadri", color = Color(0xFF8E86A7), fontSize = 9.sp)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val safeAiName = aiName.trim().ifBlank { "Nimo" }
                            aiName = safeAiName
                            prefs.edit().putString("api_key", apiKey.trim()).putString("ai_name", safeAiName)
                                .putString("user_name", userName.trim()).putBoolean("offline_only", offlineOnly)
                                .putBoolean("female_voice_preferred", femaleVoicePreferred)
                                .putBoolean("wake_on_launch", wakeOnLaunch).apply()
                            setFemaleVoicePreference(femaleVoicePreferred)
                            showSettings = false
                        },
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF713BDF))
                    ) { Icon(Icons.Default.Save, null); Spacer(Modifier.width(8.dp)); Text("SAVE ALL SETTINGS", fontWeight = FontWeight.Bold, letterSpacing = 1.sp) }
                    Text("Nemo AI  •  Developer: Sadaqat Ali Qadri", modifier = Modifier.fillMaxWidth().padding(top = 7.dp), color = Color(0xFF77718D), fontSize = 8.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF17132F)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF40316C))
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(38.dp).background(Color(0xFF30205C), RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = Color(0xFFB99BFF))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                    Text(subtitle, color = Color(0xFFAAA2C5), fontSize = 10.sp)
                }
            }
            content()
        }
    }
}

@Composable
private fun SettingsFieldLabel(text: String) {
    Text(text, color = Color(0xFFBDAAFF), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
}

@Composable
private fun SettingsSwitchRow(title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(subtitle, color = Color(0xFFAAA2C5), fontSize = 10.sp)
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun QuickButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier, action: () -> Unit) {
    FilledTonalButton(onClick = action, modifier = modifier.height(66.dp), shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null); Text(label, fontSize = 11.sp)
        }
    }
}

private fun looksLikeDeviceCommand(q: String): Boolean {
    val s = q.lowercase()
    return listOf("alarm", "الارم", "wifi", "وائی فائی", "bluetooth", "بلوٹوتھ", "call", "کال", "whatsapp", "واٹس ایپ", "sms", "میسج", "youtube", "calculator", "flashlight", "ٹارچ").any { s.contains(it) }
}

private suspend fun askAI(apiKey: String, prompt: String, aiName: String, userName: String): String = withContext(Dispatchers.IO) {
    try {
        val client = OkHttpClient.Builder().callTimeout(35, TimeUnit.SECONDS).build()
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "You are $aiName, a helpful Urdu and English personal assistant. The mobile user's name is ${userName.ifBlank { "not provided" }}. Address the user naturally by this name when appropriate, without overusing it. Reply in the user's language. Never claim to have performed a phone action unless the Android app actually did it."))
            .put(JSONObject().put("role", "user").put("content", prompt))
        val body = JSONObject().put("model", "gpt-4o-mini").put("messages", messages).toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url("https://api.openai.com/v1/chat/completions")
            .header("Authorization", "Bearer $apiKey").post(body).build()
        client.newCall(request).execute().use { response ->
            val data = JSONObject(response.body?.string().orEmpty())
            if (!response.isSuccessful) "AI service error (${response.code}). API key یا اکاؤنٹ چیک کریں۔"
            else data.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        }
    } catch (e: Exception) {
        "AI سے رابطہ نہیں ہو سکا: ${e.localizedMessage ?: "network error"}"
    }
}
