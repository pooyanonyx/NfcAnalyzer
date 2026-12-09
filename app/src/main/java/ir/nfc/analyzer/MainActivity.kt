package ir.nfc.analyzer

import android.graphics.pdf.PdfDocument
import android.graphics.Paint
import android.graphics.Typeface
import android.content.Intent
import android.nfc.*
import android.nfc.tech.Ndef
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

private data class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)
private val TABS = listOf(
    Tab("Dashboard", Icons.Filled.Home), Tab("Card", Icons.Filled.CreditCard),
    Tab("Memory", Icons.Filled.Storage), Tab("Security", Icons.Filled.Shield),
    Tab("Monitor", Icons.Filled.MonitorHeart), Tab("Write", Icons.Filled.Edit),
    Tab("History", Icons.Filled.History), Tab("Export", Icons.Filled.FileDownload),
    Tab("Settings", Icons.Filled.Settings)
)

class MainActivity : ComponentActivity(), NfcAdapter.ReaderCallback {
    private var nfc: NfcAdapter? = null
    private val userKeysList = mutableStateListOf<UserKey>()
    private val events = mutableStateListOf<String>()
    private var statusText by mutableStateOf("Starting...")
    private var statusOk by mutableStateOf<Boolean?>(null)
    private var current by mutableStateOf<JSONObject?>(null)
    private var tab by mutableStateOf("Dashboard")
    @Volatile private var testMode = false
    @Volatile private var pendingWrite: Pair<String, String>? = null // type ("text"/"uri") to payload
    private val prefs by lazy { getSharedPreferences("s", MODE_PRIVATE) }
    private val dir by lazy { File(filesDir, "history").apply { mkdirs() } }
    private var exportRequest: Pair<String, Boolean>? = null

    override fun onCreate(b: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(b)
        nfc = NfcAdapter.getDefaultAdapter(this)
        statusText = when {
            nfc == null -> "No NFC hardware on this device"
            nfc?.isEnabled == false -> "NFC is turned off — enable it in system settings"
            else -> "Ready. Hold a card on the back of the phone."
        }
        setContent {
            var light by remember { mutableStateOf(prefs.getBoolean("light", false)) }
            var testModeState by remember { mutableStateOf(testMode) }
            MaterialTheme(colorScheme = if (light) lightScheme() else darkScheme()) {
                AppScreen(
                    tab = tab, onTab = { tab = it },
                    status = statusText, statusOk = statusOk,
                    report = current, events = events,
                    testMode = testModeState, onTestMode = { testMode = it; testModeState = it },
                    scansCount = dir.list()?.size ?: 0,
                    historyList = { dir.listFiles()?.sortedByDescending { it.name }?.map { it.name.removeSuffix(".json") to JSONObject(it.readText()) } ?: emptyList() },
                    onOpenHistory = { current = it; tab = "Card" },
                    onDeleteHistory = { dir.listFiles()?.forEach { it.delete() }; current = null },
                    userKeys = userKeysList,
                    onAddKey = { k -> userKeysList.add(k) },
                    onRemoveKey = { i -> userKeysList.removeAt(i) },
                    onToggleTheme = { light = !light; prefs.edit().putBoolean("light", light).apply() },
                    onWrite = { type, payload -> pendingWrite = type to payload; statusText = "Hold the tag you want to write to..."; statusOk = null },
                    onExport = { format, redact -> doExport(format, redact) }
                )
            }
        }
    }

    private fun lines(o: JSONObject, key: String): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return List(a.length()) { a.getString(it) }
    }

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

    private fun asText(o: JSONObject) = "NFC REPORT\n${o.optString("time")}\n${o.optString("device")}\nUID: ${o.optString("uid")}\n" +
        listOf("card", "memory", "security").joinToString("") { "\n== ${it.uppercase()} ==\n" + lines(o, it).joinToString("\n") + "\n" }

    private fun doExport(format: String, redact: Boolean) {
        if (current == null) return
        exportRequest = format to redact
        val mime = mapOf("txt" to "text/plain", "json" to "application/json", "pdf" to "application/pdf")[format]!!
        val code = mapOf("txt" to 0, "json" to 1, "pdf" to 2)[format]!!
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime).putExtra(Intent.EXTRA_TITLE, "nfc-report.$format"), code)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        val req = exportRequest ?: return
        val r = report(current ?: return, req.second)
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
            statusText = "Report exported"; statusOk = true
        } catch (e: Exception) { statusText = "Export failed: ${e.message}"; statusOk = false }
    }

    override fun onResume() {
        super.onResume()
        nfc?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V, null)
    }
    override fun onPause() { super.onPause(); nfc?.disableReaderMode(this) }

    private fun log(m: String) = runOnUiThread {
        events.add(0, SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + "  " + m)
        if (events.size > 300) events.removeAt(events.lastIndex)
    }

    override fun onTagDiscovered(tag: Tag) {
        log("Card detected: " + tag.techList.joinToString { it.substringAfterLast('.') })
        val w = pendingWrite
        if (w != null) { pendingWrite = null; write(tag, w) } else {
            val r = Analyzer.analyze(tag, testMode, userKeysList.toList(), ::log)
            val time = System.currentTimeMillis()
            val o = JSONObject().put("time", Date(time).toString())
                .put("uid", tag.id.hex()).put("device", "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
                .put("card", JSONArray(r.card)).put("memory", JSONArray(r.memory)).put("security", JSONArray(r.security))
            File(dir, "$time.json").writeText(o.toString())
            runOnUiThread { current = o; statusText = "Scan complete"; statusOk = true; tab = "Card" }
        }
        nfc?.ignore(tag, 500, { log("Card removed") }, Handler(Looper.getMainLooper()))
    }

    private fun write(tag: Tag, w: Pair<String, String>) {
        val (type, payload) = w
        val msg = try {
            val n = Ndef.get(tag) ?: error("Tag is not NDEF formatted")
            val record = if (type == "uri") NdefRecord.createUri(payload) else NdefRecord.createTextRecord("en", payload)
            n.use { it.connect(); check(it.isWritable) { "Tag is read-only" }; it.writeNdefMessage(NdefMessage(record)) }
            "Write OK ($type)"
        } catch (e: Exception) { "Write failed: ${e.message}" }
        log(msg); runOnUiThread { statusText = msg; statusOk = !msg.startsWith("Write failed") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppScreen(
    tab: String, onTab: (String) -> Unit,
    status: String, statusOk: Boolean?,
    report: JSONObject?, events: List<String>,
    testMode: Boolean, onTestMode: (Boolean) -> Unit,
    scansCount: Int,
    historyList: () -> List<Pair<String, JSONObject>>,
    onOpenHistory: (JSONObject) -> Unit, onDeleteHistory: () -> Unit,
    userKeys: List<UserKey>, onAddKey: (UserKey) -> Unit, onRemoveKey: (Int) -> Unit,
    onToggleTheme: () -> Unit,
    onWrite: (String, String) -> Unit,
    onExport: (String, Boolean) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("NFC Analyzer", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface))
        },
        bottomBar = {
            NavigationBar {
                TABS.forEach { t ->
                    NavigationBarItem(selected = tab == t.label, onClick = { onTab(t.label) },
                        icon = { Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label, fontSize = 10.sp) })
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(12.dp)) {
            StatusBar(status, statusOk)
            Spacer(Modifier.height(8.dp))
            if (tab !in listOf("Dashboard", "Export", "Settings", "Write")) {
                OutlinedTextField(value = query, onValueChange = { query = it },
                    label = { Text("Search / filter") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
            }
            Box(Modifier.weight(1f)) {
                when (tab) {
                    "Dashboard" -> DashboardScreen(scansCount, testMode)
                    "Card" -> TextBlock(report?.let { linesOf(it, "card") }, query)
                    "Memory" -> TextBlock(report?.let { linesOf(it, "memory") }, query)
                    "Security" -> TextBlock(report?.let { linesOf(it, "security") }, query)
                    "Monitor" -> TextBlock(events, query)
                    "Write" -> WriteScreen(testMode, onTestMode, onWrite)
                    "History" -> HistoryScreen(historyList(), query, onOpenHistory, onDeleteHistory)
                    "Export" -> ExportScreen(report != null, onExport)
                    "Settings" -> SettingsScreen(testMode, onTestMode, userKeys, onAddKey, onRemoveKey, onToggleTheme)
                }
            }
            if (tab in listOf("Card", "Memory", "Security", "Monitor")) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = {
                    val text = when (tab) {
                        "Monitor" -> events.joinToString("\n")
                        else -> report?.let { linesOf(it, tab.lowercase()) }?.joinToString("\n") ?: ""
                    }
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(text))
                }, modifier = Modifier.align(Alignment.End)) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Copy")
                }
            }
        }
    }
}

private fun linesOf(o: JSONObject, key: String): List<String> {
    val a = o.optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getString(it) }
}

@Composable
private fun StatusBar(text: String, ok: Boolean?) {
    val color = when (ok) { true -> Color(0xFF2E7D32); false -> Color(0xFFC62828); null -> MaterialTheme.colorScheme.onSurfaceVariant }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(color, shape = androidx.compose.foundation.shape.CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
        }
    }
}

@Composable
private fun DashboardScreen(scans: Int, testMode: Boolean) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Offline, read-only NFC & RFID analyzer", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(6.dp))
                Text("Hold a compatible card on the back of the phone and keep it still until the scan completes.")
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth()) {
            StatCard("Scans saved", scans.toString(), Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            StatCard("Test-tag mode", if (testMode) "ON" else "OFF", Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("What this app will not do", fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("• No authentication bypass or key recovery on cards you don't hold the key for\n" +
                    "• No modification of balances or protected records on real transit cards\n" +
                    "• Nothing is ever fabricated: unreadable data is clearly labeled")
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun TextBlock(data: List<String>?, query: String) {
    val filtered = (data ?: listOf("No data yet. Scan a card first.")).filter { query.isBlank() || it.contains(query, true) }
    SelectionContainer {
        LazyColumn {
            items(filtered) { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}

@Composable
private fun HistoryScreen(list: List<Pair<String, JSONObject>>, query: String, onOpen: (JSONObject) -> Unit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Column {
        LazyColumn(Modifier.weight(1f)) {
            items(list.filter { query.isBlank() || it.second.optString("uid").contains(query, true) || it.second.optString("time").contains(query, true) }) { (_, h) ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column { Text(h.optString("time"), fontWeight = FontWeight.Medium); Text(h.optString("uid"), fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                        TextButton(onClick = { onOpen(h) }) { Text("Open") }
                    }
                }
            }
        }
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Filled.DeleteForever, null); Spacer(Modifier.width(6.dp)); Text("Delete all history")
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Delete all scans?") }, text = { Text("This cannot be undone.") },
        confirmButton = { TextButton(onClick = { onDelete(); confirm = false }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}

@Composable
private fun ExportScreen(hasReport: Boolean, onExport: (String, Boolean) -> Unit) {
    var redact by remember { mutableStateOf(true) }
    Column {
        if (!hasReport) Text("Scan a card first to export a report.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = redact, onCheckedChange = { redact = it })
            Text("Redact identifiers and raw data")
        }
        Spacer(Modifier.height(12.dp))
        listOf("txt" to "Export as TXT", "json" to "Export as JSON", "pdf" to "Export as PDF").forEach { (fmt, label) ->
            Button(onClick = { onExport(fmt, redact) }, enabled = hasReport, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) { Text(label) }
        }
    }
}

@Composable
private fun WriteScreen(testMode: Boolean, onTestMode: (Boolean) -> Unit, onWrite: (String, String) -> Unit) {
    var textVal by remember { mutableStateOf("") }
    var uriVal by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = testMode, onCheckedChange = onTestMode)
            Spacer(Modifier.width(8.dp))
            Text("Test-tag mode (write only to tags you own)")
        }
        Spacer(Modifier.height(16.dp))
        Text("Write a text record", fontWeight = FontWeight.Bold)
        OutlinedTextField(value = textVal, onValueChange = { textVal = it }, label = { Text("Text content") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = { onWrite("text", textVal) }, enabled = testMode && textVal.isNotBlank(), modifier = Modifier.padding(top = 8.dp)) {
            Text("Write text — tap tag next")
        }
        Spacer(Modifier.height(20.dp))
        Text("Write a URL / URI record", fontWeight = FontWeight.Bold)
        OutlinedTextField(value = uriVal, onValueChange = { uriVal = it }, label = { Text("https://...") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = { onWrite("uri", uriVal) }, enabled = testMode && uriVal.isNotBlank(), modifier = Modifier.padding(top = 8.dp)) {
            Text("Write URL — tap tag next")
        }
        if (!testMode) {
            Spacer(Modifier.height(12.dp))
            Text("Enable test-tag mode above to write. This only ever writes an NDEF message to a blank/rewritable tag that accepts it — it never touches protected transit or payment cards.",
                color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SettingsScreen(testMode: Boolean, onTestMode: (Boolean) -> Unit, keys: List<UserKey>,
                            onAdd: (UserKey) -> Unit, onRemove: (Int) -> Unit, onToggleTheme: () -> Unit) {
    var sector by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var isB by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = testMode, onCheckedChange = onTestMode)
            Spacer(Modifier.width(8.dp)); Text("Test-tag mode")
        }
        OutlinedButton(onClick = onToggleTheme, modifier = Modifier.padding(top = 8.dp)) { Text("Toggle dark / light theme") }
        Spacer(Modifier.height(20.dp))
        Text("Sector keys", fontWeight = FontWeight.Bold)
        Text("Enter a key only if you legitimately hold it (your own card, an operator test key, or a documented public key). This app never guesses, brute-forces, or derives a key itself.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = sector, onValueChange = { sector = it }, label = { Text("Sector number (blank = try all)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("Key — 12 hex chars") }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = isB, onCheckedChange = { isB = it }); Text("This is Key B (unchecked = Key A)") }
        OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Label") }, modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        Button(onClick = {
            val hex = key.trim()
            if (!hex.matches(Regex("[0-9A-Fa-f]{12}"))) { error = "Key must be exactly 6 bytes (12 hex chars)"; return@Button }
            val bytes = ByteArray(6) { ((Character.digit(hex[it * 2], 16) shl 4) + Character.digit(hex[it * 2 + 1], 16)).toByte() }
            onAdd(UserKey(sector.trim().toIntOrNull() ?: -1, isB, bytes, label.ifBlank { "user key" }))
            sector = ""; key = ""; label = ""; error = null
        }, modifier = Modifier.padding(top = 8.dp)) { Text("Add key") }
        Spacer(Modifier.height(8.dp))
        keys.forEachIndexed { i, k ->
            Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Sector ${if (k.sector == -1) "ALL" else k.sector}, ${if (k.isKeyB) "B" else "A"}: ${k.label}", fontSize = 13.sp)
                    IconButton(onClick = { onRemove(i) }) { Icon(Icons.Filled.Delete, null) }
                }
            }
        }
    }
}

private fun darkScheme() = androidx.compose.material3.darkColorScheme(primary = Color(0xFF80CBC4), secondary = Color(0xFF80CBC4))
private fun lightScheme() = androidx.compose.material3.lightColorScheme(primary = Color(0xFF00695C), secondary = Color(0xFF00695C))
