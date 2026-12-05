package org.cbava7142.mitty.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import org.cbava7142.mitty.core.ChatProtocol
import org.cbava7142.mitty.core.ChatProtocolMessage
import org.cbava7142.mitty.core.DistanceEstimator
import org.cbava7142.mitty.core.MessageType
import org.json.JSONObject
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
    private val peers = ConcurrentHashMap<String, NearbyPeer>()
    private val metadataInFlight = ConcurrentHashMap.newKeySet<String>()

    private val serviceUuid = ParcelUuid(UUID.fromString("0000FE99-0000-1000-8000-00805F9B34FB"))
    private val metadataUuid = UUID.fromString("0000FE9A-0000-1000-8000-00805F9B34FB")
    private val chatTxUuid = UUID.fromString("0000FE9B-0000-1000-8000-00805F9B34FB")
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    @Volatile private var stopped = false
    @Volatile private var scanning = false
    @Volatile private var clientGatt: BluetoothGatt? = null
    @Volatile private var clientChatChar: BluetoothGattCharacteristic? = null
    @Volatile private var serverPeerDevice: BluetoothDevice? = null
    @Volatile private var serverChatChar: BluetoothGattCharacteristic? = null
    @Volatile private var subscribedClient: BluetoothDevice? = null
    @Volatile private var negotiatedMtu = CHUNK_SIZE

    private val rxBuffer = StringBuilder()
    private val txQueue = ArrayDeque<ByteArray>()
    private var txInFlight = false
    private val txWatchdog = Runnable {
        synchronized(txQueue) {
            if (txInFlight) {
                txInFlight = false
                if (txQueue.isNotEmpty()) {
                    drainTxQueue()
                }
            }
        }
    }

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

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
            if (gattServer == null) startGattServer()
            advertiser = localAdapter.bluetoothLeAdvertiser
            if (advertiser != null) {
                startAdvertising()
            } else {
                postStatus("BLE peripheral advertising unsupported on this device; scanning enabled.")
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
                postStatus("BLE scanner unavailable.")
                return
            }
            if (scanning) localScanner.stopScan(scanCallback)
            localScanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(serviceUuid).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scanCallback
            )
            scanner = localScanner
            scanning = true
            postStatus("BLE Radar scan started.")
        } catch (error: Exception) {
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(peer: NearbyPeer) {
        if (stopped || !checkBluetoothPermissions()) return
        try {
            // Reset any stale previous session before opening a fresh GATT connection
            if (clientGatt != null || serverPeerDevice != null) {
                closeChat(notify = false, sendBye = false)
            }
            if (scanning) {
                scanner?.stopScan(scanCallback)
                scanning = false
            }
            resetBuffers()
            postStatus("Opening BLE GATT session with ${peer.handle}...")
            clientGatt = peer.device.connectGatt(
                appContext,
                false,
                chatClientGattCallback(peer.handle),
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (error: Exception) {
            postError(error)
            closeChat(notify = false)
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
        val ok = checkBluetoothPermissions()
        if (ok) closeChat(notify = false)
        try {
            if (ok) {
                if (scanning) scanner?.stopScan(scanCallback)
                advertiser?.stopAdvertising(advertiseCallback)
                gattServer?.close()
            }
        } catch (error: Exception) {
            postError(error)
        } finally {
            scanning = false
            gattServer = null
            peers.clear()
            postMain { listener.onPeersChanged(emptyList()) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGattServer() {
        requireBluetoothPermissions()
        gattServer = bluetoothManager?.openGattServer(appContext, gattServerCallback)
            ?: throw IOException("Could not open Bluetooth GATT server.")

        val service = BluetoothGattService(serviceUuid.uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val metadataChar = BluetoothGattCharacteristic(
            metadataUuid,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )

        val chatChar = BluetoothGattCharacteristic(
            chatTxUuid,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val cccd = BluetoothGattDescriptor(
            cccdUuid,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        chatChar.addDescriptor(cccd)

        service.addCharacteristic(metadataChar)
        service.addCharacteristic(chatChar)
        serverChatChar = chatChar

        if (gattServer?.addService(service) != true) {
            throw IOException("Could not register MI-TTY GATT service.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        requireBluetoothPermissions()
        advertiser?.startAdvertising(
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
            advertiseCallback
        )
    }

    private fun resetBuffers() {
        mainHandler.removeCallbacks(txWatchdog)
        synchronized(txQueue) {
            txQueue.clear()
            txInFlight = false
        }
        synchronized(rxBuffer) {
            rxBuffer.clear()
        }
    }

    private fun send(message: ChatProtocolMessage) {
        try {
            requireBluetoothPermissions()
            if (clientGatt == null && serverPeerDevice == null) {
                postStatus("No active BLE chat session. Run connect 01 first.")
                return
            }
            val framed = (ChatProtocol.encode(message) + "\n").toByteArray(Charsets.UTF_8)
            postStatus("TX ${framed.size}B (mtu=${negotiatedMtu})")
            synchronized(txQueue) {
                var offset = 0
                while (offset < framed.size) {
                    val step = negotiatedMtu.coerceAtLeast(CHUNK_SIZE)
                    val end = minOf(offset + step, framed.size)
                    txQueue.addLast(framed.copyOfRange(offset, end))
                    offset = end
                }
                if (!txInFlight) {
                    drainTxQueue()
                }
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    private fun drainTxQueue() {
        val chunk = synchronized(txQueue) {
            if (txQueue.isEmpty()) {
                txInFlight = false
                mainHandler.removeCallbacks(txWatchdog)
                return
            }
            txInFlight = true
            txQueue.removeFirst()
        }

        mainHandler.removeCallbacks(txWatchdog)
        mainHandler.postDelayed(txWatchdog, 1500)

        try {
            val gatt = clientGatt
            val cChar = clientChatChar
            if (gatt != null && cChar != null) {
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        cChar,
                        chunk,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cChar.value = chunk
                    cChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(cChar)
                }
                if (!ok) {
                    synchronized(txQueue) {
                        txQueue.addFirst(chunk)
                        txInFlight = false
                    }
                    mainHandler.postDelayed({ drainTxQueue() }, 40)
                }
                return
            }

            val peerDev = subscribedClient ?: serverPeerDevice
            val sChar = serverChatChar
            val srv = gattServer
            if (peerDev != null && sChar != null && srv != null) {
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    srv.notifyCharacteristicChanged(peerDev, sChar, false, chunk) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    sChar.value = chunk
                    @Suppress("DEPRECATION")
                    srv.notifyCharacteristicChanged(peerDev, sChar, false)
                }
                if (!ok) {
                    synchronized(txQueue) {
                        txQueue.addFirst(chunk)
                        txInFlight = false
                    }
                    mainHandler.postDelayed({ drainTxQueue() }, 40)
                }
                return
            }

            resetBuffers()
            postStatus("BLE session lost. Reconnect to continue.")
            postMain { listener.onChatClosed() }
        } catch (error: Exception) {
            resetBuffers()
            postError(error)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeChat(notify: Boolean, sendBye: Boolean = false) {
        try {
            if (sendBye) send(ChatProtocolMessage(MessageType.BYE))
        } catch (_: Exception) {}
        resetBuffers()
        try {
            clientGatt?.disconnect()
            clientGatt?.close()
        } catch (_: Exception) {}
        clientGatt = null
        clientChatChar = null
        serverPeerDevice = null
        subscribedClient = null
        negotiatedMtu = CHUNK_SIZE
        if (notify) postMain { listener.onChatClosed() }
    }

    private fun onBytesReceived(bytes: ByteArray) {
        postStatus("RX ${bytes.size}B")
        val part = String(bytes, Charsets.UTF_8)
        val completedLines = mutableListOf<String>()
        synchronized(rxBuffer) {
            rxBuffer.append(part)
            while (true) {
                val nl = rxBuffer.indexOf("\n")
                if (nl == -1) break
                val line = rxBuffer.substring(0, nl).trim()
                rxBuffer.delete(0, nl + 1)
                if (line.isNotEmpty()) completedLines.add(line)
            }
        }
        for (line in completedLines) {
            handleIncomingPayload(line)
        }
    }

    private fun handleIncomingPayload(raw: String) {
        try {
            val message = ChatProtocol.decode(raw)
            when (message.type) {
                MessageType.REQUEST -> postMain { listener.onIncomingRequest() }
                MessageType.ACCEPT -> postMain { listener.onConnected() }
                MessageType.DECLINE, MessageType.BYE -> closeChat(notify = true)
                MessageType.MSG -> postMain { listener.onMessage(message.text) }
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    private fun chatClientGattCallback(peerHandle: String) = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            try {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!gatt.requestMtu(247)) {
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (clientGatt == gatt) {
                        closeChat(notify = true)
                    } else {
                        gatt.close()
                    }
                }
            } catch (error: Exception) {
                postError(error)
                closeChat(notify = true)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                negotiatedMtu = (mtu - 5).coerceAtMost(240)
            }
            postStatus("MTU negotiated: ${negotiatedMtu}B")
            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            try {
                val characteristic = gatt.getService(serviceUuid.uuid)?.getCharacteristic(chatTxUuid)
                if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                    postStatus("Peer chat service not ready.")
                    closeChat(notify = false)
                    return
                }
                clientChatChar = characteristic
                gatt.setCharacteristicNotification(characteristic, true)
                val descriptor = characteristic.getDescriptor(cccdUuid)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                } else {
                    send(ChatProtocolMessage(MessageType.REQUEST))
                    postStatus("Connection request sent to $peerHandle.")
                }
            } catch (error: Exception) {
                postError(error)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            send(ChatProtocolMessage(MessageType.REQUEST))
            postStatus("Connection request sent to $peerHandle.")
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.removeCallbacks(txWatchdog)
            drainTxQueue()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onBytesReceived(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: return
            onBytesReceived(bytes)
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                serverPeerDevice = device
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && serverPeerDevice?.address == device.address) {
                closeChat(notify = true)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            try {
                if (characteristic.uuid != metadataUuid) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                    return
                }
                val data = JSONObject()
                    .put("handle", handle)
                    .put("model", Build.MODEL)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val response = if (offset in 0..data.size) data.copyOfRange(offset, data.size) else byteArrayOf()
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, response)
            } catch (error: Exception) {
                postError(error)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (descriptor.uuid == cccdUuid) {
                subscribedClient = device
                serverPeerDevice = device
                postStatus("Peer subscribed for chat (${device.address})")
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            try {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                if (characteristic.uuid == chatTxUuid) {
                    serverPeerDevice = device
                    onBytesReceived(value)
                }
            } catch (error: Exception) {
                postError(error)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            mainHandler.removeCallbacks(txWatchdog)
            drainTxQueue()
        }
    }

    private fun updatePeer(device: BluetoothDevice, rssi: Int, peerHandle: String? = null, model: String? = null) {
        try {
            val previous = peers[device.address]
            peers[device.address] = NearbyPeer(
                id = device.address,
                handle = peerHandle ?: previous?.handle ?: "peer",
                model = model ?: previous?.model ?: "BLE Node",
                rssi = rssi,
                distanceMeters = DistanceEstimator.meters(rssi),
                device = device
            )
            postMain {
                listener.onPeersChanged(peers.values.sortedBy { it.distanceMeters })
            }
        } catch (error: Exception) {
            postError(error)
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                updatePeer(result.device, result.rssi)
                if (metadataInFlight.add(result.device.address)) {
                    result.device.connectGatt(
                        appContext,
                        false,
                        metadataGattCallback(result.device, result.rssi),
                        BluetoothDevice.TRANSPORT_LE
                    )
                }
            } catch (error: Exception) {
                postError(error)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            postStatus("BLE scan failed (code $errorCode).")
        }
    }

    private fun metadataGattCallback(device: BluetoothDevice, rssi: Int) =
        object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                try {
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
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        @Suppress("DEPRECATION")
                        val metadata = JSONObject(String(characteristic.value ?: byteArrayOf(), Charsets.UTF_8))
                        updatePeer(
                            device,
                            rssi,
                            metadata.optString("handle", "peer"),
                            metadata.optString("model", "BLE Node")
                        )
                    }
                    metadataInFlight.remove(device.address)
                    gatt.disconnect()
                } catch (error: Exception) {
                    postError(error)
                    metadataInFlight.remove(device.address)
                }
            }
        }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            postStatus("BLE Advertising started.")
        }

        override fun onStartFailure(errorCode: Int) {
            postStatus("BLE Advertising failed (code $errorCode).")
        }
    }

    private fun postMain(action: () -> Unit) = mainHandler.post(action)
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
        private const val CHUNK_SIZE = 18
    }
}
