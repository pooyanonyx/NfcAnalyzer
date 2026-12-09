package ir.nfc.analyzer

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.nfc.*
import android.nfc.tech.Ndef
import android.os.*
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private var nfc: NfcAdapter? = null
    private lateinit var status: TextView
    private lateinit var body: TextView
    private lateinit var search: EditText
    private lateinit var actions: LinearLayout
    private var tab = "Dashboard"
    private var current: JSONObject? = null
    private val events = mutableListOf<String>()
    @Volatile private var testMode = false
    @Volatile private var pendingText: String? = null
    private val userKeys = mutableListOf<UserKey>()
    private val prefs by lazy { getSharedPreferences("s", MODE_PRIVATE) }
    private val dir by lazy { File(filesDir, "history").apply { mkdirs() } }

    override fun onCreate(b: Bundle?) {
        val light = prefs.getBoolean("light", false)
        setTheme(if (light) android.R.style.Theme_Material_Light_NoActionBar else android.R.style.Theme_Material_NoActionBar)
        super.onCreate(b)
        nfc = NfcAdapter.getDefaultAdapter(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setPadding(24, 24, 24, 24) }
        status = TextView(this).apply { textSize = 18f }
        val tabs = LinearLayout(this)
        listOf("Dashboard", "Card", "Memory", "Security", "Monitor", "History", "Export", "Settings").forEach { n ->
            tabs.addView(button(n) { tab = n; render() })
        }
        search = EditText(this).apply {
            hint = "Search / filter"; setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = render()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(true) }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(actions); addView(body) }
        root.addView(status)
        root.addView(HorizontalScrollView(this).apply { addView(tabs) })
        root.addView(search)
        root.addView(ScrollView(this).apply { addView(content) })
        setContentView(root)
        state(when { nfc == null -> "No NFC hardware"; nfc?.isEnabled == false -> "NFC is OFF: enable it in system settings"; else -> "Ready: hold a card" }, Color.GRAY)
        render()
    }

    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }
    private fun state(t: String, c: Int) { status.text = "● $t"; status.setTextColor(c) }
    private fun log(m: String) = runOnUiThread {
        events.add(0, SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + "  " + m)
        if (tab == "Monitor") render()
    }

    override fun onResume() {
        super.onResume()
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V, null)
    }
    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this) }

    override fun onTagDiscovered(tag: Tag) {
        log("Card detected: " + tag.techList.joinToString { it.substringAfterLast('.') })
        val text = pendingText
        if (text != null) { pendingText = null; write(tag, text) } else {
            val r = Analyzer.analyze(tag, testMode, userKeys.toList(), ::log)
            val time = System.currentTimeMillis()
            val o = JSONObject().put("time", Date(time).toString())
                .put("uid", tag.id.hex()).put("device", "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
                .put("card", JSONArray(r.card)).put("memory", JSONArray(r.memory)).put("security", JSONArray(r.security))
            File(dir, "$time.json").writeText(o.toString())
            runOnUiThread { current = o; state("Scan complete", Color.rgb(0, 150, 80)); tab = "Card"; render() }
        }
        nfc?.ignore(tag, 500, { log("Card removed"); }, Handler(Looper.getMainLooper()))
    }

    private fun write(tag: Tag, text: String) {
        val msg = try {
            val n = Ndef.get(tag) ?: error("Tag is not NDEF formatted")
            n.use { it.connect(); check(it.isWritable) { "Tag is read-only" }
                it.writeNdefMessage(NdefMessage(NdefRecord.createTextRecord("en", text))) }
            "NDEF write OK"
        } catch (e: Exception) { "Write failed: ${e.message}" }
        log(msg); runOnUiThread { state(msg, Color.GRAY) }
    }

    private fun lines(o: JSONObject, key: String) = o.getJSONArray(key).let { a -> List(a.length()) { a.getString(it) } }

    private fun report(o: JSONObject, redact: Boolean): JSONObject {
        val c = JSONObject(o.toString())
        if (redact) {
            c.put("uid", "REDACTED")
            c.put("card", JSONArray(lines(o, "card").filterNot { it.startsWith("UID") || it.startsWith("NFC-") || it.startsWith("ISO-DEP") }))
            c.put("memory", JSONArray(listOf("Raw memory omitted (redacted export)") +
                lines(o, "memory").filter { it.startsWith("---") || it.startsWith("Nominal") || it.startsWith("Accessible") }))
        }
        return c
    }

    private fun asText(o: JSONObject) = "NFC REPORT\n${o.getString("time")}\n${o.getString("device")}\nUID: ${o.getString("uid")}\n" +
        listOf("card", "memory", "security").joinToString("") { "\n== ${it.uppercase()} ==\n" + lines(o, it).joinToString("\n") + "\n" }

    private fun render() {
        actions.removeAllViews()
        val o = current
        val q = search.text.toString()
        val text = when (tab) {
            "Dashboard" -> "Offline, read-only NFC analyzer.\nHold a card on the back of the phone and keep it still.\n\nScans saved: ${dir.list()?.size ?: 0}\nTest-tag mode: $testMode"
            "Card", "Memory", "Security" -> o?.let { lines(it, tab.lowercase()).joinToString("\n\n") } ?: "No card scanned yet"
            "Monitor" -> events.joinToString("\n")
            "History" -> {
                dir.listFiles()?.sortedByDescending { it.name }?.forEach { f ->
                    val h = JSONObject(f.readText())
                    val label = h.getString("time") + "\n" + h.getString("uid")
                    if (label.contains(q, true)) actions.addView(button(label) { current = h; tab = "Card"; render() })
                }
                actions.addView(button("Delete all history") {
                    AlertDialog.Builder(this).setMessage("Delete all scans?").setNegativeButton("Cancel", null)
                        .setPositiveButton("Delete") { _, _ -> dir.listFiles()?.forEach { it.delete() }; current = null; render() }.show()
                })
                ""
            }
            "Export" -> {
                val redact = CheckBox(this).apply { this.text = "Redact identifiers and raw data"; isChecked = true }
                actions.addView(redact)
                listOf("txt", "json", "pdf").forEachIndexed { i, ext ->
                    actions.addView(button("Export ${ext.uppercase()}") {
                        if (current == null) return@button
                        prefs.edit().putBoolean("redact", redact.isChecked).apply()
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(listOf("text/plain", "application/json", "application/pdf")[i])
                            .putExtra(Intent.EXTRA_TITLE, "nfc-report.$ext"), i)
                    })
                }
                ""
            }
            else -> {
                actions.addView(Switch(this).apply {
                    this.text = "Test-tag mode (only for your own development tags)"; isChecked = testMode
                    setOnCheckedChangeListener { _, v -> testMode = v; if (!v) pendingText = null }
                })
                val input = EditText(this).apply { hint = "Text to write (NDEF)" }
                actions.addView(input)
                actions.addView(button("Write on next tap") {
                    if (testMode) { pendingText = input.text.toString(); state("Tap YOUR test tag to write", Color.rgb(200, 120, 0)) }
                    else state("Enable test-tag mode first", Color.RED)
                })
                actions.addView(button("Toggle dark / light") {
                    prefs.edit().putBoolean("light", !prefs.getBoolean("light", false)).apply(); recreate()
                })
                actions.addView(TextView(this).apply {
                    text = "\nSector keys\nEnter a key only if you legitimately hold it (your own card, an operator test key, " +
                        "or a documented public key). This app never guesses, brute-forces, or derives a key itself."
                })
                val sectorIn = EditText(this).apply { hint = "Sector number, or blank = try on every sector" }
                val keyIn = EditText(this).apply { hint = "Key as 12 hex chars, e.g. FFFFFFFFFFFF" }
                val isB = CheckBox(this).apply { text = "This is Key B (unchecked = Key A)" }
                val labelIn = EditText(this).apply { hint = "Label (e.g. \"operator test key\")" }
                actions.addView(sectorIn); actions.addView(keyIn); actions.addView(isB); actions.addView(labelIn)
                actions.addView(button("Add key") {
                    val hex = keyIn.text.toString().trim()
                    if (!hex.matches(Regex("[0-9A-Fa-f]{12}"))) { state("Key must be exactly 6 bytes (12 hex chars)", Color.RED); return@button }
                    val bytes = ByteArray(6) { ((Character.digit(hex[it * 2], 16) shl 4) + Character.digit(hex[it * 2 + 1], 16)).toByte() }
                    val sector = sectorIn.text.toString().trim().toIntOrNull() ?: -1
                    userKeys.add(UserKey(sector, isB.isChecked, bytes, labelIn.text.toString().ifBlank { "user key" }))
                    sectorIn.text.clear(); keyIn.text.clear(); labelIn.text.clear()
                    state("Key added (${userKeys.size} total)", Color.rgb(0, 150, 80)); render()
                })
                userKeys.forEachIndexed { idx, k ->
                    actions.addView(button("Remove: sector ${if (k.sector == -1) "ALL" else k.sector}, ${if (k.isKeyB) "B" else "A"}, \"${k.label}\"") {
                        userKeys.removeAt(idx); render()
                    })
                }
                ""
            }
        }
        val shown = if (q.isBlank()) text else text.lines().filter { it.contains(q, true) }.joinToString("\n")
        if (tab in listOf("Card", "Memory", "Security", "Monitor")) actions.addView(button("Copy") {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("nfc", shown))
        })
        body.text = shown
        search.visibility = if (tab in listOf("Dashboard", "Export", "Settings")) View.GONE else View.VISIBLE
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        val r = report(current ?: return, prefs.getBoolean("redact", true))
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                if (requestCode == 2) {
                    val pdf = PdfDocument()
                    val paint = Paint().apply { typeface = Typeface.MONOSPACE; textSize = 9f }
                    asText(r).lines().flatMap { it.chunked(95).ifEmpty { listOf("") } }.chunked(65).forEachIndexed { n, page ->
                        val p = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, n + 1).create())
                        page.forEachIndexed { i, l -> p.canvas.drawText(l, 30f, 40f + i * 12, paint) }
                        pdf.finishPage(p)
                    }
                    pdf.writeTo(out); pdf.close()
                } else out.write((if (requestCode == 1) r.toString(2) else asText(r)).toByteArray())
            }
            state("Report exported", Color.rgb(0, 150, 80))
        } catch (e: Exception) { state("Export failed: ${e.message}", Color.RED) }
    }
}
