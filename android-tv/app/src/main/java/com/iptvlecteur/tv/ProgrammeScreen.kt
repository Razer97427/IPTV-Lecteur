package com.iptvlecteur.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Programme d'une chaîne : replay des émissions passées, rappel et enregistrement des suivantes. */
@Composable
fun ProgrammeScreen(api: Xtream, ch: Item, onLive: () -> Unit, onReplay: (Programme) -> Unit) {
    val ctx = LocalContext.current
    var list by remember { mutableStateOf<List<Programme>?>(null) }
    var err by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf<Programme?>(null) }
    var msg by remember { mutableStateOf("") }
    LaunchedEffect(ch.id) { val g = GuideCache.next(api, ch)
        try {
            val l = api.fullEpg(ch.id); val now = System.currentTimeMillis() / 1000
            // le passé vient toujours du fournisseur : c'est lui qui fournit le replay
            list = if (Prefs.guideHomeFirst && g.isNotEmpty()) fillGaps(l.filter { it.stop <= now }, fillGaps(g, l.filter { it.stop > now })) else fillGaps(l, g)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (g.isNotEmpty()) list = g else err = e.message ?: "Programme indisponible" } }
    var single by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { single = try { api.account().max == 1 } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false } }
    LaunchedEffect(msg) { if (msg.isNotEmpty()) { delay(5000); msg = "" } }
    val now = System.currentTimeMillis() / 1000
    val l = list.orEmpty()
    val cur = remember(list) { l.indexOfFirst { it.stop > now }.let { if (it < 0) (l.size - 1).coerceAtLeast(0) else it } }
    val st = rememberLazyListState()
    val f = remember { FocusRequester() }
    LaunchedEffect(l.isNotEmpty()) { if (l.isNotEmpty()) { st.scrollToItem((cur - 1).coerceAtLeast(0)); delay(80); runCatching { f.requestFocus() } } }
    val hour = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
    val day = remember { SimpleDateFormat("EEEE d MMMM", Locale.FRANCE) }
    // le serveur ne marque les émissions « replay » qu'un jour plus tard, alors qu'elles sont déjà disponibles
    fun replay(p: Programme) = ch.archive > 0 && p.raw.isNotEmpty() && p.stop <= now && (p.archive || p.start > now - ch.archive * 86_400L)
    fun d(p: Programme) = day.format(Date(p.start * 1000)).replaceFirstChar { it.uppercase() }

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            AsyncImage(model = ch.icon, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.size(80.dp, 48.dp))
            Column(Modifier.weight(1f)) {
                Text(ch.name, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(msg.ifEmpty { if (ch.archive > 0) "Replay sur ${ch.archive} jour" + (if (ch.archive > 1) "s" else "") else "Pas de replay sur cette chaîne" }, color = if (msg.isEmpty()) Muted else Color(0xFF9BE8A8), fontSize = 14.sp)
            }
            Pill("▶  Regarder en direct", list != null && l.isEmpty(), onLive)
        }
        if (list == null || l.isEmpty()) Text(err.ifEmpty { if (list == null) "Chargement du programme…" else "Aucun programme pour cette chaîne." }, color = Muted)
        LazyColumn(state = st, contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
            items(l.size, key = { l[it].start }) { i ->
                val p = l[i]
                Column {
                    if (i == 0 || d(l[i - 1]) != d(p)) Text(d(p), color = Soft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 6.dp))
                    val on = p.start <= now && p.stop > now
                    val s = RoundedCornerShape(10.dp)
                    Row((if (i == cur) Modifier.focusRequester(f) else Modifier).fillMaxWidth().background(if (on) Chosen else Panel, s).tvFocus(s, zoom = 1.01f) { menu = p }.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(hour.format(Date(p.start * 1000)), color = Color.White, fontSize = 15.sp, modifier = Modifier.width(52.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.title, color = if (p.stop > now || replay(p)) Color.White else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.desc.isNotEmpty()) Text(p.desc, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val plan = Plans.of(ch, p)
                        val tag = when { plan?.rec == true -> "⏺ Programmé"; plan != null -> "🔔 Rappel"; on && Downloads.recs.any { it.state == "recording" && it.title == Plans.recTitle(p.title, ch) } -> "⏺ En cours"; on -> "En cours"; replay(p) -> "↺ Replay"; else -> "" }
                        if (tag.isNotEmpty()) IconText(tag, Soft, 13)
                    }
                }
            }
        }
    }
    menu?.let { p ->
        val on = p.start <= now && p.stop > now
        val plan = Plans.of(ch, p)
        val acts = buildList {
            if (on) {
                add(Act("▶  Regarder en direct", onLive))
                if (ch.archive > 0 && p.raw.isNotEmpty()) add(Act("↺  Reprendre depuis le début") { onReplay(p) })
            }
            if (replay(p)) {
                add(Act("▶  Regarder le replay") { onReplay(p) })
                add(Act("⬇  Télécharger le replay") { Downloads.start("${p.title} · ${cleanTitle(ch.name)}", api.replayUrl(ch, p, ts = true), ch.icon, "ts"); msg = "Ajouté dans Hors-ligne." })
            }
            if (p.stop > now) {
                if (plan != null) add(Act(if (plan.rec) "✕  Annuler l'enregistrement" else "✕  Annuler le rappel") { Plans.remove(ctx, plan.id); msg = "Annulé." })
                else {
                    if (!on) add(Act("🔔  Me le rappeler") { Plans.add(ctx, ch, p, false); msg = "Rappel programmé une minute avant." })
                    if (on && Downloads.recs.any { it.state == "recording" && it.title == Plans.recTitle(p.title, ch) }) add(Act("⏺  Enregistrement en cours") {})
                    else add(Act(if (on) "⏺  Enregistrer jusqu'à la fin" else "⏺  Enregistrer") { Plans.add(ctx, ch, p, true); msg = if (on) "Enregistrement lancé : voir Hors-ligne." else "Enregistrement programmé. Laisse la télé allumée : en veille, Android coupe le réseau." })
                }
            }
            if (isEmpty()) add(Act("Fermer") {})
        }
        MenuBox(p.title, "${hour.format(Date(p.start * 1000))} – ${hour.format(Date(p.stop * 1000))}" + (if (single && p.stop > now) "\nTon abonnement n'a qu'une connexion : ne regarde rien d'autre pendant un enregistrement." else "") + if (p.desc.isNotEmpty()) "\n${p.desc}" else "", acts) { menu = null }
    }
}
