package com.longapp.nf274slaser

import java.util.UUID

object Nf274sProtocol {
    const val DEVICE_NAME_PREFIX = "NF27-"

    val SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val WRITE_UUID: UUID = UUID.fromString("0000fff6-0000-1000-8000-00805f9b34fb")
    val NOTIFY_UUID: UUID = UUID.fromString("0000fff7-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private fun buildCmd(cmd: Int, flag: Int = 0x00): ByteArray {
        val frame = byteArrayOf(
            0xAA.toByte(),
            0x55.toByte(),
            cmd.toByte(),
            flag.toByte(),
            0x0D.toByte(),
            0x00.toByte()
        )
        var bcc = 0
        for (i in 0..4) {
            bcc = bcc xor (frame[i].toInt() and 0xFF)
        }
        frame[5] = bcc.toByte()
        return frame
    }

    val CMD_POWER_OFF = buildCmd(0x80, 0x01) // AA 55 80 01 0D 73
    val CMD_LASER_ON = buildCmd(0x81, 0x01)  // AA 55 81 01 0D 72
    val CMD_LASER_OFF = buildCmd(0x81, 0x00) // AA 55 81 00 0D 73
    val CMD_STATE = buildCmd(0x82, 0x00)     // AA 55 82 00 0D 70
    val CMD_MEASURE = buildCmd(0x83, 0x00)   // AA 55 83 00 0D 71

    sealed class ParseResult {
        data class Distance(val mm: Int, val statusS1: Int = -1, val statusS0: Int = -1) : ParseResult()
        data class InvalidReading(val rawHex: String) : ParseResult()
        data class Ack(val cmd: Int, val statusS1: Int = -1, val statusS0: Int = -1) : ParseResult()
        object Unknown : ParseResult()
    }

    fun toHex(data: ByteArray): String =
        data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun parseFrame(data: ByteArray): ParseResult {
        if (data.size < 13) return ParseResult.Unknown
        if ((data[0].toInt() and 0xFF) != 0xCC || (data[1].toInt() and 0xFF) != 0x33) {
            return ParseResult.Unknown
        }
        var bcc = 0
        for (i in 0..11) {
            bcc = bcc xor (data[i].toInt() and 0xFF)
        }
        if (bcc != (data[12].toInt() and 0xFF)) return ParseResult.Unknown

        val cmd = data[2].toInt() and 0xFF
        val flag = data[3].toInt() and 0xFF
        val status = data[4].toInt() and 0xFF
        // Only CMD 0x82 (STATE) carries valid hardware flags in bytes 9..10 (S1, S0)
        val s1 = if (cmd == 0x82) (data[9].toInt() and 0xFF) else -1
        val s0 = if (cmd == 0x82) (data[10].toInt() and 0xFF) else -1
        if (cmd == 0x83 && flag == 0x00) {
            return if (status == 0x59) { // 'Y'
                val mm = ((data[5].toInt() and 0xFF) shl 24) or
                    ((data[6].toInt() and 0xFF) shl 16) or
                    ((data[7].toInt() and 0xFF) shl 8) or
                    (data[8].toInt() and 0xFF)
                ParseResult.Distance(mm, -1, -1)
            } else {
                ParseResult.InvalidReading(toHex(data))
            }
        }
        return ParseResult.Ack(cmd, s1, s0)
    }
}
