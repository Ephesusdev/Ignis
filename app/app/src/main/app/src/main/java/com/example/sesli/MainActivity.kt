package com.example.sesli

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.CallLog
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var log: TextView
    private lateinit var status: TextView
    private lateinit var scroll: ScrollView
    private lateinit var tts: TextToSpeech
    private var sr: SpeechRecognizer? = null
    private val msgs = JSONArray()
    private var busy = false
    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }

    private val SYS = "Sen telefonda çalışan sesli bir asistansın. Türkçe, kısa (en fazla 2-3 cümle) ve konuşma diliyle cevap ver; markdown ve emoji kullanma. Alarm kurmak, kişi aramak ve son aramaları görmek için araçları kullan."
    private val TOOLS = JSONArray("""[{"functionDeclarations":[
      {"name":"set_alarm","description":"Telefonda alarm kurar.","parameters":{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"label":{"type":"string"}},"required":["hour","minute"]}},
      {"name":"call_contact","description":"Rehberden isme göre kişiyi bulup telefon ekranında aramayı hazırlar. Numara da verilebilir.","parameters":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}},
      {"name":"recent_calls","description":"Son aramaları listeler.","parameters":{"type":"object","properties":{"limit":{"type":"integer"}}}}
    ]}]""")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        log = TextView(this).apply { textSize = 17f }
        scroll = ScrollView(this).apply { addView(log) }
        status = TextView(this).apply { gravity = Gravity.CENTER; text = "Hazır" }
        val mic = Button(this).apply { text = "🎙️ Konuş"; setOnClickListener { listen() } }
        val key = Button(this).apply { text = "API anahtarı"; setOnClickListener { askKey() } }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(mic, LinearLayout.LayoutParams(-1, -2))
        root.addView(key, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts.language = Locale("tr", "TR") }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG), 1)
        if (prefs.getString("key", "").isNullOrEmpty()) askKey()
    }

    private fun askKey() {
        val e = EditText(this).apply { hint = "AIza..."; setText(prefs.getString("key", "")) }
        AlertDialog.Builder(this).setTitle("Gemini API anahtarı").setView(e)
            .setPositiveButton("Kaydet") { _, _ -> prefs.edit().putString("key", e.text.toString().trim()).apply() }
            .setNegativeButton("İptal", null).show()
    }

    private fun append(s: String) = runOnUiThread {
        log.append(s + "\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun listen() {
        if (busy) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Mikrofon izni ver, sonra tekrar dokun"; return
        }
        tts.stop()
        sr?.destroy()
        sr = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(r: Bundle) {
                    val t = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (t != null) ask(t) else status.text = "Duyamadım"
                }
                override fun onPartialResults(r: Bundle) {
                    r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { status.text = "🎙️ $it" }
                }
                override fun onError(e: Int) { status.text = "Duyamadım, tekrar dene ($e)" }
                override fun onReadyForSpeech(p: Bundle?) { status.text = "Dinliyorum…" }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(t: Int, p: Bundle?) {}
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            )
        }
    }

    private fun ask(text: String) {
        val k = prefs.getString("key", "") ?: ""
        if (k.isEmpty()) { askKey(); return }
        busy = true
        append("Sen: $text")
        msgs.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text))))
        status.text = "Düşünüyor…"
        Thread {
            try {
                var reply = ""
                for (n in 0 until 5) {
                    val cand = call(k).getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                    msgs.put(cand)
                    val parts = cand.optJSONArray("parts") ?: JSONArray()
                    val results = JSONArray()
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (p.has("text") && !p.optBoolean("thought")) reply += p.getString("text") + " "
                        p.optJSONObject("functionCall")?.let { fc ->
                            val out = runTool(fc.getString("name"), fc.optJSONObject("args") ?: JSONObject())
                            results.put(JSONObject().put("functionResponse", JSONObject().put("name", fc.getString("name")).put("response", JSONObject().put("result", out))))
                        }
                    }
                    if (results.length() == 0) break
                    msgs.put(JSONObject().put("role", "user").put("parts", results))
                }
                val r = reply.trim()
                append("Asistan: $r")
                runOnUiThread { status.text = "Hazır"; tts.speak(r, TextToSpeech.QUEUE_FLUSH, null, "r") }
            } catch (e: Exception) {
                while (msgs.length() > 0) msgs.remove(0)
                runOnUiThread { status.text = "Hata: ${e.message}" }
            }
            busy = false
        }.start()
    }

    private fun call(k: String): JSONObject {
        val sys = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYS + " Şu an: " + Date().toString())))
        val body = JSONObject().put("systemInstruction", sys).put("tools", TOOLS).put("contents", msgs)
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("x-goog-api-key", k)
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val ok = c.responseCode < 400
        val s = (if (ok) c.inputStream else c.errorStream).bufferedReader().readText()
        if (!ok) throw Exception(s.take(200))
        return JSONObject(s)
    }

    private fun runTool(name: String, a: JSONObject): String = try {
        when (name) {
            "set_alarm" -> {
                startActivity(
                    Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, a.getInt("hour"))
                        .putExtra(AlarmClock.EXTRA_MINUTES, a.getInt("minute"))
                        .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                "Alarm kuruldu."
            }
            "call_contact" -> {
                val q = a.getString("name")
                var num = if (q.any { it.isLetter() }) "" else q
                if (num.isEmpty()) {
                    contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                        arrayOf("%$q%"), null
                    )?.use { if (it.moveToFirst()) num = it.getString(0) }
                }
                if (num.isEmpty()) "Kişi bulunamadı." else {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Telefon ekranı açıldı: $num"
                }
            }
            "recent_calls" -> {
                val n = a.optInt("limit", 5).coerceIn(1, 20)
                val sb = StringBuilder()
                contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                    null, null, "${CallLog.Calls.DATE} DESC"
                )?.use {
                    val f = SimpleDateFormat("d MMM HH:mm", Locale("tr"))
                    var i = 0
                    while (i < n && it.moveToNext()) {
                        i++
                        val t = when (it.getInt(2)) {
                            CallLog.Calls.INCOMING_TYPE -> "gelen"
                            CallLog.Calls.OUTGOING_TYPE -> "giden"
                            CallLog.Calls.MISSED_TYPE -> "cevapsız"
                            else -> "diğer"
                        }
                        sb.append("${it.getString(1) ?: it.getString(0)} ($t, ${f.format(Date(it.getLong(3)))})\n")
                    }
                }
                if (sb.isEmpty()) "Kayıt yok veya izin verilmedi." else sb.toString()
            }
            else -> "Bilinmeyen araç."
        }
    } catch (e: Exception) {
        "Hata: ${e.message}"
    }
}
