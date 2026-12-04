package com.weatherlink.protocolanalyzer

import java.io.ByteArrayOutputStream

object ProtocolEngine {
    val CONTROL_TOKENS: Map<String, Byte> = mapOf(
        "{NUL}" to 0x00.toByte(),
        "{SOH}" to 0x01.toByte(),
        "{STX}" to 0x02.toByte(),
        "{ETX}" to 0x03.toByte(),
        "{EOT}" to 0x04.toByte(),
        "{ENQ}" to 0x05.toByte(),
        "{ACK}" to 0x06.toByte(),
        "{BEL}" to 0x07.toByte(),
        "{BS}"  to 0x08.toByte(),
        "{TAB}" to 0x09.toByte(),
        "{HT}"  to 0x09.toByte(),
        "{LF}"  to 0x0A.toByte(),
        "{VT}"  to 0x0B.toByte(),
        "{FF}"  to 0x0C.toByte(),
        "{CR}"  to 0x0D.toByte(),
        "{NAK}" to 0x15.toByte(),
        "{ESC}" to 0x1B.toByte()
    )

    private val REV_TOKENS: Map<Int, String> = mapOf(
        0x00 to "{NUL}", 0x01 to "{SOH}", 0x02 to "{STX}", 0x03 to "{ETX}",
        0x04 to "{EOT}", 0x05 to "{ENQ}", 0x06 to "{ACK}", 0x07 to "{BEL}",
        0x08 to "{BS}",  0x09 to "{HT}",  0x0A to "{LF}",  0x0B to "{VT}",
        0x0C to "{FF}",  0x0D to "{CR}",  0x15 to "{NAK}", 0x1B to "{ESC}"
    )

    fun parseAsciiWithTokens(input: String): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < input.length) {
            if (input[i] == '{') {
                val close = input.indexOf('}', i)
                if (close != -1) {
                    val tok = input.substring(i, close + 1).uppercase()
                    val mapped = CONTROL_TOKENS[tok]
                    if (mapped != null) {
                        out.write(mapped.toInt() and 0xFF)
                        i = close + 1
                        continue
                    }
                    if (tok.startsWith("{0X") && tok.length == 6) {
                        val hexPart = tok.substring(3, 5)
                        val v = hexPart.toIntOrNull(16)
                        if (v != null) {
                            out.write(v)
                            i = close + 1
                            continue
                        }
                    }
                }
            }
            out.write(input[i].code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    fun parseHex(input: String): ByteArray {
        val cleaned = input
            .replace("0x", " ", ignoreCase = true)
            .replace(Regex("[,;:\\-]+"), " ")
            .trim()
        if (cleaned.isEmpty()) return ByteArray(0)
        val tokens = cleaned.split(Regex("\\s+"))
        if (tokens.size == 1 && tokens[0].length > 2) {
            require(tokens[0].length % 2 == 0) { "HEX 길이는 짝수여야 합니다." }
            return ByteArray(tokens[0].length / 2) { idx ->
                tokens[0].substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }
        return ByteArray(tokens.size) { idx ->
            val v = tokens[idx].toIntOrNull(16)
                ?: throw IllegalArgumentException("잘못된 HEX 값: ${tokens[idx]}")
            require(v in 0..255) { "바이트 범위 초과: ${tokens[idx]}" }
            v.toByte()
        }
    }

    fun calcCrc16Modbus(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x0001) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xFFFF
    }

    fun buildFrame(mode: String, raw: String, crcMode: String, eolMode: String): ByteArray {
        val payload = if (mode == "HEX") parseHex(raw) else parseAsciiWithTokens(raw)
        if (payload.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        out.write(payload)

        when (crcMode) {
            "CRC-16 (Modbus LE)" -> {
                val c = calcCrc16Modbus(payload)
                out.write(c and 0xFF)
                out.write((c ushr 8) and 0xFF)
            }
            "CRC-16 (Modbus BE)" -> {
                val c = calcCrc16Modbus(payload)
                out.write((c ushr 8) and 0xFF)
                out.write(c and 0xFF)
            }
            "Checksum-8 (Sum)" -> {
                var sum = 0
                for (b in payload) sum = (sum + (b.toInt() and 0xFF)) and 0xFF
                out.write(sum)
            }
            "XOR-8" -> {
                var xr = 0
                for (b in payload) xr = (xr xor (b.toInt() and 0xFF)) and 0xFF
                out.write(xr)
            }
        }

        when (eolMode) {
            "CR (0D)" -> out.write(0x0D)
            "LF (0A)" -> out.write(0x0A)
            "CRLF (0D0A)" -> {
                out.write(0x0D)
                out.write(0x0A)
            }
        }
        return out.toByteArray()
    }

    fun toHexString(data: ByteArray): String =
        data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun toReadableAscii(data: ByteArray): String {
        val sb = StringBuilder()
        for (b in data) {
            val v = b.toInt() and 0xFF
            val tok = REV_TOKENS[v]
            when {
                tok != null -> sb.append(tok)
                v in 32..126 -> sb.append(v.toChar())
                else -> sb.append("{0x%02X}".format(v))
            }
        }
        return sb.toString()
    }

    fun analyzePacket(dir: String, data: ByteArray): String {
        val sb = StringBuilder()
        sb.appendLine("[$dir] 길이: ${data.size} Bytes")
        sb.appendLine("HEX  : ${toHexString(data)}")
        sb.appendLine("ASCII: ${toReadableAscii(data)}")

        val stxIdx = data.indexOf(0x02.toByte())
        if (stxIdx >= 0) {
            val header = String(data.copyOfRange(0, stxIdx), Charsets.ISO_8859_1).trim()
            val etxIdx = data.indexOf(0x03.toByte())
            val endBody = if (etxIdx > stxIdx) etxIdx else data.size
            val body = String(data.copyOfRange(stxIdx + 1, endBody), Charsets.ISO_8859_1).trim()
            val fields = body.split(Regex("\\s+")).filter { it.isNotEmpty() }
            sb.appendLine("----------------------------------------")
            sb.appendLine("★ STX 전문 필드 분석 (헤더: $header)")
            fields.forEachIndexed { i, f ->
                sb.appendLine("  #${"%02d".format(i + 1)}: $f")
            }
        }

        if (data.size >= 4) {
            val body = data.copyOfRange(0, data.size - 2)
            val crc = calcCrc16Modbus(body)
            sb.appendLine("----------------------------------------")
            sb.appendLine("★ CRC-16 Modbus LE 계산: %02X %02X".format(crc and 0xFF, (crc ushr 8) and 0xFF))
        }
        return sb.toString()
    }
}
