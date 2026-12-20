package com.sakina.cardev

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** The only door between the web screens and the car. Every request is checked here again. */
@SuppressLint("MissingPermission")
class ObdBridge(private val ctx: Context, private val web: WebView, private val hasBtPerm: () -> Boolean, private val askBtPerm: () -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mutex = Mutex()
    private var transport: ObdTransport? = null
    private var elm: Elm? = null
    private val logs = ArrayDeque<String>()

    fun destroy() { transport?.close(); scope.cancel() }

    private fun log(s: String) { logs.addLast(s); while (logs.size > 60) logs.removeFirst() }
    private fun ok(f: JSONObject.() -> Unit = {}) = JSONObject().put("ok", true).apply(f)
    private fun err(m: String) = JSONObject().put("ok", false).put("err", m)

    private fun reply(id: String, o: JSONObject) {
        web.post { web.evaluateJavascript("window.__nr('$id',$o)", null) }
    }

    @JavascriptInterface
    fun call(id: String, method: String, args: String) {
        scope.launch {
            val a = try { JSONObject(args) } catch (_: Exception) { JSONObject() }
            val r = try {
                mutex.withLock { run(method, a) }
            } catch (e: Exception) {
                err(e.message ?: "خطأ غير معروف")
            }
            reply(id, r)
        }
    }

    private suspend fun run(m: String, a: JSONObject): JSONObject = when (m) {
        "scan" -> scan()
        "connectWifi" -> connect(WifiTransport(a.getString("host").trim(), a.optInt("port", 35000)))
        "connectBle" -> bleConnect(a.getString("addr"))
        "disconnect" -> { transport?.close(); transport = null; elm = null; ok() }
        "live" -> live()
        "dtc" -> dtc()
        "request" -> request(a)
        "lamp" -> lamp(a)
        "readDid" -> readDid(a)
        "writeDid" -> writeDid(a)
        "restoreDid" -> restoreDid(a)
        "log" -> ok { put("log", logs.joinToString("\n")) }
        else -> err("أمر غير معروف")
    }

    // ------------------------------------------------------------------ connection

    private suspend fun scan(): JSONObject {
        if (!hasBtPerm()) { askBtPerm(); return err("أعطِ التطبيق صلاحية البلوتوث ثم اضغط بحث مرة ثانية.") }
        val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) return err("شغّل البلوتوث أولًا.")
        val found = LinkedHashMap<String, String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) {
                val n = try { r.device.name } catch (_: Exception) { null } ?: r.scanRecord?.deviceName ?: "جهاز بدون اسم"
                found[r.device.address] = n
            }
        }
        val sc = ad.bluetoothLeScanner ?: return err("البلوتوث لا يدعم البحث.")
        sc.startScan(cb)
        delay(6000)
        try { sc.stopScan(cb) } catch (_: Exception) {}
        return ok { put("devices", JSONArray(found.map { JSONObject().put("addr", it.key).put("name", it.value) })) }
    }

    private suspend fun bleConnect(addr: String): JSONObject {
        if (!hasBtPerm()) { askBtPerm(); return err("أعطِ التطبيق صلاحية البلوتوث.") }
        val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        return connect(BleTransport(ctx, ad.getRemoteDevice(addr)))
    }

    private suspend fun connect(t: ObdTransport): JSONObject {
        transport?.close(); transport = null; elm = null
        return try {
            t.connect()
            val e = Elm(t, ::log)
            val info = e.init()
            transport = t; elm = e
            val v = e.voltage(); val vin = e.vin()
            ok { put("info", info); put("volts", v ?: JSONObject.NULL); put("vin", vin ?: JSONObject.NULL) }
        } catch (ex: Exception) {
            t.close(); err(ex.message ?: "تعذّر الاتصال")
        }
    }

    // ------------------------------------------------------------------ reading (real values only)

    private suspend fun pid(e: Elm, code: String): ByteArray? {
        val b = Elm.parse(e.cmd(code, 2500)) ?: return null
        return if (b.size >= 3 && b[0] == 0x41.toByte()) b else null
    }

    private suspend fun live(): JSONObject {
        val e = elm ?: return err("غير متصل")
        fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
        val o = JSONObject()
        e.rpm()?.let { o.put("rpm", it) }
        pid(e, "010D")?.let { o.put("speed", u(it, 2)) }
        pid(e, "0105")?.let { o.put("coolant", u(it, 2) - 40) }
        pid(e, "010F")?.let { o.put("intake", u(it, 2) - 40) }
        pid(e, "0111")?.let { o.put("throttle", Math.round(u(it, 2) * 100.0 / 255)) }
        pid(e, "0104")?.let { o.put("load", Math.round(u(it, 2) * 100.0 / 255)) }
        e.voltage()?.let { o.put("volts", it) }
        return ok { put("v", o) }
    }

    private suspend fun dtc(): JSONObject {
        val e = elm ?: return err("غير متصل")
        val b = Elm.parse(e.cmd("03", 5000)) ?: return ok { put("codes", JSONArray()); put("note", "ما فيه أعطال مخزّنة أو لم ترد الوحدة") }
        if (b.isEmpty() || b[0] != 0x43.toByte()) return ok { put("codes", JSONArray()); put("note", "رد غير متوقع") }
        var d = b.copyOfRange(1, b.size)
        if (d.size % 2 == 1) d = d.copyOfRange(1, d.size)       // CAN adds a count byte
        val out = JSONArray()
        var i = 0
        while (i + 1 < d.size) {
            val x = d[i].toInt() and 0xFF; val y = d[i + 1].toInt() and 0xFF
            if (x != 0 || y != 0) {
                val l = "PCBU"[x shr 6]
                out.put("%c%d%X%02X".format(l, (x shr 4) and 3, x and 0xF, y))
            }
            i += 2
        }
        return ok { put("codes", out) }
    }

    // ------------------------------------------------------------------ guarded requests

    private fun reply(r: UdsReply): JSONObject =
        JSONObject().put("ok", r.ok).put("hex", r.data.joinToString("") { "%02X".format(it) }).put("msg", if (r.ok) "نجح" else r.explain())

    private suspend fun request(a: JSONObject): JSONObject {
        val e = elm ?: return err("غير متصل")
        val tx = a.getString("tx").trim().uppercase(); val rx = a.getString("rx").trim().uppercase()
        val hex = a.getString("hex").replace(" ", "").uppercase()
        if (!Safety.validCanId(tx) || !Safety.validCanId(rx)) return err("عنوان الوحدة 3 خانات مثل 7E0")
        if (!Safety.validHex(hex)) return err("الأمر لازم HEX زوجي")
        if (Safety.isBlocked(hex)) return err("هذه الخدمة (برمجة/ريست/مفتاح أمان) محجوبة.")
        if (!Safety.isReadOnly(hex) && !a.optBoolean("allowWrite")) return err("هذا أمر كتابة. فعّل الوضع المتقدم.")
        return reply(e.request(tx, rx, hex))
    }

    private suspend fun lamp(a: JSONObject): JSONObject {
        val e = elm ?: return err("غير متصل")
        val tx = a.getString("tx").trim().uppercase(); val rx = a.getString("rx").trim().uppercase()
        val ses = a.optString("session").trim(); val on = a.getString("on").replace(" ", "").uppercase(); val off = a.optString("off").replace(" ", "").uppercase()
        if (!Safety.validCanId(tx) || !Safety.validCanId(rx)) return err("عنوان الوحدة 3 خانات مثل 7C0")
        if (!Safety.lampAllowed(on) || (off.isNotEmpty() && !Safety.lampAllowed(off))) return err("المسموح فقط الخدمات 2F و 31 لاختبار اللوحة.")
        val hold = a.optLong("holdMs", 5000).coerceIn(1000, 10000)
        return try {
            if (ses.isNotEmpty()) e.request(tx, rx, "10$ses")
            val r = e.request(tx, rx, on)
            if (r.ok) { delay(hold); ok { put("msg", "الوحدة قبلت الأمر. تأكد بنظرك من اللوحة.") } } else err(r.explain())
        } finally {
            if (off.isNotEmpty()) try { e.request(tx, rx, off) } catch (_: Exception) {}
        }
    }

    private fun bytesHex(b: ByteArray, n: Int): String? = if (b.size >= 3 + n) b.copyOfRange(3, 3 + n).joinToString("") { "%02X".format(it) } else null

    private suspend fun readDid(a: JSONObject): JSONObject {
        val e = elm ?: return err("غير متصل")
        val tx = a.getString("tx").trim().uppercase(); val rx = a.getString("rx").trim().uppercase(); val did = a.getString("did").trim().uppercase()
        val n = a.optInt("bytes", 1).coerceIn(1, 4)
        if (!Safety.validCanId(tx) || !Safety.validCanId(rx) || !Safety.validDid(did)) return err("عنوان الوحدة أو DID غير صحيح.")
        val ses = a.optString("session").trim()
        if (ses.isNotEmpty()) e.request(tx, rx, "10$ses")
        val r = e.request(tx, rx, "22$did")
        val h = if (r.ok) bytesHex(r.data, n) else null
        return if (h != null) ok { put("hex", h) } else err(if (r.ok) "رد أقصر من المتوقع" else r.explain())
    }

    private suspend fun guards(e: Elm): String? {
        val rpm = e.rpm()
        if (rpm == null || rpm > 0) return "أطفئ المحرك (الإشعال ON فقط) قبل أي كتابة."
        val v = e.voltage()
        if (v == null || v < 12.0) return "جهد البطارية منخفض (${v ?: "؟"} فولت). وصّل شاحن."
        return null
    }

    private suspend fun writeDid(a: JSONObject): JSONObject {
        val e = elm ?: return err("غير متصل")
        val tx = a.getString("tx").trim().uppercase(); val rx = a.getString("rx").trim().uppercase(); val did = a.getString("did").trim().uppercase()
        val n = a.optInt("bytes", 1).coerceIn(1, 4)
        val newHex = a.getString("newHex").uppercase()
        if (!Safety.validCanId(tx) || !Safety.validCanId(rx) || !Safety.validDid(did)) return err("عنوان الوحدة أو DID غير صحيح.")
        if (newHex.length != n * 2 || !Safety.validHex(newHex)) return err("حجم القيمة لا يطابق الحقل.")
        guards(e)?.let { return err(it) }
        val ses = a.optString("session").trim()
        if (ses.isNotEmpty()) e.request(tx, rx, "10$ses")
        val old = e.request(tx, rx, "22$did")
        val oldHex = (if (old.ok) bytesHex(old.data, n) else null) ?: return err("ما قدرت أقرأ القيمة الحالية للنسخ الاحتياطي: " + old.explain())
        val w = e.request(tx, rx, "2E$did$newHex")
        if (!w.ok) return err(w.explain()).put("oldHex", oldHex)
        val back = e.request(tx, rx, "22$did")
        val backHex = if (back.ok) bytesHex(back.data, n) else null
        return ok { put("oldHex", oldHex); put("newHex", newHex); put("verified", backHex == newHex) }
    }

    private suspend fun restoreDid(a: JSONObject): JSONObject {
        val e = elm ?: return err("غير متصل")
        val tx = a.getString("tx").trim().uppercase(); val rx = a.getString("rx").trim().uppercase(); val did = a.getString("did").trim().uppercase()
        val hex = a.getString("hex").uppercase()
        if (!Safety.validCanId(tx) || !Safety.validCanId(rx) || !Safety.validDid(did) || !Safety.validHex(hex)) return err("بيانات غير صحيحة.")
        guards(e)?.let { return err(it) }
        val ses = a.optString("session").trim()
        if (ses.isNotEmpty()) e.request(tx, rx, "10$ses")
        val r = e.request(tx, rx, "2E$did$hex")
        return if (r.ok) ok { put("msg", "تم إرجاع القيمة القديمة.") } else err(r.explain())
    }
}
