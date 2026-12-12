# Navara Diag — Engineering Invariants (`AGENTS.md`)

## Mission
Native offline-first **Kotlin + Jetpack Compose** Android diagnostic suite for the **2017 Nissan Navara D23 (`YS23` / Renault `M9T` 2.3L dCi, Continental `SID309`, `X60A`/`X60B`/`U60`)**.

## Hard Safety Invariants (Non-Negotiable)
1. **Default `READ_ONLY`:** `SafetyGate` boots locked (`READ_ONLY`) and auto-relocks on disconnect, fatal transport error, 5 consecutive timeouts, or arm TTL expiry.
2. **Single Serialized Bus Owner:** Every ELM327 / CAN frame flows strictly through `ElmWorker`'s priority queue (`HIGH` for scans/backups/armed commands, `LOW` for background telemetry). No UI or engine talks directly to a transport.
3. **Zero Guessed Hex:** Every CAN header, UDS DID, DTC mask, and CLIP command must come from verified Renault/Nissan databases (`V5ecu.zip`, `pyrendata_247`, `addressing.xml`) compiled via `tools/build_profile.py` into `app/src/main/assets/profiles/navara_d23_sid309.json`.
4. **`REPLAY_ONLY` Live Guard:** Destructive `2E`/`30`/`31`/`3B` SID309 write/reset routines stay `verifiedForLive = false` until a live `READ_ONLY` 12-DID injector backup (`22FD0D`–`22FD10`, `22FD1D`/`3C`/`3D`/`3E`, `22FE61`–`22FE64`) is confirmed on the vehicle.
5. **No Silent Global Clears:** Fault memory clears (`14FFFFFF`) are strictly per-module after dry-run preview and explicit armed confirmation.
6. **Zero Proprietary Blobs in Git:** Never commit `V5ecu.zip`, `pyrendata_247*.zip`, `$29/` PKI keys, `debug.keystore`, or `local.properties`.

## Build & Verification (Fedora / Linux)
- **JDK:** OpenJDK 21 (`JAVA_HOME=~/.jdks/temurin-21`)
- **Android SDK:** `sdk.dir=/home/nathan/Android/Sdk` (`platforms;android-36`, `build-tools;36.0.0`)
- **Regenerate vehicle profile:** `python3 tools/build_profile.py`
- **Unit tests:** `JAVA_HOME=~/.jdks/temurin-21 ./gradlew :app:testDebugUnitTest --no-daemon`
- **Build APK:** `JAVA_HOME=~/.jdks/temurin-21 ./gradlew :app:assembleDebug --no-daemon`

See `.agents/rules/ecu-safety.md`, `.agents/rules/protocol-hygiene.md`, and `docs/ARCHITECTURE.md`.
