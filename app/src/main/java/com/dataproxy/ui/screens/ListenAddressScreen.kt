package com.dataproxy.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dataproxy.network.NetworkInterfaceLister
import com.dataproxy.network.NetworkMode
import com.dataproxy.service.ProxyService
import com.dataproxy.ui.components.Pill
import com.dataproxy.ui.theme.Accent
import com.dataproxy.ui.theme.Danger
import com.dataproxy.ui.theme.OutlineSoft
import com.dataproxy.ui.theme.OutlineStrong
import com.dataproxy.ui.theme.SurfaceLow
import com.dataproxy.ui.theme.SurfaceMid
import com.dataproxy.ui.theme.TextMuted
import com.dataproxy.ui.theme.TextPrimary
import com.dataproxy.ui.theme.TextSecondary
import com.dataproxy.ui.viewmodel.MainViewModel

@Composable
fun ListenAddressScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val candidates by viewModel.interfaces.collectAsStateWithLifecycle()
    val bindAddress by viewModel.bindAddress.collectAsStateWithLifecycle()
    val port by viewModel.port.collectAsStateWithLifecycle()
    val httpPort by viewModel.httpPort.collectAsStateWithLifecycle()
    val httpEnabled by viewModel.httpEnabled.collectAsStateWithLifecycle()
    val networkMode by viewModel.networkMode.collectAsStateWithLifecycle()
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()

    val canEdit = when (serviceState) {
        is ProxyService.State.Stopped, is ProxyService.State.Error -> true
        else -> false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = 4.dp, bottom = 12.dp),
    ) {
        TopBar(
            title = "Proxy settings",
            onBack = onBack,
            action = {
                IconButton(onClick = { viewModel.refreshInterfaces() }, enabled = canEdit) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Refresh",
                        tint = if (canEdit) TextSecondary else TextMuted,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )
        Spacer(Modifier.height(8.dp))
        if (!canEdit) {
            HintBanner(
                "Stop the proxy to change ports, listener settings or outbound network."
            )
            Spacer(Modifier.height(8.dp))
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle("Listen address")
            candidates.forEach { cand ->
                AddressRow(
                    candidate = cand,
                    selected = cand.address == bindAddress,
                    enabled = canEdit,
                    onClick = { viewModel.selectBindAddress(cand.address) },
                )
            }
            if (candidates.isEmpty()) {
                Text(
                    text = "No interfaces enumerated",
                    color = TextMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            PortField(
                port = port,
                label = "SOCKS5 port",
                enabled = canEdit,
                onChange = viewModel::selectPort,
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionTitle("HTTP proxy")
                    Text(
                        text = "Same address and login as SOCKS5.",
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = httpEnabled,
                    onCheckedChange = viewModel::setHttpEnabled,
                    enabled = canEdit,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SurfaceLow,
                        checkedTrackColor = Accent,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = SurfaceLow,
                        uncheckedBorderColor = OutlineStrong,
                    ),
                )
            }
            if (httpEnabled) {
                PortField(
                    port = httpPort,
                    label = "HTTP port",
                    enabled = canEdit,
                    onChange = viewModel::selectHttpPort,
                )
                if (port == httpPort) {
                    HintBanner(
                        "SOCKS5 and HTTP can't share a port. Change one of them, " +
                            "the proxy won't start like this.",
                        alert = true,
                    )
                }
            }

            Column(modifier = Modifier.padding(top = 6.dp)) {
                SectionTitle("Outbound network")
                Text(
                    text = "Where traffic leaves the phone, for both SOCKS5 and HTTP.",
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            NetworkMode.entries.forEach { mode ->
                NetworkModeRow(
                    mode = mode,
                    selected = mode == networkMode,
                    enabled = canEdit,
                    onClick = { viewModel.selectNetworkMode(mode) },
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        color = TextPrimary,
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
internal fun TopBar(
    title: String,
    onBack: () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.Rounded.ArrowBack,
                contentDescription = "Back",
                tint = TextPrimary,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            text = title,
            color = TextPrimary,
            style = MaterialTheme.typography.titleLarge.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            ),
            modifier = Modifier.weight(1f),
        )
        if (action != null) action()
    }
}

@Composable
internal fun HintBanner(message: String, alert: Boolean = false) {
    // Danger is a theme-independent constant: as a 1dp hairline on the light
    // theme's white surface it measures 2.77:1, under the 3:1 floor for
    // non-text, so a border alone is close to invisible in daylight. Washing
    // the surface with 10% Danger reads in both themes and still leaves the
    // text far above contrast minimums.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceLow)
            .then(if (alert) Modifier.background(Danger.copy(alpha = 0.10f)) else Modifier)
            .border(
                if (alert) 2.dp else 1.dp,
                if (alert) Danger else OutlineSoft,
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = message,
            color = if (alert) TextPrimary else TextSecondary,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun AddressRow(
    candidate: NetworkInterfaceLister.Candidate,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ChoiceRow(
        icon = when {
            candidate.isWildcard -> Icons.Rounded.SettingsEthernet
            candidate.isWifi -> Icons.Rounded.Wifi
            else -> Icons.Rounded.Router
        },
        title = candidate.address,
        titleFont = FontFamily.Monospace,
        subtitle = candidate.label,
        selected = selected,
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun NetworkModeRow(
    mode: NetworkMode,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ChoiceRow(
        icon = when (mode) {
            NetworkMode.CELLULAR -> Icons.Rounded.SignalCellularAlt
            NetworkMode.WIFI -> Icons.Rounded.Wifi
            NetworkMode.AUTO -> Icons.Rounded.SwapVert
        },
        title = when (mode) {
            NetworkMode.CELLULAR -> "Cellular"
            NetworkMode.WIFI -> "Wi-Fi"
            NetworkMode.AUTO -> "Auto"
        },
        titleFont = FontFamily.Default,
        subtitle = when (mode) {
            NetworkMode.CELLULAR -> "Always mobile data, never Wi-Fi"
            NetworkMode.WIFI -> "Always Wi-Fi, never mobile data"
            NetworkMode.AUTO -> "Whichever network Android is using"
        },
        selected = selected,
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun ChoiceRow(
    icon: ImageVector,
    title: String,
    titleFont: FontFamily,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Accent.copy(alpha = 0.08f) else SurfaceMid)
            .border(
                width = if (selected) 1.dp else 0.dp,
                color = if (selected) Accent else Color.Transparent,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) Accent else TextSecondary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = TextPrimary,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontFamily = titleFont,
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp,
                ),
            )
            Text(
                text = subtitle,
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (selected) Pill(text = "active", color = Accent)
    }
}

@Composable
private fun PortField(
    port: Int,
    label: String,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(port.toString()) }
    LaunchedEffect(port) { text = port.toString() }
    // Only a valid number is saved, so whenever the text is not one, say which
    // port is really in effect instead of letting the field imply otherwise.
    val invalid = text.toIntOrNull() !in 1..65535

    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            text = v.filter { it.isDigit() }.take(5)
            text.toIntOrNull()?.takeIf { it in 1..65535 }?.let(onChange)
        },
        label = { Text(label) },
        isError = invalid,
        supportingText = if (invalid) {
            { Text("Must be 1 to 65535. Still using $port.") }
        } else null,
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            color = TextPrimary,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Accent,
            unfocusedBorderColor = OutlineStrong,
            disabledBorderColor = OutlineSoft,
            errorBorderColor = Danger,
            errorLabelColor = Danger,
            errorCursorColor = Danger,
            errorSupportingTextColor = Danger,
            errorTextColor = TextPrimary,
            focusedLabelColor = Accent,
            unfocusedLabelColor = TextSecondary,
            cursorColor = Accent,
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
            disabledTextColor = TextMuted,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}
