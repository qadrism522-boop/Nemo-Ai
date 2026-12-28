package com.nemoai.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.net.URLEncoder
import java.util.Locale

object SmartAutomation {

    fun isAutomationCommand(raw: String): Boolean {
        val s = raw.lowercase(Locale.ROOT)
        val keys = listOf(
            "call ", "phone ", "dial ", "milao",
            "whatsapp", "message ", "msg ", "bhejo",
            "open ", "launch ", "kholo",
            "timer", "minute", "second"
        )
        return keys.any { s.contains(it) }
    }

    fun handleCommand(context: Context, raw: String): String? {
        val cmd = raw.trim()
        val low = cmd.lowercase(Locale.ROOT)

        // 1. Timer Command (e.g., "Set timer for 5 minutes", "10 minute ka timer lagao")
        if (low.contains("timer")) {
            val num = Regex("""(\d+)""").find(low)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (num != null && num > 0) {
                val seconds = if (low.contains("second")) num else num * 60
                val label = if (low.contains("second")) "$num seconds" else "$num minutes"
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Nemo AI Timer")
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                return runCatching {
                    context.startActivity(intent)
                    "Setting a timer for $label."
                }.getOrElse { "Timer app not available on this device." }
            }
            return "Please tell the duration, for example: Set timer for 5 minutes."
        }

        // 2. WhatsApp Message Command (e.g., "WhatsApp Ali Hello bhai", "WhatsApp +923001234567 Assalam o Alaikum")
        if (low.contains("whatsapp")) {
            val cleaned = cmd.replace(Regex("(?i)\\b(send|on|to|ko|par|pe|message|msg|bhejo|whatsapp)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()

            val phoneMatch = Regex("""\+?\d{10,13}""").find(cleaned)
            if (phoneMatch != null) {
                val number = phoneMatch.value
                val text = cleaned.substringAfter(number).trim()
                return openWhatsApp(context, number, text, number)
            }

            if (cleaned.isNotEmpty()) {
                val words = cleaned.split(" ")
                val contactName = words.firstOrNull().orEmpty()
                val messageText = words.drop(1).joinToString(" ")
                val found = findContactNumber(context, contactName)
                return when {
                    found == "NO_PERM" -> "Please allow Contacts permission in Settings so I can search your contacts."
                    found != null -> openWhatsApp(context, found.second, messageText, found.first)
                    else -> {
                        launchAppByName(context, "whatsapp")
                        "Could not find '$contactName' in contacts. Opening WhatsApp."
                    }
                }
            }
            launchAppByName(context, "whatsapp")
            return "Opening WhatsApp."
        }

        // 3. Call Contact or Number (e.g., "Call Ali", "Ali ko call milao", "Call 03001234567")
        if (low.startsWith("call ") || low.startsWith("dial ") || low.contains("call milao") || low.contains("ko call")) {
            val phoneMatch = Regex("""\+?\d{7,13}""").find(low)
            if (phoneMatch != null) {
                return placeCall(context, phoneMatch.value, phoneMatch.value)
            }
            val name = cmd.replace(Regex("(?i)\\b(call|dial|phone|ko|milao|karo|please)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (name.isNotEmpty()) {
                val found = findContactNumber(context, name)
                return when {
                    found == "NO_PERM" -> "Please allow Contacts permission in Settings to call contacts by name."
                    found is Pair<*, *> -> placeCall(context, found.second as String, found.first as String)
                    else -> "I could not find '$name' in your contacts."
                }
            }
            return "Whom would you like me to call?"
        }

        // 4. Dynamic App Launcher (e.g., "Open TikTok", "Open Camera", "Instagram kholo")
        if (low.startsWith("open ") || low.startsWith("launch ") || low.endsWith(" kholo")) {
            val appQuery = cmd.replace(Regex("(?i)\\b(open|launch|app|kholo|karo)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (appQuery.isNotEmpty()) {
                val opened = launchAppByName(context, appQuery)
                return if (opened != null) "Opening $opened." else "I could not find an app named $appQuery on your phone."
            }
        }

        return null
    }

    private fun placeCall(context: Context, number: String, displayName: String): String {
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return runCatching {
            context.startActivity(Intent(action, Uri.parse("tel:${Uri.encode(number)}")).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
            if (hasCallPerm) "Calling $displayName now." else "Opening dialer for $displayName."
        }.getOrElse { "Unable to place call." }
    }

    private fun openWhatsApp(context: Context, rawNumber: String, message: String, name: String): String {
        var digits = rawNumber.filter { it.isDigit() }
        if (digits.startsWith("03") && digits.length == 11) {
            digits = "92" + digits.substring(1)
        }
        val encodedMsg = if (message.isNotBlank()) "?text=${URLEncoder.encode(message, "UTF-8")}" else ""
        val url = "https://whatsapp.com"
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
            if (message.isNotBlank()) "Opening WhatsApp chat with $name with your message ready."
            else "Opening WhatsApp chat with $name."
        }.getOrElse { "WhatsApp is not installed on this device." }
    }

    private fun findContactNumber(context: Context, queryName: String): Any? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return "NO_PERM"
        }
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        context.contentResolver.query(
            uri,
            projection,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$queryName%"),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0) ?: queryName
                val num = cursor.getString(1) ?: return null
                return Pair(name, num)
            }
        }
        return null
    }

    private fun launchAppByName(context: Context, query: String): String? {
        val pm = context.packageManager
        val q = query.lowercase(Locale.ROOT)
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val match = apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase(Locale.ROOT)
            label == q || label.contains(q)
        } ?: return null

        val pkg = match.activityInfo.packageName
        val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: return null
        launchIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        context.startActivity(launchIntent)
        return match.loadLabel(pm).toString()
    }
}
