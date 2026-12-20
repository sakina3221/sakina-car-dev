package com.sakina.cardev

import kotlinx.coroutines.delay

data class UdsReply(val ok: Boolean, val data: ByteArray, val nrc: Int?, val raw: String) {
    val hex: String get() = data.joinToString("") { "%02X".format(it) }
    fun explain(): String = when {
        ok -> "تم"
        nrc != null -> "رفضت الوحدة الأمر: " + nrcText(nrc)
        raw.contains("NO DATA", true) -> "الوحدة ما ردّت (لا توجد استجابة)"
        raw.contains("UNABLE", true) -> "تعذّر الاتصال بالناقل (CAN)"
        else -> "رد غير مفهوم: " + raw.trim().take(60)
    }
}

fun nrcText(n: Int): String = when (n) {
    0x10 -> "رفض عام"
    0x11 -> "الخدمة غير مدعومة"
    0x12 -> "الوظيفة الفرعية غير مدعومة"
    0x13 -> "طول الأمر خاطئ"
    0x22 -> "الظروف غير مناسبة (جرّب والمحرك مطفي)"
    0x31 -> "العنوان أو القيمة خارج المدى"
    0x33 -> "يتطلب مفتاح أمان (غير مدعوم في هذه النسخة)"
    0x35, 0x36, 0x37 -> "فشل مفتاح الأمان"
    0x78 -> "الوحدة مشغولة"
    0x7E, 0x7F -> "غير مدعوم في هذه الجلسة"
    else -> "رمز %02X".format(n)
}

/** Talks AT and OBD/UDS commands to an ELM327 and parses the replies. */
class Elm(private val t: ObdTransport, private val onLog: (String) -> Unit) {

    suspend fun cmd(c: String, timeoutMs: Long = 4000): String {
        onLog("> $c")
        val r = t.exchange(c, timeoutMs)
        onLog("< " + r.trim().replace("\r", " ").replace("\n", " "))
        return r
    }

    suspend fun init(): String {
        val v = cmd("ATZ", 3000)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATCAF1", "ATAT1", "ATSP0")) cmd(c)
        cmd("0100", 8000)                       // lets the adapter pick the protocol
        return v.replace("\r", " ").replace("\n", " ").trim()
    }

    suspend fun voltage(): Double? = Regex("([0-9]+\\.?[0-9]*)").find(cmd("ATRV"))?.value?.toDoubleOrNull()

    suspend fun rpm(): Int? {
        val b = parse(cmd("010C")) ?: return null
        if (b.size >= 4 && b[0] == 0x41.toByte()) return ((b[2].toInt() and 0xFF) * 256 + (b[3].toInt() and 0xFF)) / 4
        return null
    }

    suspend fun vin(): String? {
        val b = parse(cmd("0902", 6000)) ?: return null
        if (b.size < 4 || b[0] != 0x49.toByte()) return null
        val s = String(b.copyOfRange(3, b.size)).filter { it.isLetterOrDigit() }
        return if (s.length >= 11) s.take(17) else null
    }

    /** Sends a UDS/OBD request (hex, no spaces) to the ECU with CAN ids tx/rx (e.g. 7E0 / 7E8). */
    suspend fun request(tx: String, rx: String, hex: String, timeoutMs: Long = 4000): UdsReply {
        cmd("ATSH $tx"); cmd("ATCRA $rx")
        val raw = cmd(hex.replace(" ", ""), timeoutMs)
        cmd("ATAR")
        return interpret(raw, hex)
    }

    fun interpret(raw: String, hex: String): UdsReply {
        val b = parse(raw) ?: return UdsReply(false, ByteArray(0), null, raw)
        if (b.isEmpty()) return UdsReply(false, b, null, raw)
        if (b[0] == 0x7F.toByte() && b.size >= 3) return UdsReply(false, b, b[2].toInt() and 0xFF, raw)
        val sid = hex.replace(" ", "").take(2).toIntOrNull(16) ?: return UdsReply(false, b, null, raw)
        return UdsReply((b[0].toInt() and 0xFF) == sid + 0x40, b, null, raw)
    }

    /** Finds which ECUs answer on the CAN bus (reads only, no changes). */
    suspend fun scanEcus(): List<String> {
        val found = linkedSetOf<String>()
        cmd("ATH1"); cmd("ATSH 7DF")
        for (q in listOf("0100", "3E00")) {
            val r = cmd(q, 3000)
            for (line in r.replace("\r", "\n").split("\n")) {
                val l = line.trim().uppercase().replace(" ", "")
                if (l.length >= 8 && Regex("^[0-9A-F]{3}[0-9A-F]+$").matches(l) && l.startsWith("7")) found.add(l.take(3))
            }
            delay(100)
        }
        cmd("ATH0"); cmd("ATAR")
        return found.toList()
    }

    companion object {
        /** Turns an ELM reply into bytes. Handles single frames and the "0:/1:" multi-frame form. */
        fun parse(raw: String): ByteArray? {
            val lines = raw.replace("\r", "\n").split("\n").map { it.trim().uppercase().replace(" ", "") }.filter { it.isNotEmpty() }
            val multi = lines.any { it.length > 2 && it[1] == ':' }
            val sb = StringBuilder()
            var declared = -1
            for (l in lines) {
                if (l.length > 2 && l[1] == ':' && l[0].isLetterOrDigit()) sb.append(l.substring(2).filter { it in "0123456789ABCDEF" })
                else if (multi && l.length == 3 && l.all { it in "0123456789ABCDEF" }) declared = l.toInt(16)
                else if (l.isNotEmpty() && l.all { it in "0123456789ABCDEF" }) sb.append(l)
            }
            if (sb.isEmpty() || sb.length % 2 != 0) return null
            val out = ByteArray(sb.length / 2) { sb.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            return if (declared in 1 until out.size) out.copyOf(declared) else out
        }
    }
}
