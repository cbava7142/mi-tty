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
    val device: BluetoothDevice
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
        val localAdapter = adapter
        if (localAdapter == null || !localAdapter.isEnabled) {
            postStatus("Bluetooth is unavailable or turned off.")
            return
        }
        try {
            registerClassicDiscoveryReceiver()
            startGattMetadataServer()
        } catch (error: SecurityException) {
            postStatus("Permission missing: ${error.message ?: "Bluetooth permission"}")
        } catch (error: IOException) {
            postStatus("GATT metadata service could not start: ${error.message ?: "I/O error"}")
        }
        try {
            advertiser = localAdapter.bluetoothLeAdvertiser
            startAdvertising(localAdapter)
        } catch (error: SecurityException) {
            postStatus("Permission missing: ${error.message ?: "BLUETOOTH_ADVERTISE"}")
        } catch (error: IOException) {
            postStatus("BLE advertising unavailable: ${error.message ?: "I/O error"}")
        }
        try {
            startRfcommListener(localAdapter)
        } catch (error: SecurityException) {
            postStatus("Permission missing: ${error.message ?: "BLUETOOTH_CONNECT"}")
        } catch (error: IOException) {
            postStatus("RFCOMM listener could not start: ${error.message ?: "I/O error"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun scan() {
        if (stopped) return
        val localScanner = adapter?.bluetoothLeScanner
        if (localScanner == null) {
            postStatus("BLE scanner unavailable; continuing with classic discovery.")
        } else {
            try {
                scanner = localScanner
                if (scanning) localScanner.stopScan(scanCallback)
                localScanner.startScan(
                    listOf(ScanFilter.Builder().setServiceUuid(serviceUuid).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    scanCallback
                )
                scanning = true
                postStatus("Scan started (BLE).")
            } catch (error: SecurityException) {
                postStatus("Permission missing: ${error.message ?: "BLUETOOTH_SCAN"}")
            }
        }
        try {
            val discoveryStarted = adapter?.startDiscovery() == true
            if (discoveryStarted) {
                postStatus("Classic Bluetooth discovery started.")
            } else {
                postStatus("Classic Bluetooth discovery did not start; BLE scan remains active.")
            }
        } catch (error: SecurityException) {
            postStatus("Permission missing: ${error.message ?: "BLUETOOTH_SCAN"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(peer: NearbyPeer) {
        if (stopped || socket != null) {
            postStatus("End the current chat before connecting to another peer.")
            return
        }
        io.execute {
            try {
                val connection = peer.device.createInsecureRfcommSocketToServiceRecord(serviceUuid.uuid)
                connection.connect()
                attachSocket(connection)
                send(ChatProtocolMessage(MessageType.REQUEST))
                postStatus("Connection request sent to ${peer.handle}.")
            } catch (error: IOException) {
                postStatus("Could not connect to ${peer.handle}: ${error.message ?: "connection failed"}")
                closeChat(notify = false)
            } catch (error: SecurityException) {
                postStatus("Bluetooth connection permission is required: ${error.message ?: "permission denied"}")
            }
        }
    }

    fun acceptRequest() {
        send(ChatProtocolMessage(MessageType.ACCEPT))
        postMain { listener.onConnected() }
    }

    fun rejectRequest() {
        send(ChatProtocolMessage(MessageType.DECLINE))
        closeChat(notify = true)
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
        closeChat(notify = false)
        try {
            if (scanning) scanner?.stopScan(scanCallback)
            scanning = false
            advertiser?.stopAdvertising(advertiseCallback)
            adapter?.cancelDiscovery()
            serverSocket?.close()
            gattServer?.close()
            if (receiverRegistered) {
                appContext.unregisterReceiver(classicDiscoveryReceiver)
                receiverRegistered = false
            }
            previousAdapterName?.let { adapter?.name = it }
        } catch (error: SecurityException) {
            postStatus("Permission missing: ${error.message ?: "BLUETOOTH_CONNECT"}")
        } catch (_: IOException) {
            postStatus("Bluetooth listener closed with an I/O error.")
        } finally {
            serverSocket = null
            gattServer = null
            io.shutdownNow()
            peers.clear()
            postMain { listener.onPeersChanged(emptyList()) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGattMetadataServer() {
        gattServer = bluetoothManager?.openGattServer(appContext, gattCallback)
            ?: throw IOException("Could not open the Bluetooth GATT server.")
        val service = BluetoothGattService(serviceUuid.uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val metadata = BluetoothGattCharacteristic(
            metadataUuid,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        service.addCharacteristic(metadata)
        if (gattServer?.addService(service) != true) {
            throw IOException("Could not register the MI-TTY metadata service.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(localAdapter: BluetoothAdapter) {
        val localAdvertiser: BluetoothLeAdvertiser = advertiser
            ?: throw IOException("Bluetooth LE advertising is unavailable.")
        previousAdapterName = localAdapter.name
        val shortHandle = handle.trim().take(MAX_ADVERTISED_HANDLE_LENGTH)
        if (shortHandle.isNotEmpty()) {
            try {
                localAdapter.name = shortHandle
            } catch (error: SecurityException) {
                postStatus("Short-handle scan response unavailable: ${error.message ?: "Bluetooth name permission denied"}")
            }
        }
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
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
            if (rssi == Short.MIN_VALUE.toInt()) return
            try {
                val name = device.name
                updatePeer(
                    device = device,
                    rssi = rssi,
                    handle = name?.takeIf(String::isNotBlank),
                    model = "Classic Bluetooth"
                )
            } catch (error: SecurityException) {
                postStatus("Permission missing: ${error.message ?: "BLUETOOTH_CONNECT"}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRfcommListener(localAdapter: BluetoothAdapter) {
        val listenerSocket = localAdapter.listenUsingInsecureRfcommWithServiceRecord("MI-TTY", serviceUuid.uuid)
        serverSocket = listenerSocket
        io.execute {
            while (!stopped) {
                try {
                    val candidate = listenerSocket.accept()
                    if (socket == null) {
                        attachSocket(candidate)
                    } else {
                        candidate.close()
                    }
                } catch (error: IOException) {
                    if (!stopped) postStatus("RFCOMM listener stopped: ${error.message ?: "I/O error"}")
                    break
                }
            }
        }
    }

    private fun attachSocket(connection: BluetoothSocket) {
        synchronized(this) {
            if (stopped || socket != null) {
                connection.close()
                return
            }
            socket = connection
            writer = PrintWriter(connection.outputStream.bufferedWriter(), true)
        }
        io.execute { readMessages(connection) }
    }

    private fun readMessages(connection: BluetoothSocket) {
        try {
            val reader = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
            while (!stopped && connection.isConnected) {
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
        } catch (error: IOException) {
            if (!stopped) postStatus("Chat connection ended: ${error.message ?: "I/O error"}")
        } catch (error: IllegalArgumentException) {
            postStatus("Received an invalid chat message: ${error.message ?: "invalid data"}")
        } finally {
            closeChat(notify = true)
        }
    }

    private fun send(message: ChatProtocolMessage) {
        synchronized(this) {
            val activeWriter = writer
            if (activeWriter == null || activeWriter.checkError()) {
                postStatus("There is no active Bluetooth chat connection.")
                return
            }
            activeWriter.println(ChatProtocol.encode(message))
            if (activeWriter.checkError()) postStatus("Could not send the Bluetooth chat message.")
        }
    }

    private fun closeChat(notify: Boolean, sendBye: Boolean = false) {
        synchronized(this) {
            if (sendBye) writer?.println(ChatProtocol.encode(ChatProtocolMessage(MessageType.BYE)))
            try {
                socket?.close()
            } catch (_: IOException) {
                postStatus("Bluetooth chat socket closed with an I/O error.")
            }
            socket = null
            writer = null
        }
        if (notify) postMain { listener.onChatClosed() }
    }

    private fun updatePeer(device: BluetoothDevice, rssi: Int, handle: String? = null, model: String? = null) {
        val previous = peers[device.address]
        peers[device.address] = NearbyPeer(
            id = device.address,
            handle = handle ?: previous?.handle ?: device.name ?: "peer",
            model = model ?: previous?.model ?: "Unknown device",
            rssi = rssi,
            distanceMeters = DistanceEstimator.meters(rssi),
            device = device
        )
        postMain {
            listener.onPeersChanged(
                peers.values.sortedBy { it.distanceMeters }
            )
        }
    }

    private fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            updatePeer(result.device, result.rssi)
            if (metadataInFlight.add(result.device.address)) {
                result.device.connectGatt(appContext, false, metadataGattCallback(result.device, result.rssi))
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
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    metadataInFlight.remove(device.address)
                    gatt.close()
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val characteristic = gatt.getService(serviceUuid.uuid)?.getCharacteristic(metadataUuid)
                if (status == BluetoothGatt.GATT_SUCCESS && characteristic != null) {
                    gatt.readCharacteristic(characteristic)
                } else {
                    metadataInFlight.remove(device.address)
                    gatt.disconnect()
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    try {
                        val metadata = JSONObject(String(characteristic.value ?: byteArrayOf(), Charsets.UTF_8))
                        updatePeer(device, rssi, metadata.optString("handle", "peer"), metadata.optString("model", "Unknown device"))
                    } catch (error: org.json.JSONException) {
                        postStatus("Peer metadata could not be decoded: ${error.message ?: "invalid data"}")
                    }
                }
                metadataInFlight.remove(device.address)
                gatt.disconnect()
            }
        }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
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

    companion object {
        private const val MAX_ADVERTISED_HANDLE_LENGTH = 8
    }
}
