package com.sakina.cardev

/** What the app is allowed to send. Flashing, resets and security access are never sent. */
object Safety {
    private val lampSids = setOf(0x2F, 0x31, 0x10, 0x3E)
    private val blocked = setOf(0x11, 0x27, 0x28, 0x34, 0x35, 0x36, 0x37, 0x38, 0x3D, 0x85, 0x87, 0x14)
    private val readOnly = setOf(0x01, 0x02, 0x03, 0x07, 0x09, 0x0A, 0x19, 0x22, 0x3E, 0x10, 0x23, 0x24, 0x2A)

    fun validHex(hex: String): Boolean {
        val h = hex.replace(" ", "")
        return h.length >= 2 && h.length % 2 == 0 && h.all { it in "0123456789abcdefABCDEF" }
    }
    fun sid(hex: String): Int = hex.replace(" ", "").take(2).toInt(16)
    fun lampAllowed(hex: String) = validHex(hex) && sid(hex) in lampSids
    fun isBlocked(hex: String) = validHex(hex) && sid(hex) in blocked
    fun isReadOnly(hex: String) = validHex(hex) && sid(hex) in readOnly
    fun validCanId(id: String) = Regex("^[0-9A-Fa-f]{3}$").matches(id.trim())
    fun validDid(d: String) = Regex("^[0-9A-Fa-f]{4}$").matches(d.trim())
}
