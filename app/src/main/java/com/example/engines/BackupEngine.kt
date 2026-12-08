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
    val didValues: Map<String, String>, // DID (4 hex) -> raw data bytes hex (excluding 62<DID>)
    val injectorCodesAscii: Map<String, String> = emptyMap()
)

/**
 * Mandatory pre-write backup engine.
 * Enforces ECU Safety Invariant #5:
 * Before any 2E, 3B, 31, or CLIP RZ/VP command, captures ECU snapshot — specifically
 * SID309 factory I2C injector data (FD0D-FD10), I2C checksums (FD1D, FD3C-FD3E),
 * factory ICVA 0km ASCII corrections (FE61-FE64), and DPF/OCS adaptation DIDs —
 * and refuses execution if the snapshot fails.
 *
 * NOTE: Because d23_deep_routines.txt confirms the 2E write DIDs (FD0D..FD10, FD1D/3C/3D/3E,
 * FE61..FE64) and 3BAD01..04 writes without an explicit DataRead response spec in sid309_full_spec.txt,
 * INJECTOR_DIDS_VERIFIED_FOR_LIVE remains false (REPLAY_ONLY) and all live SID309 pre-write backups
 * and writes are hard-blocked until the read DIDs are verified on-vehicle or via full V5ecu.zip XML.
 */
class BackupEngine(
    private val worker: ElmWorker,
    private val store: BackupSnapshotStore
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    suspend fun snapshotTarget(
        ecuName: String,
        target: ElmWorker.EcuTarget,
        reason: String
    ): BackupSnapshotEntity {
        val isSid309 = target.txHeader.equals("7E0", ignoreCase = true)
        if (isSid309 && worker.isLiveTransport && !INJECTOR_DIDS_VERIFIED_FOR_LIVE) {
            val msg = "REPLAY_ONLY: SID309 injector read DIDs (FD0D-FD10 / FE61-FE64) are unconfirmed in reference DataRead specs. Refused on live transport."
            worker.recordReplayOnlyBlock(target.txHeader, "22FD0D..22FE64", msg)
            throw com.example.transport.ReplayOnlyCommandException("22FD0D", msg)
        }

        val didsToCapture = if (isSid309) {
            SID309_CRITICAL_DIDS
        } else {
            listOf("F187", "F190")
        }

        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        for (did in didsToCapture) {
            val frame = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.HIGH,
                verifiedForLive = did !in INJECTOR_DIDS
            )
            val prefix = "62$did"
            if (!frame.isNegativeResponse && frame.hex.startsWith(prefix) && frame.hex.length > prefix.length) {
                val dataHex = frame.hex.substring(prefix.length)
                captured[did] = dataHex
                if (did in INJECTOR_ICVA_ASCII_DIDS) {
                    val cyl = INJECTOR_ICVA_ASCII_DIDS.indexOf(did) + 1
                    injectorCodes["ICVA_CYL_$cyl ($did)"] = hexToAsciiSafe(dataHex)
                } else if (did in INJECTOR_I2C_DATA_DIDS) {
                    val cyl = INJECTOR_I2C_DATA_DIDS.indexOf(did) + 1
                    injectorCodes["I2C_CYL_$cyl ($did)"] = dataHex
                }
            }
        }

        // For SID309 in Replay mode, require all 4 I2C data + 4 ICVA ASCII injector DIDs before allowing writes/resets
        if (isSid309) {
            val requiredInjectors = INJECTOR_I2C_DATA_DIDS + INJECTOR_ICVA_ASCII_DIDS
            val missingInjectors = requiredInjectors.filterNot { captured.containsKey(it) }
            if (missingInjectors.isNotEmpty()) {
                throw BackupRequiredException(
                    "Pre-write SID309 injector backup failed (missing DIDs: ${missingInjectors.joinToString()}). Write refused."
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
            screenName = "Pre-Write Safety Snapshot",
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
        if (isSid309 && worker.isLiveTransport && !INJECTOR_DIDS_VERIFIED_FOR_LIVE) {
            val msg = "REPLAY_ONLY: SID309 pre-write backup is unconfirmed for live hardware. Refused on live transport."
            worker.recordReplayOnlyBlock(target.txHeader, "22FD0D..22FE64", msg)
            throw com.example.transport.ReplayOnlyCommandException("22FD0D", msg)
        }

        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        val fullSet = if (isSid309 && !worker.isLiveTransport) {
            (dids + INJECTOR_DIDS).distinct()
        } else {
            dids.distinct()
        }

        for (did in fullSet) {
            val cleanDid = did.uppercase()
            val frame = worker.sendUds(
                command = "22$cleanDid",
                target = target,
                expectedPrefix = "62$cleanDid",
                priority = ElmWorker.Priority.HIGH
            )
            val prefix = "62$cleanDid"
            if (!frame.isNegativeResponse && frame.hex.startsWith(prefix) && frame.hex.length > prefix.length) {
                val dataHex = frame.hex.substring(prefix.length)
                captured[cleanDid] = dataHex
                if (cleanDid in INJECTOR_ICVA_ASCII_DIDS) {
                    val cyl = INJECTOR_ICVA_ASCII_DIDS.indexOf(cleanDid) + 1
                    injectorCodes["ICVA_CYL_$cyl ($cleanDid)"] = hexToAsciiSafe(dataHex)
                } else if (cleanDid in INJECTOR_I2C_DATA_DIDS) {
                    val cyl = INJECTOR_I2C_DATA_DIDS.indexOf(cleanDid) + 1
                    injectorCodes["I2C_CYL_$cyl ($cleanDid)"] = dataHex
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
         * Kept false (REPLAY_ONLY): d23_deep_routines.txt confirms write DIDs (2EFD0D..10, 2EFD1D/3C/3D/3E,
         * 2EFE61..64, 3BAD01..04) but exact DataRead response schemas for these injector DIDs are not present
         * in sid309_full_spec.txt. Live SID309 writes/backups remain hard-blocked until confirmed.
         */
        const val INJECTOR_DIDS_VERIFIED_FOR_LIVE = false

        /** Real SID309 Factory I2C data DIDs (cyl 1..4) from d23_deep_routines.txt */
        val INJECTOR_I2C_DATA_DIDS = listOf("FD0D", "FD0E", "FD0F", "FD10")

        /** Real SID309 Factory I2C CKS DIDs (cyl 1..4) from d23_deep_routines.txt */
        val INJECTOR_I2C_CKS_DIDS = listOf("FD1D", "FD3C", "FD3D", "FD3E")

        /** Real SID309 Factory ICVA 0km ASCII DIDs (cyl 1..4) from d23_deep_routines.txt */
        val INJECTOR_ICVA_ASCII_DIDS = listOf("FE61", "FE62", "FE63", "FE64")

        val INJECTOR_DIDS = INJECTOR_I2C_DATA_DIDS + INJECTOR_I2C_CKS_DIDS + INJECTOR_ICVA_ASCII_DIDS

        val SID309_CRITICAL_DIDS = listOf(
            "F190",
            "FD0D", "FD0E", "FD0F", "FD10",
            "FD1D", "FD3C", "FD3D", "FD3E",
            "FE61", "FE62", "FE63", "FE64",
            "2497", "24A5", "24FD", "24C2", "24FB", "211B", "2482", "2483", "2484", "2488"
        )
    }
}
