package io.github.oruviyex18.andmtproto.ui

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.oruviyex18.andmtproto.CfFailureReason
import io.github.oruviyex18.andmtproto.CfRoute
import io.github.oruviyex18.andmtproto.CfTrouble
import io.github.oruviyex18.andmtproto.ProxySettings
import io.github.oruviyex18.andmtproto.ProxyStatus
import io.github.oruviyex18.andmtproto.R
import io.github.oruviyex18.andmtproto.cfTrouble

/** What the big control and the status line show. */
internal enum class ProxyState(@StringRes val label: Int) {
    STOPPED(R.string.status_stopped),
    STARTING(R.string.notif_starting),
    RUNNING(R.string.status_running),
}

internal val ProxyStatus.state
    get() = when {
        !running -> ProxyState.STOPPED
        listening -> ProxyState.RUNNING
        else -> ProxyState.STARTING
    }

/**
 * The big start / stop control. Its shape morphs from a circle (stopped, running)
 * to a rounded square while the core prepares, so the three states differ by
 * shape and colour, not by colour alone.
 */
@Composable
internal fun ConnectControl(state: ProxyState, onClick: () -> Unit) {
    val good = StateColors.good
    val container by animateColorAsState(
        when (state) {
            ProxyState.STOPPED -> MaterialTheme.colorScheme.surfaceVariant
            ProxyState.STARTING -> MaterialTheme.colorScheme.primaryContainer
            ProxyState.RUNNING -> good
        }, label = "container",
    )
    val iconColor by animateColorAsState(
        when (state) {
            ProxyState.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
            ProxyState.STARTING -> MaterialTheme.colorScheme.onPrimaryContainer
            ProxyState.RUNNING -> StateColors.onGood
        }, label = "icon",
    )
    val corner by animateIntAsState(if (state == ProxyState.STARTING) 30 else 50, label = "corner")
    val description = stringResource(R.string.connect_control)
    val stateText = stringResource(state.label)
    Box(Modifier.padding(top = 16.dp).size(176.dp), contentAlignment = Alignment.Center) {
        if (state == ProxyState.RUNNING) {
            Surface(Modifier.size(176.dp), shape = RoundedCornerShape(50), color = StateColors.goodContainer) {}
        }
        if (state == ProxyState.STARTING) {
            CircularProgressIndicator(Modifier.size(168.dp), strokeWidth = 4.dp)
        }
        Surface(
            onClick = onClick,
            modifier = Modifier
                .size(148.dp)
                .semantics {
                    contentDescription = description
                    stateDescription = stateText
                    role = Role.Button
                },
            shape = RoundedCornerShape(corner),
            color = container,
            border = if (state == ProxyState.STOPPED) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            } else null,
        ) {
            Box(contentAlignment = Alignment.Center) { PowerIcon(iconColor) }
        }
    }
}

/** The power symbol: an open circle with a bar, drawn so no icon library is needed. */
@Composable
private fun PowerIcon(color: Color) {
    Canvas(Modifier.size(56.dp)) {
        val stroke = size.minDimension * 0.09f
        val inset = size.minDimension * 0.15f
        drawArc(
            color, startAngle = -60f, sweepAngle = 300f, useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(size.width - 2 * inset, size.height - 2 * inset),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
        drawLine(
            color, Offset(size.width / 2, size.height * 0.08f), Offset(size.width / 2, size.height * 0.5f),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
    }
}

@Composable
internal fun StatusLine(status: ProxyStatus, address: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            stringResource(status.state.label),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (status.state == ProxyState.RUNNING) StateColors.good else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            if (status.state == ProxyState.STOPPED) stringResource(R.string.tap_to_start) else address,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * "CF: TLS with the bypass · chosen automatically": how the core reaches the CF
 * proxy now ([saved] is updated when "Choose automatically" switches).
 */
@Composable
internal fun CfConnectionLine(saved: ProxySettings) {
    if (!saved.cfproxy) return
    val way = stringResource(cfTransportName(saved.cfTransport))
    Text(
        if (saved.cfAuto) stringResource(R.string.cf_line_auto, way) else stringResource(R.string.cf_line_fixed, way),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * "Cloudflare doesn't answer: the connection keeps being cut off…": shown while
 * recent CF proxy or own-Worker attempts mostly fail ([cfTrouble]), so the user
 * knows why media or some chats load slowly.
 */
@Composable
internal fun CfTroubleLine(status: ProxyStatus) {
    val trouble = cfTrouble(status.cfRecent, status.workerTrouble) ?: return
    val reason = stringResource(cfReasonText(trouble))
    Text(
        stringResource(
            if (trouble.route == CfRoute.WORKER) R.string.cf_trouble_worker else R.string.cf_trouble_cf, reason,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
    )
}

private fun cfReasonText(trouble: CfTrouble): Int = when (trouble.reason) {
    CfFailureReason.TIMEOUT -> R.string.cf_reason_timeout
    CfFailureReason.RESET -> R.string.cf_reason_reset
    CfFailureReason.TLS -> R.string.cf_reason_tls
    // A Worker's own domain that doesn't resolve is almost always a typo.
    CfFailureReason.DNS -> if (trouble.route == CfRoute.WORKER) R.string.cf_reason_worker_dns else R.string.cf_reason_dns
    CfFailureReason.REFUSED -> R.string.cf_reason_refused
    CfFailureReason.LIMIT -> R.string.cf_reason_limit
    CfFailureReason.FORBIDDEN -> R.string.cf_reason_forbidden
    CfFailureReason.SERVER_ERROR -> R.string.cf_reason_server_error
    CfFailureReason.HTTP -> R.string.cf_reason_http
    CfFailureReason.NETWORK -> R.string.cf_reason_network
    CfFailureReason.WORKER_CLOSED -> R.string.cf_reason_worker_closed
    CfFailureReason.OTHER -> R.string.cf_reason_other
}

/** Where connections went since start: straight to Telegram, or through Cloudflare. */
@Composable
internal fun RouteChips(status: ProxyStatus) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RouteChip(
            stringResource(R.string.route_ws, status.ws), active = status.ws > 0,
            container = StateColors.goodContainer, content = StateColors.onGoodContainer,
        )
        RouteChip(
            stringResource(R.string.route_cf, status.cf), active = status.cf > 0,
            container = MaterialTheme.colorScheme.secondaryContainer,
            content = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/**
 * "DC2 · WebSocket", "DC5 · CF", "DC1 · fails": how Telegram reached each data
 * center in the last 10 minutes ([ProxyStatus.dcs]). Through the shared CF proxy,
 * DC 1, 3 and 5 often fail while 2 and 4 work, so photos from some chats don't
 * load; a failing one adds a line pointing to the user's own CF Worker.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DcChips(status: ProxyStatus, ownWorker: Boolean) {
    if (status.dcs.isEmpty()) return
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            status.dcs.forEach { (dc, s) ->
                val way = stringResource(dcWayName(s.way))
                val (container, content) = when (s.way) {
                    null -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                    DC_WS -> StateColors.goodContainer to StateColors.onGoodContainer
                    else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                }
                Surface(shape = RoundedCornerShape(8.dp), color = container, contentColor = content) {
                    Text(
                        stringResource(R.string.dc_chip, dc, way),
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        val failing = status.dcs.filterValues { it.way == null }.keys
        if (failing.isNotEmpty()) {
            Text(
                stringResource(
                    if (ownWorker) R.string.dc_failing_worker else R.string.dc_failing,
                    failing.joinToString(", "),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!ownWorker) {
                val context = LocalContext.current
                val guide = stringResource(R.string.cf_worker_guide_url)
                TextButton(onClick = { context.openUrl(guide) }) { Text(stringResource(R.string.cf_worker_guide)) }
            }
        }
    }
}

private const val DC_WS = "ws"

@StringRes
private fun dcWayName(way: String?): Int = when (way) {
    null -> R.string.dc_way_fails
    DC_WS -> R.string.dc_way_ws
    "worker" -> R.string.dc_way_worker
    "tcp" -> R.string.dc_way_tcp
    else -> R.string.dc_way_cf
}

@Composable
private fun RouteChip(label: String, active: Boolean, container: Color, content: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (active) container else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (active) content else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun StatTiles(status: ProxyStatus) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatTile(status.active.toString(), stringResource(R.string.stat_active), Modifier.weight(1f))
        StatTile(status.lastHour.toString(), stringResource(R.string.stat_last_hour), Modifier.weight(1f))
        StatTile(
            "↓ " + Formatter.formatShortFileSize(context, status.bytesDown),
            stringResource(R.string.stat_traffic, Formatter.formatShortFileSize(context, status.bytesUp)),
            Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatTile(value: String, label: String, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(vertical = 10.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
