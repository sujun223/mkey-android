package com.mkey.carkey

/**
 * KD01 蓝牙钥匙协议（与 iOS 版同一套帧结构，真机验证过）
 *
 * 握手：55 AA 2E | 10 | LEN | 04 | 02 | 密码(3B) | CRC8
 * 指令：55 AA 2E | 10 | LEN | 0A | 02 | 随机码 | 子码 | CRC8
 * 子码：开锁 01 / 锁车 02 / 尾箱 04 / 寻车 08
 */
object Kd {

    private val table = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
        c
    }

    fun crc8(b: ByteArray, from: Int): Int {
        var c = 0
        for (i in from until b.size) c = table[(c xor (b[i].toInt() and 0xFF)) and 0xFF]
        return c
    }

    fun hexToBytes(s: String): ByteArray {
        val clean = s.filter { it.isLetterOrDigit() }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun bytesToHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02X", x.toInt() and 0xFF))
        return sb.toString()
    }

    fun pack(cmd: String, trcd: String, rest: String): ByteArray {
        val body = trcd + rest
        val len = body.length / 2
        val head = "55AA2E" + cmd + String.format("%04X", len) + body
        val bytes = hexToBytes(head)
        return bytes + byteArrayOf(crc8(bytes, 3).toByte())
    }

    fun passwordFor(name: String?): String {
        val up = (name ?: "").uppercase()
        if (up.contains("A0BB")) return "402552"
        if (up.contains("F2F8")) return "210609"
        return "000000"
    }

    fun resetFrame(pwd: String) = pack("10", "04", "02$pwd")
    fun commandFrame(randkey: String, sub: String) = pack("10", "0A", "02$randkey$sub")

    fun isKeyModule(name: String?): Boolean {
        val n = name ?: return false
        if (n.startsWith("PhoneAsKey")) return true
        return Regex("^F[0-9A-F]{11}$").matches(n.uppercase())
    }

    /** 一帧总字节数 = LEN + 7 */
    fun frameLength(hex: String): Int {
        if (hex.length < 12) return 0
        val n = try { hex.substring(8, 12).toInt(16) } catch (e: Exception) { 0 }
        return if (n > 0 && n < 260) n + 7 else 0
    }
}

/** 控车指令子码 */
object Sub {
    const val UNLOCK = "01"
    const val LOCK = "02"
    const val TRUNK = "04"
    const val FIND = "08"

    fun title(sub: String) = when (sub) {
        UNLOCK -> "解锁"
        LOCK -> "上锁"
        TRUNK -> "尾箱"
        FIND -> "寻车"
        else -> "指令"
    }
}