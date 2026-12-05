package org.cbava7142.mitty

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.cbava7142.mitty.bluetooth.NearbyPeer
import org.cbava7142.mitty.core.ChatLine
import java.util.Locale

private val TerminalGreen = Color(0xFF00FF41)
private val TerminalCyan = Color(0xFF00E5FF)
private val DarkBackground = Color(0xFF050505)
private val LightBackground = Color(0xFFF5F7F2)
private val LightGreen = Color(0xFF006B1B)
private val LightText = Color(0xFF111827)

data class BluetoothLaunchers(
    val launchPermissionRequest: (Array<String>) -> Unit,
    val requestEnableBluetooth: () -> Unit,
    val requestDiscoverability: () -> Unit
)

private class BluetoothLauncherHolder {
    lateinit var launchers: BluetoothLaunchers
}

@Composable
fun MiTtyApp(
    darkTheme: Boolean,
    privacyAccepted: Boolean,
    localHandle: String,
    deviceModel: String,
    isLocked: Boolean,
    lockEnabled: Boolean,
    statusText: String,
    terminalLines: List<String>,
    peers: List<NearbyPeer>,
    messages: List<ChatLine>,
    incomingRequest: Boolean,
    connected: Boolean,
    onCommand: (String, BluetoothLaunchers) -> Unit,
    onPrivacyAccept: () -> Unit,
    onSaveHandle: (String) -> Unit,
    onTerminalReady: (BluetoothLaunchers) -> Unit,
    onBluetoothPermissionResult: (BluetoothLaunchers) -> Unit,
    onBluetoothEnableResult: (Boolean, BluetoothLaunchers) -> Unit,
    onDiscoverabilityResult: (Boolean, BluetoothLaunchers) -> Unit,
    onUnlockRetry: () -> Unit,
    onThemeToggle: () -> Unit,
    onLockToggle: (Boolean) -> Unit,
    onPeerClick: (NearbyPeer, BluetoothLaunchers) -> Unit,
    onAcceptRequest: () -> Unit,
    onRejectRequest: () -> Unit,
    onEndChat: () -> Unit
) {
    val context = LocalContext.current
    val launcherHolder = remember { BluetoothLauncherHolder() }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { onBluetoothPermissionResult(launcherHolder.launchers) }
    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        onBluetoothEnableResult(result.resultCode == Activity.RESULT_OK, launcherHolder.launchers)
    }
    val discoverabilityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        onDiscoverabilityResult(result.resultCode != Activity.RESULT_CANCELED, launcherHolder.launchers)
    }
    val launchers = remember(permissionLauncher, enableBluetoothLauncher, discoverabilityLauncher, context) {
        BluetoothLaunchers(
            launchPermissionRequest = { permissionLauncher.launch(it) },
            requestEnableBluetooth = {
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            },
            requestDiscoverability = {
                discoverabilityLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE))
            }
        )
    }
    launcherHolder.launchers = launchers
    val background = if (darkTheme) DarkBackground else LightBackground
    val foreground = if (darkTheme) TerminalGreen else LightGreen
    val secondary = if (darkTheme) TerminalCyan else LightText
    MaterialTheme(
        colorScheme = if (darkTheme) {
            darkColorScheme(
                primary = foreground,
                secondary = secondary,
                background = background,
                surface = background,
                onBackground = foreground,
                onSurface = foreground
            )
        } else {
            lightColorScheme(
                primary = foreground,
                secondary = secondary,
                background = background,
                surface = background,
                onBackground = foreground,
                onSurface = foreground
            )
        }
    ) {
        Surface(Modifier.fillMaxSize(), color = background, contentColor = foreground) {
            Column(Modifier.fillMaxSize()) {
                if (!isLocked) {
                    TerminalTopBar(
                        darkTheme = darkTheme,
                        lockEnabled = lockEnabled,
                        onThemeToggle = onThemeToggle,
                        onLockToggle = onLockToggle
                    )
                }
                when {
                    isLocked -> LockedScreen(statusText, onUnlockRetry)
                    !privacyAccepted -> PrivacyScreen(
                        onAccept = onPrivacyAccept,
                        onCommand = { command -> onCommand(command, launchers) },
                        statusText = statusText
                    )
                    localHandle.isBlank() -> HandleSetupScreen(
                        deviceModel = deviceModel,
                        onSave = onSaveHandle,
                        onCommand = { command -> onCommand(command, launchers) },
                        statusText = statusText
                    )
                    else -> TerminalScreen(
                        localHandle = localHandle,
                        deviceModel = deviceModel,
                        statusText = statusText,
                        terminalLines = terminalLines,
                        peers = peers,
                        messages = messages,
                        onTerminalReady = { onTerminalReady(launchers) },
                        incomingRequest = incomingRequest,
                        connected = connected,
                        onCommand = { command -> onCommand(command, launchers) },
                        onPeerClick = { peer -> onPeerClick(peer, launchers) },
                        onAcceptRequest = onAcceptRequest,
                        onRejectRequest = onRejectRequest,
                        onEndChat = onEndChat
                    )
                }
            }
        }
    }
}

@Composable
private fun TerminalTopBar(
    darkTheme: Boolean,
    lockEnabled: Boolean,
    onThemeToggle: () -> Unit,
    onLockToggle: (Boolean) -> Unit
) {
    val foreground = if (darkTheme) TerminalGreen else LightGreen
    val borderColor = if (darkTheme) TerminalCyan else LightText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (darkTheme) DarkBackground else LightBackground)
            .border(1.dp, borderColor.copy(alpha = 0.6f), RoundedCornerShape(0.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("MI-TTY", color = foreground, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        TextButtonLabel(
            text = if (darkTheme) "[LIGHT]" else "[DARK]",
            color = foreground,
            onClick = onThemeToggle
        )
        Spacer(Modifier.width(10.dp))
        TextButtonLabel(
            text = if (lockEnabled) "[LOCK]" else "[LOCK OFF]",
            color = foreground,
            onClick = { onLockToggle(!lockEnabled) }
        )
    }
}

@Composable
private fun TextButtonLabel(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text = text,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(6.dp),
        color = color,
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp
    )
}

@Composable
private fun PrivacyScreen(
    onAccept: () -> Unit,
    onCommand: (String) -> Unit,
    statusText: String
) {
    var command by remember { mutableStateOf("") }
    Column(
        Modifier
            .fillMaxSize()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("[POLICY] Privacy Policy", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.secondary, RoundedCornerShape(4.dp))
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("MI-TTY is a local, peer-to-peer terminal chat. There are no cloud servers, accounts, analytics, or internet access.", fontFamily = FontFamily.Monospace)
            Text("Your local nickname/handle and preferences are stored on this device. The app does not keep a message database or message logs.", fontFamily = FontFamily.Monospace)
            Text("Chat messages exist in volatile app memory and are cleared when you end a chat or the app is closed. Clearing references is not a guaranteed physical overwrite of device memory.", fontFamily = FontFamily.Monospace)
            Text("Bluetooth is used only for nearby discovery and direct chat. MI-TTY advertises its service UUID; your chosen handle and device model are available to nearby devices through GATT metadata. Android Bluetooth may also expose a rotating device address.", fontFamily = FontFamily.Monospace)
            Text("Bluetooth messages are sent directly over an insecure RFCOMM connection and are not end-to-end encrypted. Only connect with people you trust.", fontFamily = FontFamily.Monospace)
        }
        Text(statusText, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        CommandInput(
            value = command,
            onValueChange = { command = it },
            onSubmit = {
                onCommand(command)
                command = ""
            },
            hint = "type accept"
        )
        Button(
            onClick = onAccept,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.background
            )
        ) {
            Text("[ACCEPT & CONTINUE]", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun HandleSetupScreen(
    deviceModel: String,
    onSave: (String) -> Unit,
    onCommand: (String) -> Unit,
    statusText: String
) {
    var handle by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    Column(
        Modifier
            .fillMaxSize()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("[IDENTITY] Local setup", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Text("Device model: $deviceModel", fontFamily = FontFamily.Monospace)
        Text("Choose a local handle. No account is created.", fontFamily = FontFamily.Monospace)
        TextField(
            value = handle,
            onValueChange = { handle = it.take(32) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Local handle") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSave(handle) }),
            colors = terminalFieldColors()
        )
        Button(
            onClick = { onSave(handle) },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.background
            )
        ) {
            Text("[SET HANDLE]", fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.weight(1f))
        Text(statusText, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        CommandInput(
            value = command,
            onValueChange = { command = it },
            onSubmit = {
                onCommand(command)
                command = ""
            },
            hint = "terminal command"
        )
    }
}

@Composable
private fun LockedScreen(statusText: String, onUnlockRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "[SECURITY] Terminal locked by biometric-guard",
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary
        )
        Text(statusText, modifier = Modifier.padding(12.dp), fontFamily = FontFamily.Monospace)
        Button(onClick = onUnlockRetry) {
            Text("[UNLOCK]", fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun TerminalScreen(
    localHandle: String,
    deviceModel: String,
    statusText: String,
    terminalLines: List<String>,
    peers: List<NearbyPeer>,
    messages: List<ChatLine>,
    onTerminalReady: () -> Unit,
    incomingRequest: Boolean,
    connected: Boolean,
    onCommand: (String) -> Unit,
    onPeerClick: (NearbyPeer) -> Unit,
    onAcceptRequest: () -> Unit,
    onRejectRequest: () -> Unit,
    onEndChat: () -> Unit
) {
    var command by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        onTerminalReady()
    }
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Text("[$localHandle]  $deviceModel", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Text(statusText, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
        if (incomingRequest) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAcceptRequest) { Text("[ACCEPT]", fontFamily = FontFamily.Monospace) }
                Button(onClick = onRejectRequest) { Text("[REJECT]", fontFamily = FontFamily.Monospace) }
            }
        }
        if (connected) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("[CHAT CONNECTED]", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.weight(1f))
                TextButtonLabel("[END CHAT]", MaterialTheme.colorScheme.primary, onEndChat)
            }
        }
        SonarView(peers.size, Modifier.fillMaxWidth().height(104.dp))
        PeerTable(peers = peers, onPeerClick = onPeerClick, modifier = Modifier.weight(0.9f))
        Text("[RAM CHAT] (${messages.size} msgs)", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        val chatListState = rememberLazyListState()
        LaunchedEffect(messages.size, terminalLines.size) {
            val total = messages.size + terminalLines.size
            if (total > 0) {
                chatListState.scrollToItem(total - 1)
            }
        }
        LazyColumn(
            state = chatListState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.85f)
                .border(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                .padding(8.dp)
        ) {
            itemsIndexed(terminalLines) { _, line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.75f))
            }
            itemsIndexed(messages) { _, message ->
                Text(
                    "${message.sender}> ${message.text}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        CommandInput(
            value = command,
            onValueChange = { command = it },
            onSubmit = {
                onCommand(command)
                command = ""
            },
            hint = "scan | connect 01 | msg text"
        )
    }
}

@Composable
private fun PeerTable(
    peers: List<NearbyPeer>,
    onPeerClick: (NearbyPeer) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
            .padding(8.dp)
    ) {
        Text("[NEARBY PEERS]", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("ID / HANDLE", fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            Text("MODEL  RSSI  DIST", fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
        LazyColumn {
            itemsIndexed(peers) { index, peer ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPeerClick(peer) }
                        .padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        String.format(Locale.ROOT, "%02d %s", index + 1, peer.handle),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
                    Text(
                        "${peer.model.take(10)} ${peer.rssi} ${"%.1f".format(Locale.ROOT, peer.distanceMeters)}m",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp
                    )
                }
            }
            if (peers.isEmpty()) {
                item { Text("No peers found. Use scan.", fontFamily = FontFamily.Monospace, fontSize = 10.sp) }
            }
        }
    }
}

@Composable
private fun SonarView(peerCount: Int, modifier: Modifier = Modifier) {
    val pulse by rememberInfiniteTransition(label = "sonar")
        .animateFloat(
            initialValue = 0.15f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Restart),
            label = "pulse"
        )
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    Canvas(
        modifier = modifier
            .border(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f), RoundedCornerShape(4.dp))
            .padding(4.dp)
    ) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val maxRadius = size.height * 0.43f
        val color = primary
        for (ring in 1..3) {
            drawCircle(
                color = color.copy(alpha = if (ring == 1) 0.45f else 0.2f),
                radius = maxRadius * ring / 3f,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
        }
        drawCircle(
            color = color.copy(alpha = 1f - pulse * 0.7f),
            radius = maxRadius * pulse,
            center = center,
            style = Stroke(width = 2.dp.toPx())
        )
        drawLine(
            color = secondary.copy(alpha = 0.75f),
            start = center,
            end = Offset(center.x + maxRadius * 0.8f, center.y - maxRadius * 0.25f),
            strokeWidth = 1.dp.toPx(),
            cap = StrokeCap.Round
        )
        repeat(peerCount.coerceAtMost(8)) { index ->
            val angle = index * 0.9 - 1.1
            val x = center.x + kotlin.math.cos(angle).toFloat() * maxRadius * 0.72f
            val y = center.y + kotlin.math.sin(angle).toFloat() * maxRadius * 0.72f
            drawCircle(color = color, radius = 3.dp.toPx(), center = Offset(x, y))
        }
    }
}

@Composable
private fun CommandInput(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    hint: String
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(">", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            placeholder = { Text(hint, fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSubmit() }),
            colors = terminalFieldColors()
        )
        TextButtonLabel("[RUN]", MaterialTheme.colorScheme.primary, onSubmit)
    }
}

@Composable
private fun terminalFieldColors() = TextFieldDefaults.colors(
    focusedTextColor = MaterialTheme.colorScheme.primary,
    unfocusedTextColor = MaterialTheme.colorScheme.primary,
    focusedContainerColor = MaterialTheme.colorScheme.background,
    unfocusedContainerColor = MaterialTheme.colorScheme.background,
    focusedIndicatorColor = MaterialTheme.colorScheme.secondary,
    unfocusedIndicatorColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
    cursorColor = MaterialTheme.colorScheme.primary
)
