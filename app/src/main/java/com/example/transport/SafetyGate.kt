package com.example.transport

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

/**
 * Hard transport-level SafetyGate preventing accidental ECU writes, DTC clears,
 * non-default diagnostic sessions, or coding wipes.
 *
 * Invariants:
 * - Boots strictly in READ_ONLY mode.
 * - Allowlist-only enforcement in READ_ONLY mode.
 * - Arming requires explicit unlock with bounded TTL (default 120s, max 300s).
 * - Relocks automatically on TTL expiry or transport disconnect.
 */
class SafetyGate(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    val defaultTtlSec: Int = 120,
    val maxTtlSec: Int = 300
) {
    private val random = SecureRandom()
    private val lock = Any()

    private val _state = MutableStateFlow(SafetyState())
    val state: StateFlow<SafetyState> = _state.asStateFlow()

    fun arm(ttlSec: Int = defaultTtlSec): SafetyState = synchronized(lock) {
        val boundedTtl = ttlSec.coerceIn(10, maxTtlSec)
        val now = clockMs()
        val tokenBytes = ByteArray(16)
        random.nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }
        val next = SafetyState(
            mode = SafetyMode.ARMED,
            armToken = token,
            expiresAtMs = now + boundedTtl * 1000L,
            remainingSec = boundedTtl,
            totalTtlSec = boundedTtl,
            lastReason = "Armed for ${boundedTtl}s"
        )
        _state.value = next
        next
    }

    fun disarm(reason: String = "Manual disarm"): SafetyState = synchronized(lock) {
        val next = SafetyState(
            mode = SafetyMode.READ_ONLY,
            armToken = null,
            expiresAtMs = 0L,
            remainingSec = 0,
            totalTtlSec = defaultTtlSec,
            lastReason = reason
        )
        _state.value = next
        next
    }

    fun tick(): SafetyState = synchronized(lock) {
        val current = _state.value
        if (current.mode != SafetyMode.ARMED) return current
        val now = clockMs()
        val remMs = current.expiresAtMs - now
        if (remMs <= 0L) {
            return disarm("Arm TTL expired — auto-relocked")
        }
        val remSec = ((remMs + 999L) / 1000L).toInt()
        if (remSec != current.remainingSec) {
            val updated = current.copy(remainingSec = remSec)
            _state.value = updated
            return updated
        }
        current
    }

    /**
     * Validates a raw ELM327 / OBD-II / UDS command before it can touch any transport socket.
     * Throws [ReadOnlyViolationException] if disallowed in READ_ONLY mode or token is invalid/expired.
     */
    fun validate(rawCmd: String, armToken: String? = null) = synchronized(lock) {
        val normalized = normalize(rawCmd)
        if (normalized.isEmpty()) {
            throw ReadOnlyViolationException(rawCmd, "Empty ELM command rejected")
        }

        if (isReadOnlyAllowed(normalized)) {
            return@synchronized
        }

        val current = tick()
        if (current.mode != SafetyMode.ARMED || current.armToken == null) {
            throw ReadOnlyViolationException(
                normalized,
                "Command '$normalized' blocked: SafetyGate is READ_ONLY (HTTP 403 equivalent)"
            )
        }
        if (armToken.isNullOrBlank() || armToken != current.armToken) {
            throw ReadOnlyViolationException(
                normalized,
                "Command '$normalized' blocked: missing or invalid arm_token"
            )
        }
    }

    fun isReadOnlyAllowed(rawCmd: String): Boolean {
        val cmd = normalize(rawCmd)
        if (cmd.isEmpty()) return false

        // 1. Strict ELM327 AT setup/info allowlist
        if (cmd.startsWith("AT")) {
            return isAllowedAtCommand(cmd)
        }

        // Must be even-length hex bytes for OBD/UDS frames
        if (cmd.length < 2 || !HEX_REGEX.matches(cmd)) {
            return false
        }

        val service = cmd.substring(0, 2)

        // Explicitly block dangerous/write/session services while locked
        if (service in EXPLICITLY_BLOCKED_SERVICES) {
            // Only Default Session (1001 UDS / 1081 SID309 KWP) is safe; 10C0 / 1085 / 1003 / 1002 are blocked
            if (service == "10" && (cmd == "1001" || cmd == "1081")) {
                return true
            }
            return false
        }

        // 2. Standard OBD-II read modes: 01, 02, 03, 07, 09, 0A
        if (service in ALLOWED_OBD_MODES) {
            return true
        }

        // 3. UDS read-only services: 19, 21, 22, 3E
        if (service in ALLOWED_UDS_READ_SERVICES) {
            return true
        }

        return false
    }

    private fun isAllowedAtCommand(cmd: String): Boolean {
        if (cmd in EXACT_AT_ALLOWLIST) return true
        return PREFIX_AT_ALLOWLIST.any { prefix ->
            cmd.startsWith(prefix) && cmd.length > prefix.length
        }
    }

    companion object {
        private val HEX_REGEX = Regex("^[0-9A-F]+$")

        private val EXACT_AT_ALLOWLIST = setOf(
            "ATZ", "ATI", "ATE0", "ATL0", "ATS0", "ATH0", "ATH1", "ATRV", "ATD", "ATDP", "ATDPN"
        )

        private val PREFIX_AT_ALLOWLIST = listOf(
            "ATSP", "ATCAF", "ATSH", "ATCRA", "ATFCSH", "ATFCSD", "ATFCSM", "ATAT", "ATST"
        )

        private val ALLOWED_OBD_MODES = setOf("01", "02", "03", "07", "09", "0A")

        private val ALLOWED_UDS_READ_SERVICES = setOf("19", "21", "22", "3E")

        private val EXPLICITLY_BLOCKED_SERVICES = setOf(
            "10", "11", "14", "27", "2E", "2F", "30", "31", "32", "3B", "3D"
        )

        fun normalize(rawCmd: String): String =
            rawCmd.trim().uppercase().replace(Regex("\\s+"), "")
    }
}
