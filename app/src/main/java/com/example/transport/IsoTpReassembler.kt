package com.example.transport

/**
 * Standard ELM327 ISO-TP multi-frame & single-frame UDS response reassembler.
 *
 * Handles standard ELM327-class adapters (e.g. Veepeak OBDCheck BLE+) without
 * STN/MIC hardware shortcuts:
 * - Strips prompts (`>`), echoes, `SEARCHING...`, `BUS INIT...`, whitespace.
 * - Strips ISO-TP total length lines (e.g. `017`, `00D`).
 * - Strips ISO-TP sequence frame prefixes (`0:`, `1:`, `2:` ...).
 * - Extracts payload starting at expected positive response prefix (e.g. `62255A`, `59`).
 */
object IsoTpReassembler {

    private val FRAME_PREFIX_REGEX = Regex("^[0-9A-F]:")
    private val HEX_ONLY_REGEX = Regex("^[0-9A-F]+$")

    data class ReassembledFrame(
        val hex: String,
        val bytes: ByteArray,
        val declaredLength: Int? = null,
        val isNegativeResponse: Boolean = false,
        val nrcCode: Int? = null,
        val nrcDescription: String? = null
    )

    fun reassemble(rawResponse: String, expectedPrefix: String? = null): ReassembledFrame {
        val cleanLines = rawResponse
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { it.replace(">", "").trim().uppercase() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("SEARCHING") &&
                    !line.startsWith("BUS INIT") &&
                    line != "OK" &&
                    line != "NO DATA" &&
                    line != "STOPPED" &&
                    !line.startsWith("UNABLE") &&
                    !line.startsWith("CAN ERROR")
            }

        var declaredByteLength: Int? = null
        val payloadBuilder = StringBuilder()

        for (rawLine in cleanLines) {
            val noSpaces = rawLine.replace(" ", "")

            // 3-hex-char line before 0: frame is ISO-TP total byte count (e.g. "017" = 23 bytes)
            if (noSpaces.length == 3 && HEX_ONLY_REGEX.matches(noSpaces) && payloadBuilder.isEmpty()) {
                declaredByteLength = noSpaces.toIntOrNull(16)
                continue
            }

            // Multi-frame numbered line e.g. "0:62255A00..." or "1:01F4..."
            val stripped = if (FRAME_PREFIX_REGEX.containsMatchIn(noSpaces)) {
                noSpaces.substring(2)
            } else {
                noSpaces
            }

            // Skip echoed request line if it wasn't suppressed
            if (HEX_ONLY_REGEX.matches(stripped)) {
                payloadBuilder.append(stripped)
            }
        }

        var combined = payloadBuilder.toString()

        // If expected prefix (e.g. "62255A" or "59") is specified, slice from its occurrence
        val target = expectedPrefix?.trim()?.uppercase()?.replace(" ", "")
        if (!target.isNullOrEmpty()) {
            val idx = combined.indexOf(target)
            if (idx >= 0) {
                combined = combined.substring(idx)
            }
        }

        // Trim to exact ISO-TP declared byte length when available
        if (declaredByteLength != null && combined.length >= declaredByteLength * 2) {
            combined = combined.substring(0, declaredByteLength * 2)
        }

        // Ensure even number of hex characters
        if (combined.length % 2 != 0) {
            combined = combined.dropLast(1)
        }

        // Detect UDS Negative Response (7F <SID> <NRC>)
        if (combined.startsWith("7F") && combined.length >= 6) {
            val nrc = combined.substring(4, 6).toIntOrNull(16) ?: 0
            return ReassembledFrame(
                hex = combined,
                bytes = hexToBytes(combined),
                declaredLength = declaredByteLength,
                isNegativeResponse = true,
                nrcCode = nrc,
                nrcDescription = describeNrc(nrc)
            )
        }

        return ReassembledFrame(
            hex = combined,
            bytes = hexToBytes(combined),
            declaredLength = declaredByteLength
        )
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(" ", "")
        val len = clean.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it) }

    fun describeNrc(nrc: Int): String = when (nrc) {
        0x10 -> "General Reject"
        0x11 -> "Service Not Supported"
        0x12 -> "Sub-Function Not Supported"
        0x13 -> "Incorrect Message Length"
        0x22 -> "Conditions Not Correct"
        0x24 -> "Request Sequence Error"
        0x31 -> "Request Out Of Range"
        0x33 -> "Security Access Denied"
        0x35 -> "Invalid Key"
        0x78 -> "Response Pending"
        0x7E -> "Sub-Function Not Supported In Active Session"
        0x7F -> "Service Not Supported In Active Session"
        else -> "UDS NRC 0x%02X".format(nrc)
    }
}
