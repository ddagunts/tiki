package com.tkey.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "TKey.Scan"

/**
 * Thrown when Android won't deliver BLE scan results for lack of location: the
 * permission isn't granted, or the system Location toggle is off. Surfaced to the user
 * as-is, so the message says what to do.
 */
class LocationUnavailableException(message: String) : IllegalStateException(message)

/**
 * Finds Teslas over BLE with [android.bluetooth.le.BluetoothLeScanner].
 *
 * Why this needs location: every Tesla advertises an iBeacon ([TESLA_IBEACON_UUID]) and
 * Android's LE scanner silently drops any advertisement carrying iBeacon/Eddystone data
 * for apps that declare `BLUETOOTH_SCAN` with `neverForLocation` (AOSP ScanController's
 * location denylist). So the app holds fine location instead, and Android also requires
 * the system Location toggle to be on for scan results to arrive.
 *
 * Filters: a VIN-agnostic filter on Tesla's iBeacon, plus a local-name filter per target
 * passed in. Android pauses *unfiltered* scans while the screen is off, so filters are
 * what keep the proximity service working in a pocket. The iBeacon filter means a
 * proximity scanner keeps seeing newly enabled cars without restarting.
 *
 * The iBeacon fills the advertising packet, so the car's name normally arrives in the scan
 * response. Results without a name are attributed through a per-address name cache.
 */
class CarScanner(private val ctx: Context) {

    sealed class Event {
        data class Match(val beacon: Beacon) : Event()
        data class Other(val beacon: Beacon) : Event()
    }

    enum class Mode(val androidScanMode: Int) {
        /** Foreground "find my car now" — continuous scanning, highest power. */
        FAST(ScanSettings.SCAN_MODE_LOW_LATENCY),
        /** Long-running proximity watching — ~25% radio duty cycle. */
        BALANCED(ScanSettings.SCAN_MODE_BALANCED),
    }

    /**
     * Emits every Tesla beacon the scanner sees (any VIN), with RSSI, for as long as the flow
     * is collected. [targetNames] (as from [VinHash.localName]) add name filters for cars the
     * caller cares about. Callers filter by name themselves.
     *
     * Fails with [LocationUnavailableException] if location is missing, or
     * [IllegalStateException] if Bluetooth is off or the scan can't start.
     */
    @SuppressLint("MissingPermission")
    fun discoverRaw(targetNames: Set<String> = emptySet(), mode: Mode = Mode.BALANCED): Flow<Beacon> = callbackFlow {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            close(IllegalStateException("Bluetooth disabled"))
            return@callbackFlow
        }
        locationProblem(ctx)?.let {
            close(LocationUnavailableException(it))
            return@callbackFlow
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            close(IllegalStateException("BLE scanner unavailable"))
            return@callbackFlow
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                val name = result.scanRecord?.deviceName?.also { rememberName(address, it) }
                    ?: namesByAddress[address]
                    ?: return
                trySend(Beacon(address, name, result.rssi))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r)
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("BLE scan failed: ${scanErrorName(errorCode)}"))
            }
        }

        val filters = buildList {
            add(teslaIBeaconFilter)
            for (name in targetNames) add(ScanFilter.Builder().setDeviceName(name).build())
        }
        val settings = ScanSettings.Builder()
            .setScanMode(mode.androidScanMode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setReportDelay(0)
            .build()

        awaitStartSlot()
        Log.i(TAG, "LE scan starting mode=$mode targets=${targetNames.size}")
        scanner.startScan(filters, settings, callback)

        awaitClose {
            Log.i(TAG, "LE scan stopping")
            // Throws if Bluetooth was turned off meanwhile; the scan is gone either way.
            runCatching { scanner.stopScan(callback) }
        }
    }

    /** Emits a [Event.Match] for [vin]'s beacon and [Event.Other] for every other Tesla. */
    fun discover(vin: String, mode: Mode = Mode.FAST): Flow<Event> {
        val target = VinHash.localName(vin)
        Log.i(TAG, "Discovering target=$target")
        return discoverRaw(setOf(target), mode).map { beacon ->
            if (beacon.localName == target) Event.Match(beacon) else Event.Other(beacon)
        }
    }

    companion object {
        /** iBeacon proximity UUID every Tesla advertises (passive-entry beacon). */
        val TESLA_IBEACON_UUID: UUID = UUID.fromString("74278bda-b644-4520-8f0c-720eaf059935")

        private const val APPLE_COMPANY_ID = 0x004C

        /**
         * Start of Tesla's iBeacon in Apple manufacturer data: `02 15 <proximity uuid>` (iBeacon
         * type, remaining length, UUID). Major/minor/tx power follow and aren't matched.
         */
        internal fun teslaIBeaconPrefix(): ByteArray {
            val data = ByteArray(18)
            data[0] = 0x02
            data[1] = 0x15
            val msb = TESLA_IBEACON_UUID.mostSignificantBits
            val lsb = TESLA_IBEACON_UUID.leastSignificantBits
            for (i in 0 until 8) {
                data[2 + i] = (msb ushr (8 * (7 - i))).toByte()
                data[10 + i] = (lsb ushr (8 * (7 - i))).toByte()
            }
            return data
        }

        private val teslaIBeaconFilter: ScanFilter by lazy {
            val prefix = teslaIBeaconPrefix()
            ScanFilter.Builder()
                .setManufacturerData(APPLE_COMPANY_ID, prefix, ByteArray(prefix.size) { 0xFF.toByte() })
                .build()
        }

        /**
         * Address → advertised name, for results that carry only the iBeacon packet. Process-wide
         * so a name learned by one scanner helps the next. Only Teslas pass the filters, so it
         * stays small; the cap is a backstop.
         */
        private val namesByAddress = ConcurrentHashMap<String, String>()
        private const val MAX_CACHED_NAMES = 64

        private fun rememberName(address: String, name: String) {
            if (namesByAddress.size >= MAX_CACHED_NAMES && !namesByAddress.containsKey(address)) namesByAddress.clear()
            namesByAddress[address] = name
        }

        /**
         * Android stops an app's scans if it starts more than 5 in 30 s — silently, with no
         * results and no error. Reconnect backoff plus proximity pause/resume can get close, so
         * keep starts under that budget process-wide.
         */
        private const val MAX_STARTS_PER_WINDOW = 4
        private const val START_WINDOW_MS = 30_000L
        private val startTimes = ArrayDeque<Long>()
        private val startMutex = Mutex()

        private suspend fun awaitStartSlot() = startMutex.withLock {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                while (startTimes.isNotEmpty() && now - startTimes.peekFirst()!! >= START_WINDOW_MS) startTimes.pollFirst()
                if (startTimes.size < MAX_STARTS_PER_WINDOW) {
                    startTimes.addLast(now)
                    return@withLock
                }
                val waitMs = START_WINDOW_MS - (now - startTimes.peekFirst()!!) + 50
                Log.i(TAG, "Scan start budget used; waiting ${waitMs}ms")
                delay(waitMs)
            }
        }

        /**
         * Why scan results won't arrive for lack of location, or null if they will. Used by
         * the scanner and by the UI to explain itself before the user taps a car.
         */
        fun locationProblem(ctx: Context): String? {
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                return "Precise location permission is needed to find the car over Bluetooth"
            }
            val lm = ctx.getSystemService(LocationManager::class.java)
            if (lm != null && !lm.isLocationEnabled) {
                return "Turn on Location — Android needs it on to scan for the car over Bluetooth"
            }
            return null
        }

        private fun scanErrorName(code: Int): String = when (code) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "already started"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "app registration failed"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "internal error"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "unsupported"
            ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> "out of hardware resources"
            ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> "scanning too frequently"
            else -> "error $code"
        }
    }
}
