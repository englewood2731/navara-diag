package com.example.engines

import com.example.data.BackupSnapshotEntity
import com.example.data.BackupSnapshotStore
import com.example.transport.ElmWorker
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
    val injectorCodesAscii: Map<String, String> = emptyMap()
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
 * All destructive 2E / 31 / 30 writes remain REPLAY_ONLY in ClipEngine / DdtEngine / ScenarioEngine.
 */
class BackupEngine(
    private val worker: ElmWorker,
    private val store: BackupSnapshotStore
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    /**
     * Captures a READ_ONLY SID309 injector + identification + adaptation snapshot (or F187/F190
     * for secondary modules). Safe to invoke in READ_ONLY mode on live transports.
     */
    suspend fun snapshotTarget(
        ecuName: String,
        target: ElmWorker.EcuTarget,
        reason: String
    ): BackupSnapshotEntity {
        val isSid309 = target.txHeader.equals("7E0", ignoreCase = true)
        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        if (isSid309) {
            // Read RenaultR2 Identification (2180 -> 6180...)
            val identFrame = runCatching {
                worker.sendUds(
                    command = "2180",
                    target = target,
                    expectedPrefix = "6180",
                    priority = ElmWorker.Priority.HIGH,
                    verifiedForLive = true
                )
            }.getOrNull()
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
            val frame = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.HIGH,
                verifiedForLive = true
            )
            val prefix = "62$did"
            if (!frame.isNegativeResponse && frame.hex.startsWith(prefix) && frame.hex.length > prefix.length) {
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

        // Require all 12 confirmed SID309 injector DIDs (4 I2C + 4 CKS + 4 ICVA) to succeed
        if (isSid309) {
            val missingInjectors = INJECTOR_DIDS.filterNot { captured.containsKey(it) }
            if (missingInjectors.isNotEmpty()) {
                throw BackupRequiredException(
                    "SID309 injector backup incomplete (missing DIDs: ${missingInjectors.joinToString()}). Write refused."
                )
            }
        } else if (captured.isEmpty()) {
            throw BackupRequiredException(
                "Pre-write backup for $ecuName (${target.txHeader}) captured zero DIDs. Write refused."
            )
        }

        val now = System.currentTimeMillis()
        val payload = BackupPayload(
            ecuName = ecuName,
            txHeader = target.txHeader,
            rxFilter = target.rxFilter,
            screenName = "SID309 Injector & Ident Snapshot",
            reason = reason,
            timestampMs = now,
            didValues = captured,
            injectorCodesAscii = injectorCodes
        )

        val entity = BackupSnapshotEntity(
            timestampMs = now,
            ecuName = ecuName,
            ecuHeader = target.txHeader,
            snapshotType = "INJECTOR_BACKUP",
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

        val now = System.currentTimeMillis()
        val payload = BackupPayload(
            ecuName = ecuName,
            txHeader = target.txHeader,
            rxFilter = target.rxFilter,
            screenName = screenName,
            reason = reason,
            timestampMs = now,
            didValues = captured,
            injectorCodesAscii = injectorCodes
        )
        val entity = BackupSnapshotEntity(
            timestampMs = now,
            ecuName = ecuName,
            ecuHeader = target.txHeader,
            snapshotType = "DDT_ROLLBACK",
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

    private fun hexToAsciiSafe(hex: String): String {
        val sb = StringBuilder()
        for (i in 0 until hex.length - 1 step 2) {
            val code = hex.substring(i, i + 2).toIntOrNull(16) ?: continue
            if (code in 32..126) sb.append(code.toChar())
        }
        return sb.toString().ifEmpty { hex }
    }

    companion object {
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
    }
}
