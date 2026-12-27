package com.meshlink.app.ui.components

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.meshlink.app.domain.models.LocationPin
import com.meshlink.app.ui.theme.MeshSpace
import kotlin.math.roundToInt

/**
 * Offline GPS coordinate & pin picker dialog.
 * Uses Android's built-in LocationManager (GPS/passive providers — zero internet needed)
 * and also allows manual coordinate entry for waypoints or indoor testing.
 */
@Composable
fun LocationPinDialog(
    onSendPin: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var latText by remember { mutableStateOf("") }
    var lonText by remember { mutableStateOf("") }
    var labelText by remember { mutableStateOf("") }
    var accuracy by remember { mutableStateOf<Int?>(null) }
    var gpsStatus by remember { mutableStateOf("Tap Acquire GPS or enter coordinates manually.") }
    var acquiring by remember { mutableStateOf(false) }

    fun applyLocation(loc: Location, source: String) {
        latText = String.format(java.util.Locale.US, "%.6f", loc.latitude)
        lonText = String.format(java.util.Locale.US, "%.6f", loc.longitude)
        accuracy = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy.roundToInt() else null
        gpsStatus = buildString {
            append(source)
            accuracy?.let { append(" (±${it}m)") }
        }
    }

    val listener = remember {
        object : LocationListener {
            override fun onLocationChanged(location: Location) {
                acquiring = false
                applyLocation(location, "GPS fix acquired")
                val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                runCatching { manager?.removeUpdates(this) }
            }
            @Deprecated("Deprecated in Android API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            runCatching { manager?.removeUpdates(listener) }
        }
    }

    fun acquireOfflineGps() {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            gpsStatus = "Location permission required for GPS. You can still type coordinates manually."
            return
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager == null) {
            gpsStatus = "Location service unavailable. Enter coordinates manually."
            return
        }
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }

        val bestLast = providers.mapNotNull { provider ->
            try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null } catch (_: Exception) { null }
        }.maxByOrNull { it.time }

        if (bestLast != null) {
            applyLocation(bestLast, "Last known GPS fix")
        }

        val activeProvider = when {
            LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
            LocationManager.NETWORK_PROVIDER in providers -> LocationManager.NETWORK_PROVIDER
            else -> null
        }

        if (activeProvider != null) {
            acquiring = true
            gpsStatus = if (bestLast != null) "Updating GPS fix… (last known fix loaded)" else "Acquiring offline GPS fix…"
            try {
                manager.requestLocationUpdates(activeProvider, 1_000L, 0f, listener, Looper.getMainLooper())
            } catch (_: SecurityException) {
                acquiring = false
                gpsStatus = "Location permission denied. Enter coordinates manually."
            } catch (_: Exception) {
                acquiring = false
                gpsStatus = "Could not start GPS updates. Enter coordinates manually."
            }
        } else if (bestLast == null) {
            gpsStatus = "GPS provider is off. Enable Location or enter coordinates manually."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) acquireOfflineGps()
        else gpsStatus = "Location permission denied. You can still type coordinates manually."
    }

    fun requestOrAcquire() {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) acquireOfflineGps()
        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    LaunchedEffect(Unit) {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) acquireOfflineGps()
    }

    val parsedPin = remember(latText, lonText, labelText, accuracy) {
        val lat = latText.trim().toDoubleOrNull()
        val lon = lonText.trim().toDoubleOrNull()
        if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
            runCatching { LocationPin(lat, lon, labelText.trim(), accuracy) }.getOrNull()
        } else null
    }
    val encodedPreview = remember(parsedPin) { parsedPin?.encode() }
    val wireBytes = encodedPreview?.toByteArray(Charsets.UTF_8)?.size ?: 0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Share offline GPS pin")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(gpsStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    onClick = { requestOrAcquire() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (acquiring) "Acquiring GPS…" else "Acquire offline GPS fix")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = latText,
                        onValueChange = { latText = it.take(16); accuracy = null },
                        label = { Text("Latitude") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = lonText,
                        onValueChange = { lonText = it.take(16); accuracy = null },
                        label = { Text("Longitude") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = labelText,
                    onValueChange = { labelText = it.take(40) },
                    label = { Text("Label (optional, e.g. Base Camp)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (encodedPreview != null) {
                    Text(
                        "Compact payload: $wireBytes / ${LocationPin.MAX_WIRE_BYTES} bytes",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = encodedPreview != null,
                onClick = { encodedPreview?.let { onSendPin(it); onDismiss() } }
            ) { Text("Send pin") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/**
 * Compact, self-contained card rendered inside a chat bubble for a received or sent [LocationPin].
 */
@Composable
fun LocationPinCard(pin: LocationPin, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var mapError by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
    ) {
        Column(
            modifier = Modifier.padding(MeshSpace.small + 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    Icons.Default.LocationOn,
                    contentDescription = "GPS location pin",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = pin.label.ifBlank { "Shared GPS pin" },
                    style = MaterialTheme.typography.titleSmall
                )
            }
            Text(
                text = pin.formattedCoordinates(),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace
            )
            pin.accuracyMeters?.let { acc ->
                Text(
                    text = "GPS accuracy ±${acc}m",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString("${pin.latitude}, ${pin.longitude}"))
                        copied = true
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (copied) "Copied" else "Copy", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(pin.mapsIntentUri()))
                        runCatching { context.startActivity(intent) }.onFailure { mapError = true }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Open map", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (mapError) {
                Text(
                    "No map app installed. Copy coordinates to use offline.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
