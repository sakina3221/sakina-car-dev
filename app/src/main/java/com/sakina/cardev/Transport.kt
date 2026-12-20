package com.sakina.cardev

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** A pipe to an ELM327 adapter. Sends one text command and returns everything up to the '>' prompt. */
interface ObdTransport {
    suspend fun connect()
    fun close()
    suspend fun exchange(cmd: String, timeoutMs: Long = 4000): String
}

/** ELM327 over WiFi: a plain TCP socket (usually 192.168.0.10, port 35000). */
class WifiTransport(private val host: String, private val port: Int) : ObdTransport {
    private var socket: Socket? = null

    override suspend fun connect() = withContext(Dispatchers.IO) {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000)
        socket = s
    }

    override fun close() { try { socket?.close() } catch (_: Exception) {}; socket = null }

    override suspend fun exchange(cmd: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val s = socket ?: throw IllegalStateException("غير متصل")
        s.soTimeout = 300
        val out = s.getOutputStream()
        val inp = s.getInputStream()
        while (inp.available() > 0) inp.read()          // drop leftovers
        out.write((cmd + "\r").toByteArray()); out.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            try {
                val b = inp.read()
                if (b < 0) throw IllegalStateException("انقطع الاتصال")
                val ch = b.toChar()
                if (ch == '>') return@withContext sb.toString()
                sb.append(ch)
            } catch (_: java.net.SocketTimeoutException) { /* keep waiting */ }
        }
        sb.toString()
    }
}

/** ELM327 over Bluetooth Low Energy (the kind iPhones can also use). */
@SuppressLint("MissingPermission")
class BleTransport(private val ctx: Context, private val device: BluetoothDevice) : ObdTransport {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    private val ready = CompletableDeferred<Boolean>()

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) { ready.complete(false); rx.close() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            var notify: BluetoothGattCharacteristic? = null
            var write: BluetoothGattCharacteristic? = null
            for (svc in g.services) {
                val id = svc.uuid.toString().lowercase()
                if (id.startsWith("00001800") || id.startsWith("00001801")) continue
                var n: BluetoothGattCharacteristic? = null
                var w: BluetoothGattCharacteristic? = null
                for (c in svc.characteristics) {
                    val p = c.properties
                    if (n == null && (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) n = c
                    if (w == null && (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c
                }
                if (n != null && w != null) { notify = n; write = w; break }
            }
            if (notify == null || write == null) { ready.complete(false); return }
            writeChar = write
            g.setCharacteristicNotification(notify, true)
            val d = notify.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (d == null) { ready.complete(true); return }
            @Suppress("DEPRECATION")
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { ready.complete(true) }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { rx.trySend(it.copyOf()) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            rx.trySend(value.copyOf())
        }
    }

    override suspend fun connect() {
        gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(10_000) { ready.await() } ?: false
        if (!ok) { close(); throw IllegalStateException("تعذّر الاتصال بالجهاز عبر BLE (تأكد أنه جهاز BLE وليس بلوتوث عادي)") }
    }

    override fun close() { try { gatt?.close() } catch (_: Exception) {}; gatt = null }

    @Suppress("DEPRECATION")
    override suspend fun exchange(cmd: String, timeoutMs: Long): String {
        val g = gatt ?: throw IllegalStateException("غير متصل")
        val c = writeChar ?: throw IllegalStateException("غير متصل")
        while (rx.tryReceive().isSuccess) { /* drop leftovers */ }
        val bytes = (cmd + "\r").toByteArray()
        var i = 0
        while (i < bytes.size) {
            val chunk = bytes.copyOfRange(i, minOf(i + 20, bytes.size))
            c.writeType = if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = chunk
            g.writeCharacteristic(c)
            delay(25)
            i += 20
        }
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val part = withTimeoutOrNull(300) { rx.receiveCatching().getOrNull() } ?: continue
            val s = String(part)
            val idx = s.indexOf('>')
            if (idx >= 0) { sb.append(s.substring(0, idx)); return sb.toString() }
            sb.append(s)
        }
        return sb.toString()
    }
}
