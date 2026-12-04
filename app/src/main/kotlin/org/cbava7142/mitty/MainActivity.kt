package org.cbava7142.mitty

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import org.cbava7142.mitty.bluetooth.BluetoothChatListener
import org.cbava7142.mitty.bluetooth.BluetoothChatManager
import org.cbava7142.mitty.bluetooth.NearbyPeer
import org.cbava7142.mitty.core.ChatLine
import org.cbava7142.mitty.core.CommandParser
import org.cbava7142.mitty.core.VolatileMessageStore
import java.io.IOException

private val Context.settingsStore by preferencesDataStore(name = "mi_tty_settings")
private val privacyAcceptedKey = booleanPreferencesKey("privacy_accepted")
private val handleKey = stringPreferencesKey("local_handle")
private val themeKey = stringPreferencesKey("theme")
private val lockEnabledKey = booleanPreferencesKey("biometric_guard")

class MainActivity : FragmentActivity() {
    private var privacyAccepted by mutableStateOf(false)
    private var localHandle by mutableStateOf("")
    private var darkTheme by mutableStateOf(true)
    private var lockEnabled by mutableStateOf(false)
    private var settingsLoaded = false
    private var isLocked by mutableStateOf(false)
    private var promptVisible = false
    private var needsLock = true
    private var incomingRequest by mutableStateOf(false)
    private var connected by mutableStateOf(false)
    private var statusText by mutableStateOf("Terminal ready.")
    private val peers = mutableStateListOf<NearbyPeer>()
    private val terminalLines = mutableStateListOf("[MI-TTY] Ready.")
    private val messageStore = VolatileMessageStore()
    private var bluetoothChat: BluetoothChatManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            settingsStore.data.collect { preferences ->
                val firstLoad = !settingsLoaded
                privacyAccepted = preferences[privacyAcceptedKey] ?: false
                localHandle = preferences[handleKey].orEmpty()
                darkTheme = preferences[themeKey] != "light"
                lockEnabled = preferences[lockEnabledKey] ?: false
                settingsLoaded = true
                if (firstLoad && resumed && lockEnabled && needsLock) lockAndPrompt()
                if (privacyAccepted && localHandle.isNotBlank()) ensureBluetoothStarted()
            }
        }
        setContent {
            MiTtyApp(
                darkTheme = darkTheme,
                privacyAccepted = privacyAccepted,
                localHandle = localHandle,
                deviceModel = Build.MODEL,
                isLocked = isLocked,
                lockEnabled = lockEnabled,
                statusText = statusText,
                terminalLines = terminalLines.toList(),
                peers = peers.toList(),
                messages = messageStore.messages.toList(),
                incomingRequest = incomingRequest,
                connected = connected,
                onCommand = ::runCommand,
                onPrivacyAccept = ::acceptPrivacyPolicy,
                onSaveHandle = ::saveHandle,
                onUnlockRetry = ::lockAndPrompt,
                onThemeToggle = ::toggleTheme,
                onLockToggle = ::toggleLock,
                onPeerClick = ::connectToPeer,
                onAcceptRequest = ::acceptRequest,
                onRejectRequest = ::rejectRequest,
                onEndChat = ::endChat
            )
        }
    }

    private var resumed = false

    override fun onResume() {
        super.onResume()
        resumed = true
        if (settingsLoaded && lockEnabled && needsLock && !promptVisible) {
            lockAndPrompt()
        }
    }

    override fun onPause() {
        resumed = false
        if (lockEnabled && !promptVisible) {
            needsLock = true
            isLocked = true
        }
        super.onPause()
    }

    override fun onDestroy() {
        messageStore.clear()
        bluetoothChat?.stop()
        bluetoothChat = null
        super.onDestroy()
    }

    private fun acceptPrivacyPolicy() {
        lifecycleScope.launch {
            try {
                settingsStore.edit { it[privacyAcceptedKey] = true }
                privacyAccepted = true
                addTerminalLine("[POLICY] Acceptance saved locally.")
            } catch (error: IOException) {
                statusText = "Could not save policy acceptance: ${error.message ?: "storage error"}"
            }
        }
    }

    private fun saveHandle(value: String) {
        val cleanHandle = value.trim().take(32)
        if (cleanHandle.isBlank()) {
            statusText = "Choose a non-empty local handle."
            return
        }
        localHandle = cleanHandle
        lifecycleScope.launch {
            settingsStore.edit { it[handleKey] = cleanHandle }
        }
        addTerminalLine("[IDENTITY] Local handle set to $cleanHandle.")
        ensureBluetoothStarted()
    }

    private fun toggleTheme() {
        darkTheme = !darkTheme
        lifecycleScope.launch {
            settingsStore.edit { it[themeKey] = if (darkTheme) "dark" else "light" }
        }
    }

    private fun toggleLock(enabled: Boolean) {
        lockEnabled = enabled
        needsLock = enabled
        lifecycleScope.launch {
            settingsStore.edit { it[lockEnabledKey] = enabled }
        }
        addTerminalLine("[SECURITY] Biometric guard ${if (enabled) "enabled" else "disabled"}.")
        if (enabled) lockAndPrompt() else isLocked = false
    }

    private fun lockAndPrompt() {
        if (!lockEnabled || isFinishing || isDestroyed || promptVisible) return
        isLocked = true
        needsLock = false
        promptVisible = true
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    promptVisible = false
                    isLocked = false
                    needsLock = false
                    statusText = "Biometric guard unlocked."
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    promptVisible = false
                    isLocked = true
                    needsLock = true
                    statusText = "Biometric authentication unavailable: $errString"
                }

                override fun onAuthenticationFailed() {
                    statusText = "Biometric not recognized. Try again."
                }
            }
        )
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("MI-TTY")
            .setSubtitle("Unlock the local terminal")
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    setDeviceCredentialAllowed(true)
                }
            }
            .build()
        try {
            prompt.authenticate(promptInfo)
        } catch (error: IllegalArgumentException) {
            promptVisible = false
            needsLock = true
            statusText = "Biometric lock is not supported on this device: ${error.message ?: "unavailable"}"
        }
    }

    private fun runCommand(input: String) {
        val command = CommandParser.parse(input)
        when (command.name) {
            "accept" -> if (!privacyAccepted) acceptPrivacyPolicy() else acceptRequest()
            "scan" -> {
                if (ensureBluetoothStarted()) bluetoothChat?.scan()
            }
            "connect" -> {
                val index = command.argument.toIntOrNull()
                val peer = index?.let { peers.getOrNull(it - 1) }
                if (peer == null) {
                    statusText = "Peer not found. Use connect 01 for the first peer."
                } else {
                    connectToPeer(peer)
                }
            }
            "reject" -> rejectRequest()
            "exit" -> {
                endChat()
                bluetoothChat?.stop()
                finish()
            }
            "clear" -> {
                messageStore.clear()
                terminalLines.clear()
                addTerminalLine("[RAM] Visible messages cleared.")
            }
            "theme" -> when (command.argument.lowercase()) {
                "dark" -> setTheme(true)
                "light" -> setTheme(false)
                else -> statusText = "Usage: theme dark | theme light"
            }
            "lock" -> when (command.argument.lowercase()) {
                "on" -> toggleLock(true)
                "off" -> toggleLock(false)
                else -> statusText = "Usage: lock on | lock off"
            }
            "privacy" -> {
                messageStore.clear()
                bluetoothChat?.stop()
                bluetoothChat = null
                lifecycleScope.launch {
                    try {
                        settingsStore.edit { it[privacyAcceptedKey] = false }
                        privacyAccepted = false
                    } catch (error: IOException) {
                        statusText = "Could not reopen the privacy policy: ${error.message ?: "storage error"}"
                    }
                }
            }
            "msg" -> if (command.argument.isNotBlank()) {
                if (connected) {
                    messageStore.add(localHandle, command.argument)
                    bluetoothChat?.sendText(command.argument)
                } else statusText = "Connect to a peer before sending a message."
            } else statusText = "Usage: msg <text>"
            "end" -> endChat()
            "" -> Unit
            else -> statusText = "Unknown command: ${command.name}"
        }
        if (input.isNotBlank()) {
            addTerminalLine(if (command.name == "msg") "> msg [message content hidden]" else "> $input")
        }
    }

    private fun setTheme(dark: Boolean) {
        darkTheme = dark
        lifecycleScope.launch {
            settingsStore.edit { it[themeKey] = if (dark) "dark" else "light" }
        }
    }

    private fun connectToPeer(peer: NearbyPeer) {
        if (ensureBluetoothStarted()) bluetoothChat?.connect(peer)
    }

    private fun acceptRequest() {
        if (incomingRequest) {
            incomingRequest = false
            connected = true
            bluetoothChat?.acceptRequest()
        } else statusText = "No incoming request to accept."
    }

    private fun rejectRequest() {
        if (incomingRequest) {
            incomingRequest = false
            bluetoothChat?.rejectRequest()
        } else statusText = "No incoming request to reject."
    }

    private fun endChat() {
        messageStore.clear()
        incomingRequest = false
        connected = false
        bluetoothChat?.endChat()
        statusText = "Chat ended; in-memory messages cleared."
    }

    private fun addTerminalLine(line: String) {
        terminalLines.add(line)
        while (terminalLines.size > 80) terminalLines.removeAt(0)
    }

    @SuppressLint("MissingPermission")
    private fun ensureBluetoothStarted(): Boolean {
        if (localHandle.isBlank() || !privacyAccepted) return false
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_BLUETOOTH_PERMISSIONS)
            statusText = "Allow nearby-device permissions to advertise and scan."
            return false
        }
        if (bluetoothChat == null) {
            val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            if (adapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
                statusText = "This device does not support Bluetooth LE."
                return false
            }
            bluetoothChat = BluetoothChatManager(this, localHandle, bluetoothListener)
            bluetoothChat?.start()
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                ensureBluetoothStarted()
            } else {
                statusText = "Nearby-device permission denied; Bluetooth discovery is unavailable."
            }
        }
    }

    private val bluetoothListener = object : BluetoothChatListener {
        override fun onPeersChanged(updatedPeers: List<NearbyPeer>) {
            peers.clear()
            peers.addAll(updatedPeers)
        }

        override fun onIncomingRequest() {
            incomingRequest = true
            statusText = "Incoming chat request. Accept or reject it."
        }

        override fun onConnected() {
            incomingRequest = false
            connected = true
            statusText = "Chat connected. Use msg <text> to send."
        }

        override fun onMessage(text: String) {
            messageStore.add("peer", text)
        }

        override fun onChatClosed() {
            messageStore.clear()
            connected = false
            incomingRequest = false
            statusText = "Chat ended; in-memory messages cleared."
        }

        override fun onStatus(text: String) {
            statusText = text
        }
    }

    companion object {
        private const val REQUEST_BLUETOOTH_PERMISSIONS = 42
    }
}
