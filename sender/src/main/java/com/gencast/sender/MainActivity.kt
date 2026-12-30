package com.gencast.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

private data class CastTarget(val model: String, val ip: String, val port: Int = 9100)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = CastTheme.BgBottom,
                    surface = CastTheme.Glass,
                    primary = CastTheme.AccentCyan,
                    secondary = CastTheme.AccentIndigo
                )
            ) {
                GenCastPhoneApp()
            }
        }
    }
}

@Composable
private fun GenCastPhoneApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("gencast_prefs", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var ip by remember { mutableStateOf(prefs.getString("last_ip", "") ?: "") }
    var discovered by remember { mutableStateOf<List<CastTarget>>(emptyList()) }
    var status by remember { mutableStateOf(CastService.status) }
    var maxSide by remember { mutableIntStateOf(prefs.getInt("max_side", 1920)) }
    var fps by remember { mutableIntStateOf(prefs.getInt("fps", 30)) }
    var bitrateMbps by remember { mutableIntStateOf(prefs.getInt("bitrate", 6)) }
    var includeAudio by remember { mutableStateOf(prefs.getBoolean("audio", true)) }
    var showIpDialog by remember { mutableStateOf(false) }

    fun toast(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    fun saveTargetIp(newIp: String) {
        ip = newIp.trim()
        prefs.edit().putString("last_ip", ip).apply()
    }

    fun startProjectionIntent(resultCode: Int, data: Intent) {
        val target = ip.trim()
        if (target.isEmpty()) {
            toast("Enter or select your projector IP first")
            return
        }
        prefs.edit()
            .putString("last_ip", target)
            .putInt("max_side", maxSide)
            .putInt("fps", fps)
            .putInt("bitrate", bitrateMbps)
            .putBoolean("audio", includeAudio)
            .apply()

        val svc = Intent(context, CastService::class.java).apply {
            action = CastService.ACTION_START
            putExtra(CastService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CastService.EXTRA_RESULT_DATA, data)
            putExtra(CastService.EXTRA_TARGET_IP, target)
            putExtra(CastService.EXTRA_PORT, 9100)
            putExtra(CastService.EXTRA_MAX_SIDE, maxSide)
            putExtra(CastService.EXTRA_FPS, fps)
            putExtra(CastService.EXTRA_BITRATE_MBPS, bitrateMbps)
            putExtra(CastService.EXTRA_AUDIO, includeAudio)
        }
        ContextCompat.startForegroundService(context, svc)
    }

    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            startProjectionIntent(res.resultCode, res.data!!)
        } else {
            toast("Screen capture permission cancelled")
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    fun beginCast() {
        if (ip.isBlank()) {
            showIpDialog = true
            return
        }
        val needed = buildList {
            if (includeAudio && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        } else {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
    }

    DisposableEffect(Unit) {
        CastService.statusListener = { status = it }
        onDispose { CastService.statusListener = null }
    }

    // Auto-discover GenCast TV (:9101 GCST) — holds MulticastLock so Android never drops beacons.
    LaunchedEffect(Unit) {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching {
            wm?.createMulticastLock("GenCast::DiscLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        try {
            while (true) {
                val found = withContext(Dispatchers.IO) { listenBeaconOnce(9101, 2000) }
                if (found != null) {
                    val map = LinkedHashMap<String, CastTarget>()
                    discovered.forEach { map[it.ip] = it }
                    map[found.ip] = found
                    discovered = map.values.toList()
                    if (ip.isBlank() || (!status.active && ip != found.ip)) {
                        saveTargetIp(found.ip)
                    }
                }
                delay(if (discovered.isEmpty()) 1000L else 3000L)
            }
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }

    if (showIpDialog) {
        var draft by remember(ip) { mutableStateOf(ip) }
        AlertDialog(
            onDismissRequest = { showIpDialog = false },
            containerColor = CastTheme.GlassElevated,
            title = { Text("Projector IP Address", color = CastTheme.TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("e.g. 10.192.160.145") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = { saveTargetIp(draft); showIpDialog = false }) {
                    Text("Save", color = CastTheme.AccentCyan, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showIpDialog = false }) { Text("Cancel", color = CastTheme.TextSecondary) }
            }
        )
    }

    CastBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbar) }
        ) { pad ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(CastTheme.HeroGradient),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Cast, contentDescription = null, tint = Color.White, modifier = Modifier.size(21.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Row {
                                Text("Gen", color = CastTheme.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                Text("Cast", color = CastTheme.AccentCyan, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            }
                            Text("Native 1080p Wi-Fi Mirroring", color = CastTheme.TextDim, fontSize = 11.sp)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background((if (status.active) CastTheme.AccentEmerald else CastTheme.AccentAmber).copy(alpha = 0.16f))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            if (status.active) "LIVE" else "READY",
                            color = if (status.active) CastTheme.AccentEmerald else CastTheme.AccentAmber,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Hero Cast Card
                Column(
                    modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(24.dp), accentBorder = true).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        status.message,
                        color = if (status.active) CastTheme.AccentEmerald else CastTheme.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (status.active) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatPill("${status.width}×${status.height}")
                            StatPill("${status.fps} fps")
                            StatPill("%.1f Mbps".format(status.mbps))
                            StatPill(if (status.audioActive) "Audio ON" else "Video Only")
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (status.active) CastTheme.AccentCoral else CastTheme.AccentCyan)
                            .clickable {
                                if (status.active) {
                                    context.startService(Intent(context, CastService::class.java).setAction(CastService.ACTION_STOP))
                                } else {
                                    beginCast()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (status.active) Icons.Rounded.Stop else Icons.Rounded.CastConnected,
                                contentDescription = null,
                                tint = Color(0xFF070B13),
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (status.active) "Stop Casting" else "Start 1080p Cast",
                                color = Color(0xFF070B13),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (status.active) {
                        TextButton(onClick = {
                            context.startService(Intent(context, CastService::class.java).setAction(CastService.ACTION_KEYFRAME))
                            toast("Sent instant keyframe refresh")
                        }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = CastTheme.AccentCyan, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Refresh Picture", color = CastTheme.AccentCyan, fontSize = 12.sp)
                        }
                    }
                }

                // Target Projector
                Column(
                    modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(20.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Target Projector", color = CastTheme.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        TextButton(onClick = { showIpDialog = true }) {
                            Text(if (ip.isBlank()) "Enter IP" else "Change IP", color = CastTheme.AccentCyan, fontSize = 12.sp)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(14.dp), elevated = true).clickable { showIpDialog = true }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Tv, contentDescription = null, tint = if (ip.isNotBlank()) CastTheme.AccentEmerald else CastTheme.TextDim)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                discovered.firstOrNull { it.ip == ip }?.model ?: if (ip.isBlank()) "Open GenCast TV on projector" else "Manual Projector",
                                color = CastTheme.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(if (ip.isBlank()) "Listening on UDP :9101…" else "$ip:9100", color = CastTheme.TextDim, fontSize = 11.sp)
                        }
                    }
                    discovered.filter { it.ip != ip }.forEach { target ->
                        Row(
                            modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(12.dp)).clickable { saveTargetIp(target.ip) }.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, tint = CastTheme.AccentCyan, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("${target.model} • ${target.ip}", color = CastTheme.TextSecondary, fontSize = 12.sp)
                        }
                    }
                }

                // Stream Quality Settings
                Column(
                    modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(20.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Stream Quality", color = CastTheme.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)

                    Text("Resolution", color = CastTheme.TextSecondary, fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1920 to "1080p Native", 1280 to "720p Fast").forEach { (valSide, label) ->
                            FilterChip(
                                selected = maxSide == valSide,
                                onClick = { maxSide = valSide },
                                enabled = !status.active,
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }

                    Text("Frame Rate", color = CastTheme.TextSecondary, fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(30 to "30 fps (Smooth)", 60 to "60 fps (Gaming)").forEach { (f, label) ->
                            FilterChip(
                                selected = fps == f,
                                onClick = { fps = f },
                                enabled = !status.active,
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }

                    Text("Bitrate (VBR — 6 Mbps recommended for smooth 1080p)", color = CastTheme.TextSecondary, fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(4 to "4 Mbps", 6 to "6 Mbps", 10 to "10 Mbps").forEach { (mb, label) ->
                            FilterChip(
                                selected = bitrateMbps == mb,
                                onClick = { bitrateMbps = mb },
                                enabled = !status.active,
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("Stream Phone Audio", color = CastTheme.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("48 kHz stereo internal playback capture", color = CastTheme.TextDim, fontSize = 11.sp)
                        }
                        Switch(checked = includeAudio, onCheckedChange = { includeAudio = it }, enabled = !status.active)
                    }
                }

                // Quick tip card
                Row(
                    modifier = Modifier.fillMaxWidth().glassCard(RoundedCornerShape(16.dp)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.ScreenRotation, contentDescription = null, tint = CastTheme.AccentCyan, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Rotate your phone sideways for full edge-to-edge 1920×1080 mirroring. Keep both devices on 5 GHz Wi-Fi for silky zero-lag playback.",
                        color = CastTheme.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun StatPill(label: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(CastTheme.AccentCyan.copy(alpha = 0.14f))
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(label, color = CastTheme.AccentCyan, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun listenBeaconOnce(port: Int, timeoutMs: Int): CastTarget? {
    return try {
        DatagramSocket(null).use { sock ->
            sock.reuseAddress = true
            sock.soTimeout = timeoutMs
            sock.bind(InetSocketAddress(port))
            val buf = ByteArray(256)
            val pkt = DatagramPacket(buf, buf.size)
            sock.receive(pkt)
            val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
            val parts = text.split("|")
            if (parts.size >= 4 && parts[0] == "GCST") {
                CastTarget(
                    model = parts[1].ifBlank { "GenCast TV" },
                    ip = parts[2].ifBlank { pkt.address?.hostAddress.orEmpty() },
                    port = parts[3].toIntOrNull() ?: 9100
                )
            } else null
        }
    } catch (_: Exception) {
        null
    }
}
