package net.prototux.aare.ui.car

/*
 * AARE Spirit — tuiles Spirit Horizon du tableau de bord (maquette 2).
 *  - SpiritCard : la voiture (photo), batterie % et autonomie lues dans la voiture (CarData),
 *    barre d'autonomie façon combiné Mach-E avec repères 15 % et « à l'arrivée ».
 *  - SpiritNextCard : prochaine étape du trajet que Spirit Horizon envoie (Trip) : nom, distance,
 *    heure d'arrivée, % estimé à l'arrivée, prochaine consigne. Sans trajet : « Planifier ».
 * Fork personnel de Roby (GPL v3, comme AARE).
 */

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.EvStation
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.car.app.model.Distance
import net.prototux.aare.R
import net.prototux.aare.car.CarData
import net.prototux.aare.ui.theme.LocalCarDimens
import fr.spirit.horizon.live.RechargeNetwork
import java.text.DateFormat
import java.util.Date

/** Le paquet de Spirit Horizon : ses trajets alimentent les tuiles, un appui l'ouvre. */
internal const val SPIRIT_PACKAGE = net.prototux.aare.BuildConfig.APPLICATION_ID

private val Amber = Color(0xFFFFC14D)
private val AmberLow = Color(0xFFE07A2E)
private val Track = Color(0xFF263455)
private val Ink = Color(0xFF081326)
private val Mint = Color(0xFFC3F9AD)

/** Consommation moyenne retenue par Spirit (≈ 35 km par % de batterie sur la Mach-E SR). */
private const val METERS_PER_PERCENT = 3500.0

@Composable
private fun SpiritBox(modifier: Modifier, onClick: (() -> Unit)?, content: @Composable () -> Unit) {
    val r = LocalCarDimens.current.cardRadius
    Box(
        modifier
            .clip(RoundedCornerShape(r))
            .background(Brush.verticalGradient(listOf(Color(0xFF233955), Ink)))
            .border(1.dp, Color(0x7375D5EE), RoundedCornerShape(r))
            .let { if (onClick != null) it.carFocusHighlight(RoundedCornerShape(r)).clickable(onClick = onClick) else it },
    ) { content() }
}

private fun spiritApp(state: CarUiState): CarAppEntry? = state.apps.firstOrNull { it.packageName == SPIRIT_PACKAGE && it.kind == CarAppKind.NAVIGATION }

/** Distance restante jusqu'à la prochaine étape (m), si Spirit guide. */
private fun remainingMeters(state: CarUiState): Double? {
    if (state.tripPackage != SPIRIT_PACKAGE) return null
    val d = state.trip?.destinationTravelEstimates?.firstOrNull()?.remainingDistance ?: return null
    return metersOf(d)
}

private fun metersOf(d: Distance): Double = when (d.displayUnit) {
    Distance.UNIT_KILOMETERS, Distance.UNIT_KILOMETERS_P1 -> d.displayDistance * 1000
    Distance.UNIT_MILES, Distance.UNIT_MILES_P1 -> d.displayDistance * 1609.34
    Distance.UNIT_FEET -> d.displayDistance * 0.3048
    Distance.UNIT_YARDS -> d.displayDistance * 0.9144
    else -> d.displayDistance
}

private fun distanceText(meters: Double): String = when {
    meters < 1000 -> "${(Math.round(meters / 10) * 10)} m"
    meters < 10000 -> String.format(java.util.Locale.FRANCE, "%.1f km", meters / 1000)
    else -> "${Math.round(meters / 1000)} km"
}

/** La tuile Spirit : photo, %, autonomie, barre façon combiné Mach-E. */
@Composable
internal fun SpiritCard(state: CarUiState, actions: CarActions, modifier: Modifier, compact: Boolean) {
    val car by CarData.state.collectAsState()
    val fuel = car.fuel?.value
    val percent = fuel?.levelPercent
    val range = fuel?.rangeKm
    val arrival = percent?.let { p -> remainingMeters(state)?.let { p - it / METERS_PER_PERCENT } }
    SpiritBox(modifier, onClick = spiritApp(state)?.let { app -> { actions.openApp(app) } }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Spirit", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.Bold)
                Text(if (percent != null) "Batterie via SYNC" else "Batterie en attente",
                    style = MaterialTheme.typography.labelSmall, color = Color(0xFF9DB7CC))
            }
            if (!compact) Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.spirit_detoure), contentDescription = null,
                    contentScale = ContentScale.Fit, modifier = Modifier.weight(1f).fillMaxHeight())
                Column(horizontalAlignment = Alignment.End) {
                    Text(percent?.let { "$it %" } ?: "— %", color = Color(0xFF8EF1FF), fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    if (range != null) Text("$range km", style = MaterialTheme.typography.titleSmall, color = Color.White)
                }
            } else Text(percent?.let { "$it %" + (range?.let { r -> " · $r km" } ?: "") } ?: "— %",
                color = Color(0xFF8EF1FF), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            RangeBar(percent, arrival)
        }
    }
}

/** Barre d'autonomie : remplissage ambre, repère 15 % (réserve) et repère vert « à l'arrivée ». */
@Composable
private fun RangeBar(percent: Int?, arrival: Double?) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(14.dp)) {
        val w = maxWidth
        val p = (percent ?: 0).coerceIn(0, 100) / 100f
        val low = arrival != null && arrival < 15
        Box(Modifier.fillMaxWidth().height(8.dp).align(Alignment.Center).clip(RoundedCornerShape(4.dp)).background(Track))
        Box(Modifier.width(w * p).height(8.dp).align(Alignment.CenterStart).clip(RoundedCornerShape(4.dp))
            .background(Brush.horizontalGradient(if (low) listOf(Color(0xFFB8651E), AmberLow) else listOf(Color(0xFFE39828), Amber))))
        Box(Modifier.offset(x = w * 0.15f).width(2.dp).fillMaxHeight().background(Color(0xFFFF6B6B)))
        if (arrival != null && arrival in 0.0..100.0) {
            Box(Modifier.offset(x = w * (arrival / 100.0).toFloat()).width(3.dp).fillMaxHeight().background(Mint))
        }
    }
}

/**
 * Tuile Recharge sur un fond de station éclairée, avec les trois bornes rapides les plus proches :
 * logo du réseau (ou pictogramme), nom sur
 * 2 lignes, distance · kW, places libres. En guidage, la première ligne est l'arrêt prévu par Spirit.
 */
@Composable
internal fun SpiritNextCard(state: CarUiState, actions: CarActions, modifier: Modifier, compact: Boolean) {
    val car by CarData.state.collectAsState()
    val trip = state.trip?.takeIf { state.tripPackage == SPIRIT_PACKAGE && it.destinations.isNotEmpty() }
    val app = spiritApp(state)
    val muted = Color(0xFF9DB7CC)
    val chargers = state.spiritNearby.take(if (trip != null) 2 else 3)
    SpiritBox(modifier, onClick = app?.let { a -> { actions.openSpiritRecharge(a) } }) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val showSubtitle = !compact && maxHeight >= 210.dp
            Image(
                painterResource(R.drawable.spirit_borne_scene), contentDescription = null,
                modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop,
                alignment = Alignment.CenterStart,
            )
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                0f to Color(0x33081326),
                0.40f to Color(0x71081326),
                1f to Color(0xCD081326),
            )))
            Column(Modifier.fillMaxSize().padding(horizontal = 9.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF103749)),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Bolt, null, tint = Turquoise, modifier = Modifier.size(22.dp))
                    }
                    Column {
                        Text(if (trip != null) "Recharge en trajet" else "Recharge", color = Color.White,
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (showSubtitle) {
                            Text("Bornes rapides CCS", color = muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
                var rows = 0
                if (trip != null) {
                    val dest = trip.destinations.first()
                    val estimate = trip.destinationTravelEstimates.firstOrNull()
                    val meters = estimate?.remainingDistance?.let(::metersOf)
                    val eta = estimate?.arrivalTimeAtDestination?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it.timeSinceEpochMillis)) }
                    val percent = car.fuel?.value?.levelPercent
                    val arrival = if (percent != null && meters != null) percent - meters / METERS_PER_PERCENT else null
                    val name = dest.name?.toString() ?: dest.address?.toString().orEmpty()
                    ChargerRow(name, RechargeNetwork.identify(name),
                        listOfNotNull(meters?.let(::distanceText), eta).joinToString(" · "),
                        arrival?.let { if (it < 0) "—" else "${Math.round(it)} %" } ?: "—",
                        if (arrival != null && arrival < 0) "hors autonomie" else "à l’arrivée",
                        if (arrival != null && arrival < 15) AmberLow else Mint,
                        highlight = true, modifier = Modifier.weight(1f))
                    rows++
                }
                chargers.forEach { c ->
                    ChargerRow(c.name, RechargeNetwork.identify(c.name + " " + c.operator),
                        "≈ " + distanceText(c.km * 1000) + " · " + c.powerKw + " kW",
                        if (c.free != null && c.total != null) "${c.free}/${c.total}" else "—",
                        if (c.free == null) "dispo ?" else if (c.free <= 1) "libre" else "libres",
                        when { c.free == null -> muted; c.free == 0 -> AmberLow; else -> Mint },
                        modifier = Modifier.weight(1f))
                    rows++
                }
                if (rows == 0) Text(if (app != null) "Recherche des bornes proches… Appuie pour planifier dans Spirit." else "Spirit Horizon n'est pas installé",
                    color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 3)
            }
        }
    }
}

private val Turquoise = Color(0xFF5DE0D2)

private fun networkLogo(network: RechargeNetwork?): Int = when (network) {
    RechargeNetwork.IONITY -> R.drawable.logo_ionity
    RechargeNetwork.TESLA -> R.drawable.logo_tesla
    RechargeNetwork.FASTNED -> R.drawable.logo_fastned
    RechargeNetwork.ALLEGO -> R.drawable.logo_allego
    RechargeNetwork.ELECTRA -> R.drawable.logo_electra
    RechargeNetwork.SHELL -> R.drawable.logo_shell
    RechargeNetwork.SIG -> R.drawable.logo_sig
    null -> 0
}

/**
 * Thor audit 1 : une ligne de borne lisible en roulant. Logo (ou pictogramme), nom sur 2 lignes et
 * « ≈ km · kW » dessous ; à droite, en gros, l'info clé (places libres, ou % à l'arrivée en trajet).
 */
@Composable
private fun ChargerRow(name: String, network: RechargeNetwork?, detail: String, value: String, valueLabel: String,
                       valueColor: Color, highlight: Boolean = false, modifier: Modifier = Modifier) {
    val logo = networkLogo(network)
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(Brush.horizontalGradient(
                if (highlight) listOf(Color(0xE6174466), Color(0xF50B2946))
                else listOf(Color(0xD9152742), Color(0xF20A2138)),
            ))
            .border(1.dp, if (highlight) Turquoise.copy(alpha = 0.5f) else Color(0x4668A6CE), RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(if (logo != 0) Color.White else Color(0xFF14303F)),
            contentAlignment = Alignment.Center) {
            when {
                logo != 0 -> Image(painterResource(logo), network?.label, Modifier.fillMaxSize().padding(3.dp), contentScale = ContentScale.Fit)
                else -> Icon(Icons.Rounded.EvStation, network?.label, tint = Turquoise, modifier = Modifier.size(22.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
            if (detail.isNotBlank()) Text(detail, color = Color(0xFF9DB7CC), fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(value, color = valueColor, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, lineHeight = 22.sp)
            Text(valueLabel, color = Color(0xFF9DB7CC), fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun Figure(value: String, label: String, color: Color = Color.White) {
    Column {
        Text(value, color = color, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color(0xFF9DB7CC))
    }
}
