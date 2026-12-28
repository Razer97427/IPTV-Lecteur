package com.iptvlecteur.tv

import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Catalogue d'un onglet, conservé en mémoire entre les écrans. */
class Catalog {
    var items by mutableStateOf<List<Item>>(emptyList())
    var cats by mutableStateOf<List<Category>>(emptyList())
    var cat by mutableStateOf("")
    var loaded by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var focusIndex = 0
    fun visible(): List<Item> = if (cat.isEmpty()) items else items.filter { it.cat == cat }
    fun clear() { items = emptyList(); cats = emptyList(); cat = ""; loaded = false; error = null; focusIndex = 0 }
}

private val Accent = Color(0xFF8B6CFF)
private val Muted = Color(0xFFAAB0C5)
private val Panel = Color(0xFF232942)

/** Bordure visible quand l'élément a le focus de la télécommande. */
@Composable
fun Modifier.tvFocus(shape: RoundedCornerShape = RoundedCornerShape(12.dp), onFocused: (() -> Unit)? = null, onClick: () -> Unit): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused?.invoke() }
        .clip(shape)
        .border(BorderStroke(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent), shape)
        .clickable(onClick = onClick)
        .focusable()
}

@Composable
fun LoginScreen(prefs: SharedPreferences, done: () -> Unit) {
    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().padding(80.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("IPTV Lecteur", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color.White)
        OutlinedTextField(server, { server = it }, label = { Text("Serveur (http://hôte:port)") }, singleLine = true, modifier = Modifier.width(520.dp))
        OutlinedTextField(user, { user = it }, label = { Text("Identifiant") }, singleLine = true, modifier = Modifier.width(520.dp))
        OutlinedTextField(pass, { pass = it }, label = { Text("Mot de passe") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.width(520.dp))
        Box(Modifier.width(520.dp).height(52.dp).background(Accent, RoundedCornerShape(12.dp)).tvFocus(onClick = {
            if (busy) return@tvFocus
            busy = true; msg = "Connexion…"
            scope.launch {
                try {
                    Xtream(server, user, pass).login()
                    prefs.edit().putString("server", server).putString("user", user).putString("pass", pass).apply()
                    done()
                } catch (e: Exception) { msg = e.message ?: "Échec" }
                busy = false
            }
        }), contentAlignment = Alignment.Center) { Text("Se connecter", color = Color.White, fontWeight = FontWeight.SemiBold) }
        Text(msg, color = Color(0xFFFFB4AB))
    }
}

@Composable
fun MainScreen(api: Xtream, tab: Kind, setTab: (Kind) -> Unit, catalogs: Map<Kind, Catalog>, onOpen: (Kind, Item) -> Unit, onLogout: () -> Unit) {
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(200.dp).fillMaxHeight().background(Color(0xFF0C0F1A)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("IPTV Lecteur", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.padding(bottom = 16.dp))
            Kind.entries.forEach { k -> RailItem(k.label, tab == k) { setTab(k) } }
            Spacer(Modifier.weight(1f))
            RailItem("Déconnexion", false, onLogout)
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            key(tab) { Browse(api, tab, catalogs.getValue(tab)) { onOpen(tab, it) } }
        }
    }
}

@Composable
fun RailItem(label: String, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().background(if (on) Panel else Color.Transparent, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(label, color = if (on) Color.White else Muted, fontSize = 16.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun Browse(api: Xtream, kind: Kind, cat: Catalog, onOpen: (Item) -> Unit) {
    LaunchedEffect(kind) {
        if (!cat.loaded) {
            try {
                cat.cats = api.categories(kind)
                cat.items = api.items(kind)
                cat.loaded = true
            } catch (e: Exception) { cat.error = e.message ?: "Erreur" }
        }
    }
    val shown = remember(cat.items, cat.cat) { cat.visible() }
    val grid = rememberLazyGridState(cat.focusIndex)
    val first = remember { FocusRequester() }
    LaunchedEffect(shown.isNotEmpty()) { if (shown.isNotEmpty()) runCatching { first.requestFocus() } }
    var focused by remember { mutableStateOf<Item?>(null) }
    val live = kind == Kind.LIVE

    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(kind.label, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (cat.loaded) "${shown.size} titres" else (cat.error ?: "Chargement du catalogue…"), color = Muted)
        }
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 6.dp)) {
            item(key = "all") { Chip("Tout", cat.cat.isEmpty()) { cat.cat = ""; cat.focusIndex = 0 } }
            items(cat.cats, key = { it.id }) { c -> Chip(c.name, cat.cat == c.id) { cat.cat = c.id; cat.focusIndex = 0 } }
        }
        Spacer(Modifier.height(8.dp))
        LazyVerticalGrid(
            columns = if (live) GridCells.Adaptive(220.dp) else GridCells.Adaptive(160.dp), state = grid,
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            itemsIndexed(shown, key = { _, it -> it.id }) { i, m ->
                val mod = if (i == cat.focusIndex.coerceAtMost(shown.size - 1)) Modifier.focusRequester(first) else Modifier
                ItemCard(m, live, mod, onFocused = { cat.focusIndex = i; focused = m }) { onOpen(m) }
            }
        }
        if (live) NowNext(api, focused)
    }
}

@Composable
fun NowNext(api: Xtream, ch: Item?) {
    var progs by remember { mutableStateOf<List<Programme>>(emptyList()) }
    LaunchedEffect(ch?.id) {
        progs = emptyList()
        if (ch != null) { delay(350); progs = try { api.shortEpg(ch.id) } catch (e: Exception) { emptyList() } }
    }
    val fmt = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
    fun t(p: Programme) = "${fmt.format(Date(p.start * 1000))}–${fmt.format(Date(p.stop * 1000))}"
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).background(Color(0xFF141826), RoundedCornerShape(12.dp)).padding(12.dp).heightIn(min = 70.dp)) {
        Text(ch?.name ?: "", color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
        val now = progs.getOrNull(0); val next = progs.getOrNull(1)
        if (now != null) Text("Maintenant · ${t(now)} · ${now.title}", color = Color(0xFFD5D9E8), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        else if (ch != null) Text("Pas de programme", color = Muted, fontSize = 14.sp)
        if (next != null) Text("Ensuite · ${t(next)} · ${next.title}", color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (on) Accent else Panel, RoundedCornerShape(20.dp)).tvFocus(RoundedCornerShape(20.dp), onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, color = Color.White, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
fun ItemCard(m: Item, live: Boolean, modifier: Modifier, onFocused: () -> Unit, onClick: () -> Unit) {
    Column(modifier.tvFocus(onFocused = onFocused, onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (live) 16f / 9f else 2f / 3f).background(Color(0xFF141826))) {
            AsyncImage(model = m.icon, contentDescription = null, contentScale = if (live) ContentScale.Fit else ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(if (live) 14.dp else 0.dp))
            if (!live && m.rating > 0) Text("★ ${"%.1f".format(m.rating)}", color = Color(0xFFFFD166), fontSize = 12.sp, modifier = Modifier.padding(6.dp).background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Text(m.name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(6.dp))
    }
}

@Composable
fun MovieDetail(api: Xtream, m: Item, onPlay: () -> Unit) {
    var info by remember { mutableStateOf<Info?>(null) }
    LaunchedEffect(m.id) { info = try { api.vodInfo(m.id) } catch (e: Exception) { null } }
    val play = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { play.requestFocus() } }
    Box(Modifier.fillMaxSize()) {
        info?.backdrop?.takeIf { it.isNotEmpty() }?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, alpha = 0.25f, modifier = Modifier.fillMaxSize()) }
        Row(Modifier.fillMaxSize().padding(48.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            AsyncImage(model = m.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.width(280.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(m.name, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
                val i = info
                Text(listOfNotNull(i?.year?.takeIf { it.isNotEmpty() }, if (m.rating > 0) "★ ${"%.1f".format(m.rating)}" else null, i?.duration?.takeIf { it.isNotEmpty() }, i?.genre?.takeIf { it.isNotEmpty() }).joinToString("  ·  "), color = Muted)
                Box(Modifier.width(240.dp).height(52.dp).background(Accent, RoundedCornerShape(12.dp)).focusRequester(play).tvFocus(onClick = onPlay), contentAlignment = Alignment.Center) {
                    Text("▶  Lire", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                }
                Text(i?.plot?.ifEmpty { null } ?: if (i == null) "Chargement…" else "Pas de description.", color = Color(0xFFD5D9E8), fontSize = 16.sp, maxLines = 8, overflow = TextOverflow.Ellipsis)
                if (!i?.director.isNullOrEmpty()) Text("Réalisateur : ${i!!.director}", color = Muted, fontSize = 14.sp)
                if (!i?.cast.isNullOrEmpty()) Text("Distribution : ${i!!.cast}", color = Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun SeriesDetail(api: Xtream, s: Item, onPlay: (Episode) -> Unit) {
    var data by remember { mutableStateOf<SeriesInfo?>(null) }
    var failed by remember { mutableStateOf(false) }
    var season by remember { mutableIntStateOf(-1) }
    LaunchedEffect(s.id) {
        try { data = api.seriesInfo(s.id); season = data!!.seasons.keys.firstOrNull() ?: -1 } catch (e: Exception) { failed = true }
    }
    val firstEp = remember { FocusRequester() }
    val eps = data?.seasons?.get(season).orEmpty()
    LaunchedEffect(season, eps.isNotEmpty()) { if (eps.isNotEmpty()) runCatching { firstEp.requestFocus() } }
    Row(Modifier.fillMaxSize().padding(40.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.width(260.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AsyncImage(model = s.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(s.name, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            val i = data?.info
            Text(listOfNotNull(i?.year?.takeIf { it.isNotEmpty() }, if (s.rating > 0) "★ ${"%.1f".format(s.rating)}" else null, i?.genre?.takeIf { it.isNotEmpty() }).joinToString("  ·  "), color = Muted)
            Text(i?.plot?.ifEmpty { null } ?: if (failed) "Impossible de charger la série." else if (data == null) "Chargement…" else "", color = Color(0xFFD5D9E8), fontSize = 15.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(data?.seasons?.keys?.toList().orEmpty(), key = { it }) { n -> Chip("Saison $n", season == n) { season = n } }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                items(eps, key = { it.id }) { e ->
                    val mod = if (e == eps.first()) Modifier.focusRequester(firstEp) else Modifier
                    Column(mod.fillMaxWidth().background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp)) { onPlay(e) }.padding(12.dp)) {
                        Text("${e.num}. ${e.title}", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOf(e.duration, e.plot).filter { it.isNotEmpty() }.joinToString(" · ")
                        if (sub.isNotEmpty()) Text(sub, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
