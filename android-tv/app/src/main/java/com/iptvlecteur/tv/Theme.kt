@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.iptvlecteur.tv

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Style « Cinéma » : fond neutre, une seule surface claire à la fois, celle qui est sélectionnée.
internal val Ground = Color(0xFF0B0B0D)
internal val Sheet = Color(0xFF1B1B1F)
internal val Panel = Color(0xFF1A1A1D)
/** Choix actif, quand il n'est pas sélectionné. */
internal val Chosen = Color(0xFF3A3A40)
internal val Accent = Color(0xFFF4F4F5)
internal val Soft = Color(0xFFD4D4D8)
internal val Muted = Color(0xFFA1A1AA)
internal val Track = Color(0x40FFFFFF)
internal val Ink = Color(0xFF111113)

/** Signes placés en tête des libellés, dessinés avec de vraies icônes. */
private val GLYPHS: Map<String, ImageVector> = mapOf(
    "▶" to Icons.Rounded.PlayArrow, "↺" to Icons.Rounded.Replay, "↻" to Icons.Rounded.Refresh, "🔄" to Icons.Rounded.SystemUpdateAlt,
    "★" to Icons.Rounded.Favorite, "☆" to Icons.Rounded.FavoriteBorder, "🕒" to Icons.Rounded.Schedule, "✓" to Icons.Rounded.Check,
    "✕" to Icons.Rounded.Close, "⬇" to Icons.Rounded.Download, "🎞" to Icons.Rounded.Theaters, "🔍" to Icons.Rounded.Search,
    "⇅" to Icons.Rounded.SwapVert, "☰" to Icons.Rounded.FilterList, "📱" to Icons.Rounded.PhoneAndroid, "📌" to Icons.Rounded.PushPin,
    "🗓" to Icons.Rounded.CalendarMonth, "🔔" to Icons.Rounded.NotificationsNone, "⏺" to Icons.Rounded.FiberManualRecord,
    "⏸" to Icons.Rounded.Pause, "■" to Icons.Rounded.Stop, "⌫" to Icons.AutoMirrored.Rounded.Backspace,
)

/** Texte précédé, s'il commence par un signe connu, de l'icône correspondante. */
@Composable
fun IconText(label: String, color: Color, size: Int = 14, weight: FontWeight = FontWeight.Medium, m: Modifier = Modifier) {
    val key = GLYPHS.keys.firstOrNull { label.startsWith(it) }
    val text = if (key == null) label else label.removePrefix(key).trim()
    Row(m, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (key != null) Icon(GLYPHS.getValue(key), contentDescription = null, tint = color, modifier = Modifier.size((size + 4).dp))
        if (text.isNotEmpty()) Text(text, color = color, fontSize = size.sp, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Bouton : discret au repos, blanc quand il est sélectionné. on : choix actif. */
@Composable
fun Btn(label: String, m: Modifier = Modifier, on: Boolean = false, size: Int = 14, fill: Boolean = false, pad: Dp = 16.dp, onFocused: (() -> Unit)? = null, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
    var f by remember { mutableStateOf(false) }
    val s = RoundedCornerShape(8.dp)
    Box(m.onFocusChanged { f = it.isFocused }.tvFocus(s, onFocused, zoom = if (fill) 1f else 1.04f, onLongClick = onLong, ring = false, onClick = onClick)
        .background(if (f) Accent else if (on) Chosen else Color(0x1FFFFFFF)).padding(horizontal = pad, vertical = 9.dp), contentAlignment = if (fill) Alignment.CenterStart else Alignment.Center) {
        IconText(label, if (f) Ink else Color.White, size)
    }
}

/** Titre d'écran. */
@Composable
fun ScreenTitle(t: String, m: Modifier = Modifier) = Text(t, m, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)

/** Image de fond plein écran, assombrie à gauche et en bas pour que le texte reste lisible. */
@Composable
fun Backdrop(url: String, veil: Float = 0f) {
    Box(Modifier.fillMaxSize().background(Ground)) {
        androidx.compose.animation.Crossfade(url, animationSpec = tween(450), label = "fond") { u ->
            if (u.startsWith("http")) coil3.compose.AsyncImage(model = u, contentDescription = null, contentScale = androidx.compose.ui.layout.ContentScale.Crop, alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
            else Box(Modifier.fillMaxSize())
        }
        if (veil > 0) Box(Modifier.fillMaxSize().background(Ground.copy(alpha = veil)))
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Ground.copy(alpha = .94f), .4f to Ground.copy(alpha = .76f), .7f to Ground.copy(alpha = .3f), 1f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.25f to Color.Transparent, .62f to Ground.copy(alpha = .88f), 1f to Ground)))
    }
}

/** Défilement : l'élément sélectionné se cale toujours au même endroit (lead : distance au bord). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
class PinSpec(private val lead: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = offset - lead
}

internal val RAIL = 64.dp

private fun railIcon(k: Kind) = when (k) {
    Kind.HOME -> Icons.Rounded.Home; Kind.VOD -> Icons.Rounded.Movie; Kind.SERIES -> Icons.Rounded.VideoLibrary; Kind.LIVE -> Icons.Rounded.LiveTv
    Kind.GUIDE -> Icons.Rounded.CalendarMonth; Kind.FAVS -> Icons.Rounded.FavoriteBorder; Kind.SEARCH -> Icons.Rounded.Search
    Kind.DOWNLOADS -> Icons.Rounded.Download; Kind.SETTINGS -> Icons.Rounded.Settings
}

/** Menu de gauche : des icônes seules ; les noms apparaissent quand on y entre. */
@Composable
fun Rail(tab: Kind, update: Boolean, setTab: (Kind) -> Unit, onProfiles: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val w by animateDpAsState(if (open) 220.dp else RAIL, tween(180), label = "menu")
    val here = remember { FocusRequester() }
    if (open) Box(Modifier.width(420.dp).fillMaxHeight().background(Brush.horizontalGradient(0f to Ground, .55f to Ground.copy(alpha = .98f), 1f to Color.Transparent)))
    // on entre toujours sur l'onglet affiché, pas sur celui qui se trouve en face
    Column(Modifier.width(w).fillMaxHeight().clipToBounds().onFocusChanged { open = it.hasFocus }.focusProperties { enter = { here } }.focusGroup().padding(horizontal = 10.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        androidx.compose.foundation.Image(painterResource(R.drawable.logo), contentDescription = "IPTV Lecteur", modifier = Modifier.padding(start = 4.dp).size(36.dp).clip(RoundedCornerShape(8.dp)))
        Spacer(Modifier.weight(1f))
        Kind.entries.forEach { k -> RailRow(k.label, tab == k, open, if (tab == k) Modifier.focusRequester(here) else Modifier, { setTab(k) }) { c -> 
            Box {
                Icon(railIcon(k), contentDescription = k.label, tint = c, modifier = Modifier.size(22.dp))
                if (k == Kind.SETTINGS && update) Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(Color(0xFFFF6B5E), CircleShape))
            }
        } }
        Spacer(Modifier.weight(1f))
        val name = Profiles.active?.name ?: "Profils"
        RailRow(name, false, open, Modifier, onProfiles) { _ -> Box(Modifier.size(24.dp).background(Chosen, CircleShape), contentAlignment = Alignment.Center) { Text(name.take(1).uppercase(), color = Color.White, fontSize = 12.sp, lineHeight = 12.sp, fontWeight = FontWeight.SemiBold) } }
    }
}

@Composable
private fun RailRow(label: String, on: Boolean, open: Boolean, m: Modifier, onClick: () -> Unit, icon: @Composable (Color) -> Unit) {
    var f by remember { mutableStateOf(false) }
    val c = if (f) Ink else if (on) Color.White else Color(0xFF8E8E96)
    Row(m.fillMaxWidth().height(38.dp).onFocusChanged { f = it.isFocused }.tvFocus(RoundedCornerShape(8.dp), zoom = 1f, ring = false, onClick = onClick).background(if (f) Accent else Color.Transparent).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { icon(c) }
        if (open) Text(label, color = c, fontSize = 15.sp, fontWeight = if (on || f) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
    }
}
