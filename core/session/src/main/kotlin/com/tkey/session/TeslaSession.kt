package com.tkey.session

import android.os.SystemClock
import android.util.Log
import com.google.protobuf.ByteString
import com.tesla.generated.carserver.common.Common
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.keys.Keys
import com.tesla.generated.signatures.Signatures
import com.tesla.generated.universalmessage.UniversalMessage
import com.tesla.generated.vcsec.Vcsec
import com.tkey.ble.CarConnection
import com.tkey.crypto.Identity
import com.tkey.crypto.Metadata
import com.tkey.crypto.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "TKey.Sess"

/**
 * Drives the encrypted session handshake on top of [CarConnection].
 *
 *   1. Listens to [CarConnection.incoming] and parses each frame as
 *      [UniversalMessage.RoutableMessage].
 *   2. On request, sends a `session_info_request` to a given [Domain] carrying our
 *      P-256 public key and a random 16-byte challenge.
 *   3. When the vehicle replies with a `session_info` (Signatures.SessionInfo), derives
 *      an AES-GCM/HMAC [Session] via [Identity.deriveSession] and stores it per-domain
 *      (VCSEC and Infotainment have independent sessions).
 */
class TeslaSession(
    private val identity: Identity,
    private val connection: CarConnection,
    val vin: String,
    /**
     * Seconds to wait for a VCSEC reply before declaring a signed command unanswered
     * and refreshing the session. Returns 0 to disable. Read on every send so the
     * user's choice takes effect immediately, without tearing down the link.
     */
    private val commandTimeoutSecProvider: () -> Int = { 0 },
    /**
     * Monotonic clock used to extrapolate the vehicle clock between handshakes. Must not be
     * wall-clock time: an NTP correction or manual clock change between the handshake and a
     * command would otherwise skew `expires_at` and the car would reject the command.
     */
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) {

    /**
     * State cached after a successful session_info handshake with a specific domain.
     * Every read and write goes through [stateLock]: handshakes land on the inbound
     * coroutine while commands are signed on the caller's thread.
     */
    private class DomainState(
        val session: Session,
        val epoch: ByteArray,
        var counter: Int,
        /** Vehicle clock (seconds) at the moment we observed the SessionInfo. */
        val clockAtHandshake: Long,
        /** [elapsedRealtimeMs] at the moment we observed the SessionInfo. */
        val elapsedAtHandshake: Long,
    )

    /** Values a command signer needs, captured atomically with its counter increment. */
    private class SigningSnapshot(val session: Session, val epoch: ByteArray, val counter: Int, val expiresAt: Int)

    private val stateLock = Any()
    private val domainStates = HashMap<UniversalMessage.Domain, DomainState>()

    /**
     * Every request we sent recently, keyed by the random routing address we sent it from.
     * Replies come back addressed to that routing address; VCSEC usually leaves
     * `request_uuid` empty (protocol.md, "uuid"), so the address is the reliable way to pair
     * a reply with its request.
     *
     * A SessionInfo reply is accepted only if it answers one of these, within
     * [REQUEST_TTL_MS], from the domain we asked, and its HMAC tag verifies against the
     * request's UUID. That mirrors vehicle-command's dispatcher, which drops unsolicited,
     * late, or untagged session info.
     */
    private class SentRequest(
        val domain: UniversalMessage.Domain,
        val uuid: ByteString,
        /** Explicit `SessionInfoRequest.challenge` we sent, if any. */
        val challenge: ByteArray?,
        val sentAtMs: Long,
    )
    private val sentByAddress = ConcurrentHashMap<ByteString, SentRequest>()

    /**
     * Serializes the counter-increment + wire-send pair so two concurrent command
     * coroutines (e.g. two UI taps in quick succession) can't both read the same
     * counter, both increment, and emit duplicate counters — VCSEC would reject one
     * as a replay. [CarConnection.send] already serializes bytes on the wire, but
     * this mutex is needed *before* the counter read.
     */
    private val sendMutex = Mutex()

    sealed class Status {
        data object Idle : Status()
        data class Requested(val domain: UniversalMessage.Domain) : Status()
        data class Established(
            val domain: UniversalMessage.Domain,
            val counter: Int,
            val epochHex: String,
            val vehicleClockSec: Long,
            val statusEnum: Signatures.Session_Info_Status,
        ) : Status()
        data class Failed(val reason: String) : Status()
    }

    private val scope = CoroutineScope(SupervisorJob())
    private val rng = SecureRandom()

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    sealed class Enrollment {
        data object Idle : Enrollment()
        data object Requested : Enrollment()
        /** VCSEC accepted the request and is waiting for the user to tap the keycard. */
        data object AwaitingKeycard : Enrollment()
        data object Success : Enrollment()
        data class Failed(val reason: String) : Enrollment()
    }
    /** Enrollment of this phone's BLE key ([requestEnrollment]). */
    private val _enrollment = MutableStateFlow<Enrollment>(Enrollment.Idle)
    val enrollment: StateFlow<Enrollment> = _enrollment.asStateFlow()

    /**
     * Enrollment of the phone-as-keycard NFC key ([requestKeycardEnrollment]). Kept apart from
     * [enrollment] so a keycard success is never mistaken for the BLE key being whitelisted.
     */
    private val _keycardEnrollment = MutableStateFlow<Enrollment>(Enrollment.Idle)
    val keycardEnrollment: StateFlow<Enrollment> = _keycardEnrollment.asStateFlow()

    /**
     * Which flow the next WhitelistOperationStatus belongs to. VCSEC's status reply doesn't say
     * which key it's about, and only one whitelist-add is in flight at a time.
     */
    @Volatile private var pendingEnrollment: MutableStateFlow<Enrollment>? = null

    /** Latest VehicleStatus pushed by VCSEC (either auto-broadcast or in response to GET_STATUS). */
    private val _vehicleStatus = MutableStateFlow<VehicleStatusSnapshot?>(null)
    val vehicleStatus: StateFlow<VehicleStatusSnapshot?> = _vehicleStatus.asStateFlow()

    /** Latest VehicleData decoded from an Infotainment Response. */
    private val _vehicleData = MutableStateFlow<VehicleDataSnapshot?>(null)
    val vehicleData: StateFlow<VehicleDataSnapshot?> = _vehicleData.asStateFlow()

    /**
     * Outstanding Infotainment requests indexed by the UUID we generated. Each entry
     * stores the AES-GCM authentication tag we used on the request — needed to compute
     * the AAD for the response decryption.
     */
    private class PendingRequest(
        val tag: ByteArray,
        val label: String,
        val sentAtMs: Long,
        /** Completed true when the car acknowledges, false on a fault or timeout. */
        val reply: CompletableDeferred<Boolean> = CompletableDeferred(),
    )
    // Concurrent: written by send coroutines, removed by handleIncoming on the internal scope.
    private val pendingByUuid = ConcurrentHashMap<ByteString, PendingRequest>()

    /** Number of inbound RoutableMessages parsed since [start]. Exposed for the UI. */
    private val _rxCount = MutableStateFlow(0)
    val rxCount: StateFlow<Int> = _rxCount.asStateFlow()

    fun start() {
        scope.launch {
            connection.incoming.collect { bytes -> handleIncoming(bytes) }
        }
    }

    fun stop() {
        scope.cancel()
        // Nothing will answer these now; don't leave callers awaiting a reply hanging.
        pendingByUuid.values.forEach { it.reply.complete(false) }
        pendingByUuid.clear()
    }

    /** True after we've done a successful session_info handshake for [domain]. */
    fun isReady(domain: UniversalMessage.Domain): Boolean = synchronized(stateLock) { domainStates.containsKey(domain) }

    /**
     * Lock/unlock/wake and the closure commands return once the command is on the wire. The
     * returned [Deferred] completes true when VCSEC acknowledges it, false on a fault or when
     * the command watchdog gives up. Callers that don't care can ignore it.
     */
    suspend fun lock() = sendVcsecSigned(
        Vcsec.UnsignedMessage.newBuilder().setRKEAction(Vcsec.RKEAction_E.RKE_ACTION_LOCK).build(),
        label = "RKE_LOCK",
    )
    suspend fun unlock() = sendVcsecSigned(
        Vcsec.UnsignedMessage.newBuilder().setRKEAction(Vcsec.RKEAction_E.RKE_ACTION_UNLOCK).build(),
        label = "RKE_UNLOCK",
    )

    /**
     * Wake the car's infotainment domain so it can answer session_info / vehicle_data.
     * VCSEC stays up while the car sleeps, but infotainment doesn't — without this, our
     * session_info_request to DOMAIN_INFOTAINMENT silently goes nowhere.
     */
    suspend fun wakeVehicle() = sendVcsecSigned(
        Vcsec.UnsignedMessage.newBuilder().setRKEAction(Vcsec.RKEAction_E.RKE_ACTION_WAKE_VEHICLE).build(),
        label = "RKE_WAKE",
    )

    suspend fun openFrunk() = sendClosure(label = "FRUNK_OPEN") { setFrontTrunk(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_OPEN) }
    suspend fun openTrunk() = sendClosure(label = "TRUNK_OPEN") { setRearTrunk(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_OPEN) }
    suspend fun closeTrunk() = sendClosure(label = "TRUNK_CLOSE") { setRearTrunk(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_CLOSE) }
    suspend fun openChargePort() = sendClosure(label = "CHARGE_PORT_OPEN") { setChargePort(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_OPEN) }
    suspend fun closeChargePort() = sendClosure(label = "CHARGE_PORT_CLOSE") { setChargePort(Vcsec.ClosureMoveType_E.CLOSURE_MOVE_TYPE_CLOSE) }

    private suspend fun sendClosure(label: String, build: Vcsec.ClosureMoveRequest.Builder.() -> Unit): Deferred<Boolean> {
        val req = Vcsec.ClosureMoveRequest.newBuilder().apply(build).build()
        val unsigned = Vcsec.UnsignedMessage.newBuilder().setClosureMoveRequest(req).build()
        return sendVcsecSigned(unsigned, label = label)
    }

    // -- Infotainment domain ------------------------------------------------------------

    suspend fun ventWindows() = sendInfotainmentAction(
        label = "WINDOWS_VENT",
        build = {
            setVehicleControlWindowAction(
                CarServer.VehicleControlWindowAction.newBuilder().setVent(VOID)
            )
        },
    )

    suspend fun closeWindows() = sendInfotainmentAction(
        label = "WINDOWS_CLOSE",
        build = {
            setVehicleControlWindowAction(
                CarServer.VehicleControlWindowAction.newBuilder().setClose(VOID)
            )
        },
    )

    suspend fun setVolumeAbsolute(level: Float) = sendInfotainmentAction(
        label = "VOLUME_SET",
        build = {
            setMediaUpdateVolume(
                CarServer.MediaUpdateVolume.newBuilder()
                    .setVolumeAbsoluteFloat(level)
            )
        },
    )

    suspend fun bumpVolume(delta: Int) = sendInfotainmentAction(
        label = "VOLUME_BUMP",
        build = {
            setMediaUpdateVolume(
                CarServer.MediaUpdateVolume.newBuilder()
                    .setVolumeDelta(delta)
            )
        },
    )

    suspend fun mediaNextTrack() = sendInfotainmentAction(
        label = "MEDIA_NEXT_TRACK",
        build = { setMediaNextTrack(CarServer.MediaNextTrack.getDefaultInstance()) },
    )

    suspend fun mediaPreviousTrack() = sendInfotainmentAction(
        label = "MEDIA_PREV_TRACK",
        build = { setMediaPreviousTrack(CarServer.MediaPreviousTrack.getDefaultInstance()) },
    )

    suspend fun mediaTogglePlayback() = sendInfotainmentAction(
        label = "MEDIA_TOGGLE",
        build = { setMediaPlayAction(CarServer.MediaPlayAction.getDefaultInstance()) },
    )

    suspend fun mediaNextFavorite() = sendInfotainmentAction(
        label = "MEDIA_NEXT_FAV",
        build = { setMediaNextFavorite(CarServer.MediaNextFavorite.getDefaultInstance()) },
    )

    suspend fun mediaPreviousFavorite() = sendInfotainmentAction(
        label = "MEDIA_PREV_FAV",
        build = { setMediaPreviousFavorite(CarServer.MediaPreviousFavorite.getDefaultInstance()) },
    )

    // -- Climate / HVAC -----------------------------------------------------------------

    suspend fun climateOn() = sendInfotainmentAction(
        label = "CLIMATE_ON",
        build = {
            setHvacAutoAction(CarServer.HvacAutoAction.newBuilder().setPowerOn(true))
        },
    )

    suspend fun climateOff() = sendInfotainmentAction(
        label = "CLIMATE_OFF",
        build = {
            setHvacAutoAction(CarServer.HvacAutoAction.newBuilder().setPowerOn(false))
        },
    )

    /**
     * Match Tesla's vehicle-command Go reference: set both driver/passenger temps in °C and
     * mark `Level = TEMP_MAX` so the receiver interprets the absolute_celsius fields as the
     * target. See teslamotors/vehicle-command pkg/vehicle/climate.go::ChangeClimateTemp.
     */
    suspend fun setClimateTemperature(driverC: Float, passengerC: Float) = sendInfotainmentAction(
        label = "CLIMATE_TEMP",
        build = {
            setHvacTemperatureAdjustmentAction(
                CarServer.HvacTemperatureAdjustmentAction.newBuilder()
                    .setDriverTempCelsius(driverC)
                    .setPassengerTempCelsius(passengerC)
                    .setLevel(
                        CarServer.HvacTemperatureAdjustmentAction.Temperature.newBuilder()
                            .setTEMPMAX(VOID)
                    )
            )
        },
    )

    suspend fun setSteeringWheelHeater(on: Boolean) = sendInfotainmentAction(
        label = "STW_HEATER",
        build = {
            setHvacSteeringWheelHeaterAction(
                CarServer.HvacSteeringWheelHeaterAction.newBuilder().setPowerOn(on)
            )
        },
    )

    suspend fun setBioweaponMode(on: Boolean, manualOverride: Boolean = true) = sendInfotainmentAction(
        label = "BIOWEAPON",
        build = {
            setHvacBioweaponModeAction(
                CarServer.HvacBioweaponModeAction.newBuilder()
                    .setOn(on)
                    .setManualOverride(manualOverride)
            )
        },
    )

    suspend fun setPreconditioningMax(on: Boolean, manualOverride: Boolean = true) = sendInfotainmentAction(
        label = "PRECONDITION_MAX",
        build = {
            setHvacSetPreconditioningMaxAction(
                CarServer.HvacSetPreconditioningMaxAction.newBuilder()
                    .setOn(on)
                    .setManualOverride(manualOverride)
            )
        },
    )

    suspend fun setClimateKeeperMode(
        mode: CarServer.HvacClimateKeeperAction.ClimateKeeperAction_E,
        manualOverride: Boolean = true,
    ) = sendInfotainmentAction(
        label = "CLIMATE_KEEPER",
        build = {
            setHvacClimateKeeperAction(
                CarServer.HvacClimateKeeperAction.newBuilder()
                    .setClimateKeeperAction(mode)
                    .setManualOverride(manualOverride)
            )
        },
    )

    suspend fun setCabinOverheatProtection(on: Boolean, fanOnly: Boolean = false) = sendInfotainmentAction(
        label = "COP",
        build = {
            setSetCabinOverheatProtectionAction(
                CarServer.SetCabinOverheatProtectionAction.newBuilder()
                    .setOn(on)
                    .setFanOnly(fanOnly)
            )
        },
    )

    // -- Seats --------------------------------------------------------------------------

    enum class SeatPosition { FRONT_LEFT, FRONT_RIGHT, REAR_LEFT, REAR_CENTER, REAR_RIGHT }
    enum class HeaterLevel { OFF, LOW, MED, HIGH }
    enum class CoolerLevel { OFF, LOW, MED, HIGH }

    suspend fun setSeatHeater(seat: SeatPosition, level: HeaterLevel) = sendInfotainmentAction(
        label = "SEAT_HEATER",
        build = {
            val a = CarServer.HvacSeatHeaterActions.HvacSeatHeaterAction.newBuilder()
            when (level) {
                HeaterLevel.OFF -> a.setSEATHEATEROFF(VOID)
                HeaterLevel.LOW -> a.setSEATHEATERLOW(VOID)
                HeaterLevel.MED -> a.setSEATHEATERMED(VOID)
                HeaterLevel.HIGH -> a.setSEATHEATERHIGH(VOID)
            }
            when (seat) {
                SeatPosition.FRONT_LEFT -> a.setCARSEATFRONTLEFT(VOID)
                SeatPosition.FRONT_RIGHT -> a.setCARSEATFRONTRIGHT(VOID)
                SeatPosition.REAR_LEFT -> a.setCARSEATREARLEFT(VOID)
                SeatPosition.REAR_CENTER -> a.setCARSEATREARCENTER(VOID)
                SeatPosition.REAR_RIGHT -> a.setCARSEATREARRIGHT(VOID)
            }
            setHvacSeatHeaterActions(
                CarServer.HvacSeatHeaterActions.newBuilder()
                    .addHvacSeatHeaterAction(a)
            )
        },
    )

    /**
     * Front-seat cooling. vehicle-command's SetSeatCooler offsets the enum by +1 because
     * proto's `HvacSeatCoolerLevel_Off = 1`. We mirror the explicit enum here for clarity.
     */
    suspend fun setSeatCooler(seat: SeatPosition, level: CoolerLevel) = sendInfotainmentAction(
        label = "SEAT_COOLER",
        build = {
            val position = when (seat) {
                SeatPosition.FRONT_LEFT ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerPosition_E.HvacSeatCoolerPosition_FrontLeft
                SeatPosition.FRONT_RIGHT ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerPosition_E.HvacSeatCoolerPosition_FrontRight
                else -> error("Seat cooling only available on front seats")
            }
            val lvl = when (level) {
                CoolerLevel.OFF ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerLevel_E.HvacSeatCoolerLevel_Off
                CoolerLevel.LOW ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerLevel_E.HvacSeatCoolerLevel_Low
                CoolerLevel.MED ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerLevel_E.HvacSeatCoolerLevel_Med
                CoolerLevel.HIGH ->
                    CarServer.HvacSeatCoolerActions.HvacSeatCoolerLevel_E.HvacSeatCoolerLevel_High
            }
            setHvacSeatCoolerActions(
                CarServer.HvacSeatCoolerActions.newBuilder()
                    .addHvacSeatCoolerAction(
                        CarServer.HvacSeatCoolerActions.HvacSeatCoolerAction.newBuilder()
                            .setSeatPosition(position)
                            .setSeatCoolerLevel(lvl)
                    )
            )
        },
    )

    suspend fun setAutoSeatClimate(seat: SeatPosition, on: Boolean) = sendInfotainmentAction(
        label = "AUTO_SEAT",
        build = {
            val position = when (seat) {
                SeatPosition.FRONT_LEFT ->
                    CarServer.AutoSeatClimateAction.AutoSeatPosition_E.AutoSeatPosition_FrontLeft
                SeatPosition.FRONT_RIGHT ->
                    CarServer.AutoSeatClimateAction.AutoSeatPosition_E.AutoSeatPosition_FrontRight
                else -> error("Auto seat climate only available on front seats")
            }
            setAutoSeatClimateAction(
                CarServer.AutoSeatClimateAction.newBuilder()
                    .addCarseat(
                        CarServer.AutoSeatClimateAction.CarSeat.newBuilder()
                            .setSeatPosition(position)
                            .setOn(on)
                    )
            )
        },
    )

    // -- Charging -----------------------------------------------------------------------

    suspend fun chargeStart() = sendInfotainmentAction(
        label = "CHARGE_START",
        build = {
            setChargingStartStopAction(
                CarServer.ChargingStartStopAction.newBuilder().setStart(VOID)
            )
        },
    )

    suspend fun chargeStop() = sendInfotainmentAction(
        label = "CHARGE_STOP",
        build = {
            setChargingStartStopAction(
                CarServer.ChargingStartStopAction.newBuilder().setStop(VOID)
            )
        },
    )

    suspend fun setChargeLimit(percent: Int) = sendInfotainmentAction(
        label = "CHARGE_LIMIT",
        build = {
            setChargingSetLimitAction(
                CarServer.ChargingSetLimitAction.newBuilder().setPercent(percent)
            )
        },
    )

    suspend fun setChargingAmps(amps: Int) = sendInfotainmentAction(
        label = "CHARGE_AMPS",
        build = {
            setSetChargingAmpsAction(
                CarServer.SetChargingAmpsAction.newBuilder().setChargingAmps(amps)
            )
        },
    )

    // -- Misc vehicle controls ----------------------------------------------------------

    suspend fun flashLights() = sendInfotainmentAction(
        label = "FLASH",
        build = {
            setVehicleControlFlashLightsAction(
                CarServer.VehicleControlFlashLightsAction.getDefaultInstance()
            )
        },
    )

    suspend fun honkHorn() = sendInfotainmentAction(
        label = "HONK",
        build = {
            setVehicleControlHonkHornAction(
                CarServer.VehicleControlHonkHornAction.getDefaultInstance()
            )
        },
    )

    suspend fun setSentryMode(on: Boolean) = sendInfotainmentAction(
        label = "SENTRY",
        build = {
            setVehicleControlSetSentryModeAction(
                CarServer.VehicleControlSetSentryModeAction.newBuilder().setOn(on)
            )
        },
    )

    /**
     * Ask the car for its current [Vehicle.VehicleData]. Issued as several small requests
     * because asking for everything at once trips
     * `MESSAGEFAULT_ERROR_RESPONSE_MTU_EXCEEDED` — the encrypted VehicleData response
     * doesn't fit a single BLE-MTU-bounded frame. Closures intentionally omitted; VCSEC
     * auto-broadcasts those via VehicleStatus.
     *
     * Each response is merged into [_vehicleData] in [handleInfotainmentResponse] so the
     * UI sees fields populate as they arrive.
     */
    suspend fun requestVehicleData() {
        requestChargeState()
        requestClimateState()
        requestTirePressureState()
        requestMediaState()
    }

    suspend fun requestChargeState() = sendInfotainmentAction(
        label = "GET_CHARGE_STATE",
        build = {
            setGetVehicleData(
                CarServer.GetVehicleData.newBuilder()
                    .setGetChargeState(CarServer.GetChargeState.getDefaultInstance())
            )
        },
        encryptResponse = true,
    )

    suspend fun requestClimateState() = sendInfotainmentAction(
        label = "GET_CLIMATE_STATE",
        build = {
            setGetVehicleData(
                CarServer.GetVehicleData.newBuilder()
                    .setGetClimateState(CarServer.GetClimateState.getDefaultInstance())
            )
        },
        encryptResponse = true,
    )

    suspend fun requestTirePressureState() = sendInfotainmentAction(
        label = "GET_TIRE_STATE",
        build = {
            setGetVehicleData(
                CarServer.GetVehicleData.newBuilder()
                    .setGetTirePressureState(CarServer.GetTirePressureState.getDefaultInstance())
            )
        },
        encryptResponse = true,
    )

    suspend fun requestMediaState() = sendInfotainmentAction(
        label = "GET_MEDIA_STATE",
        build = {
            setGetVehicleData(
                CarServer.GetVehicleData.newBuilder()
                    .setGetMediaState(CarServer.GetMediaState.getDefaultInstance())
            )
        },
        encryptResponse = true,
    )

    private suspend fun sendInfotainmentAction(
        label: String,
        encryptResponse: Boolean = false,
        build: CarServer.VehicleAction.Builder.() -> Unit,
    ) {
        val vehicleAction = CarServer.VehicleAction.newBuilder().apply(build).build()
        val action = CarServer.Action.newBuilder()
            .setVehicleAction(vehicleAction)
            .build()
        sendInfotainmentSigned(action.toByteArray(), label, encryptResponse)
    }

    private suspend fun sendInfotainmentSigned(
        plaintext: ByteArray,
        label: String,
        encryptResponse: Boolean,
    ) = sendMutex.withLock {
        val state = nextSigning(UniversalMessage.Domain.DOMAIN_INFOTAINMENT)
            ?: error("Infotainment session not yet established — call requestSessionInfo(DOMAIN_INFOTAINMENT) first")
        val counter = state.counter
        val expiresAt = state.expiresAt
        // Tesla's "Flags" enum gives bit *positions*: FLAG_ENCRYPT_RESPONSE=1 → bit 1 → mask 0b10.
        val flags = if (encryptResponse) 1 shl UniversalMessage.Flags.FLAG_ENCRYPT_RESPONSE_VALUE else 0

        val aadBuilder = Metadata.sha256()
            .addByte(
                Metadata.Tag.SIGNATURE_TYPE,
                Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_PERSONALIZED.number,
            )
            .addByte(Metadata.Tag.DOMAIN, UniversalMessage.Domain.DOMAIN_INFOTAINMENT.number)
            .add(Metadata.Tag.PERSONALIZATION, vin.toByteArray(Charsets.US_ASCII))
            .add(Metadata.Tag.EPOCH, state.epoch)
            .addUint32BE(Metadata.Tag.EXPIRES_AT, expiresAt)
            .addUint32BE(Metadata.Tag.COUNTER, counter)
        if (flags != 0) aadBuilder.addUint32BE(Metadata.Tag.FLAGS, flags)
        val aad = aadBuilder.checksum()

        val frame = state.session.encrypt(plaintext, aad)

        val sigData = Signatures.SignatureData.newBuilder()
            .setSignerIdentity(
                Signatures.KeyIdentity.newBuilder()
                    .setPublicKey(ByteString.copyFrom(identity.publicKeyBytes()))
            )
            .setAESGCMPersonalizedData(
                Signatures.AES_GCM_Personalized_Signature_Data.newBuilder()
                    .setEpoch(ByteString.copyFrom(state.epoch))
                    .setNonce(ByteString.copyFrom(frame.nonce))
                    .setCounter(counter)
                    .setExpiresAt(expiresAt)
                    .setTag(ByteString.copyFrom(frame.tag))
            )
            .build()

        val msgBuilder = newRoutable(UniversalMessage.Domain.DOMAIN_INFOTAINMENT)
            .setProtobufMessageAsBytes(ByteString.copyFrom(frame.ciphertext))
            .setSignatureData(sigData)
        if (flags != 0) msgBuilder.flags = flags

        trackPending(msgBuilder.uuid, PendingRequest(frame.tag, label, elapsedRealtimeMs()))

        val bytes = msgBuilder.build().toByteArray()
        Log.i(TAG, "TX infotainment $label counter=$counter flags=$flags bytes=${bytes.size}")
        connection.send(bytes)
    }

    private suspend fun sendVcsecSigned(
        unsigned: Vcsec.UnsignedMessage,
        label: String,
    ): Deferred<Boolean> = sendMutex.withLock {
        val state = nextSigning(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY)
            ?: error("VCSEC session not yet established — call requestSessionInfo first")

        val innerBytes = unsigned.toByteArray()
        val counter = state.counter
        val expiresAt = state.expiresAt

        val mac = state.session.newHmac("authenticated command")
        val tag = Metadata.hmac(mac)
            .addByte(Metadata.Tag.SIGNATURE_TYPE, Signatures.SignatureType.SIGNATURE_TYPE_HMAC_PERSONALIZED.number)
            .addByte(Metadata.Tag.DOMAIN, UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY.number)
            .add(Metadata.Tag.PERSONALIZATION, vin.toByteArray(Charsets.US_ASCII))
            .add(Metadata.Tag.EPOCH, state.epoch)
            .addUint32BE(Metadata.Tag.EXPIRES_AT, expiresAt)
            .addUint32BE(Metadata.Tag.COUNTER, counter)
            .checksum(innerBytes)

        val sigData = Signatures.SignatureData.newBuilder()
            .setSignerIdentity(
                Signatures.KeyIdentity.newBuilder()
                    .setPublicKey(ByteString.copyFrom(identity.publicKeyBytes()))
            )
            .setHMACPersonalizedData(
                Signatures.HMAC_Personalized_Signature_Data.newBuilder()
                    .setEpoch(ByteString.copyFrom(state.epoch))
                    .setCounter(counter)
                    .setExpiresAt(expiresAt)
                    .setTag(ByteString.copyFrom(tag))
            )
            .build()

        val msg = newRoutable(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY)
            .setProtobufMessageAsBytes(ByteString.copyFrom(innerBytes))
            .setSignatureData(sigData)
            .build()
        val uuid = msg.uuid

        // Track for both the existing fault-handler lookup (`signedMessageStatus`) and the
        // new timeout watcher below. tag is unused for VCSEC replies (no AEAD decryption
        // on the response path) but PendingRequest's shape is shared with infotainment.
        val pending = PendingRequest(ByteArray(0), label, elapsedRealtimeMs())
        trackPending(uuid, pending)

        val bytes = msg.toByteArray()
        Log.i(TAG, "TX $label counter=$counter expiresAt=$expiresAt bytes=${bytes.size}")
        try {
            connection.send(bytes)
        } catch (e: Throwable) {
            pendingByUuid.remove(uuid)
            pending.reply.complete(false)
            throw e
        }

        val timeoutSec = commandTimeoutSecProvider()
        if (timeoutSec > 0) {
            scope.launch { watchSignedTimeout(uuid, label, timeoutSec) }
        }
        pending.reply
    }

    /** Bump [domain]'s counter and capture everything the signer needs, atomically. */
    private fun nextSigning(domain: UniversalMessage.Domain): SigningSnapshot? = synchronized(stateLock) {
        val state = domainStates[domain] ?: return null
        state.counter += 1
        SigningSnapshot(state.session, state.epoch, state.counter, vehicleClockNow(state) + COMMAND_EXPIRY_SEC)
    }

    /**
     * Start a RoutableMessage to [domain] with a fresh random routing address and UUID, and
     * remember the request so its reply can be matched (see [SentRequest]).
     */
    private fun newRoutable(
        domain: UniversalMessage.Domain,
        challenge: ByteArray? = null,
    ): UniversalMessage.RoutableMessage.Builder {
        val now = elapsedRealtimeMs()
        sentByAddress.entries.removeIf { now - it.value.sentAtMs > REQUEST_TTL_MS }
        val uuid = ByteString.copyFrom(randomBytes(16))
        val address = ByteString.copyFrom(randomBytes(16))
        sentByAddress[address] = SentRequest(domain, uuid, challenge, now)
        return UniversalMessage.RoutableMessage.newBuilder()
            .setToDestination(UniversalMessage.Destination.newBuilder().setDomain(domain))
            .setFromDestination(UniversalMessage.Destination.newBuilder().setRoutingAddress(address))
            .setUuid(uuid)
    }

    /** The request [msg] answers: by routing address (VCSEC), falling back to `request_uuid`. */
    private fun requestFor(msg: UniversalMessage.RoutableMessage): SentRequest? {
        val byAddress = if (msg.toDestination.hasRoutingAddress()) sentByAddress[msg.toDestination.routingAddress] else null
        if (byAddress != null) return byAddress
        if (msg.requestUuid.isEmpty) return null
        return sentByAddress.values.firstOrNull { it.uuid == msg.requestUuid }
    }

    /**
     * Register [pending] under [uuid], first expiring entries the car never answered (e.g.
     * infotainment requests sent while it was asleep) so the map can't grow without bound
     * over a long-lived connection.
     */
    private fun trackPending(uuid: ByteString, pending: PendingRequest) {
        val now = elapsedRealtimeMs()
        pendingByUuid.entries.removeIf { (_, p) ->
            (now - p.sentAtMs > PENDING_TTL_MS).also { stale -> if (stale) p.reply.complete(false) }
        }
        pendingByUuid[uuid] = pending
    }

    /**
     * If a signed VCSEC command goes unanswered for [timeoutSec] seconds, refresh the
     * session (counter/epoch desync is the usual reason a command is silently ignored).
     * Deliberately does NOT re-send the command: a lock/unlock replayed seconds after
     * the tap proved more confusing than a command that visibly did nothing, and the
     * dead-link case is now handled up front by the foreground link check.
     */
    private suspend fun watchSignedTimeout(
        uuid: ByteString,
        label: String,
        timeoutSec: Int,
    ) {
        delay(timeoutSec * 1000L)
        // Reply already landed → handleIncoming removed the entry. Nothing to do.
        val pending = pendingByUuid.remove(uuid) ?: return
        pending.reply.complete(false)
        Log.w(TAG, "$label unanswered after ${timeoutSec}s — refreshing VCSEC session")
        runCatching { requestSessionInfo(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY) }
            .onFailure { Log.w(TAG, "auto-refresh requestSessionInfo failed: ${it.message}") }
    }

    private fun vehicleClockNow(state: DomainState): Int {
        val elapsedSec = (elapsedRealtimeMs() - state.elapsedAtHandshake) / 1000
        return (state.clockAtHandshake + elapsedSec).toInt()
    }

    private companion object Const {
        const val COMMAND_EXPIRY_SEC = 5
        /**
         * How long after a request its SessionInfo reply is still accepted. Generous next to
         * vehicle-command's default because infotainment can take seconds to wake over BLE.
         */
        const val REQUEST_TTL_MS = 30_000L
        /** Unanswered requests older than this are dropped from [pendingByUuid]. */
        const val PENDING_TTL_MS = 120_000L
        val VOID: Common.Void = Common.Void.getDefaultInstance()
    }

    /**
     * Ask VCSEC to whitelist this device's BLE identity. Tesla's protocol says the
     * vehicle will respond with `OPERATIONSTATUS_WAIT` until the user taps a
     * registered NFC keycard on the center-console reader, then `OPERATIONSTATUS_OK`.
     *
     * Per [[tesla-ble-flow]]: the order is strict — Connect first, *then* tap card.
     * Calling this method only enqueues the request; the UI must guide the tap.
     */
    suspend fun requestEnrollment(role: Keys.Role = Keys.Role.ROLE_OWNER) {
        sendWhitelistAdd(
            publicKey = identity.publicKeyBytes(),
            formFactor = Vcsec.KeyFormFactor.KEY_FORM_FACTOR_ANDROID_DEVICE,
            role = role,
            target = _enrollment,
        )
    }

    /**
     * Whitelist a separate public key as an NFC keycard — used by the HCE
     * "phone-as-keycard" feature. The car will respond `OPERATIONSTATUS_WAIT` and
     * expect a physical NFC tap on the center console; satisfying it requires the
     * caller to have the HCE service armed and the phone held to the console.
     *
     * The current BLE session (signed by [identity]) authorizes the request — same
     * VCSEC path as [requestEnrollment], only the key bytes and form-factor differ.
     */
    suspend fun requestKeycardEnrollment(
        keycardPublicKey: ByteArray,
        role: Keys.Role = Keys.Role.ROLE_DRIVER,
    ) {
        sendWhitelistAdd(
            publicKey = keycardPublicKey,
            formFactor = Vcsec.KeyFormFactor.KEY_FORM_FACTOR_NFC_CARD,
            role = role,
            target = _keycardEnrollment,
        )
    }

    private suspend fun sendWhitelistAdd(
        publicKey: ByteArray,
        formFactor: Vcsec.KeyFormFactor,
        role: Keys.Role,
        target: MutableStateFlow<Enrollment>,
    ) {
        target.value = Enrollment.Requested
        pendingEnrollment = target
        val whitelistOp = Vcsec.WhitelistOperation.newBuilder()
            .setAddKeyToWhitelistAndAddPermissions(
                Vcsec.PermissionChange.newBuilder()
                    .setKey(Vcsec.PublicKey.newBuilder().setPublicKeyRaw(ByteString.copyFrom(publicKey)))
                    .setKeyRole(role)
            )
            .setMetadataForKey(
                Vcsec.KeyMetadata.newBuilder()
                    .setKeyFormFactor(formFactor)
            )
            .build()
        val unsigned = Vcsec.UnsignedMessage.newBuilder()
            .setWhitelistOperation(whitelistOp)
            .build()
        val msg = newRoutable(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY)
            .setProtobufMessageAsBytes(ByteString.copyFrom(unsigned.toByteArray()))
            .build()
        val bytes = msg.toByteArray()
        Log.i(TAG, "TX whitelist-add role=$role form=$formFactor bytes=${bytes.size}")
        connection.send(bytes)
    }

    /**
     * Ask VCSEC for the current [Vcsec.VehicleStatus] (lock, closures, sleep, user presence).
     *
     * This is an unsigned [Vcsec.InformationRequest] with type `GET_STATUS`. The reply
     * arrives as a [Vcsec.FromVCSECMessage] whose `vehicleStatus` sub_message lands in
     * [vehicleStatus]. VCSEC also auto-broadcasts the same message on state changes, so
     * the flow can update without us asking.
     */
    suspend fun requestVehicleStatus() {
        val infoReq = Vcsec.InformationRequest.newBuilder()
            .setInformationRequestType(Vcsec.InformationRequestType.INFORMATION_REQUEST_TYPE_GET_STATUS)
            .build()
        val unsigned = Vcsec.UnsignedMessage.newBuilder()
            .setInformationRequest(infoReq)
            .build()
        val msg = newRoutable(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY)
            .setProtobufMessageAsBytes(ByteString.copyFrom(unsigned.toByteArray()))
            .build()
        val bytes = msg.toByteArray()
        Log.i(TAG, "TX info-request GET_STATUS bytes=${bytes.size}")
        connection.send(bytes)
    }

    /** Send a session_info_request for [domain] over the connection. */
    suspend fun requestSessionInfo(domain: UniversalMessage.Domain) {
        _status.value = Status.Requested(domain)
        // The vehicle authenticates its reply with our request UUID as the challenge
        // (protocol.md, "Response authentication"). The explicit challenge field is kept
        // because it's what this client has always sent; the reply verifier accepts either.
        val challenge = randomBytes(16)
        val msg = newRoutable(domain, challenge)
            .setSessionInfoRequest(
                UniversalMessage.SessionInfoRequest.newBuilder()
                    .setPublicKey(ByteString.copyFrom(identity.publicKeyBytes()))
                    .setChallenge(ByteString.copyFrom(challenge))
            )
            .build()
        val bytes = msg.toByteArray()
        Log.i(TAG, "TX session_info_request domain=$domain bytes=${bytes.size}")
        connection.send(bytes)
    }

    private fun handleIncoming(bytes: ByteArray) {
        _rxCount.update { it + 1 }
        val msg = try {
            UniversalMessage.RoutableMessage.parseFrom(bytes)
        } catch (e: Throwable) {
            Log.w(TAG, "parse RoutableMessage failed (${bytes.size}B): ${e.message}")
            return
        }
        val fromDomain = if (msg.fromDestination.hasDomain()) msg.fromDestination.domain else null
        Log.i(TAG, "RX from=${fromDomain?.name ?: "addr"} payload=${msg.payloadCase}")

        val request = requestFor(msg)
        val faulted = msg.hasSignedMessageStatus() &&
            msg.signedMessageStatus.signedMessageFault != UniversalMessage.MessageFault_E.MESSAGEFAULT_ERROR_NONE

        // Any VCSEC reply to one of our signed commands is proof the car saw it — settle the
        // pending entry so the timeout watcher in sendVcsecSigned doesn't fire. The
        // successful-RKE path lands as PROTOBUF_MESSAGE_AS_BYTES (often with an empty
        // FromVCSECMessage); a rejected one carries a signedMessageStatus fault.
        if (fromDomain == UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY && request != null) {
            pendingByUuid.remove(request.uuid)?.let { pending ->
                pending.reply.complete(!faulted)
                if (faulted) {
                    Log.w(TAG, "VCSEC rejected ${pending.label}: ${msg.signedMessageStatus.signedMessageFault}")
                } else {
                    Log.i(TAG, "VCSEC ack for ${pending.label}")
                }
            }
        }

        when (msg.payloadCase) {
            UniversalMessage.RoutableMessage.PayloadCase.PROTOBUF_MESSAGE_AS_BYTES -> {
                if (fromDomain == UniversalMessage.Domain.DOMAIN_INFOTAINMENT) {
                    handleInfotainmentResponse(msg)
                } else {
                    handleVcsecMessage(msg.protobufMessageAsBytes.toByteArray())
                }
            }
            UniversalMessage.RoutableMessage.PayloadCase.SESSION_INFO ->
                handleSessionInfo(msg, fromDomain, request)
            else -> {
                // No payload (e.g. infotainment rejecting a signed command). Surface the
                // signedMessageStatus so we can see which fault the car returned, and
                // discard any pending entry so we don't leak it.
                if (msg.hasSignedMessageStatus()) {
                    val status = msg.signedMessageStatus
                    val pending = request?.let { pendingByUuid.remove(it.uuid) }
                    pending?.reply?.complete(!faulted)
                    Log.w(
                        TAG,
                        "RX ${fromDomain?.name ?: "addr"} no payload — fault=${status.signedMessageFault} " +
                            "op=${status.operationStatus} for ${pending?.label ?: "?"}",
                    )
                }
            }
        }
    }

    /**
     * Apply a SessionInfo reply — but only after authenticating it. Without this check an
     * attacker on the BLE link could relay the car's real public key and epoch with a forged
     * clock, and we'd sign commands that stay valid long after we sent them (protocol.md,
     * "Response authentication").
     */
    private fun handleSessionInfo(
        msg: UniversalMessage.RoutableMessage,
        fromDomain: UniversalMessage.Domain?,
        request: SentRequest?,
    ) {
        if (request == null || elapsedRealtimeMs() - request.sentAtMs > REQUEST_TTL_MS) {
            Log.w(TAG, "Dropping SessionInfo that doesn't answer a recent request of ours")
            return
        }
        if (fromDomain != request.domain) {
            Log.w(TAG, "Dropping SessionInfo from $fromDomain answering a ${request.domain} request")
            return
        }
        val domain = request.domain
        val encodedInfo = msg.sessionInfo.toByteArray()
        val info = try {
            Signatures.SessionInfo.parseFrom(encodedInfo)
        } catch (e: Throwable) {
            Log.w(TAG, "parse SessionInfo failed: ${e.message}")
            _status.value = Status.Failed("invalid SessionInfo: ${e.message}")
            return
        }
        Log.i(TAG, "SessionInfo domain=$domain status=${info.status} counter=${info.counter} clock=${info.clockTime}")

        // Unpaired keys get a SessionInfo with status=KEY_NOT_ON_WHITELIST and an
        // empty publicKey field — that's a normal "not on whitelist yet" reply, not
        // a malformed message. Surface it as Established with the non-OK enum so
        // the UI can offer Enroll; just don't try to derive an ECDH session. There's
        // no shared key to authenticate it with, but nothing here is used for signing.
        val pubBytes = info.publicKey.toByteArray()
        if (info.status != Signatures.Session_Info_Status.SESSION_INFO_STATUS_OK) {
            Log.i(TAG, "SessionInfo non-OK (status=${info.status}, pubKey=${pubBytes.size}B) — skipping ECDH")
            _status.value = Status.Established(
                domain = domain,
                counter = info.counter,
                epochHex = info.epoch.toByteArray().toHex(),
                vehicleClockSec = info.clockTime.toLong() and 0xFFFFFFFFL,
                statusEnum = info.status,
            )
            return
        }

        if (pubBytes.size != 65 || pubBytes[0] != 0x04.toByte()) {
            Log.w(TAG, "SessionInfo publicKey bad: size=${pubBytes.size}")
            _status.value = Status.Failed("vehicle public key wrong size: ${pubBytes.size}")
            return
        }

        val derived = try {
            val pub = Session.decodePublicKey(pubBytes)
            identity.deriveSession(pub)
        } catch (e: Throwable) {
            Log.w(TAG, "deriveSession failed: ${e.message}")
            _status.value = Status.Failed("ECDH failed: ${e.message}")
            return
        }

        val tag = if (msg.signatureData.hasSessionInfoTag()) {
            msg.signatureData.sessionInfoTag.tag.toByteArray()
        } else {
            ByteArray(0)
        }
        val vinBytes = vin.toByteArray(Charsets.US_ASCII)
        // The spec's challenge is our request UUID. vehicle-command passes the reply's
        // request_uuid as received (VCSEC may leave it empty), so accept that too, plus the
        // explicit challenge we sent. Every candidate still needs the ECDH session key to
        // produce a valid tag, so none lets an attacker forge or forward-date session info.
        val challenges = listOfNotNull(request.uuid, msg.requestUuid, request.challenge?.let(ByteString::copyFrom))
            .distinct()
        val authentic = challenges.any { derived.verifySessionInfo(vinBytes, it.toByteArray(), encodedInfo, tag) }
        if (!authentic) {
            Log.w(TAG, "SessionInfo for $domain failed authentication (tag=${tag.size}B) — dropping")
            _status.value = Status.Failed("session info failed authentication")
            return
        }
        // One reply per request: a replay of this same (authentic) reply is ignored.
        sentByAddress.values.removeIf { it === request }

        val epoch = info.epoch.toByteArray()
        val clock = info.clockTime.toLong() and 0xFFFFFFFFL
        val state = synchronized(stateLock) {
            val prev = domainStates[domain]
            val sameEpoch = prev != null && prev.epoch.contentEquals(epoch)
            if (prev != null && sameEpoch && clock < prev.clockAtHandshake) {
                // Older than what we already hold. Like Signer.UpdateSessionInfo, only move
                // the clock forward within an epoch.
                Log.w(TAG, "Ignoring stale SessionInfo for $domain (clock $clock < ${prev.clockAtHandshake})")
                prev
            } else {
                // Within an epoch the counter only rises, so a reordered reply can't make us
                // reuse a counter the car has already seen.
                val counter = if (prev != null && sameEpoch && Integer.compareUnsigned(prev.counter, info.counter) > 0) {
                    prev.counter
                } else {
                    info.counter
                }
                DomainState(derived, epoch, counter, clock, elapsedRealtimeMs()).also { domainStates[domain] = it }
            }
        }
        _status.value = Status.Established(
            domain = domain,
            counter = state.counter,
            epochHex = state.epoch.toHex(),
            vehicleClockSec = state.clockAtHandshake,
            statusEnum = info.status,
        )
        Log.i(TAG, "Session established for $domain")

        // Once Infotainment is up, fetch the data the UI needs (range, window state).
        if (domain == UniversalMessage.Domain.DOMAIN_INFOTAINMENT) {
            scope.launch {
                runCatching { requestVehicleData() }
                    .onFailure { Log.w(TAG, "auto GET_VEHICLE_DATA failed: ${it.message}") }
            }
        }
    }

    private fun handleVcsecMessage(payload: ByteArray) {
        val msg = try {
            Vcsec.FromVCSECMessage.parseFrom(payload)
        } catch (e: Throwable) {
            Log.w(TAG, "parse FromVCSECMessage failed: ${e.message}")
            return
        }
        Log.i(TAG, "VCSEC sub=${msg.subMessageCase}")
        if (msg.subMessageCase == Vcsec.FromVCSECMessage.SubMessageCase.VEHICLESTATUS) {
            _vehicleStatus.value = VehicleStatusSnapshot(msg.vehicleStatus, System.currentTimeMillis())
            return
        }
        if (msg.subMessageCase != Vcsec.FromVCSECMessage.SubMessageCase.COMMANDSTATUS) return
        val cmd = msg.commandStatus
        if (cmd.subMessageCase != Vcsec.CommandStatus.SubMessageCase.WHITELISTOPERATIONSTATUS) {
            Log.i(TAG, "CommandStatus op=${cmd.operationStatus} sub=${cmd.subMessageCase}")
            return
        }
        val wls = cmd.whitelistOperationStatus
        Log.i(
            TAG,
            "WhitelistOpStatus op=${cmd.operationStatus} info=${wls.whitelistOperationInformation}",
        )
        val target = pendingEnrollment
        if (target == null) {
            Log.i(TAG, "WhitelistOpStatus with no enrollment in flight — ignoring")
            return
        }
        target.value = when (cmd.operationStatus) {
            Vcsec.OperationStatus_E.OPERATIONSTATUS_OK ->
                Enrollment.Success
            Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT ->
                Enrollment.AwaitingKeycard
            Vcsec.OperationStatus_E.OPERATIONSTATUS_ERROR ->
                Enrollment.Failed(wls.whitelistOperationInformation.name)
            else -> Enrollment.Failed("unknown op status: ${cmd.operationStatus}")
        }
        if (cmd.operationStatus != Vcsec.OperationStatus_E.OPERATIONSTATUS_WAIT) pendingEnrollment = null
        // This phone's BLE key just landed on the whitelist — re-handshake both domains so
        // the next session_info brings back a valid publicKey (lets us derive ECDH keys),
        // and pull initial vehicle status + data without waiting for the user to bounce out
        // and re-enter the car view. A keycard enrollment doesn't change the BLE key's status.
        if (cmd.operationStatus == Vcsec.OperationStatus_E.OPERATIONSTATUS_OK && target === _enrollment) {
            scope.launch {
                runCatching { requestSessionInfo(UniversalMessage.Domain.DOMAIN_VEHICLE_SECURITY) }
                    .onFailure { Log.w(TAG, "post-enroll VCSEC session_info failed: ${it.message}") }
                runCatching { requestSessionInfo(UniversalMessage.Domain.DOMAIN_INFOTAINMENT) }
                    .onFailure { Log.w(TAG, "post-enroll Infotainment session_info failed: ${it.message}") }
                runCatching { requestVehicleStatus() }
                    .onFailure { Log.w(TAG, "post-enroll GET_STATUS failed: ${it.message}") }
            }
        }
    }

    /**
     * Decrypt an Infotainment reply addressed to one of our outstanding requests.
     *
     * Per Tesla's protocol.md, the AES_GCM_Response AAD is the SHA-256 of:
     *   SIG_TYPE(AES_GCM_RESPONSE) ‖ DOMAIN ‖ PERSONALIZATION(VIN) ‖ COUNTER
     *   ‖ FLAGS (of the response, *always* present) ‖ REQUEST_HASH
     *   ‖ FAULT (only if non-zero) ‖ TAG_END
     * REQUEST_HASH = SIG_TYPE_byte_of_request ‖ request_gcm_tag(16B). Skipping any of
     * DOMAIN/PERSONALIZATION/COUNTER/FLAGS causes GCM auth-tag mismatch and a silent
     * BAD_DECRYPT, which is what bit us in v0.1.2.
     */
    private fun handleInfotainmentResponse(msg: UniversalMessage.RoutableMessage) {
        val state = synchronized(stateLock) { domainStates[UniversalMessage.Domain.DOMAIN_INFOTAINMENT] }
        if (state == null) {
            Log.w(TAG, "Infotainment RX but no session established yet — dropping")
            return
        }
        val sigCase = msg.signatureData.sigTypeCase
        if (sigCase != Signatures.SignatureData.SigTypeCase.AES_GCM_RESPONSE_DATA) {
            Log.w(TAG, "Infotainment RX without AES_GCM_Response sig data (got $sigCase)")
            return
        }
        val respSig = msg.signatureData.getAESGCMResponseData()
        val pending = pendingByUuid.remove(msg.requestUuid)
        if (pending == null) {
            Log.w(TAG, "Infotainment RX for unknown request_uuid=${msg.requestUuid.toByteArray().toHex()}")
            return
        }

        val requestHash = byteArrayOf(
            Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_PERSONALIZED.number.toByte(),
        ) + pending.tag
        val fault = msg.signedMessageStatus.signedMessageFault.number
        // Mirrors `responseMetadata` in vehicle-command/internal/authentication/peer.go:
        // every field is always included (no zero-skip), and FAULT/COUNTER/FLAGS go in as
        // uint32 BE — not as single bytes. Missing FAULT or downcasting it to one byte
        // makes the AAD mismatch and GCM fails with BAD_DECRYPT even on a successful
        // (fault=0) response.
        val aad = Metadata.sha256()
            .addByte(
                Metadata.Tag.SIGNATURE_TYPE,
                Signatures.SignatureType.SIGNATURE_TYPE_AES_GCM_RESPONSE.number,
            )
            .addByte(Metadata.Tag.DOMAIN, UniversalMessage.Domain.DOMAIN_INFOTAINMENT.number)
            .add(Metadata.Tag.PERSONALIZATION, vin.toByteArray(Charsets.US_ASCII))
            .addUint32BE(Metadata.Tag.COUNTER, respSig.counter)
            .addUint32BE(Metadata.Tag.FLAGS, msg.flags)
            .add(Metadata.Tag.REQUEST_HASH, requestHash)
            .addUint32BE(Metadata.Tag.FAULT, fault)
            .checksum()

        val ciphertext = msg.protobufMessageAsBytes.toByteArray()
        val plaintext = try {
            state.session.decrypt(
                respSig.nonce.toByteArray(),
                ciphertext,
                respSig.tag.toByteArray(),
                aad,
            )
        } catch (e: Throwable) {
            Log.w(
                TAG,
                "Infotainment decrypt failed for ${pending.label}: ${e.message} " +
                    "resp.counter=${respSig.counter} msg.flags=${msg.flags} " +
                    "msgStatus.op=${msg.signedMessageStatus.operationStatus} fault=$fault",
            )
            pending.reply.complete(false)
            return
        }

        val response = try {
            CarServer.Response.parseFrom(plaintext)
        } catch (e: Throwable) {
            Log.w(TAG, "Infotainment Response parse failed for ${pending.label}: ${e.message}")
            pending.reply.complete(false)
            return
        }
        pending.reply.complete(true)

        Log.i(
            TAG,
            "RX infotainment ${pending.label} status=${response.actionStatus.result} payload=${response.responseMsgCase}",
        )

        if (response.responseMsgCase == CarServer.Response.ResponseMsgCase.VEHICLEDATA) {
            mergeVehicleData(response.vehicleData)
        }
    }

    /**
     * Each [requestVehicleData] now arrives in pieces (charge / climate / tires / media)
     * because the whole-vehicle response trips the car's response-MTU limit. Merge each
     * incoming subset into the cached snapshot rather than overwriting; that way a fresh
     * ChargeState doesn't blank out climate data the UI is already showing.
     */
    private fun mergeVehicleData(incoming: Vehicle.VehicleData) {
        val prev = _vehicleData.value?.data
        val merged = if (prev == null) {
            incoming
        } else {
            prev.toBuilder().apply {
                if (incoming.hasChargeState()) chargeState = incoming.chargeState
                if (incoming.hasClimateState()) climateState = incoming.climateState
                if (incoming.hasTirePressureState()) tirePressureState = incoming.tirePressureState
                if (incoming.hasMediaState()) mediaState = incoming.mediaState
                if (incoming.hasClosuresState()) closuresState = incoming.closuresState
            }.build()
        }
        _vehicleData.value = VehicleDataSnapshot(merged, System.currentTimeMillis())
    }

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    data class VehicleStatusSnapshot(
        val status: Vcsec.VehicleStatus,
        val receivedAtMs: Long,
    )

    data class VehicleDataSnapshot(
        val data: Vehicle.VehicleData,
        val receivedAtMs: Long,
    )
}
