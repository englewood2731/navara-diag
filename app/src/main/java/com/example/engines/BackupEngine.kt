package com.example.engines

import com.example.data.BackupSnapshotEntity
import com.example.data.BackupSnapshotStore
import com.example.transport.ElmTransportException
import com.example.transport.ElmWorker
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupRequiredException(message: String) : IllegalStateException(message)

@Serializable
data class BackupPayload(
    val ecuName: String,
    val txHeader: String,
    val rxFilter: String,
    val screenName: String,
    val reason: String,
    val timestampMs: Long,
    val didValues: Map<String, String>, // DID/Service ("2180" or 4-hex DID) -> raw data bytes hex
    val injectorCodesAscii: Map<String, String> = emptyMap(),
    val isPartial: Boolean = false,
    val missingDids: List<String> = emptyList(),
    val captureSource: String = "UNKNOWN", // "LIVE", "REPLAY", or "UNKNOWN"
    val transportUri: String = ""
)

/**
 * Mandatory pre-write & live READ_ONLY SID309 injector backup engine.
 *
 * Confirmed against SID309_87_700_88_820_V01 (d23_can_headers_and_alliance_ecus.txt §2):
 * - 22FD0D..22FD10 : Factory corrections of the injector I2C data (cyl 1–4)
 * - 22FD1D, 22FD3C, 22FD3D, 22FD3E : Factory I2C checksums (cyl 1–4)
 * - 22FE61..22FE64 : Factory ICVA 0km corrections in ASCII (cyl 1–4)
 * - 2180           : RenaultR2 Identification
 * - 22F187         : Part Number
 * - 22F190         : VIN + CRC
 *
 * Safe READ_ONLY live injector snapshots are enabled on live transports (TCP, BLE, Classic BT).
 * Manual READ_ONLY snapshots can opt into `allowPartial = true` so if some injector DIDs return
 * NRC 0x31 on a live ECU, captured codes are still preserved as `INJECTOR_BACKUP_PARTIAL`.
 * Pre-write backups strictly keep `allowPartial = false` and refuse writes if any of the 12
 * injector DIDs are missing.
 */
class BackupEngine(
    private val worker: ElmWorker,
    private val store: BackupSnapshotStore
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    /**
     * Captures a READ_ONLY SID309 injector + identification + adaptation snapshot (or F187/F190
     * for secondary modules). Safe to invoke in READ_ONLY mode on live transports.
     *
     * @param allowPartial When `true` (manual READ_ONLY backups), saves captured codes flagged
     * `PARTIAL` with `missingDids` populated if some DIDs return NRC 0x31 / timeout. When `false`
     * (mandatory pre-write backups), strictly refuses unless all 12 injector DIDs succeed.
     */
    suspend fun snapshotTarget(
        ecuName: String,
        target: ElmWorker.EcuTarget,
        reason: String,
        allowPartial: Boolean = false
    ): BackupSnapshotEntity {
        val isSid309 = target.txHeader.equals("7E0", ignoreCase = true)
        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        if (isSid309) {
            // Read RenaultR2 Identification (2180 -> 6180...)
            val identFrame = try {
                worker.sendUds(
                    command = "2180",
                    target = target,
                    expectedPrefix = "6180",
                    priority = ElmWorker.Priority.HIGH,
                    verifiedForLive = true
                )
            } catch (fatal: ElmTransportException) {
                throw fatal
            } catch (_: Exception) {
                null
            }
            if (identFrame != null && !identFrame.isNegativeResponse && identFrame.hex.startsWith("6180") && identFrame.hex.length > 4) {
                captured["2180"] = identFrame.hex.substring(4)
            }
        }

        val didsToCapture = if (isSid309) {
            SID309_CRITICAL_DIDS
        } else {
            listOf("F187", "F190")
        }

        for (did in didsToCapture) {
            val frame = try {
                worker.sendUds(
                    command = "22$did",
                    target = target,
                    expectedPrefix = "62$did",
                    priority = ElmWorker.Priority.HIGH,
                    verifiedForLive = true
                )
            } catch (fatal: ElmTransportException) {
                throw fatal
            } catch (e: Exception) {
                if (!allowPartial) throw e
                null
            }
            val prefix = "62$did"
            if (frame != null && !frame.isNegativeResponse && frame.hex.startsWith(prefix) && frame.hex.length > prefix.length) {
                val dataHex = frame.hex.substring(prefix.length)
                captured[did] = dataHex
                when (did) {
                    in INJECTOR_I2C_DATA_DIDS -> {
                        val cyl = INJECTOR_I2C_DATA_DIDS.indexOf(did) + 1
                        injectorCodes["I2C_CYL_$cyl ($did)"] = dataHex
                    }
                    in INJECTOR_I2C_CKS_DIDS -> {
                        val cyl = INJECTOR_I2C_CKS_DIDS.indexOf(did) + 1
                        injectorCodes["I2C_CKS_$cyl ($did)"] = dataHex
                    }
                    in INJECTOR_ICVA_ASCII_DIDS -> {
                        val cyl = INJECTOR_ICVA_ASCII_DIDS.indexOf(did) + 1
                        injectorCodes["ICVA_CYL_$cyl ($did)"] = hexToAsciiSafe(dataHex)
                    }
                }
            }
        }

        val missingInjectors = if (isSid309) {
            INJECTOR_DIDS.filterNot { captured.containsKey(it) }
        } else {
            emptyList()
        }

        val isPartial = isSid309 && missingInjectors.isNotEmpty()

        // Pre-write backups strictly require all 12 confirmed SID309 injector DIDs.
        // Manual READ_ONLY backups with allowPartial=true preserve partial captures instead of discarding.
        if (isSid309 && missingInjectors.isNotEmpty() && !allowPartial) {
            throw BackupRequiredException(
                "SID309 injector backup incomplete (missing DIDs: ${missingInjectors.joinToString()}). Write refused."
            )
        } else if (captured.isEmpty()) {
            throw BackupRequiredException(
                "Backup for $ecuName (${target.txHeader}) captured zero DIDs."
            )
        }

        val now = System.currentTimeMillis()
        val payload = BackupPayload(
            ecuName = ecuName,
            txHeader = target.txHeader,
            rxFilter = target.rxFilter,
            screenName = if (isPartial) "SID309 Injector Snapshot (PARTIAL)" else "SID309 Injector & Ident Snapshot",
            reason = reason,
            timestampMs = now,
            didValues = captured,
            injectorCodesAscii = injectorCodes,
            isPartial = isPartial,
            missingDids = missingInjectors,
            captureSource = if (worker.isLiveTransport) SOURCE_LIVE else SOURCE_REPLAY,
            transportUri = worker.connectionState.value.uri
        )

        val entity = BackupSnapshotEntity(
            timestampMs = now,
            ecuName = ecuName,
            ecuHeader = target.txHeader,
            snapshotType = if (isPartial) SNAPSHOT_TYPE_INJECTOR_PARTIAL else SNAPSHOT_TYPE_INJECTOR,
            screenName = payload.screenName,
            reason = reason,
            payloadJson = json.encodeToString(payload),
            didCount = captured.size
        )
        val id = store.save(entity)
        return entity.copy(id = id)
    }

    suspend fun snapshotDdtScreen(
        ecuName: String,
        target: ElmWorker.EcuTarget,
        screenName: String,
        dids: List<String>,
        reason: String
    ): BackupSnapshotEntity {
        val isSid309 = target.txHeader.equals("7E0", ignoreCase = true)
        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        val fullSet = if (isSid309) {
            (dids + INJECTOR_DIDS + listOf("F187", "F190")).distinct()
        } else {
            dids.distinct()
        }

        for (did in fullSet) {
            val cleanDid = did.uppercase()
            val frame = worker.sendUds(
                command = "22$cleanDid",
                target = target,
                expectedPrefix = "62$cleanDid",
                priority = ElmWorker.Priority.HIGH,
                verifiedForLive = true
            )
            val prefix = "62$cleanDid"
            if (!frame.isNegativeResponse && frame.hex.startsWith(prefix) && frame.hex.length > prefix.length) {
                val dataHex = frame.hex.substring(prefix.length)
                captured[cleanDid] = dataHex
                when (cleanDid) {
                    in INJECTOR_I2C_DATA_DIDS -> {
                        val cyl = INJECTOR_I2C_DATA_DIDS.indexOf(cleanDid) + 1
                        injectorCodes["I2C_CYL_$cyl ($cleanDid)"] = dataHex
                    }
                    in INJECTOR_I2C_CKS_DIDS -> {
                        val cyl = INJECTOR_I2C_CKS_DIDS.indexOf(cleanDid) + 1
                        injectorCodes["I2C_CKS_$cyl ($cleanDid)"] = dataHex
                    }
                    in INJECTOR_ICVA_ASCII_DIDS -> {
                        val cyl = INJECTOR_ICVA_ASCII_DIDS.indexOf(cleanDid) + 1
                        injectorCodes["ICVA_CYL_$cyl ($cleanDid)"] = hexToAsciiSafe(dataHex)
                    }
                }
            }
        }

        if (captured.isEmpty()) {
            throw BackupRequiredException(
                "Pre-write DDT rollback snapshot for '$screenName' captured 0 DIDs. Write refused."
            )
        }

        val missingInjectors = if (isSid309) {
            INJECTOR_DIDS.filterNot { captured.containsKey(it) }
        } else {
            emptyList()
        }

        val now = System.currentTimeMillis()
        val payload = BackupPayload(
            ecuName = ecuName,
            txHeader = target.txHeader,
            rxFilter = target.rxFilter,
            screenName = screenName,
            reason = reason,
            timestampMs = now,
            didValues = captured,
            injectorCodesAscii = injectorCodes,
            isPartial = missingInjectors.isNotEmpty(),
            missingDids = missingInjectors,
            captureSource = if (worker.isLiveTransport) SOURCE_LIVE else SOURCE_REPLAY,
            transportUri = worker.connectionState.value.uri
        )
        val entity = BackupSnapshotEntity(
            timestampMs = now,
            ecuName = ecuName,
            ecuHeader = target.txHeader,
            snapshotType = SNAPSHOT_TYPE_DDT_ROLLBACK,
            screenName = screenName,
            reason = reason,
            payloadJson = json.encodeToString(payload),
            didCount = captured.size
        )
        val id = store.save(entity)
        return entity.copy(id = id)
    }

    fun parsePayload(entity: BackupSnapshotEntity): BackupPayload =
        json.decodeFromString(entity.payloadJson)

    fun formatSnapshotJson(entity: BackupSnapshotEntity): String {
        val payload = parsePayload(entity)
        return json.encodeToString(payload)
    }

    fun formatSnapshotPlainText(entity: BackupSnapshotEntity): String {
        val payload = parsePayload(entity)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val status = if (payload.isPartial || entity.snapshotType == SNAPSHOT_TYPE_INJECTOR_PARTIAL) {
            "PARTIAL (missing: ${payload.missingDids.joinToString(", ").ifEmpty { "unknown" }})"
        } else {
            "COMPLETE"
        }

        return buildString {
            appendLine("=== NAVARA D23 / SID309 ECU BACKUP SNAPSHOT #${entity.id} ===")
            appendLine("Timestamp  : ${fmt.format(Date(payload.timestampMs))}")
            appendLine("ECU        : ${payload.ecuName} (CAN ${payload.txHeader} -> ${payload.rxFilter})")
            appendLine("Type       : ${entity.snapshotType}")
            appendLine("Source     : ${payload.captureSource}")
            appendLine("Status     : $status")
            appendLine("Golden 11594: ${if (isCompleteGoldenInjectorBackup(payload)) "VERIFIED COMPLETE (12/12 + 2180)" else "NOT GOLDEN"}")
            appendLine("Screen     : ${payload.screenName}")
            appendLine("Reason     : ${payload.reason}")
            appendLine("DIDs Saved : ${payload.didValues.size}")
            appendLine()
            appendLine("--- VEHICLE & ECU IDENTIFICATION ---")
            appendLine("VIN (F190)         : ${decodeVinAscii(payload)}")
            appendLine("Part Number (F187) : ${decodePartNumberAscii(payload)}")
            appendLine("Ident (2180)       : ${decodeIdentSummary(payload)}")
            appendLine()
            appendLine("--- SID309 INJECTOR CALIBRATION CODES (CYL 1–4, CLIP ID009–ID012 8-CHAR: CKS+I2C+ICVA[0..1]) ---")
            for (cyl in 1..4) {
                val i2cDid = INJECTOR_I2C_DATA_DIDS[cyl - 1]
                val cksDid = INJECTOR_I2C_CKS_DIDS[cyl - 1]
                val icvaDid = INJECTOR_ICVA_ASCII_DIDS[cyl - 1]
                val i2cVal = payload.didValues[i2cDid] ?: "MISSING"
                val cksVal = payload.didValues[cksDid] ?: "MISSING"
                val icvaRaw = payload.didValues[icvaDid]
                val icvaAscii = icvaRaw?.let { "${hexToAsciiSafe(it)} [$it]" } ?: "MISSING"
                val fullClip = assembleClipInjectorCode(payload, cyl) ?: "INCOMPLETE"
                appendLine("Cyl $cyl | CLIP8=$fullClip | CKS($cksDid)=$cksVal | I2C($i2cDid)=$i2cVal | ICVA($icvaDid)=$icvaAscii")
            }
            if (payload.missingDids.isNotEmpty()) {
                appendLine()
                appendLine("WARNING: Missing injector DIDs (NRC 0x31 / timeout): ${payload.missingDids.joinToString(", ")}")
            }
            appendLine()
            appendLine("--- RAW CAPTURED DID HEX VALUES ---")
            payload.didValues.forEach { (did, rawHex) ->
                val cmdLabel = if (did == "2180") "2180" else "22$did"
                appendLine("$cmdLabel = $rawHex")
            }
        }
    }

    companion object {
        const val SNAPSHOT_TYPE_INJECTOR = "INJECTOR_BACKUP"
        const val SNAPSHOT_TYPE_INJECTOR_PARTIAL = "INJECTOR_BACKUP_PARTIAL"
        const val SNAPSHOT_TYPE_DDT_ROLLBACK = "DDT_ROLLBACK"

        const val SOURCE_LIVE = "LIVE"
        const val SOURCE_REPLAY = "REPLAY"
        const val SOURCE_UNKNOWN = "UNKNOWN"

        /**
         * Confirmed against SID309_87_700_88_820_V01 (d23_can_headers_and_alliance_ecus.txt §2):
         * 22FD0D..22FD10, 22FD1D/3C/3D/3E, 22FE61..22FE64, 2180, 22F187, 22F190 are verified
         * READ_ONLY commands safe on live transports.
         */
        const val INJECTOR_DIDS_VERIFIED_FOR_LIVE = true

        /** Confirmed SID309 Factory I2C data DIDs (cyl 1..4) */
        val INJECTOR_I2C_DATA_DIDS = listOf("FD0D", "FD0E", "FD0F", "FD10")

        /** Confirmed SID309 Factory I2C CKS DIDs (cyl 1..4) */
        val INJECTOR_I2C_CKS_DIDS = listOf("FD1D", "FD3C", "FD3D", "FD3E")

        /** Confirmed SID309 Factory ICVA 0km ASCII DIDs (cyl 1..4) */
        val INJECTOR_ICVA_ASCII_DIDS = listOf("FE61", "FE62", "FE63", "FE64")

        val INJECTOR_DIDS = INJECTOR_I2C_DATA_DIDS + INJECTOR_I2C_CKS_DIDS + INJECTOR_ICVA_ASCII_DIDS

        val SID309_CRITICAL_DIDS = listOf(
            "F187", "F190",
            "FD0D", "FD0E", "FD0F", "FD10",
            "FD1D", "FD3C", "FD3D", "FD3E",
            "FE61", "FE62", "FE63", "FE64",
            "2497", "24A5", "24FD", "24C2", "24FB", "211B", "2482", "2483", "2484", "2488"
        )

        fun hexToAsciiSafe(hex: String): String {
            val sb = StringBuilder()
            for (i in 0 until hex.length - 1 step 2) {
                val code = hex.substring(i, i + 2).toIntOrNull(16) ?: continue
                if (code in 32..126) sb.append(code.toChar())
            }
            return sb.toString().ifEmpty { hex }
        }

        fun decodeVinAscii(payload: BackupPayload): String {
            val raw = payload.didValues["F190"] ?: return "—"
            if (raw.isNotEmpty() && raw.all { it == '0' }) {
                return "— (Unprogrammed 0x00 on ECU 11594)"
            }
            // Standard VIN is 17 ASCII chars (34 hex chars); SID309 F190 appends 2-byte CRC
            val vinHex = if (raw.length >= 34) raw.substring(0, 34) else raw
            val decoded = hexToAsciiSafe(vinHex)
            return if (raw.length > 34) "$decoded (CRC ${raw.substring(34)})" else decoded
        }

        fun decodePartNumberAscii(payload: BackupPayload): String {
            val raw = payload.didValues["F187"] ?: return "— (Use 2180 on ECU 11594)"
            return hexToAsciiSafe(raw)
        }

        fun decodeIdentSummary(payload: BackupPayload): String {
            val raw = payload.didValues["2180"] ?: return "—"
            // Real SID309 ECU 11594 2180 layout (24 bytes after 6180):
            // bytes 0..4 (hex 0..10): Nissan Part (e.g. 4KE9D), byte 5 (10..12): VDIAG (E0),
            // bytes 6..8 (12..18): Supplier (1U9), bytes 9..13 (18..28): Hardware (4JA00)
            if (raw.length >= 28) {
                val part = hexToStrictAscii(raw.substring(0, 10), 5)
                val vdiag = raw.substring(10, 12)
                val supplier = hexToStrictAscii(raw.substring(12, 18), 3)
                val hw = hexToStrictAscii(raw.substring(18, 28), 5)
                if (part != null && supplier != null && hw != null) {
                    return "Part $part • HW $hw • Sup $supplier • VDIAG $vdiag [$raw]"
                }
            }
            val ascii = hexToAsciiSafe(raw)
            return if (ascii != raw && ascii.length >= 4) "$ascii [$raw]" else raw
        }

        /**
         * Validates a single raw injector DID value captured from SID309 (ECU 11594):
         * - CKS (`FD1D`/`FD3C`/`FD3D`/`FD3E`): 2 printable ASCII bytes (4 hex chars)
         * - I2C (`FD0D`..`FD10`): 4 printable ASCII bytes (8 hex chars)
         * - ICVA (`FE61`..`FE64`): 3 raw bytes (6 hex chars) where bytes 0..1 are printable ASCII
         *   (`_22FE61_OCTETS_4_TO_5`) and byte 2 is either `0x00` (real live ECU 11594 NUL pad per
         *   `scen_ecri_calinj5_11594.xml` `UserInputAddByte="00"`) or printable ASCII (`0x30`).
         */
        fun isValidInjectorDidHex(did: String, rawHex: String?): Boolean {
            val hex = rawHex?.trim()?.uppercase() ?: return false
            return when (did.uppercase()) {
                in INJECTOR_I2C_CKS_DIDS -> hex.length == 4 && hexToStrictAscii(hex, 2) != null
                in INJECTOR_I2C_DATA_DIDS -> hex.length == 8 && hexToStrictAscii(hex, 4) != null
                in INJECTOR_ICVA_ASCII_DIDS -> {
                    if (hex.length != 6) return false
                    if (hexToStrictAscii(hex, 2) == null) return false
                    val b2 = hex.substring(4, 6).toIntOrNull(16) ?: return false
                    b2 == 0x00 || b2 in 32..126
                }
                else -> false
            }
        }

        /**
         * Returns true when [payload] contains a complete, hardware-verified SID309 ECU 11594
         * injector backup anchored to `2180` ECU identity (since real 2017 AU D23 ECU 11594
         * returns `7F2212` for `22F187` and all-zeros for `22F190`) and all 12 valid injector DIDs
         * (including trailing `0x00` on `22FE61..FE64`).
         */
        fun isCompleteGoldenInjectorBackup(payload: BackupPayload, requireLiveSource: Boolean = false): Boolean {
            if (!payload.txHeader.equals("7E0", ignoreCase = true)) return false
            if (payload.isPartial) return false
            if (requireLiveSource && payload.captureSource != SOURCE_LIVE) return false
            val ident2180 = payload.didValues["2180"]
            if (ident2180.isNullOrBlank() || ident2180.length < 16) return false
            if (INJECTOR_DIDS.any { !isValidInjectorDidHex(it, payload.didValues[it]) }) return false
            return (1..4).all { assembleClipInjectorCode(payload, it)?.length == 8 }
        }

        /**
         * Decodes exactly [expectedBytes] printable ASCII bytes from [hex], returning null if
         * truncated or containing non-printable bytes.
         */
        fun hexToStrictAscii(hex: String, expectedBytes: Int): String? {
            val requiredHexChars = expectedBytes * 2
            if (hex.length < requiredHexChars) return null
            val sb = StringBuilder(expectedBytes)
            for (i in 0 until requiredHexChars step 2) {
                val code = hex.substring(i, i + 2).toIntOrNull(16) ?: return null
                if (code !in 32..126) return null
                sb.append(code.toChar())
            }
            return sb.toString()
        }

        /**
         * Assembles the official 8-character Renault CLIP v247 (`SG0111594.p` `Identification\I009..I012`
         * & `scen_ecri_calinj5_11594.xml`) piezo injector code:
         * - `CKS` (`FD1D`/`FD3C`/`FD3D`/`FD3E`): 2 bytes (2 ASCII chars)
         * - `I2C` (`FD0D`..`FD10`): 4 bytes (4 ASCII chars)
         * - `ICVA` (`FE61`..`FE64`): first 2 bytes (`_22FE61_OCTETS_4_TO_5`, 2 ASCII chars)
         *
         * All 3 raw bytes of `22FE61..22FE64` remain preserved verbatim inside [BackupPayload.didValues].
         */
        fun assembleClipInjectorCode(payload: BackupPayload, cylinder: Int): String? {
            if (cylinder !in 1..4) return null
            val cksHex = payload.didValues[INJECTOR_I2C_CKS_DIDS[cylinder - 1]] ?: return null
            val i2cHex = payload.didValues[INJECTOR_I2C_DATA_DIDS[cylinder - 1]] ?: return null
            val icvaHex = payload.didValues[INJECTOR_ICVA_ASCII_DIDS[cylinder - 1]] ?: return null
            val cksAscii = hexToStrictAscii(cksHex, 2) ?: return null
            val i2cAscii = hexToStrictAscii(i2cHex, 4) ?: return null
            val icvaAscii = hexToStrictAscii(icvaHex, 2) ?: return null
            return "$cksAscii$i2cAscii$icvaAscii"
        }
    }
}
