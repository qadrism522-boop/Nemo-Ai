package com.nemoai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import java.util.Locale

class WakeWordService : Service() {
    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var active = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("${getSharedPreferences("nemo", 0).getString("ai_name", "Nimo")} wake word is active")
            .setContentText("Say “${getSharedPreferences("nemo", 0).getString("ai_name", "Nimo")}" to wake your assistant. Experimental.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIFICATION_ID, notification)
        active = true
        beginRecognition()
        return START_NOT_STICKY
    }

    private fun beginRecognition() {
        if (!active || !SpeechRecognizer.isRecognitionAvailable(this)) return
        handler.post {
            runCatching {
                recognizer?.destroy()
                recognizer = SpeechRecognizer.createSpeechRecognizer(this)
                recognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) { if (active) handler.postDelayed({ beginRecognition() }, 900) }
                    override fun onResults(results: Bundle?) {
                        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        val wakeName = getSharedPreferences("nemo", 0).getString("ai_name", "Nimo")?.trim().orEmpty().ifBlank { "Nimo" }
                        val normalizedHeard = heard.lowercase(Locale.ROOT).replace(" ", "")
                        val normalizedWakeName = wakeName.lowercase(Locale.ROOT).replace(" ", "")
                        if (normalizedHeard.contains(normalizedWakeName) || (wakeName.equals("Nimo", true) && heard.contains("نیمو"))) {
                            sendBroadcast(Intent(ACTION_WAKE).setPackage(packageName))
                            handler.postDelayed({ beginRecognition() }, 1800)
                        } else if (active) handler.postDelayed({ beginRecognition() }, 500)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, getSharedPreferences("nemo", 0).getBoolean("offline_only", true))
                }
                recognizer?.startListening(intent)
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Custom AI Wake Listener", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onDestroy() {
        active = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_WAKE = "com.nemoai.assistant.ACTION_WAKE"
        private const val CHANNEL = "nemo_wake_channel"
        private const val NOTIFICATION_ID = 707
    }
}
