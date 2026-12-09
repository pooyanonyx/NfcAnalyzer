package ir.nfc.analyzer

import android.nfc.Tag
import android.nfc.tech.*

fun ByteArray?.hex() = this?.joinToString(" ") { "%02X".format(it) } ?: "n/a"
fun ByteArray.ascii() = map { val c = it.toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }.joinToString("")

class Report(val card: MutableList<String> = mutableListOf(), val memory: MutableList<String> = mutableListOf(),
             val security: MutableList<String> = mutableListOf())

// A key the user has explicitly supplied for one sector (e.g. an operator test key they
// legitimately hold, or the known key of a card they own). sector == -1 means "try on every sector".
data class UserKey(val sector: Int, val isKeyB: Boolean, val key: ByteArray, val label: String)

object Analyzer {
    fun analyze(tag: Tag, testMode: Boolean, userKeys: List<UserKey>, log: (String) -> Unit): Report {
        val r = Report()
        val a = NfcA.get(tag)
        val sak = a?.sak?.toInt()?.and(0xFF)
        r.card += "UID [confirmed]: ${tag.id.hex()} (${tag.id.size} bytes)"
        r.card += "Technologies [confirmed]: " + tag.techList.joinToString { it.substringAfterLast('.') }
        if (a != null) {
            r.card += "ISO/IEC 14443-3 Type A, 13.56 MHz"
            r.card += "ATQA (as reported by Android): ${a.atqa.hex()}"
            r.card += "SAK: %02X".format(sak)
        }
        NfcB.get(tag)?.let { r.card += "NFC-B app data: ${it.applicationData.hex()}, protocol: ${it.protocolInfo.hex()}" }
        NfcF.get(tag)?.let { r.card += "NFC-F system code: ${it.systemCode.hex()}, PMm: ${it.manufacturer.hex()}" }
        NfcV.get(tag)?.let { r.card += "NFC-V (ISO 15693) DSFID: %02X".format(it.dsfId) }
        IsoDep.get(tag)?.let {
            r.card += "ISO-DEP (14443-4). Historical bytes: ${it.historicalBytes.hex()}, HiLayer: ${it.hiLayerResponse.hex()}"
            r.card += "Full ATS: not exposed by Android API"
        }
        val maker = if (a != null && tag.id.size == 7) mapOf(2 to "STMicroelectronics", 4 to "NXP", 5 to "Infineon")[tag.id[0].toInt()] else null
        r.card += "Manufacturer [estimated]: ${maker ?: "not identifiable"}"
        val family = when (sak) {
            0x08, 0x88 -> "MIFARE Classic 1K compatible"
            0x18 -> "MIFARE Classic 4K compatible"
            0x09 -> "MIFARE Classic Mini compatible"
            0x00 -> "Type 2 tag (Ultralight / NTAG class)"
            0x20 -> "ISO-DEP card (DESFire or other; model unknown)"
            else -> "Unknown"
        }
        r.card += "Family [estimated from SAK]: $family"
        val classic = sak in listOf(0x08, 0x88, 0x18, 0x09)
        if (classic) {
            r.card += "Profile: Public Transport Smart Card (technical match only)"
            r.card += "Confidence: LOW for transit use; city/operator cannot be determined"
        }
        try {
            Ndef.get(tag)?.let { n ->
                r.memory += "NDEF max ${n.maxSize} bytes, writable: ${n.isWritable}"
                n.cachedNdefMessage?.records?.forEach { r.memory += "NDEF record: ${it.payload.hex()} | ${it.payload.ascii()}" }
            }
            val mc = MifareClassic.get(tag)
            if (mc != null) readClassic(mc, testMode, userKeys, r, log)
            else if (classic) r.memory += "Unsupported Operation: this phone's NFC hardware cannot access MIFARE Classic"
            MifareUltralight.get(tag)?.use { u ->
                u.connect()
                r.memory += "First 16 pages only (total capacity not determined)"
                for (p in 0 until 16 step 4) u.readPages(p).toList().chunked(4).forEachIndexed { i, b ->
                    val d = b.toByteArray(); r.memory += "Page %02d: %s | %s".format(p + i, d.hex(), d.ascii())
                }
            }
        } catch (e: Exception) {
            log("Read error: ${e.javaClass.simpleName} ${e.message ?: ""}")
            r.memory += "Read incomplete (card moved, access restricted, or unsupported)"
        }
        if (r.memory.isEmpty()) r.memory += "No memory accessible through supported public interfaces"
        if (classic) r.security += listOf(
            "Crypto-1 compatibility [inferred from family, not measured]",
            "Authentication: per-sector Key A / Key B",
            "Verified public weakness: Crypto-1 in original MIFARE Classic is broken (published research, 2008 onward)",
            "Exact variant (EV1, clone, emulation) is unknown, so its specific resistance is unknown",
            "Theoretical impact: cloning/tampering risk if a system trusts card data without backend checks")
        else if (sak == 0x20) r.security += "Algorithm not identified. DESFire variants may use DES/3DES/AES, but this scan does not confirm it"
        else r.security += "No cryptographic mechanism identified from available data"
        r.security += "Encryption hides data; authentication proves key knowledge; access control limits operations."
        r.security += "Identifying an algorithm is not recovering its keys. This app performs no key recovery."
        return r
    }

    private fun readClassic(mc: MifareClassic, testMode: Boolean, userKeys: List<UserKey>, r: Report, log: (String) -> Unit) = mc.use {
        mc.connect()
        r.memory += "Nominal: ${mc.size} bytes, ${mc.sectorCount} sectors, ${mc.blockCount} blocks, 16 bytes/block"
        if (userKeys.isNotEmpty()) r.memory += "${userKeys.size} user-supplied key(s) loaded (entered by you, not recovered by this app)"
        // Only publicly documented keys; factory default is tried in test-tag mode only.
        val publicKeys = mutableListOf("MAD public" to MifareClassic.KEY_MIFARE_APPLICATION_DIRECTORY,
            "NDEF public" to MifareClassic.KEY_NFC_FORUM)
        if (testMode) publicKeys += "Factory default" to MifareClassic.KEY_DEFAULT
        var readable = 0
        for (s in 0 until mc.sectorCount) {
            // Try the user's own keys for this sector first (their key, their authorization), then
            // the publicly documented ones. This app never guesses or derives a key itself.
            val candidates = userKeys.filter { it.sector == s || it.sector == -1 }
            var authed: String? = null
            for (uk in candidates) {
                val ok = if (uk.isKeyB) mc.authenticateSectorWithKeyB(s, uk.key) else mc.authenticateSectorWithKeyA(s, uk.key)
                if (!ok) { mc.close(); mc.connect() } else { authed = "${if (uk.isKeyB) "Key B" else "Key A"} OK (your key: ${uk.label})"; break }
            }
            if (authed == null) for (k in publicKeys) {
                if (mc.authenticateSectorWithKeyA(s, k.second)) { authed = "Key A OK (${k.first})"; break }
                mc.close(); mc.connect()
            }
            val count = mc.getBlockCountInSector(s)
            r.memory += "--- Sector %02d: %s".format(s, authed ?: "Authentication Required / Key Unavailable")
            log("Sector $s authentication: ${if (authed != null) "OK" else "unavailable"}")
            if (authed == null) continue
            val first = mc.sectorToBlock(s)
            for (i in 0 until count) try {
                val d = mc.readBlock(first + i)
                readable += 16
                if (i == count - 1) {
                    r.memory += "B$i trailer: [Key A hidden] ${d.copyOfRange(6, 10).hex()} [Key B hidden]"
                    r.memory += access(d, count)
                } else r.memory += "B$i data: ${d.hex()} | ${d.ascii()}"
            } catch (e: Exception) { r.memory += "B$i: Access Restricted" }
        }
        r.memory += "Accessible: $readable of ${mc.size} bytes (includes masked trailers)"
    }

    private fun access(d: ByteArray, count: Int): List<String> {
        val b6 = d[6].toInt() and 255; val b7 = d[7].toInt() and 255; val b8 = d[8].toInt() and 255
        val c1 = b7 shr 4; val c2 = b8 and 15; val c3 = b8 shr 4
        if ((b6 and 15) != (c1 xor 15) || (b6 shr 4) != (c2 xor 15) || (b7 and 15) != (c3 xor 15))
            return listOf("Access bits: invalid format")
        val names = listOf("read/write/inc/dec A|B", "read A|B, dec A|B", "read A|B", "read/write B",
            "read A|B, write B", "read B", "read A|B, write/inc B, dec A|B", "no access")
        return (0..3).map { g ->
            val code = (((c1 shr g) and 1) shl 2) or (((c2 shr g) and 1) shl 1) or ((c3 shr g) and 1)
            val label = if (count == 4) "group $g" else "group $g (5 blocks)"
            if (g < 3) "  access $label: ${names[code]}"
            else "  trailer code ${code.toString(2).padStart(3, '0')}; access bits writable by: " +
                when (code) { 1 -> "A"; 3, 5 -> "B"; else -> "nobody" }
        }
    }
}
