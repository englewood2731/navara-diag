package com.example.engines

import com.example.data.BackupSnapshotEntity
import com.example.transport.ElmWorker
import com.example.transport.IsoTpReassembler
import com.example.transport.RiskTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.round

data class DdtFieldSpec(
    val name: String,
    val did: String,              // 4-hex DID e.g. "2432"
    val writeDid: String? = null, // Optional 4-hex DID for 2E write (defaults to did when writable)
    val firstByte: Int,           // 1-indexed within full UDS response (e.g. 4 = first byte after 62<DID>)
    val bitOffset: Int = 0,       // 0..7 MSB-first bit offset within firstByte
    val bitsCount: Int? = 8,      // null defaults to 8 per protocol-hygiene.md
    val signed: Boolean = false,
    val step: Double = 1.0,
    val offset: Double = 0.0,
    val divideBy: Double = 1.0,
    val unit: String = "",
    val enumValues: Map<Int, String> = emptyMap(),
    val writable: Boolean = false,
    val verifiedForLive: Boolean = false
)

data class DdtScreenSpec(
    val id: String,
    val category: String,
    val name: String,
    val buttons: List<String>,
    val fields: List<DdtFieldSpec>
) {
    /** Automatically computed per SPEC.md §2.3: 0 buttons => strictly READ-ONLY */
    val readOnly: Boolean get() = buttons.isEmpty()
}

data class DdtEcuSpec(
    val fileName: String,
    val name: String,
    val txHeader: String,
    val rxFilter: String,
    val source: String, // "Built-In Verified" or "Imported V5ecu.zip"
    val screens: List<DdtScreenSpec>,
    val verifiedForLive: Boolean = false
)

data class DecodedDdtField(
    val spec: DdtFieldSpec,
    val rawInt: Long,
    val numericValue: Double,
    val formattedValue: String,
    val rawFrameHex: String
)

data class DdtWriteDryRun(
    val ecuName: String,
    val screenName: String,
    val fieldName: String,
    val txHeader: String,
    val rxFilter: String,
    val did: String,
    val oldFormattedValue: String,
    val newFormattedValue: String,
    val oldRawHex: String,
    val writeCommandHex: String,
    val riskTier: RiskTier,
    val verifiedForLive: Boolean = false
)

data class DdtDiffEntry(
    val did: String,
    val fieldName: String,
    val beforeHex: String,
    val afterHex: String,
    val beforeFormatted: String,
    val afterFormatted: String
)

data class DdtWriteResult(
    val snapshot: BackupSnapshotEntity,
    val diffEntries: List<DdtDiffEntry>,
    val writeResponseHex: String
)

/**
 * Native DDT2000 / V5ecu.zip engine with verified 1-indexed bit/scale decoding,
 * automatic READ-ONLY vs WRITE-ENABLED screen tagging, in-place zip parsing,
 * and Phase 4 pre-write diff & rollback support.
 */
class DdtEngine(
    private val worker: ElmWorker,
    private val backupEngine: BackupEngine
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val loadedEcus = mutableListOf<DdtEcuSpec>().apply {
        addAll(buildVerifiedDefaultEcus())
    }

    fun listEcus(filter: String = ""): List<DdtEcuSpec> {
        val q = filter.trim().lowercase()
        return if (q.isEmpty()) loadedEcus.toList()
        else loadedEcus.filter {
            it.name.lowercase().contains(q) || it.fileName.lowercase().contains(q)
        }
    }

    fun getEcu(fileName: String): DdtEcuSpec? =
        loadedEcus.firstOrNull { it.fileName == fileName }

    /**
     * Reads screens for an ECU and decodes every DataRead (22xxxx) field.
     */
    suspend fun readScreen(ecu: DdtEcuSpec, screen: DdtScreenSpec): List<DecodedDdtField> {
        val target = ElmWorker.EcuTarget(ecu.txHeader, ecu.rxFilter, flowControl = true)
        val didCache = mutableMapOf<String, String>()
        val results = mutableListOf<DecodedDdtField>()

        for (field in screen.fields) {
            val cleanDid = field.did.uppercase()
            val frameHex = didCache.getOrPut(cleanDid) {
                val frame = worker.sendUds(
                    command = "22$cleanDid",
                    target = target,
                    expectedPrefix = "62$cleanDid",
                    priority = ElmWorker.Priority.HIGH
                )
                frame.hex
            }
            if (frameHex.startsWith("62$cleanDid")) {
                results += decodeField(frameHex, field)
            }
        }
        return results
    }

    /**
     * Builds a Phase 4 dry-run write preview without touching the CAN bus.
     */
    fun buildWriteDryRun(
        ecu: DdtEcuSpec,
        screen: DdtScreenSpec,
        currentDecoded: DecodedDdtField,
        newNumericValue: Double
    ): DdtWriteDryRun {
        val field = currentDecoded.spec
        val did = (field.writeDid ?: field.did).uppercase()
        val currentFrameBytes = IsoTpReassembler.hexToBytes(currentDecoded.rawFrameHex)
        val dataBytes = if (currentFrameBytes.size > 3) {
            currentFrameBytes.copyOfRange(3, currentFrameBytes.size)
        } else {
            ByteArray(((field.bitsCount ?: 8) + 7) / 8)
        }
        val updatedDataBytes = encodeFieldIntoDataBytes(dataBytes, field, newNumericValue)
        val newDataHex = IsoTpReassembler.bytesToHex(updatedDataBytes)
        val oldDataHex = IsoTpReassembler.bytesToHex(dataBytes)
        val formattedNew = formatValue(newNumericValue, field)

        return DdtWriteDryRun(
            ecuName = ecu.name,
            screenName = screen.name,
            fieldName = field.name,
            txHeader = ecu.txHeader,
            rxFilter = ecu.rxFilter,
            did = did,
            oldFormattedValue = currentDecoded.formattedValue,
            newFormattedValue = formattedNew,
            oldRawHex = oldDataHex,
            writeCommandHex = "2E$did$newDataHex",
            riskTier = RiskTier.DANGEROUS_CODING,
            verifiedForLive = ecu.verifiedForLive && field.verifiedForLive
        )
    }

    /**
     * Executes an armed DDT write with REPLAY_ONLY live guard, mandatory pre-write rollback
     * snapshot, and before/after diff.
     */
    suspend fun executeArmedWrite(
        ecu: DdtEcuSpec,
        screen: DdtScreenSpec,
        dryRun: DdtWriteDryRun,
        armToken: String?
    ): DdtWriteResult {
        val target = ElmWorker.EcuTarget(ecu.txHeader, ecu.rxFilter, flowControl = true)

        // Hard REPLAY_ONLY guard before touching bus or taking snapshots on live hardware
        if ((!dryRun.verifiedForLive || !ecu.verifiedForLive) && worker.isLiveTransport) {
            val msg = "REPLAY_ONLY: DDT write '${dryRun.fieldName}' (${dryRun.writeCommandHex}) on ${ecu.name} is not verified for live hardware."
            worker.recordReplayOnlyBlock(ecu.txHeader, dryRun.writeCommandHex, msg)
            throw com.example.transport.ReplayOnlyCommandException(dryRun.writeCommandHex, msg)
        }

        val screenDids = screen.fields.map { it.did.uppercase() }.distinct()
        val snapshot = backupEngine.snapshotDdtScreen(
            ecuName = ecu.name,
            target = target,
            screenName = screen.name,
            dids = screenDids,
            reason = "Pre-write DDT rollback for ${dryRun.fieldName} (${dryRun.did})"
        )

        val beforePayload = backupEngine.parsePayload(snapshot)

        // Transmit 2E write via ElmWorker + SafetyGate
        val writeResp = worker.sendUds(
            command = dryRun.writeCommandHex,
            target = target,
            expectedPrefix = "6E${dryRun.did}",
            priority = ElmWorker.Priority.HIGH,
            armToken = armToken,
            verifiedForLive = dryRun.verifiedForLive
        )

        // Re-read target DID to verify new ECU state and compute exact diff
        val verifyFrame = worker.sendUds(
            command = "22${dryRun.did}",
            target = target,
            expectedPrefix = "62${dryRun.did}",
            priority = ElmWorker.Priority.HIGH
        )
        val afterDataHex = verifyFrame.hex.removePrefix("62${dryRun.did}")
        val beforeDataHex = beforePayload.didValues[dryRun.did] ?: dryRun.oldRawHex

        val fieldSpec = screen.fields.firstOrNull { it.did.equals(dryRun.did, ignoreCase = true) }
        val beforeFormatted = if (fieldSpec != null) {
            decodeField("62${dryRun.did}$beforeDataHex", fieldSpec).formattedValue
        } else beforeDataHex
        val afterFormatted = if (fieldSpec != null) {
            decodeField("62${dryRun.did}$afterDataHex", fieldSpec).formattedValue
        } else afterDataHex

        return DdtWriteResult(
            snapshot = snapshot,
            diffEntries = listOf(
                DdtDiffEntry(
                    did = dryRun.did,
                    fieldName = dryRun.fieldName,
                    beforeHex = beforeDataHex,
                    afterHex = afterDataHex,
                    beforeFormatted = beforeFormatted,
                    afterFormatted = afterFormatted
                )
            ),
            writeResponseHex = writeResp.hex
        )
    }

    /**
     * Restores all DIDs saved in a DDT rollback snapshot via armed 2E writes.
     */
    suspend fun rollbackSnapshot(
        snapshot: BackupSnapshotEntity,
        armToken: String?
    ): List<DdtDiffEntry> {
        val payload = backupEngine.parsePayload(snapshot)
        val target = ElmWorker.EcuTarget(payload.txHeader, payload.rxFilter, flowControl = true)
        val restored = mutableListOf<DdtDiffEntry>()

        for ((did, savedHex) in payload.didValues) {
            // Skip read-only VIN/injector DIDs during screen rollback unless explicitly mutated
            if (did == "F190" || did in BackupEngine.INJECTOR_DIDS) continue

            val isReplayOnlyDid = did.uppercase() in BUILTIN_REPLAY_ONLY_WRITABLE_DIDS
            if (isReplayOnlyDid && worker.isLiveTransport) {
                val cmd = "2E$did$savedHex"
                val msg = "REPLAY_ONLY: Rollback write $cmd for unverified built-in DID $did refused on live transport."
                worker.recordReplayOnlyBlock(payload.txHeader, cmd, msg)
                throw com.example.transport.ReplayOnlyCommandException(cmd, msg)
            }

            val currentBefore = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.HIGH
            ).hex.removePrefix("62$did")

            if (currentBefore.equals(savedHex, ignoreCase = true)) continue

            worker.sendUds(
                command = "2E$did$savedHex",
                target = target,
                expectedPrefix = "6E$did",
                priority = ElmWorker.Priority.HIGH,
                armToken = armToken,
                verifiedForLive = !isReplayOnlyDid
            )

            val after = worker.sendUds(
                command = "22$did",
                target = target,
                expectedPrefix = "62$did",
                priority = ElmWorker.Priority.HIGH
            ).hex.removePrefix("62$did")

            restored += DdtDiffEntry(
                did = did,
                fieldName = "DID $did",
                beforeHex = currentBefore,
                afterHex = after,
                beforeFormatted = currentBefore,
                afterFormatted = after
            )
        }
        return restored
    }

    /**
     * Parses a user-imported V5ecu.zip stream directly in-memory (including db.json CAN headers
     * and SID309 / N_H60A / N_H60B ECUs) without extracting to disk.
     */
    fun importV5EcuZip(inputStream: InputStream): Int {
        val ecuJsonContents = mutableMapOf<String, String>()
        val layoutJsonContents = mutableMapOf<String, String>()
        var dbJsonText: String? = null

        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                val shortName = name.substringAfterLast('/')
                if (!entry.isDirectory && shortName.equals("db.json", ignoreCase = true)) {
                    dbJsonText = zis.readBytes().toString(Charsets.UTF_8)
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                val relevant = shortName.contains("SID309", ignoreCase = true) ||
                    shortName.startsWith("N_H60A", ignoreCase = true) ||
                    shortName.startsWith("N_H60B", ignoreCase = true) ||
                    shortName.contains("X60", ignoreCase = true) ||
                    ecuJsonContents.size < 25

                if (!entry.isDirectory && relevant) {
                    if (shortName.endsWith(".json.layout", ignoreCase = true)) {
                        layoutJsonContents[shortName.removeSuffix(".layout")] =
                            zis.readBytes().toString(Charsets.UTF_8)
                    } else if (shortName.endsWith(".json", ignoreCase = true)) {
                        ecuJsonContents[shortName] = zis.readBytes().toString(Charsets.UTF_8)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val headerMap = parseDbJsonHeaders(dbJsonText)

        var importedCount = 0
        for ((fileName, ecuText) in ecuJsonContents) {
            val parsed = parseDdtEcuJson(fileName, ecuText, layoutJsonContents[fileName], headerMap[fileName])
            if (parsed != null) {
                loadedEcus.removeAll { it.fileName == parsed.fileName }
                loadedEcus.add(parsed)
                importedCount++
            }
        }
        return importedCount
    }

    private fun parseDbJsonHeaders(dbJsonText: String?): Map<String, Pair<String, String>> {
        if (dbJsonText.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = json.parseToJsonElement(dbJsonText).jsonObject
            val result = mutableMapOf<String, Pair<String, String>>()
            for ((key, elem) in root) {
                val obj = elem as? JsonObject ?: continue
                val tx = obj["tx_id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["send_id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["tx"]?.jsonPrimitive?.contentOrNull
                val rx = obj["rx_id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["recv_id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["rx"]?.jsonPrimitive?.contentOrNull
                if (!tx.isNullOrBlank() && !rx.isNullOrBlank()) {
                    result[key.substringAfterLast('/')] = tx.uppercase() to rx.uppercase()
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun parseDdtEcuJson(
        fileName: String,
        ecuText: String,
        layoutText: String?,
        dbHeaders: Pair<String, String>? = null
    ): DdtEcuSpec? = runCatching {
        val root = json.parseToJsonElement(ecuText).jsonObject
        val ecuName = root["ecuname"]?.jsonPrimitive?.contentOrNull
            ?: fileName.removeSuffix(".json")

        val dataDefs = root["data"]?.jsonObject ?: JsonObject(emptyMap())
        val requests = root["requests"]?.jsonArray.orEmpty()

        // Map DataName -> DdtFieldSpec from DataRead (22xxxx) requests
        val fieldByDataName = mutableMapOf<String, DdtFieldSpec>()
        for (reqElem in requests) {
            val req = reqElem.jsonObject
            val sentBytes = req["sentbytes"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: continue
            if (!sentBytes.startsWith("22") || sentBytes.length != 6) continue
            val did = sentBytes.substring(2, 6)
            val receiveItems = req["receivebyte_dataitems"]?.jsonObject ?: continue

            for ((dataName, posElem) in receiveItems) {
                val posObj = posElem.jsonObject
                val firstByte = posObj["firstbyte"]?.jsonPrimitive?.intOrNull ?: continue
                val bitOffset = posObj["bitoffset"]?.jsonPrimitive?.intOrNull ?: 0
                val dataMeta = dataDefs[dataName]?.jsonObject
                val bitsCount = dataMeta?.get("bitscount")?.jsonPrimitive?.intOrNull ?: 8
                val signed = dataMeta?.get("signed")?.jsonPrimitive?.booleanOrNull ?: false
                val step = dataMeta?.get("step")?.jsonPrimitive?.doubleOrNull ?: 1.0
                val offset = dataMeta?.get("offset")?.jsonPrimitive?.doubleOrNull ?: 0.0
                val divideBy = dataMeta?.get("divideby")?.jsonPrimitive?.doubleOrNull ?: 1.0
                val unit = dataMeta?.get("unit")?.jsonPrimitive?.contentOrNull ?: ""
                val enumMap = mutableMapOf<Int, String>()
                dataMeta?.get("lists")?.jsonObject?.forEach { (k, v) ->
                    val intKey = k.toIntOrNull()
                    val label = v.jsonPrimitive.contentOrNull
                    if (intKey != null && label != null) enumMap[intKey] = label
                }

                fieldByDataName[dataName] = DdtFieldSpec(
                    name = dataName,
                    did = did,
                    firstByte = firstByte,
                    bitOffset = bitOffset,
                    bitsCount = bitsCount,
                    signed = signed,
                    step = step,
                    offset = offset,
                    divideBy = divideBy,
                    unit = unit,
                    enumValues = enumMap,
                    writable = false
                )
            }
        }

        val screens = mutableListOf<DdtScreenSpec>()
        if (layoutText != null) {
            val layoutRoot = json.parseToJsonElement(layoutText).jsonObject
            val categories = layoutRoot["categories"]?.jsonObject ?: JsonObject(emptyMap())
            val screensObj = layoutRoot["screens"]?.jsonObject ?: JsonObject(emptyMap())

            val screenToCategory = mutableMapOf<String, String>()
            for ((catName, scrList) in categories) {
                scrList.jsonArray.forEach { s ->
                    s.jsonPrimitive.contentOrNull?.let { screenToCategory[it] = catName }
                }
            }

            for ((scrName, scrElem) in screensObj) {
                val scrObj = scrElem.jsonObject
                val buttons = scrObj["buttons"]?.jsonArray?.mapNotNull {
                    it.jsonObject["text"]?.jsonPrimitive?.contentOrNull
                }.orEmpty()
                val isWritableScreen = buttons.isNotEmpty()

                val fields = mutableListOf<DdtFieldSpec>()
                val displays = scrObj["displays"]?.jsonArray.orEmpty()
                val inputs = scrObj["inputs"]?.jsonArray.orEmpty()

                for (d in displays) {
                    val text = d.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: continue
                    fieldByDataName[text]?.let { fields.add(it) }
                }
                for (inp in inputs) {
                    val text = inp.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: continue
                    fieldByDataName[text]?.let { fields.add(it.copy(writable = isWritableScreen)) }
                }

                if (fields.isNotEmpty() || buttons.isNotEmpty()) {
                    screens += DdtScreenSpec(
                        id = "$fileName::$scrName",
                        category = screenToCategory[scrName] ?: "General",
                        name = scrName,
                        buttons = buttons,
                        fields = fields.distinctBy { "${it.did}_${it.name}" }
                    )
                }
            }
        }

        if (screens.isEmpty() && fieldByDataName.isNotEmpty()) {
            screens += DdtScreenSpec(
                id = "$fileName::AllData",
                category = "DataRead",
                name = "All Decoded Parameters",
                buttons = emptyList(),
                fields = fieldByDataName.values.take(40)
            )
        }

        val isSid309 = ecuName.contains("SID309", ignoreCase = true)
        val is4wd = ecuName.contains("4WD", ignoreCase = true)
        DdtEcuSpec(
            fileName = fileName,
            name = ecuName,
            txHeader = dbHeaders?.first ?: when {
                isSid309 -> "7E0"
                is4wd -> "746"
                else -> "7E0"
            },
            rxFilter = dbHeaders?.second ?: when {
                isSid309 -> "7E8"
                is4wd -> "766"
                else -> "7E8"
            },
            source = "Imported V5ecu.zip",
            screens = screens,
            verifiedForLive = dbHeaders != null || isSid309
        )
    }.getOrNull()

    companion object {
        /**
         * Verified DDT bit/scale decoder strictly following protocol-hygiene.md:
         * - 1-indexed firstByte
         * - bitOffset (0..7, MSB-first within firstByte)
         * - bitsCount (defaults to 8 when null)
         * - signed two's complement extraction
         * - (raw * step + offset) / divideBy
         */
        fun decodeField(frameHex: String, spec: DdtFieldSpec): DecodedDdtField {
            val bytes = IsoTpReassembler.hexToBytes(frameHex)
            val bitsCount = spec.bitsCount ?: 8
            val startBit = (spec.firstByte - 1) * 8 + spec.bitOffset
            val rawUnsigned = extractBitsBigEndian(bytes, startBit, bitsCount)
            val rawVal = if (spec.signed && bitsCount in 1..63) {
                val signBit = 1L shl (bitsCount - 1)
                if ((rawUnsigned and signBit) != 0L) {
                    rawUnsigned - (1L shl bitsCount)
                } else {
                    rawUnsigned
                }
            } else {
                rawUnsigned
            }

            val divisor = if (spec.divideBy == 0.0) 1.0 else spec.divideBy
            val scaled = (rawVal.toDouble() * spec.step + spec.offset) / divisor
            val formatted = formatValue(scaled, spec, rawVal.toInt())

            return DecodedDdtField(
                spec = spec,
                rawInt = rawVal,
                numericValue = scaled,
                formattedValue = formatted,
                rawFrameHex = frameHex.uppercase()
            )
        }

        fun extractBitsBigEndian(bytes: ByteArray, startBit: Int, bitsCount: Int): Long {
            var acc = 0L
            for (i in 0 until bitsCount) {
                val bitIndex = startBit + i
                val byteIdx = bitIndex / 8
                val bitInByte = 7 - (bitIndex % 8)
                val bit = if (byteIdx in bytes.indices) {
                    ((bytes[byteIdx].toInt() ushr bitInByte) and 1).toLong()
                } else {
                    0L
                }
                acc = (acc shl 1) or bit
            }
            return acc
        }

        fun encodeFieldIntoDataBytes(
            originalDataBytes: ByteArray,
            spec: DdtFieldSpec,
            targetValue: Double
        ): ByteArray {
            val result = originalDataBytes.copyOf()
            val bitsCount = spec.bitsCount ?: 8
            val divisor = if (spec.divideBy == 0.0) 1.0 else spec.divideBy
            val step = if (spec.step == 0.0) 1.0 else spec.step
            val rawDouble = ((targetValue * divisor) - spec.offset) / step
            val rawLong = round(rawDouble).toLong()

            // Convert 1-indexed frame firstByte to 0-indexed offset inside DID data payload (after 3-byte 62<DID>)
            val dataStartBit = ((spec.firstByte - 4).coerceAtLeast(0)) * 8 + spec.bitOffset
            for (i in 0 until bitsCount) {
                val bitVal = ((rawLong ushr (bitsCount - 1 - i)) and 1L).toInt()
                val bitIndex = dataStartBit + i
                val byteIdx = bitIndex / 8
                val bitInByte = 7 - (bitIndex % 8)
                if (byteIdx in result.indices) {
                    val cur = result[byteIdx].toInt() and 0xFF
                    val next = if (bitVal == 1) cur or (1 shl bitInByte) else cur and (1 shl bitInByte).inv()
                    result[byteIdx] = next.toByte()
                }
            }
            return result
        }

        fun formatValue(value: Double, spec: DdtFieldSpec, rawInt: Int = round(value).toInt()): String {
            val enumLabel = spec.enumValues[rawInt]
            if (enumLabel != null) {
                return "$rawInt ($enumLabel)"
            }
            val decimals = when {
                spec.unit == "%" && spec.divideBy > 100.0 -> 2
                abs(spec.divideBy - 100.0) < 0.01 || abs(spec.step - 0.01) < 0.001 -> 2
                abs(spec.divideBy - 10.0) < 0.01 || abs(spec.step - 0.1) < 0.001 -> 1
                else -> if (abs(value - round(value)) < 0.0001) 0 else 2
            }
            val numStr = "%.${decimals}f".format(value)
            return if (spec.unit.isNotEmpty()) "$numStr ${spec.unit}" else numStr
        }

        val BUILTIN_REPLAY_ONLY_WRITABLE_DIDS = setOf(
            "2112", "211B", "211E", "212A", "212B",
            "2497", "2499", "24A5", "24C2", "24FB", "24FD", "2558", "255F"
        )

        /**
         * Verified SID309 Combustion Mode (222056, low nibble A&15) from sid309_full_spec.txt.
         */
        val COMBUSTION_MODE_ENUM = mapOf(
            0 to "Reserved",
            1 to "Regular",
            2 to "Start Regen",
            3 to "DPF Regen",
            4 to "DPF Protect",
            5 to "NOx Purge",
            6 to "SOx Purge",
            7 to "Starting",
            8 to "Cat Diag"
        )

        /**
         * Verified SID309 After-Sales Diagnosis Regen State (222434, bits=3) from sid309_full_spec.txt.
         */
        val AFTER_SALES_REGEN_STATE_ENUM = mapOf(
            0 to "Wait",
            1 to "Heating",
            2 to "Regeneration",
            3 to "Cooling",
            4 to "Success",
            5 to "Failure"
        )

        /**
         * Built-in Navara D23 SID309 + N_H60A_4WD DDT screens strictly verified against
         * sid309_full_spec.txt, sid309_dpf_macros.txt, and d23_deep_routines.txt.
         *
         * Read-only DIDs (F187, 242C, 2432) are strictly writable=false.
         * Real 2E writable DIDs (212A, 212B, 2497, 24C2, 24FB, 211B, 211E, 2558) remain
         * verifiedForLive=false (REPLAY_ONLY) until SID309 injector backup read DIDs are confirmed.
         */
        fun buildVerifiedDefaultEcus(): List<DdtEcuSpec> = listOf(
            DdtEcuSpec(
                fileName = "SID309_87_700_88_820_V01_20170210T140447.json",
                name = "SID309 (M9T 2.3 dCi ECM)",
                txHeader = "7E0",
                rxFilter = "7E8",
                source = "Built-In Verified",
                verifiedForLive = true,
                screens = listOf(
                    DdtScreenSpec(
                        id = "sid309_fap_state",
                        category = "FAP",
                        name = "[FAP] Fap state",
                        buttons = emptyList(), // 0 buttons => READ-ONLY
                        fields = listOf(
                            DdtFieldSpec("Soot mass in CSF", "242C", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "g"),
                            DdtFieldSpec("CSF upstream temperature setpoint", "2432", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C"),
                            DdtFieldSpec("Temperature before turbine", "2439", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C"),
                            DdtFieldSpec("Temperature upstream CSF (Pre-DPF)", "2442", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C"),
                            DdtFieldSpec("Temperature downstream CSF (Post-DPF)", "2441", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C"),
                            DdtFieldSpec("Differential pressure (2542)", "2542", firstByte = 4, bitsCount = 16, offset = -32768.0, unit = "hPa"),
                            DdtFieldSpec("Combustion mode", "2056", firstByte = 4, bitOffset = 4, bitsCount = 4, enumValues = COMBUSTION_MODE_ENUM),
                            DdtFieldSpec("After-sales regen state (2434)", "2434", firstByte = 4, bitOffset = 5, bitsCount = 3, enumValues = AFTER_SALES_REGEN_STATE_ENUM),
                            DdtFieldSpec("Distance since last regeneration", "2558", firstByte = 4, bitsCount = 16, unit = "km"),
                            DdtFieldSpec("Post-injection fuel quantity", "280D", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "mg/strk")
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_iupr_dpf",
                        category = "IUPR",
                        name = "[IUPR] IUPR_DPF",
                        buttons = emptyList(), // 0 buttons => READ-ONLY
                        fields = listOf(
                            DdtFieldSpec("Regen successes (Cold)", "2482", firstByte = 4, bitsCount = 16),
                            DdtFieldSpec("Regen successes (Medium)", "2483", firstByte = 4, bitsCount = 16),
                            DdtFieldSpec("Regen successes (Hot)", "2484", firstByte = 4, bitsCount = 16),
                            DdtFieldSpec("Regen failures since last success", "2485", firstByte = 4, bitsCount = 8),
                            DdtFieldSpec("Low-burn regen failures", "255E", firstByte = 4, bitsCount = 16),
                            DdtFieldSpec("Memorized soot left after regen", "24A5", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "g")
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_ocs_reading",
                        category = "OCS",
                        name = "[OCS] OCS - Reading",
                        buttons = emptyList(), // 0 buttons => READ-ONLY
                        fields = listOf(
                            DdtFieldSpec("Current oil dilution rate", "211B", firstByte = 4, bitsCount = 16, divideBy = 655.35, unit = "%"),
                            DdtFieldSpec("Oil drain requested", "211E", firstByte = 4, bitOffset = 7, bitsCount = 1, enumValues = mapOf(0 to "Deactivated", 1 to "Activated")),
                            DdtFieldSpec("Oil soot rate", "3439", firstByte = 4, bitsCount = 8, step = 0.1, unit = "%"),
                            DdtFieldSpec("Regen starts since oil drain", "25A3", firstByte = 4, bitsCount = 16),
                            DdtFieldSpec("Regen interrupts since oil drain", "25A4", firstByte = 4, bitsCount = 16)
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_sensors_voltage",
                        category = "Supplier Data",
                        name = "[Supplier Data] Sensors Voltage",
                        buttons = emptyList(), // 0 buttons => READ-ONLY
                        fields = listOf(
                            DdtFieldSpec("DPF DiffP sensor voltage (2444)", "2444", firstByte = 4, bitsCount = 16, step = 0.01, offset = -327.68, unit = "V"),
                            DdtFieldSpec("DPF Upstream sensor voltage", "2446", firstByte = 4, bitsCount = 16, unit = "mV"),
                            DdtFieldSpec("Boost pressure", "2401", firstByte = 4, bitsCount = 16, unit = "mbar"),
                            DdtFieldSpec("Pre-turbo exhaust pressure", "2448", firstByte = 4, bitsCount = 16, unit = "mbar")
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_regen_fap_rw",
                        category = "FAP",
                        name = "[FAP] Regeneration FAP",
                        buttons = listOf("Write"),
                        fields = listOf(
                            DdtFieldSpec("OBD request of active combustion mode", "212A", firstByte = 4, bitOffset = 4, bitsCount = 4, enumValues = COMBUSTION_MODE_ENUM, writable = true, verifiedForLive = false),
                            DdtFieldSpec("OBD combustion mode request boolean", "212B", firstByte = 4, bitOffset = 7, bitsCount = 1, enumValues = mapOf(0 to "Off", 1 to "Requested"), writable = true, verifiedForLive = false),
                            DdtFieldSpec("Post-treatment mode requirement (2053)", "2053", firstByte = 4, bitOffset = 4, bitsCount = 4, enumValues = COMBUSTION_MODE_ENUM, writable = false),
                            DdtFieldSpec("Stationary regen authorized (25AE)", "25AE", firstByte = 4, bitOffset = 7, bitsCount = 1, enumValues = mapOf(0 to "Soot too high", 1 to "Authorized"), writable = false)
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_csf_diffp_rw",
                        category = "Reinitialisation",
                        name = "[Reinit] CSF differential pressure sensor",
                        buttons = listOf("Write", "Reset"),
                        fields = listOf(
                            DdtFieldSpec("Estimated soot mass offset (cold start, 2497)", "2497", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "g", writable = true, verifiedForLive = false),
                            DdtFieldSpec("Memorised diffP offset (24C2)", "24C2", firstByte = 4, bitsCount = 16, offset = -32768.0, unit = "mbar", writable = true, verifiedForLive = false),
                            DdtFieldSpec("CSF diffP adaptation offset (24FB)", "24FB", firstByte = 4, bitsCount = 16, offset = -32768.0, unit = "hPa", writable = true, verifiedForLive = false),
                            DdtFieldSpec("Soot mass in CSF (read-only)", "242C", firstByte = 4, bitsCount = 16, divideBy = 100.0, unit = "g", writable = false),
                            DdtFieldSpec("CSF upstream temp setpoint (read-only)", "2432", firstByte = 4, bitsCount = 16, offset = -2730.0, divideBy = 10.0, unit = "°C", writable = false)
                        )
                    ),
                    DdtScreenSpec(
                        id = "sid309_ocs_writing",
                        category = "OCS",
                        name = "[OCS] OCS - Writing 2",
                        buttons = listOf("Write \$211B", "Write \$211E"),
                        fields = listOf(
                            DdtFieldSpec("Current oil dilution rate (211B)", "211B", firstByte = 4, bitsCount = 16, divideBy = 655.35, unit = "%", writable = true, verifiedForLive = false),
                            DdtFieldSpec("Oil drain requested (211E)", "211E", firstByte = 4, bitOffset = 7, bitsCount = 1, enumValues = mapOf(0 to "Deactivated", 1 to "Activated"), writable = true, verifiedForLive = false),
                            DdtFieldSpec("Distance since last regeneration (2558)", "2558", firstByte = 4, bitsCount = 16, unit = "km", writable = true, verifiedForLive = false)
                        )
                    )
                )
            ),
            DdtEcuSpec(
                fileName = "N_H60A_4WD_20170606_20170614T101033.json",
                name = "N_H60A_4WD (All-Mode 4x4, Addr 1E • Header Unverified)",
                txHeader = "746",
                rxFilter = "766",
                source = "Built-In (Replay Header)",
                verifiedForLive = false,
                screens = listOf(
                    DdtScreenSpec(
                        id = "h60a_4wd_id",
                        category = "Identification",
                        name = "[4WD] Module Identification",
                        buttons = emptyList(), // Strictly READ-ONLY (F187 is never writable)
                        fields = listOf(
                            DdtFieldSpec("ECU Part Number Byte 1 (read-only)", "F187", firstByte = 4, bitsCount = 8, writable = false)
                        )
                    )
                )
            )
        )
    }
}
