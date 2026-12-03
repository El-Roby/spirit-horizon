package net.prototux.aare.ui.car

import android.text.format.DateFormat
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Thunderstorm
import androidx.compose.material.icons.rounded.Umbrella
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import net.prototux.aare.R
import net.prototux.aare.car.NextEvent
import net.prototux.aare.car.Weather

/** WMO weather codes (Open-Meteo) to an icon. */
private fun weatherIcon(w: Weather): ImageVector = iconFor(w.code, w.day)

/** AARE Spirit : même correspondance, pour les prévisions horaires. */
private fun iconFor(code: Int, day: Boolean): ImageVector = when (code) {
    0, 1 -> if (day) Icons.Rounded.WbSunny else Icons.Rounded.NightsStay
    in 51..67, in 80..82 -> Icons.Rounded.Umbrella
    in 71..77, 85, 86 -> Icons.Rounded.AcUnit
    in 95..99 -> Icons.Rounded.Thunderstorm
    else -> Icons.Rounded.Cloud
}

/** The temperature and sky, next to the clock like Android Auto's. */
@Composable
internal fun WeatherChip(weather: Weather?) {
    val w = weather ?: return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(weatherIcon(w), null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
        Text("${w.temperature}${w.unit}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Weather in the dashboard slot, Home Assistant style (AARE Spirit): sky, temperature, today's min / max, next hours. */
@Composable
internal fun WeatherCard(weather: Weather) {
    val condition = when (weather.code) {
        0, 1 -> R.string.horizon_weather_clear
        2, 3 -> R.string.horizon_weather_cloudy
        45, 48 -> R.string.horizon_weather_fog
        in 51..67, in 80..82 -> R.string.horizon_weather_rain
        in 71..77, 85, 86 -> R.string.horizon_weather_snow
        in 95..99 -> R.string.horizon_weather_storm
        else -> R.string.horizon_weather_label
    }
    val muted = Color(0xFF9DB7CC)
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF132A47))) {
        val compact = maxHeight < 120.dp
        WeatherSky(weather.code, weather.day, Modifier.matchParentSize())
        Column(
            Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = if (compact) 6.dp else 12.dp),
            verticalArrangement = if (compact) Arrangement.Center else Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(weatherIcon(weather), null, tint = Color(0xFF9FE1CB), modifier = Modifier.size(if (compact) 30.dp else 44.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("${weather.temperature}${weather.unit}", color = Color.White,
                        fontSize = if (compact) 24.sp else 34.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(stringResource(condition), color = Color(0xFFDBE8FF), style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (weather.max != null && weather.min != null) Column(horizontalAlignment = Alignment.End) {
                    Text("↑ ${weather.max}${weather.unit}", color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    Text("↓ ${weather.min}${weather.unit}", color = muted, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                }
            }
            if (!compact && weather.hours.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    weather.hours.forEach { h ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${h.hour} h", color = muted, style = MaterialTheme.typography.labelMedium)
                            Icon(iconFor(h.code, h.hour in 7..18), null, tint = Color(0xFFDEEBFF), modifier = Modifier.size(22.dp))
                            Text("${h.temperature}${weather.unit}", color = Color.White, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

/** The next calendar event, with a shortcut to navigate to its place. */
@Composable
internal fun CalendarCard(event: NextEvent, onNavigate: (String) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val time = if (event.allDay) stringResource(R.string.dash_event_today) else DateFormat.getTimeFormat(context).format(event.startMs)
    Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Event, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Text(time, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(6.dp))
        Text(event.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (event.location.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.secondaryContainer)
                    .clickable { onNavigate(event.location) }.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Navigation, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(event.location, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Built-in wallpapers: soft gradients that keep the cards readable by day and by night. */
private val WALLPAPERS = mapOf(
    "dusk" to listOf(Color(0xFF2B1B3D), Color(0xFF6B3A5B), Color(0xFFC2735A)),
    "forest" to listOf(Color(0xFF0F2A1D), Color(0xFF1F4D36), Color(0xFF4F7A4A)),
    "ocean" to listOf(Color(0xFF071E3D), Color(0xFF1F4E79), Color(0xFF3E8DB8)),
)
val WALLPAPER_NAMES = WALLPAPERS.keys.toList()

/** The dashboard's wallpaper, filling [modifier]; nothing for "none". */
@Composable
internal fun Wallpaper(ui: CarUiState, modifier: Modifier) {
    val image = ui.wallpaperImage
    when {
        ui.wallpaper == net.prototux.aare.Settings.WALLPAPER_CUSTOM && image != null ->
            Image(image.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
        else -> WALLPAPERS[ui.wallpaper]?.let { colors -> Box(modifier.background(Brush.linearGradient(colors))) }
    }
}

/** The latest message, for the third card of very wide dashboards. */
@Composable
internal fun LatestNotification(n: CarNotice, driving: Boolean) {
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Notifications, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.dash_latest_label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(6.dp))
        Text(n.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (driving) stringResource(R.string.notif_new_message_placeholder) else n.text, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}
