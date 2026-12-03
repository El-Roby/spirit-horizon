package net.prototux.aare.ui.car

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.delay
import net.prototux.aare.R
import net.prototux.aare.car.CarData
import net.prototux.aare.notify.CarNotificationListener

/**
 * AARE Spirit (barre Spirit) : la barre du bas dans le style des tuiles. Bande bleu nuit à liseré
 * turquoise, boutons arrondis, Spirit avec le pony illuminé, WhatsApp avec un badge, et à droite
 * la batterie de la voiture, l'autonomie, la température et l'heure.
 */
internal object SpiritBar {
    val Night = Color(0xFF081326)
    val Tile = Color(0xFF14303F)
    val Edge = Color(0xFF2A5A63)
    val Turquoise = Color(0xFF5DE0D2)
    val Green = Color(0xFF7EE2A0)
    val Muted = Color(0xFF9DB7CC)
    val Badge = Color(0xFFE07A2E)
    val Shape = RoundedCornerShape(16.dp)
    val ButtonShape = RoundedCornerShape(12.dp)
    /** Un peu sous les 76 dp d'AARE : six boutons et l'état tiennent sur la largeur du SYNC en portrait. */
    val ButtonSize = 66.dp
    const val WHATSAPP = "com.whatsapp"
    const val WHATSAPP_BUSINESS = "com.whatsapp.w4b"
}

/** WhatsApp (ou WhatsApp Business) parmi les applis de messagerie que la voiture peut ouvrir. */
internal fun CarUiState.whatsApp(): CarAppEntry? =
    apps.firstOrNull { it.kind == CarAppKind.MESSAGING && it.packageName == SpiritBar.WHATSAPP }
        ?: apps.firstOrNull { it.kind == CarAppKind.MESSAGING && it.packageName == SpiritBar.WHATSAPP_BUSINESS }

/** Bouton de la barre : tuile arrondie, l'icône de l'appli (ou [content]), sélection en turquoise. */
@Composable
internal fun SpiritBarTile(selected: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    @OptIn(ExperimentalFoundationApi::class)
    Box(
        Modifier.size(SpiritBar.ButtonSize).clip(SpiritBar.ButtonShape)
            .background(if (selected) SpiritBar.Edge else SpiritBar.Tile)
            .then(if (selected) Modifier.border(1.5.dp, SpiritBar.Turquoise, SpiritBar.ButtonShape) else Modifier)
            .carFocusHighlight(SpiritBar.ButtonShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Une appli dans la barre ; Spirit Horizon prend le pony illuminé. */
@Composable
internal fun SpiritBarApp(app: CarAppEntry?, fallback: androidx.compose.ui.graphics.vector.ImageVector, selected: Boolean, tint: Color = Color.White,
                          badge: Int = 0, onClick: () -> Unit) {
    Box {
        SpiritBarTile(selected, onClick) {
            val icon = app?.icon
            when {
                app?.packageName == SPIRIT_PACKAGE && app.kind == CarAppKind.NAVIGATION ->
                    Image(painterResource(R.drawable.spirit_pony), app?.label, Modifier.width(46.dp).padding(2.dp), contentScale = ContentScale.Fit)
                icon != null ->
                    Image(icon.asImageBitmap(), app?.label, Modifier.size(40.dp).clip(SpiritBar.ButtonShape))
                else -> Icon(fallback, app?.label, tint = tint, modifier = Modifier.size(30.dp))
            }
        }
        if (badge > 0) Box(
            Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-4).dp).clip(CircleShape).background(SpiritBar.Badge).padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center,
        ) { Text(if (badge > 9) "9+" else badge.toString(), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
    }
}

/**
 * WhatsApp avec le nombre de conversations non lues (ses notifications en cours). Thor audit 1 : la
 * place est réservée même si AARE ne le liste pas comme messagerie ; il ouvre alors les notifications.
 */
@Composable
internal fun SpiritBarWhatsApp(state: CarUiState, actions: CarActions) {
    val listed = state.whatsApp()
    val context = LocalContext.current
    val installed = remember {
        listOf(SpiritBar.WHATSAPP, SpiritBar.WHATSAPP_BUSINESS).firstOrNull { p ->
            runCatching { context.packageManager.getApplicationInfo(p, 0) }.isSuccess
        }
    }
    val pkg = listed?.packageName ?: installed
    val fallback = remember(installed) {
        installed?.let { p ->
            val icon = runCatching { context.packageManager.getApplicationIcon(p).toBitmap(96, 96) }.getOrNull()
            CarAppEntry("spirit-whatsapp", p, "WhatsApp", icon, CarAppKind.MESSAGING)
        }
    }
    val app = listed ?: fallback
    val changes by CarNotificationListener.changes.collectAsState()
    val unread = remember(changes, pkg) {
        pkg?.let { CarNotificationListener.instance?.conversations(it)?.size } ?: 0
    }
    if (app == null) return
    SpiritBarApp(app, Icons.Rounded.Apps, listed != null && state.screen == CarScreen.App(listed.id), badge = unread) {
        if (listed != null) actions.openApp(listed)
        else state.apps.firstOrNull { it.kind == CarAppKind.NOTIFICATIONS }?.let(actions::openApp) ?: actions.openLauncher()
    }
}

/** Menu (grille d'applis, ou accueil hors du tableau de bord) ; un appui long ouvre les réglages. */
@Composable
internal fun SpiritBarMenu(state: CarUiState, actions: CarActions) {
    val settings = state.apps.firstOrNull { it.kind == CarAppKind.SETTINGS }
    val home = state.screen != CarScreen.Dashboard
    SpiritBarTile(false, onClick = { if (home) actions.goHome() else actions.openLauncher() },
        onLongClick = settings?.let { s -> { actions.openApp(s) } }) {
        Icon(if (home) Icons.Rounded.Home else Icons.Rounded.Apps,
            stringResource(if (home) R.string.dash_menu_home else R.string.dash_menu_apps), tint = Color.White,
            modifier = Modifier.size(30.dp))
    }
}

/** Thor audit 1 : « 84 % · 284 km » en gros, « 7° · 14:35 » dessous, lisibles d'un coup d'œil. */
@Composable
internal fun SpiritBarStatus(state: CarUiState) {
    val car by CarData.state.collectAsState()
    val fuel = car.fuel?.value
    val status = buildAnnotatedString {
        fuel?.levelPercent?.let {
            withStyle(SpanStyle(color = if (fuel?.low == true) SpiritBar.Badge else SpiritBar.Turquoise)) { append("$it %") }
        }
        fuel?.rangeKm?.let {
            if (length > 0) append(" · ")
            append("$it km")
        }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(60_000 - now % 60_000 + 50) } }
    val time = android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(now))
    Column(horizontalAlignment = Alignment.End) {
        if (status.isNotEmpty()) Text(status, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(listOfNotNull(state.weather?.let { "${it.temperature}${it.unit}" }, time).joinToString(" · "),
            color = SpiritBar.Muted, fontSize = 13.sp, maxLines = 1)
    }
}
