package org.cbava7142.mitty.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import org.cbava7142.mitty.core.ChatProtocol
import org.cbava7142.mitty.core.ChatProtocolMessage
import org.cbava7142.mitty.core.DistanceEstimator
import org.cbava7142.mitty.core.MessageType
import org.json.JSONObject
import java.io.IOException
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import androidx.core.content.ContextCompat

data class NearbyPeer(
    val id: String,
    val handle: String,
    val model: String,
    val rssi: Int,
    val distanceMeters: Double,
    val device: BluetoothDevice,
    val isClassic: Boolean = false
)

interface BluetoothChatListener {
    fun onPeersChanged(peers: List<NearbyPeer>)
    fun onIncomingRequest()
    fun onConnected()
    fun onMessage(text: String)
    fun onChatClosed()
    fun onStatus(text: String)
}

class BluetoothChatManager(
    context: Context,
    private val handle: String,
    private val listener: BluetoothChatListener
) {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newCachedThreadPool()
    private val peers = ConcurrentHashMap<String, NearbyPeer>()
    private val classicDevicesByHandle = ConcurrentHashMap<String, BluetoothDevice>()
    private val metadataInFlight = ConcurrentHashMap.newKeySet<String>()
    private val serviceUuid = ParcelUuid(UUID.fromString("0000FE99-0000-1000-8000-00805F9B34FB"))
    private val metadataUuid = UUID.fromString("0000FE9A-0000-1000-8000-00805F9B34FB")
    @Volatile private var stopped = false
    @Volatile private var scanning = false
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var writer: PrintWriter? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var previousAdapterName: String? = null
    private var receiverRegistered = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (stopped) return
        if (!checkBluetoothPermissions()) return
        try {
            val localAdapter = adapter
            if (localAdapter == null || !localAdapter.isEnabled) {
                postStatus("Bluetooth is unavailable or turned off.")
                return
            }
            try {
                registerClassicDiscoveryReceiver()
                startGattMetadataServer()
            } catch (error: Exception) {
                postError(error)
            }
            try {
                advertiser = localAdapter.bluetoothLeAdvertiser
                startAdvertising(localAdapter)
            } catch (error: Exception) {
                postError(error)
            }
            try {
                startRfcommListener(localAdapter)
            } catch (error: Exception) {
                postError(error)
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    fun scan() {
        if (stopped || !checkBluetoothPermissions()) return
        try {
            val localScanner = adapter?.bluetoothLeScanner
            if (localScanner == null) {
                postStatus("BLE scanner unavailable; continuing with classic discovery.")
            } else {
                requireBluetoothPermissions()
                if (scanning) localScanner.stopScan(scanCallback)
                requireBluetoothPermissions()
                localScanner.startScan(
                    listOf(ScanFilter.Builder().setServiceUuid(serviceUuid).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    scanCallback
                )
                scanner = localScanner
                scanning = true
                postStatus("Scan started (BLE).")
            }
        } catch (error: Exception) {
            postError(error)
        }
        try {
            requireBluetoothPermissions()
            if (adapter?.isDiscovering == true) adapter?.cancelDiscovery()
            val discoveryStarted = adapter?.startDiscovery() == true
            postStatus(
                if (discoveryStarted) "Classic Bluetooth discovery started."
                else "Classic Bluetooth discovery did not start; BLE scan remains active."
            )
        } catch (error: Exception) {
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(peer: NearbyPeer) {
        if (stopped || socket != null || !checkBluetoothPermissions()) {
            if (!stopped && socket != null) postStatus("End the current chat before connecting to another peer.")
            return
        }
        try {
            io.execute {
                var pendingConnection: BluetoothSocket? = null
                try {
                    requireBluetoothPermissions()
                    // Stop discovery before opening RFCOMM socket (required by Android BT stack)
                    try {
                        if (scanning) {
                            scanner?.stopScan(scanCallback)
                            scanning = false
                        }
                        if (adapter?.isDiscovering == true) {
                            adapter?.cancelDiscovery()
                        }
                    } catch (_: Exception) {}

                    // Prefer real Classic BR/EDR BluetoothDevice if discovered for this handle
                    val targetDevice = if (peer.isClassic) {
                        peer.device
                    } else {
                        classicDevicesByHandle[peer.handle.lowercase()] ?: peer.device
                    }

                    postStatus("Connecting to ${peer.handle} (${targetDevice.address})...")
                    val connection = openRfcommWithFallback(targetDevice)
                    pendingConnection = connection
                    attachSocket(connection)
                    send(ChatProtocolMessage(MessageType.REQUEST))
                    postStatus("Connection request sent to ${peer.handle}.")
                } catch (error: Exception) {
                    postError(error)
                    try {
                        if (checkBluetoothPermissions()) pendingConnection?.close()
                    } catch (closeError: Exception) {
                        postError(closeError)
                    }
                    closeChat(notify = false)
                }
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommWithFallback(device: BluetoothDevice): BluetoothSocket {
        // Attempt 1: Standard Insecure RFCOMM via Service UUID
        try {
            val s1 = device.createInsecureRfcommSocketToServiceRecord(serviceUuid.uuid)
            s1.connect()
            return s1
        } catch (firstError: Exception) {
            // Attempt 2: Reflection fallback to RFCOMM channel 1 (bypasses slow SDP lookup on MediaTek/Spreadtrum)
            try {
                val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                val s2 = method.invoke(device, 1) as BluetoothSocket
                s2.connect()
                return s2
            } catch (_: Exception) {
                throw firstError
            }
        }
    }

    fun acceptRequest() {
        try {
            send(ChatProtocolMessage(MessageType.ACCEPT))
            postMain { listener.onConnected() }
        } catch (error: Exception) {
            postError(error)
        }
    }

    fun rejectRequest() {
        try {
            send(ChatProtocolMessage(MessageType.DECLINE))
            closeChat(notify = true)
        } catch (error: Exception) {
            postError(error)
        }
    }

    fun sendText(text: String) {
        send(ChatProtocolMessage(MessageType.MSG, text))
    }

    fun endChat() {
        closeChat(notify = true, sendBye = true)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (stopped) return
        stopped = true
        val permissionsAvailable = checkBluetoothPermissions()
        if (permissionsAvailable) closeChat(notify = false)
        try {
            if (!permissionsAvailable) return
            requireBluetoothPermissions()
            if (scanning) scanner?.stopScan(scanCallback)
            scanning = false
            requireBluetoothPermissions()
            advertiser?.stopAdvertising(advertiseCallback)
            requireBluetoothPermissions()
            adapter?.cancelDiscovery()
            requireBluetoothPermissions()
            serverSocket?.close()
            requireBluetoothPermissions()
            gattServer?.close()
            if (receiverRegistered) {
                appContext.unregisterReceiver(classicDiscoveryReceiver)
                receiverRegistered = false
            }
            previousAdapterName?.let {
                requireBluetoothPermissions()
                adapter?.name = it
            }
        } catch (error: Exception) {
            postError(error)
        } finally {
            serverSocket = null
            gattServer = null
            if (receiverRegistered) {
                try {
                    appContext.unregisterReceiver(classicDiscoveryReceiver)
                    receiverRegistered = false
                } catch (error: Exception) {
                    postError(error)
                }
            }
            io.shutdownNow()
            peers.clear()
            classicDevicesByHandle.clear()
            postMain { listener.onPeersChanged(emptyList()) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGattMetadataServer() {
        requireBluetoothPermissions()
        gattServer = bluetoothManager?.openGattServer(appContext, gattCallback)
            ?: throw IOException("Could not open the Bluetooth GATT server.")
        val service = BluetoothGattService(serviceUuid.uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val metadata = BluetoothGattCharacteristic(
            metadataUuid,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        service.addCharacteristic(metadata)
        requireBluetoothPermissions()
        if (gattServer?.addService(service) != true) {
            throw IOException("Could not register the MI-TTY metadata service.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(localAdapter: BluetoothAdapter) {
        requireBluetoothPermissions()
        val localAdvertiser: BluetoothLeAdvertiser = advertiser
            ?: throw IOException("Bluetooth LE advertising is unavailable.")
        previousAdapterName = localAdapter.name
        val shortHandle = handle.trim().take(MAX_ADVERTISED_HANDLE_LENGTH)
        if (shortHandle.isNotEmpty()) {
            try {
                requireBluetoothPermissions()
                localAdapter.name = shortHandle
            } catch (error: Exception) {
                postError(error)
            }
        }
        requireBluetoothPermissions()
        localAdvertiser.startAdvertising(
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .build(),
            AdvertiseData.Builder()
                .addServiceUuid(serviceUuid)
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build(),
            AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build(),
            advertiseCallback
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerClassicDiscoveryReceiver() {
        requireBluetoothPermissions()
        if (receiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            classicDiscoveryReceiver,
            IntentFilter(BluetoothDevice.ACTION_FOUND),
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    private val classicDiscoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_FOUND) return
            try {
                requireBluetoothPermissions()
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                if (rssi == Short.MIN_VALUE.toInt()) return
                val name = device.name?.takeIf(String::isNotBlank) ?: return
                classicDevicesByHandle[name.lowercase()] = device
                updatePeer(
                    device = device,
                    rssi = rssi,
                    handle = name,
                    model = "Classic BT",
                    isClassic = true
                )
            } catch (error: Exception) {
                postError(error)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRfcommListener(localAdapter: BluetoothAdapter) {
        requireBluetoothPermissions()
        val listenerSocket = localAdapter.listenUsingInsecureRfcommWithServiceRecord("MI-TTY", serviceUuid.uuid)
        serverSocket = listenerSocket
        io.execute {
            while (!stopped) {
                try {
                    requireBluetoothPermissions()
                    val candidate = listenerSocket.accept()
                    if (socket == null) {
                        attachSocket(candidate)
                    } else {
                        candidate.close()
                    }
                } catch (error: Exception) {
                    if (!stopped) postError(error)
                    break
                }
            }
        }
    }

    private fun attachSocket(connection: BluetoothSocket) {
        try {
            requireBluetoothPermissions()
            synchronized(this) {
                if (stopped || socket != null) {
                    connection.close()
                    return
                }
                socket = connection
                writer = PrintWriter(connection.outputStream.bufferedWriter(), true)
            }
            io.execute { readMessages(connection) }
        } catch (error: Exception) {
            postError(error)
            try {
                if (checkBluetoothPermissions()) connection.close()
            } catch (closeError: Exception) {
                postError(closeError)
            }
        }
    }

    private fun readMessages(connection: BluetoothSocket) {
        try {
            requireBluetoothPermissions()
            val reader = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
            while (!stopped) {
                requireBluetoothPermissions()
                if (!connection.isConnected) break
                val line = reader.readLine() ?: break
                val message = ChatProtocol.decode(line)
                when (message.type) {
                    MessageType.REQUEST -> postMain { listener.onIncomingRequest() }
                    MessageType.ACCEPT -> postMain { listener.onConnected() }
                    MessageType.DECLINE, MessageType.BYE -> {
                        closeChat(notify = true)
                        return
                    }
                    MessageType.MSG -> postMain { listener.onMessage(message.text) }
                }
            }
        } catch (error: Exception) {
            if (!stopped) postError(error)
        } finally {
            closeChat(notify = true)
        }
    }

    private fun send(message: ChatProtocolMessage) {
        try {
            requireBluetoothPermissions()
            synchronized(this) {
                val activeWriter = writer
                if (activeWriter == null || activeWriter.checkError()) {
                    postStatus("There is no active Bluetooth chat connection.")
                    return
                }
                activeWriter.println(ChatProtocol.encode(message))
                if (activeWriter.checkError()) postStatus("Could not send the Bluetooth chat message.")
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    private fun closeChat(notify: Boolean, sendBye: Boolean = false) {
        try {
            requireBluetoothPermissions()
            synchronized(this) {
                if (sendBye) writer?.println(ChatProtocol.encode(ChatProtocolMessage(MessageType.BYE)))
                socket?.close()
                socket = null
                writer = null
            }
        } catch (error: Exception) {
            postError(error)
            synchronized(this) {
                socket = null
                writer = null
            }
        }
        if (notify) postMain { listener.onChatClosed() }
    }

    @SuppressLint("MissingPermission")
    private fun updatePeer(
        device: BluetoothDevice,
        rssi: Int,
        handle: String? = null,
        model: String? = null,
        isClassic: Boolean = false
    ) {
        try {
            requireBluetoothPermissions()
            val resolvedHandle = handle ?: peers[device.address]?.handle ?: device.name ?: "peer"
            // Deduplicate: merge BLE & Classic entries by handle so user sees one clean entry with Classic device preferred
            val existingKey = peers.entries.firstOrNull {
                it.value.handle.equals(resolvedHandle, ignoreCase = true) && resolvedHandle != "peer"
            }?.key ?: device.address

            val existing = peers[existingKey]
            val preferredDevice = when {
                isClassic -> device
                existing?.isClassic == true -> existing.device
                else -> classicDevicesByHandle[resolvedHandle.lowercase()] ?: device
            }
            val preferredClassic = isClassic || (existing?.isClassic == true) || classicDevicesByHandle.containsKey(resolvedHandle.lowercase())
            val resolvedModel = when {
                model != null && model != "Classic BT" && model != "Unknown device" -> model
                existing != null && existing.model != "Classic BT" && existing.model != "Unknown device" -> existing.model
                else -> model ?: existing?.model ?: "Unknown device"
            }

            if (existingKey != device.address && isClassic) {
                peers.remove(existingKey)
            }

            peers[if (isClassic) device.address else existingKey] = NearbyPeer(
                id = if (isClassic) device.address else existingKey,
                handle = resolvedHandle,
                model = resolvedModel,
                rssi = rssi,
                distanceMeters = DistanceEstimator.meters(rssi),
                device = preferredDevice,
                isClassic = preferredClassic
            )
            postMain {
                listener.onPeersChanged(
                    peers.values.sortedBy { it.distanceMeters }
                )
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    private fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                requireBluetoothPermissions()
                updatePeer(result.device, result.rssi)
                if (metadataInFlight.add(result.device.address)) {
                    result.device.connectGatt(appContext, false, metadataGattCallback(result.device, result.rssi))
                }
            } catch (error: Exception) {
                postError(error)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            postStatus("Bluetooth scan failed (code $errorCode).")
        }
    }

    private fun metadataGattCallback(device: BluetoothDevice, rssi: Int) =
        object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                try {
                    requireBluetoothPermissions()
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        metadataInFlight.remove(device.address)
                        gatt.close()
                    }
                } catch (error: Exception) {
                    postError(error)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                try {
                    requireBluetoothPermissions()
                    val characteristic = gatt.getService(serviceUuid.uuid)?.getCharacteristic(metadataUuid)
                    if (status == BluetoothGatt.GATT_SUCCESS && characteristic != null) {
                        gatt.readCharacteristic(characteristic)
                    } else {
                        metadataInFlight.remove(device.address)
                        gatt.disconnect()
                    }
                } catch (error: Exception) {
                    postError(error)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                try {
                    requireBluetoothPermissions()
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val metadata = JSONObject(String(characteristic.value ?: byteArrayOf(), Charsets.UTF_8))
                        updatePeer(device, rssi, metadata.optString("handle", "peer"), metadata.optString("model", "Unknown device"))
                    }
                    metadataInFlight.remove(device.address)
                    gatt.disconnect()
                } catch (error: Exception) {
                    postError(error)
                    metadataInFlight.remove(device.address)
                }
            }
        }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            try {
                requireBluetoothPermissions()
                if (characteristic.uuid != metadataUuid) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                    return
                }
                val data = JSONObject()
                    .put("handle", handle)
                    .put("model", android.os.Build.MODEL)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val response = if (offset in 0..data.size) data.copyOfRange(offset, data.size) else byteArrayOf()
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, response)
            } catch (error: Exception) {
                postError(error)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            postStatus("Advertising started.")
        }

        override fun onStartFailure(errorCode: Int) {
            val reason = if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                "advertisement data too large"
            } else {
                "advertiser error"
            }
            postStatus("Advertising failed: $reason (code $errorCode).")
        }
    }

    private fun postStatus(text: String) = postMain { listener.onStatus("[BT] $text") }

    private fun checkBluetoothPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return try {
            val missing = required.filter {
                ContextCompat.checkSelfPermission(appContext, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                postStatus("Permission missing: ${missing.joinToString { it.substringAfterLast('.') }}")
                false
            } else true
        } catch (error: Exception) {
            postError(error)
            false
        }
    }

    private fun requireBluetoothPermissions() {
        if (!checkBluetoothPermissions()) {
            throw SecurityException("Required Bluetooth permission is missing.")
        }
    }

    private fun postError(error: Exception) = postMain {
        listener.onStatus("[ERROR] ${error.message ?: error.javaClass.simpleName}")
    }

    companion object {
        private const val MAX_ADVERTISED_HANDLE_LENGTH = 8
    }
}
