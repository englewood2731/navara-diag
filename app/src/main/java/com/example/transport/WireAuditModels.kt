package com.example.transport

import kotlinx.serialization.Serializable

@Serializable
enum class WireDirection {
    TX,
    RX,
    BLOCKED,
    SYS
}

@Serializable
data class WireEvent(
    val id: Long,
    val timestampMs: Long,
    val direction: WireDirection,
    val header: String,
    val command: String,
    val response: String,
    val latencyMs: Long = 0L,
    val note: String = ""
)

@Serializable
enum class SafetyMode {
    READ_ONLY,
    ARMED
}

data class SafetyState(
    val mode: SafetyMode = SafetyMode.READ_ONLY,
    val armToken: String? = null,
    val expiresAtMs: Long = 0L,
    val remainingSec: Int = 0,
    val totalTtlSec: Int = 120,
    val lastReason: String = "Boot default READ_ONLY lock"
) {
    val isArmed: Boolean get() = mode == SafetyMode.ARMED && armToken != null && remainingSec > 0
}

@Serializable
enum class RiskTier(val label: String) {
    SAFE_RESET("SAFE RESET"),
    ACTUATOR("ACTUATOR"),
    DTC_CLEAR("DTC CLEAR"),
    DANGEROUS_CODING("DANGEROUS CODING")
}

class ReadOnlyViolationException(
    val blockedCommand: String,
    message: String
) : SecurityException(message)

class ReplayOnlyCommandException(
    val blockedCommand: String,
    message: String
) : SecurityException(message)

class ElmTransportException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Non-fatal single-command timeout (e.g., unequipped CAN module or slow ECU response).
 * Distinct from [ElmTransportException] so ElmWorker increments consecutiveErrors without
 * immediately dropping the Bluetooth/TCP socket on strike 1 (disconnects at >= 5 strikes).
 */
class ElmCommandTimeoutException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

@Serializable
data class LastAdapterConfig(
    val type: String, // "BT_CLASSIC", "BLE", "TCP"
    val name: String,
    val addressOrHost: String,
    val port: Int = 35000
) {
    val displayLabel: String
        get() = when (type) {
            "TCP" -> "$addressOrHost:$port"
            else -> name.ifBlank { addressOrHost }
        }
}

data class ConnectionState(
    val connected: Boolean = false,
    val uri: String = "replay://default",
    val transportLabel: String = "Offline Replay",
    val elmVersion: String = "—",
    val batteryVoltage: String = "—",
    val activeTxHeader: String = "7E0",
    val activeRxFilter: String = "7E8",
    val isLiveTransport: Boolean = false,
    val simulateActiveRegen: Boolean = false,
    val errorMessage: String? = null
)

data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int
)

data class PairedBtDeviceInfo(
    val name: String,
    val address: String
)
