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
 * dumping SID309 injector I2C/ICVA codes (2701-2704) + VIN (F190) + adaptation DIDs —
 * and refuses execution if the snapshot fails.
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
            val msg = "REPLAY_ONLY: Built-in SID309 injector backup DIDs (2701-2704) are unverified for live hardware. Refused on live transport."
            worker.recordReplayOnlyBlock(target.txHeader, "222701..222704", msg)
            throw com.example.transport.ReplayOnlyCommandException("222701", msg)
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
                if (did in INJECTOR_DIDS) {
                    val cyl = INJECTOR_DIDS.indexOf(did) + 1
                    injectorCodes["CYL_$cyl ($did)"] = hexToAsciiSafe(dataHex)
                }
            }
        }

        // For SID309 in Replay mode, require all 4 injector codes to be backed up before allowing writes/resets
        if (isSid309) {
            val missingInjectors = INJECTOR_DIDS.filterNot { captured.containsKey(it) }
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
        val captured = linkedMapOf<String, String>()
        val injectorCodes = linkedMapOf<String, String>()

        val fullSet = if (target.txHeader.equals("7E0", ignoreCase = true) && !worker.isLiveTransport) {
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
                if (cleanDid in INJECTOR_DIDS) {
                    val cyl = INJECTOR_DIDS.indexOf(cleanDid) + 1
                    injectorCodes["CYL_$cyl ($cleanDid)"] = hexToAsciiSafe(dataHex)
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
        const val INJECTOR_DIDS_VERIFIED_FOR_LIVE = false
        val INJECTOR_DIDS = listOf("2701", "2702", "2703", "2704")
        val SID309_CRITICAL_DIDS = listOf(
            "F190", "2701", "2702", "2703", "2704", "2432", "24FB", "24C2", "211B", "242C"
        )
    }
}
