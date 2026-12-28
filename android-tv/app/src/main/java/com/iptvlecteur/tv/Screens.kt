@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.iptvlecteur.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.items as gridItems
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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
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

/** Fond d'écran qui ne reçoit plus le focus tant qu'une fenêtre (recherche, catégories) est ouverte. */
fun Modifier.blockedWhen(blocked: Boolean): Modifier = this.focusProperties { canFocus = !blocked }.focusGroup()
    .focusProperties { enter = { if (blocked) FocusRequester.Cancel else FocusRequester.Default } }

/** Fenêtre qui garde le focus : on n'en sort pas avec les flèches. */
fun Modifier.trapFocus(): Modifier = this.focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()

internal val Accent = Color(0xFF8B6CFF)
internal val Muted = Color(0xFFAAB0C5)
internal val Panel = Color(0xFF1B2036)

/** Focus de la télécommande : léger zoom animé et liseré clair. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun Modifier.tvFocus(shape: RoundedCornerShape = RoundedCornerShape(14.dp), onFocused: (() -> Unit)? = null, zoom: Float = 1.05f, onLongClick: (() -> Unit)? = null, onClick: () -> Unit): Modifier {
    var focused by remember { mutableStateOf(false) }
    val scale by androidx.compose.animation.core.animateFloatAsState(if (focused) zoom else 1f, androidx.compose.animation.core.tween(140), label = "focus")
    return this
        .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused?.invoke() }
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(shape)
        .border(BorderStroke(if (focused) 2.5.dp else 0.dp, if (focused) Color(0xFFEDE7FF) else Color.Transparent), shape)
        // une seule cible de focus, sélectionnable même après un clic à la souris ou au doigt (sinon le liseré disparaît)
        .focusProperties { canFocus = true }
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)
}

@Composable
fun LoginScreen(edit: Profile?, done: (Profile) -> Unit) {
    var name by remember { mutableStateOf(edit?.name ?: if (Profiles.list.isEmpty()) "Principal" else "") }
    var server by remember { mutableStateOf(edit?.server ?: "") }
    var user by remember { mutableStateOf(edit?.user ?: "") }
    var phone by remember { mutableStateOf(false) }
    // profil envoyé depuis le téléphone pendant que cet écran est ouvert
    val before = remember { Profiles.list.toList() }
    if (phone) PhoneDialog { phone = false; Profiles.list.lastOrNull { it.ready && it !in before }?.let(done) }
    var pass by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().padding(horizontal = 80.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.logo), contentDescription = "IPTV Lecteur", modifier = Modifier.size(76.dp).clip(RoundedCornerShape(18.dp)))
        Pill("📱  Remplir depuis le téléphone (QR code)", false) { phone = true }
        OutlinedTextField(name, { name = it.take(20) }, label = { Text("Nom du profil") }, singleLine = true, modifier = Modifier.width(520.dp))
        OutlinedTextField(server, { server = it }, label = { Text("Serveur (http://hôte:port)") }, singleLine = true, modifier = Modifier.width(520.dp))
        OutlinedTextField(user, { user = it }, label = { Text("Identifiant") }, singleLine = true, modifier = Modifier.width(520.dp))
        OutlinedTextField(pass, { pass = it }, label = { Text("Mot de passe") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.width(520.dp))
        Box(Modifier.width(520.dp).height(52.dp).background(Accent, RoundedCornerShape(12.dp)).tvFocus(onClick = {
            if (busy) return@tvFocus
            busy = true; msg = "Connexion…"
            scope.launch {
                try {
                    val x = Profile(edit?.id ?: Profiles.newId(), name.trim().ifEmpty { "Profil" }, server.trim(), user.trim(), pass)
                    x.api().login()
                    // les autres profils restaurés du même abonnement attendent le même mot de passe
                    Profiles.list.filter { it.pass.isEmpty() && it.server == x.server && it.user == x.user && it.id != x.id }.forEach { Profiles.put(it.copy(pass = pass)) }
                    Profiles.put(x)
                    done(x)
                } catch (e: Exception) { msg = e.message ?: "Échec" }
                busy = false
            }
        }), contentAlignment = Alignment.Center) { Text("Se connecter", color = Color.White, fontWeight = FontWeight.SemiBold) }
        Text(msg, color = Color(0xFFFFB4AB))
    }
}

@Composable
fun MainScreen(updateAvailable: Boolean, home: HomeState, onPlayMovie: (Item) -> Unit, api: Xtream, tab: Kind, setTab: (Kind) -> Unit, catalogs: Map<Kind, Catalog>, onPlayLive: (Item) -> Unit, onResume: (Hist) -> Unit, onPlayFile: (String, String) -> Unit, onOpen: (Kind, Item) -> Unit, onProfiles: () -> Unit) {
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(200.dp).fillMaxHeight().background(Brush.verticalGradient(listOf(Color(0xFF10142A), Color(0xFF080A14)))).padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.logo), contentDescription = "IPTV Lecteur", modifier = Modifier.padding(bottom = 8.dp).size(60.dp).clip(RoundedCornerShape(14.dp)))
            Kind.entries.forEach { k -> RailItem(if (k == Kind.SETTINGS && updateAvailable) "Réglages  ●" else k.label, tab == k, icon(k)) { setTab(k) } }
            Spacer(Modifier.weight(1f))
            RailItem(Profiles.active?.name ?: "Profils", false, "👤", onProfiles)
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            key(tab) {
                when (tab) {
                    Kind.GUIDE -> GuideScreen(api, catalogs.getValue(Kind.LIVE), catalogs.getValue(Kind.GUIDE), onPlayLive)
                    Kind.HOME -> HomeScreen(api, catalogs, home, onResume, onOpen, onPlayLive, onPlayMovie) { k, c -> catalogs.getValue(k).let { it.cat = c; it.query = ""; it.focusIndex = 0 }; setTab(k) }
                    Kind.FAVS -> FavsScreen(catalogs, onOpen)
                    Kind.SEARCH -> SearchScreen(api, catalogs, onOpen)
                    Kind.DOWNLOADS -> DownloadsScreen(onPlayFile)
                    Kind.SETTINGS -> SettingsScreen(api, catalogs)
                    else -> Browse(api, tab, catalogs.getValue(tab)) { onOpen(tab, it) }
                }
            }
        }
    }
}

private fun icon(k: Kind) = when (k) { Kind.VOD -> "🎬"; Kind.SERIES -> "📺"; Kind.LIVE -> "📡"; Kind.GUIDE -> "🗓"; Kind.HOME -> "🏠"; Kind.FAVS -> "⭐"; Kind.SEARCH -> "🔍"; Kind.DOWNLOADS -> "📥"; Kind.SETTINGS -> "🛠" }

@Composable
fun RailItem(label: String, on: Boolean, ic: String = "", onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(if (on) Brush.horizontalGradient(listOf(Accent.copy(alpha = .35f), Color.Transparent)) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)), RoundedCornerShape(12.dp))
        .tvFocus(RoundedCornerShape(12.dp), zoom = 1.03f, onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(ic, fontSize = 17.sp, modifier = Modifier.width(24.dp))
        Text(label, color = if (on) Color.White else Muted, fontSize = 16.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun Browse(api: Xtream, kind: Kind, cat: Catalog, onOpen: (Item) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(kind) { cat.ensure(ctx, api, kind) }
    val shown = remember(cat.items, cat.cat, cat.query, cat.sort) { cat.visible() }
    val grid = rememberLazyGridState(cat.focusIndex)
    val first = remember { FocusRequester() }
    var picker by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(shown.isNotEmpty(), cat.query, cat.cat, picker, searching) { if (shown.isNotEmpty() && !picker && !searching) { grid.scrollToItem(cat.focusIndex.coerceIn(0, shown.size - 1)); delay(60); runCatching { first.requestFocus() } } }
    LaunchedEffect(cat.sort) { if (cat.focusIndex == 0) grid.scrollToItem(0) }
    var focused by remember { mutableStateOf<Item?>(null) }
    val live = kind == Kind.LIVE
    val catName = if (cat.cat.isEmpty()) "Catégories" else cat.cats.firstOrNull { it.id == cat.cat }?.name ?: "Catégorie"

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().blockedWhen(picker || searching).padding(horizontal = 28.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(kind.label, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(if (cat.loaded) "${shown.size} titres" else (cat.error ?: "Chargement du catalogue…"), color = Muted)
                Spacer(Modifier.weight(1f))
                Pill("🔍  " + cat.query.ifEmpty { "Rechercher" }, cat.query.isNotEmpty()) { searching = true }
                if (cat.query.isNotEmpty()) Pill("✕", false) { cat.query = ""; cat.focusIndex = 0 }
                Pill("⇅  " + cat.sort.label, cat.sort != Sort.DEFAULT) {
                    val opts = if (live) listOf(Sort.DEFAULT, Sort.NAME) else Sort.entries.toList()
                    cat.focusIndex = 0
                    cat.sort = opts[(opts.indexOf(cat.sort) + 1) % opts.size]
                }
                Pill("☰  " + catName.take(26), cat.cat.isNotEmpty()) { picker = true }
            }
            Spacer(Modifier.height(10.dp))
            if (cat.loaded && shown.isEmpty()) Text("Aucun résultat.", color = Muted, modifier = Modifier.padding(16.dp))
            LazyVerticalGrid(
                columns = if (live) GridCells.Adaptive(168.dp) else GridCells.Adaptive(118.dp), state = grid, contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                itemsIndexed(shown, key = { _, it -> it.id }) { i, m ->
                    val mod = if (i == cat.focusIndex.coerceAtMost(shown.size - 1)) Modifier.focusRequester(first) else Modifier
                    ItemCard(m, live, mod, onFocused = { cat.focusIndex = i; focused = m }, kindOf = kind) { onOpen(m) }
                }
            }
            if (live) NowNext(api, focused)
        }
        if (picker) CategoryPicker(cat, onClose = { picker = false })
        if (searching) SearchBox(cat.query, "Rechercher dans ${kind.label.lowercase()}", onClose = { searching = false }) { cat.query = it; cat.focusIndex = 0 }
    }
}

@Composable
fun Pill(label: String, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (on) Accent else Panel, RoundedCornerShape(22.dp)).tvFocus(RoundedCornerShape(22.dp), zoom = 1.05f, onClick = onClick).padding(horizontal = 18.dp, vertical = 10.dp)) {
        Text(label, color = Color.White, fontSize = 15.sp, maxLines = 1, fontWeight = FontWeight.Medium)
    }
}

/** Fenêtre de saisie : le texte filtre en direct, OK/Entrée ferme le clavier puis la fenêtre. */
@Composable
fun SearchBox(initial: String, hint: String, onClose: () -> Unit, onText: (String) -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val ok = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(Modifier.fillMaxSize().background(Color(0xE6070812)).pointerInput(Unit) { detectTapGestures { onClose() } }.trapFocus(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.padding(top = 90.dp).width(640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(hint, color = Muted, fontSize = 16.sp)
            val fm = androidx.compose.ui.platform.LocalFocusManager.current
            val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
            OutlinedTextField(text, { text = it; onText(it) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { e: androidx.compose.ui.input.key.KeyEvent ->
                    // flèche bas : on quitte le champ vers les boutons, même si le clavier est encore affiché
                    if (e.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN && e.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) { kb?.hide(); runCatching { ok.requestFocus() }; true } else false
                },
                keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { kb?.hide(); onClose() }), textStyle = androidx.compose.ui.text.TextStyle(fontSize = 22.sp, color = Color.White))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.focusRequester(ok)) { Pill("Voir les résultats", true, onClose) }
                Pill("Effacer", false) { text = ""; onText("") }
            }
        }
    }
}

/** Toutes les catégories d'un coup, avec un filtre. Appui long : épingler en tête ou masquer. */
@Composable
fun CategoryPicker(cat: Catalog, onClose: () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    var q by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf<Category?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val list = remember(cat.cats, q) { val n = norm(q.trim()); cat.cats.filter { n.isEmpty() || norm(it.name).contains(n) } }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    // une catégorie masquée, réaffichée ou épinglée change de place : la sélection passe à sa voisine au lieu de sortir de la fenêtre
    val next = remember { FocusRequester() }
    var nextId by remember { mutableStateOf("") }
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    fun pick(id: String) { cat.cat = id; cat.focusIndex = 0; onClose() }
    Box(Modifier.fillMaxSize().background(Color(0xF2070812)).pointerInput(Unit) { detectTapGestures { } }.trapFocus().padding(40.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Catégories", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                OutlinedTextField(q, { q = it }, singleLine = true, label = { Text("Filtrer") }, modifier = Modifier.width(220.dp))
                if (cat.hiddenCats.isNotEmpty() || showHidden) Pill(if (showHidden) "Cacher" else "Masquées (${cat.hiddenCats.size})", showHidden) { showHidden = !showHidden }
                Pill("Fermer", false, onClose)
            }
            Text("Appui long sur une catégorie : l'épingler en tête ou la masquer partout.", color = Muted, fontSize = 13.sp)
            LazyVerticalGrid(GridCells.Adaptive(300.dp), state = grid, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp), modifier = Modifier.weight(1f)) {
                if (q.isEmpty()) item(key = "all") {
                    Box(Modifier.focusRequester(first).fillMaxWidth().background(if (cat.cat.isEmpty()) Accent else Panel, RoundedCornerShape(12.dp)).tvFocus(RoundedCornerShape(12.dp), zoom = 1.03f) { pick("") }.padding(14.dp)) { Text("Toutes les catégories", color = Color.White, fontWeight = FontWeight.SemiBold) }
                }
                if (showHidden) gridItems(cat.hiddenCats, key = { "h" + it.id }) { c ->
                    Box(Modifier.fillMaxWidth().background(Color(0xFF10131F), RoundedCornerShape(12.dp)).tvFocus(RoundedCornerShape(12.dp), zoom = 1.03f) { menu = c }.padding(14.dp)) { Text("Masquée  ·  " + c.name, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                gridItems(list, key = { it.id }) { c ->
                    Box((if (c.id == nextId) Modifier.focusRequester(next) else Modifier).fillMaxWidth().background(if (cat.cat == c.id) Accent else Panel, RoundedCornerShape(12.dp)).tvFocus(RoundedCornerShape(12.dp), zoom = 1.03f, onLongClick = { menu = c }) { pick(c.id) }.padding(14.dp)) {
                        Text((if (Library.isPinned(cat.kind, c.id)) "📌  " else "") + c.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    menu?.let { c ->
        val hid = Library.isCatHidden(cat.kind, c.id)
        fun done() {
            val i = list.indexOfFirst { it.id == c.id }
            nextId = if (i < 0) "" else (list.getOrNull(i + 1) ?: list.getOrNull(i - 1))?.id.orEmpty()
            scope.launch {
                cat.reapply(); kotlinx.coroutines.delay(150)
                if (nextId.isEmpty() || runCatching { next.requestFocus() }.isFailure) { grid.scrollToItem(0); kotlinx.coroutines.delay(50); runCatching { first.requestFocus() } }
            }
        }
        MenuBox(c.name, acts = buildList {
            if (!hid) add(Act(if (Library.isPinned(cat.kind, c.id)) "Ne plus épingler" else "📌  Épingler en tête") { Library.togglePin(cat.kind, c.id); done() })
            add(Act(if (hid) "Réafficher cette catégorie" else "Masquer cette catégorie") { Library.toggleHidden(cat.kind, c.id); done() })
        }) { menu = null }
    }
}

/** Recherche dans les films, séries et chaînes à la fois. */
@Composable
fun SearchScreen(api: Xtream, catalogs: Map<Kind, Catalog>, onOpen: (Kind, Item) -> Unit) {
    var q by remember { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    val kinds = listOf(Kind.VOD, Kind.SERIES, Kind.LIVE)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { kinds.forEach { catalogs.getValue(it).ensure(ctx, api, it) } }
    val ready = kinds.all { catalogs.getValue(it).loaded }
    val results = remember(q, ready) { kinds.associateWith { catalogs.getValue(it).search(q, 40) } }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().blockedWhen(typing).padding(horizontal = 28.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("Recherche", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Pill("🔍  " + q.ifEmpty { "Taper pour chercher" }, q.isNotEmpty()) { typing = true }
                    if (!ready) Text("Chargement des catalogues…", color = Muted)
                }
            }
            if (q.isNotBlank()) kinds.forEach { k ->
                val r = results.getValue(k)
                if (r.isNotEmpty()) {
                    item(key = "t$k") { Text("${k.label} · ${r.size}${if (r.size >= 40) "+" else ""}", color = Muted, fontSize = 16.sp) }
                    item(key = "r$k") {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(8.dp)) {
                            items(r, key = { it.id }) { m -> ItemCard(m, k == Kind.LIVE, Modifier.width(if (k == Kind.LIVE) 168.dp else 118.dp), onFocused = {}, kindOf = k) { onOpen(k, m) } }
                        }
                    }
                }
            }
            if (q.isNotBlank() && ready && results.values.all { it.isEmpty() }) item { Text("Aucun résultat.", color = Muted) }
        }
        if (typing) SearchBox(q, "Films, séries et chaînes", onClose = { typing = false }) { q = it }
    }
}

@Composable
fun NowNext(api: Xtream, ch: Item?) {
    val progs = rememberNow(api, ch, 350)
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
    Box(Modifier.background(if (on) Accent else Panel, RoundedCornerShape(20.dp)).tvFocus(RoundedCornerShape(20.dp), zoom = 1.06f, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, color = Color.White, fontSize = 14.sp, maxLines = 1, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun ItemCard(m: Item, live: Boolean, modifier: Modifier, onFocused: () -> Unit, kindOf: Kind = if (live) Kind.LIVE else Kind.VOD, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(modifier.tvFocus(shape, onFocused = onFocused, zoom = 1.06f, onLongClick = onLong ?: { ItemMenu.open(kindOf, m) }, onClick = onClick).aspectRatio(if (live) 16f / 9f else 2f / 3f).background(Color(0xFF141826))) {
        AsyncImage(model = m.icon, contentDescription = null, contentScale = if (live) ContentScale.Fit else ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(if (live) 22.dp else 0.dp))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE05060B)))).padding(start = 10.dp, end = 10.dp, top = 28.dp, bottom = 8.dp)) {
            Text(m.name.substringAfter("| ", m.name), color = Color.White, fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (Library.isFav(kindOf, m) || Library.isLater(kindOf, m)) Text(if (Library.isFav(kindOf, m)) "★" else "🕒", color = Color(0xFFFFD166), fontSize = 16.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
        if (live && m.archive > 0) Text("↺", color = Color(0xFF45D6F5), fontSize = 15.sp, modifier = Modifier.align(Alignment.TopStart).padding(6.dp))
        if (!live && m.rating > 0) Text("★ ${"%.1f".format(m.rating)}", color = Color(0xFFFFD166), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.align(Alignment.TopStart).padding(5.dp).background(Color(0xBB000000), RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 3.dp))
    }
}

@Composable
fun MovieDetail(api: Xtream, cat: Catalog, m: Item, onOpen: (Item) -> Unit, onPlay: (Boolean) -> Unit, onDownload: () -> Unit) {
    var info by remember { mutableStateOf<Info?>(null) }
    var more by remember { mutableStateOf<Tmdb.More?>(null) }
    LaunchedEffect(m.id) {
        val i = try { api.vodInfo(m.id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
        info = i
        more = Tmdb.find(Kind.VOD, m, i)
        info = Tmdb.fill(Kind.VOD, m, i ?: Info("", "", "", "", "", "", ""))
    }
    val play = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { play.requestFocus() } }
    Box(Modifier.fillMaxSize()) {
        info?.backdrop?.takeIf { it.isNotEmpty() }?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, alpha = 0.25f, modifier = Modifier.fillMaxSize()) }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 350.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            AsyncImage(model = m.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.width(230.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(m.name, fontSize = 28.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, color = Color.White)
                val i = info
                Text(listOfNotNull(i?.year?.takeIf { it.isNotEmpty() }, if (m.rating > 0) "★ ${"%.1f".format(m.rating)}" else null, i?.duration?.takeIf { it.isNotEmpty() }, i?.genre?.takeIf { it.isNotEmpty() }).joinToString("  ·  "), color = Muted)
                var queued by remember { mutableStateOf(false) }
                val pos = Library.posFor(api.movieUrl(m))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.width(240.dp).height(52.dp).background(Accent, RoundedCornerShape(12.dp)).focusRequester(play).tvFocus(onClick = { onPlay(false) }), contentAlignment = Alignment.Center) {
                        Text(if (pos > 10_000) "▶  Reprendre à ${hms(pos)}" else "▶  Lire", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    }
                    if (pos > 10_000) Box(Modifier.height(52.dp).background(Panel, RoundedCornerShape(12.dp)).tvFocus(onClick = { onPlay(true) }).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        Text("↺  Début", color = Color.White, fontSize = 16.sp)
                    }
                    Box(Modifier.height(52.dp).background(Panel, RoundedCornerShape(12.dp)).tvFocus(onClick = { Library.toggleFav(Kind.VOD, m) }).padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                        Text(if (Library.isFav(Kind.VOD, m)) "★  Favori" else "☆  Favori", color = Color.White, fontSize = 16.sp)
                    }
                    Box(Modifier.height(52.dp).background(Panel, RoundedCornerShape(12.dp)).tvFocus(onClick = { onDownload(); queued = true }).padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                        Text(if (queued) "✓ Ajouté" else "⬇  Télécharger", color = Color.White, fontSize = 16.sp)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LaterPill(Kind.VOD, m)
                    TrailerPill(i?.trailer?.ifEmpty { null } ?: more?.trailer.orEmpty())
                }
                Text(i?.plot?.ifEmpty { null } ?: if (i == null) "Chargement…" else "Pas de description.", color = Color(0xFFD5D9E8), fontSize = 16.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                if (!i?.director.isNullOrEmpty()) Text("Réalisateur : ${i!!.director}", color = Muted, fontSize = 14.sp)
                if (!i?.cast.isNullOrEmpty()) Text("Distribution : ${i!!.cast}", color = Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        SimilarRow(cat, Kind.VOD, m, more, info != null, onOpen)
        }
    }
}

@Composable
private fun LaterPill(k: Kind, m: Item) { val on = Library.isLater(k, m); Pill(if (on) "✓  Dans « Plus tard »" else "🕒  Plus tard", on) { Library.toggleLater(k, m) } }

/** Bande-annonce, ouverte dans l'app YouTube de la télé. */
@Composable
private fun TrailerPill(id: String) {
    if (id.isEmpty()) return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Pill("🎞  Bande-annonce", false) {
        try { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/watch?v=$id"))) }
        catch (e: Exception) { android.widget.Toast.makeText(ctx, "YouTube n'est pas installé sur cette télé", android.widget.Toast.LENGTH_LONG).show() }
    }
}

/** Titres proches trouvés dans le catalogue ; sinon, d'autres titres de la même catégorie. */
@Composable
private fun SimilarRow(cat: Catalog, kind: Kind, m: Item, more: Tmdb.More?, ready: Boolean, onOpen: (Item) -> Unit) {
    var list by remember { mutableStateOf<List<Item>>(emptyList()) }
    var title by remember { mutableStateOf("") }
    LaunchedEffect(more, ready, cat.items) {
        if (!ready) return@LaunchedEffect
        val a = cat.byTitles(more?.similar.orEmpty(), 20).filter { it.id != m.id }
        if (a.size >= 3) { title = "Dans le même esprit"; list = a }
        else {
            title = "Dans la même catégorie"
            list = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { (a + cat.items.filter { it.cat == m.cat && it.id != m.id && it.icon.isNotEmpty() }.sortedByDescending { it.added }.take(60)).distinctBy { norm(cleanTitle(it.name)) }.filter { norm(cleanTitle(it.name)) != norm(cleanTitle(m.name)) }.take(20) }
        }
    }
    if (list.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
            items(list, key = { it.id }) { x -> ItemCard(x, false, Modifier.width(104.dp), onFocused = {}, kindOf = kind) { onOpen(x) } }
        }
    }
}

/** Épisode à proposer : celui en cours, sinon le premier après le dernier vu. */
private fun resumeId(api: Xtream, s: Item, d: SeriesInfo): Int? {
    val flat = d.seasons.values.flatten()
    Library.history.firstOrNull { it.kind == Kind.SERIES && it.item.id == s.id }?.let { h -> flat.firstOrNull { api.episodeUrl(it) == h.url }?.let { return it.id } }
    val last = flat.indexOfLast { Library.isWatched(api.episodeUrl(it)) }
    return if (last >= 0) flat.getOrNull(last + 1)?.id else null
}

@Composable
fun SeriesDetail(api: Xtream, cat: Catalog, s: Item, onOpen: (Item) -> Unit, onPlay: (Episode) -> Unit, onDownload: (Episode) -> Unit) {
    var data by remember { mutableStateOf<SeriesInfo?>(null) }
    var failed by remember { mutableStateOf(false) }
    var season by remember { mutableIntStateOf(-1) }
    var more by remember { mutableStateOf<Tmdb.More?>(null) }
    LaunchedEffect(s.id) {
        try { val d = api.seriesInfo(s.id); data = d; season = (d.seasons.values.flatten().firstOrNull { it.id == resumeId(api, s, d) }?.season) ?: d.seasons.keys.firstOrNull() ?: -1 } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failed = true }
        more = Tmdb.find(Kind.SERIES, s, data?.info)
        data = data?.let { it.copy(info = Tmdb.fill(Kind.SERIES, s, it.info)) }
    }
    val firstEp = remember { FocusRequester() }
    val eps = data?.seasons?.get(season).orEmpty()
    val target = remember(data?.seasons, season) { val r = data?.let { resumeId(api, s, it) }; eps.indexOfFirst { it.id == r }.coerceAtLeast(0) }
    val epList = androidx.compose.foundation.lazy.rememberLazyListState()
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(season, eps.isNotEmpty()) {
        if (eps.isEmpty()) return@LaunchedEffect
        epList.scrollToItem(target)
        // à l'ouverture seulement : ensuite, le focus reste sur le bouton de saison
        if (!entered) { entered = true; delay(80); runCatching { firstEp.requestFocus() } }
    }
    Row(Modifier.fillMaxSize().padding(40.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.width(260.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AsyncImage(model = s.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.width(210.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)))
            LaterPill(Kind.SERIES, s)
            TrailerPill(data?.info?.trailer?.ifEmpty { null } ?: more?.trailer.orEmpty())
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(s.name, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f, fill = false))
                Pill(if (Library.isFav(Kind.SERIES, s)) "★ Favori" else "☆ Favori", Library.isFav(Kind.SERIES, s)) { Library.toggleFav(Kind.SERIES, s) }
            }
            val i = data?.info
            Text(listOfNotNull(i?.year?.takeIf { it.isNotEmpty() }, if (s.rating > 0) "★ ${"%.1f".format(s.rating)}" else null, i?.genre?.takeIf { it.isNotEmpty() }).joinToString("  ·  "), color = Muted)
            Text(i?.plot?.ifEmpty { null } ?: if (failed) "Impossible de charger la série." else if (data == null) "Chargement…" else "", color = Color(0xFFD5D9E8), fontSize = 15.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(data?.seasons?.keys?.toList().orEmpty(), key = { it }) { n -> Chip("Saison $n", season == n) { season = n } }
            }
            LazyColumn(state = epList, contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                items(eps, key = { it.id }) { e ->
                    val mod = if (e.id == eps.getOrNull(target)?.id) Modifier.focusRequester(firstEp) else Modifier
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(mod.weight(1f).background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), zoom = 1.01f) { onPlay(e) }.padding(12.dp)) {
                            val h = Library.history.firstOrNull { it.url == api.episodeUrl(e) }
                            Text((if (h == null && Library.isWatched(api.episodeUrl(e))) "✓  " else "") + "${e.num}. ${e.title}", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sub = listOf(e.duration, e.plot).filter { it.isNotEmpty() }.joinToString(" · ")
                            if (sub.isNotEmpty()) Text(sub, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (h != null) Progress(h.pos.toFloat() / h.dur.coerceAtLeast(1))
                        }
                        var queued by remember(e.id) { mutableStateOf(false) }
                        Box(Modifier.background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), onClick = { onDownload(e); queued = true }).padding(horizontal = 16.dp, vertical = 14.dp)) {
                            Text(if (queued) "✓" else "⬇", color = Color.White, fontSize = 16.sp)
                        }
                    }
                }
                item(key = "similar") { SimilarRow(cat, Kind.SERIES, s, more, data != null, onOpen) }
            }
        }
    }
}

@Composable
fun GuideScreen(api: Xtream, live: Catalog, guide: Catalog, onPlay: (Item) -> Unit) {
    val data = GuideCache.of(api)
    var picker by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        live.ensure(ctx, api, Kind.LIVE)
        GuideCache.load(api, live.items.map { it.epg }.filter { it.isNotEmpty() }.toHashSet())
    }
    val shown = remember(live.items, live.cat, data) { live.visible().filter { data.containsKey(it.epg) } }
    val fmt = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
    val first = remember { FocusRequester() }
    LaunchedEffect(shown.isNotEmpty(), live.cat, picker) { if (shown.isNotEmpty() && !picker) { delay(60); runCatching { first.requestFocus() } } }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().blockedWhen(picker).padding(horizontal = 28.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Guide TV", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text((if (shown.isEmpty()) "" else "${shown.size} chaînes  ·  ") + GuideCache.status, color = Muted, maxLines = 1)
            Spacer(Modifier.weight(1f))
            Pill("☰  " + (live.cats.firstOrNull { it.id == live.cat }?.name ?: "Catégories").take(26), live.cat.isNotEmpty()) { picker = true }
        }
        Spacer(Modifier.height(8.dp))
        Text("OK : regarder  ·  appui long : programme complet, replay, enregistrement", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(shown, key = { it.id }) { ch ->
                val list = data[ch.epg].orEmpty()
                val now = System.currentTimeMillis() / 1000
                val cur = list.firstOrNull { it.start <= now && it.stop > now }
                val nxt = list.firstOrNull { it.start >= (cur?.stop ?: now) }
                val mod = if (ch == shown.first()) Modifier.focusRequester(first) else Modifier
                Row(mod.fillMaxWidth().background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), zoom = 1.01f, onLongClick = { ItemMenu.open(Kind.LIVE, ch) }) { onPlay(ch) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    AsyncImage(model = ch.icon, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.width(72.dp).height(44.dp))
                    Column(Modifier.width(200.dp)) { Text(ch.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    Column(Modifier.weight(1f)) {
                        if (cur != null) {
                            Text("${fmt.format(Date(cur.start * 1000))}–${fmt.format(Date(cur.stop * 1000))}  ${cur.title}", color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0xFF3A4163))) { Box(Modifier.fillMaxWidth(((now - cur.start).toFloat() / (cur.stop - cur.start).coerceAtLeast(1)).coerceIn(0f, 1f)).fillMaxHeight().background(Accent)) }
                        } else Text("Pas de programme en cours", color = Muted, fontSize = 14.sp)
                        if (nxt != null) Text("${fmt.format(Date(nxt.start * 1000))}  ${nxt.title}", color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (picker) CategoryPicker(live) { picker = false }
    }
}

/**
 * Le guide pèse lourd (plus d'une minute de chargement) : il se charge en arrière-plan, même si on change d'onglet,
 * s'affiche au fur et à mesure et reste deux heures en mémoire.
 */
object GuideCache {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    private var job: kotlinx.coroutines.Job? = null
    private var id by mutableStateOf("")
    private var at = 0L
    private var data by mutableStateOf<Map<String, List<Programme>>>(emptyMap())
    var status by mutableStateOf(""); private set

    fun of(api: Xtream): Map<String, List<Programme>> = if (id == api.id) data else emptyMap()

    fun load(api: Xtream, wanted: Set<String>) {
        val same = id == api.id
        if (same && (job?.isActive == true || data.isNotEmpty() && System.currentTimeMillis() - at < 2 * 3600_000L)) return
        if (wanted.isEmpty()) { status = "Aucune chaîne avec guide."; return }
        job?.cancel()
        if (!same) data = emptyMap()
        id = api.id; status = "Chargement du guide…"
        val old = data.isNotEmpty()
        job = scope.launch {
            try {
                val d = api.guide(wanted) { mb, part -> scope.launch { if (id == api.id && job?.isActive == true) { status = "chargement… $mb Mo"; if (!old) data = part } } }
                data = d; at = System.currentTimeMillis()
                status = if (d.isEmpty()) "Le fournisseur ne propose pas de guide." else "guide à jour"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { status = "Guide interrompu : ${e.message ?: "erreur"}" }
        }
    }
}

@Composable
fun DownloadsScreen(onPlayFile: (String, String) -> Unit) {
    val recs = Downloads.recs
    var planMenu by remember { mutableStateOf<Plan?>(null) }
    fun mb(b: Long) = "%.0f Mo".format(b / 1048576.0)
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 16.dp)) {
        Text("Hors-ligne", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
        val where = StoreCfg.load(androidx.compose.ui.platform.LocalContext.current)
        Text(if (where.remote) "Enregistrés sur le partage ${where.store.uppercase()} ${where.host}." else "Enregistrés sur cet appareil.", color = Muted)
        Spacer(Modifier.height(12.dp))
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val hm = remember { SimpleDateFormat("EEE d à HH:mm", Locale.FRANCE) }
        if (Plans.list.isNotEmpty()) {
            Text("Programmés", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp)) {
                items(Plans.list.sortedBy { it.start }, key = { it.id }) { x ->
                    Column(Modifier.width(250.dp).background(Panel, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), zoom = 1.02f) { planMenu = x }.padding(12.dp)) {
                        Text((if (x.rec) "⏺  " else "🔔  ") + x.title, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(hm.format(Date(x.start * 1000)) + " · " + cleanTitle(x.ch.name), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        planMenu?.let { x -> MenuBox(x.title, acts = listOf(Act(if (x.rec) "✕  Annuler l'enregistrement" else "✕  Annuler le rappel") { Plans.remove(ctx, x.id) }, Act("Fermer") {})) { planMenu = null } }
        if (recs.isEmpty()) Text("Aucun téléchargement. Ouvre un film ou un épisode et choisis « Télécharger ».", color = Muted)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(recs.toList(), key = { it.id }) { r ->
                Row(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(r.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val st = when (r.state) {
                            "done" -> (if (r.error.isEmpty()) "Terminé · " else "Incomplet (${r.error}) · ") + mb(r.done)
                            "recording" -> "⏺ Enregistrement jusqu'à ${SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(r.until))} · ${mb(r.done)}"
                            "downloading" -> "${mb(r.done)}${if (r.total > 0) " / ${mb(r.total)}" else ""}"
                            "paused" -> "En pause · ${mb(r.done)}"
                            "error" -> "Erreur : ${r.error}"
                            else -> "En attente…"
                        }
                        Text(st, color = Muted, fontSize = 13.sp)
                        if (r.state == "downloading" && r.total > 0) Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(4.dp).background(Color(0xFF3A4163))) { Box(Modifier.fillMaxWidth((r.done.toFloat() / r.total).coerceIn(0f, 1f)).fillMaxHeight().background(Accent)) }
                    }
                    val label = when (r.state) { "done" -> "▶ Lire"; "downloading", "queued" -> "⏸ Pause"; "recording" -> "■ Arrêter"; else -> "↻ Reprendre" }
                    if (!(r.state == "error" && r.until > 0)) Box(Modifier.background(Accent, RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), onClick = {
                        when (r.state) {
                            "done" -> onPlayFile(r.title, if (r.remote) "remote://${r.file}" else android.net.Uri.fromFile(Downloads.fileOf(r)).toString())
                            "downloading", "queued", "recording" -> Downloads.pause(r.id)
                            else -> Downloads.resume(r.id)
                        }
                    }).padding(horizontal = 16.dp, vertical = 10.dp)) { Text(label, color = Color.White, fontSize = 14.sp) }
                    Box(Modifier.background(Color(0xFF5A2A35), RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), onClick = { Downloads.remove(r.id) }).padding(horizontal = 16.dp, vertical = 10.dp)) { Text("Supprimer", color = Color.White, fontSize = 14.sp) }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(api: Xtream, catalogs: Map<Kind, Catalog>) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { StoreCfg.prefs(ctx) }
    var cfg by remember(StoreCfg.rev.intValue) { mutableStateOf(StoreCfg.load(ctx)) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun upd(n: StoreCfg) { cfg = n; n.save(prefs) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Réglages", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White) }
        item { UpdateRow() }
        item { AccountRow(api) }
        item { CatalogRow(api, catalogs) }
        item { ParentalRow(catalogs) }
        item { PlaybackRow() }
        item { AndroidHomeRow() }
        item { BackupRow(catalogs) }
        item { Text("Où enregistrer les téléchargements", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Sur cet appareil", cfg.store == "local") { upd(cfg.copy(store = "local")) }
                Chip("Partage SMB", cfg.store == "smb") { upd(cfg.copy(store = "smb")) }
                Chip("Partage NFS", cfg.store == "nfs") { upd(cfg.copy(store = "nfs")) }
            }
        }
        if (cfg.network && !cfg.remote) item { Text("Tant que l'adresse et le dossier ne sont pas remplis, les téléchargements vont dans la mémoire de l'appareil.", color = Color(0xFFFFD166), fontSize = 13.sp) }
        if (cfg.network) {
            val nfs = cfg.store == "nfs"
            item { Field("Adresse du serveur (ex. 192.168.1.10)", cfg.host) { upd(cfg.copy(host = it)) } }
            item { Field(if (nfs) "Dossier exporté (ex. /volume1/media)" else "Nom du partage", cfg.share) { upd(cfg.copy(share = it)) } }
            item { Field("Sous-dossier", cfg.dir) { upd(cfg.copy(dir = it)) } }
            item { Field(if (nfs) "Utilisateur uid:gid (ex. 0:0)" else "Utilisateur", cfg.user) { upd(cfg.copy(user = it)) } }
            if (!nfs) item { Field("Mot de passe", cfg.pass, secret = true) { upd(cfg.copy(pass = it)) } }
            item {
                Box(Modifier.background(Accent, RoundedCornerShape(12.dp)).tvFocus(onClick = {
                    if (busy) return@tvFocus
                    busy = true; msg = "Test en cours…"
                    val c = cfg
                    scope.launch {
                        msg = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RemoteStore(c).use { it.test() } } }
                        catch (e: Throwable) { "Échec : ${e.message ?: e.javaClass.simpleName}" }
                        busy = false
                    }
                }).padding(horizontal = 24.dp, vertical = 12.dp)) { Text("Tester la connexion", color = Color.White, fontWeight = FontWeight.SemiBold) }
            }
            item { Text(msg, color = if (msg.startsWith("Échec")) Color(0xFFFFB4AB) else Color(0xFF9BE8A8)) }
        } else item { Text("Les films et épisodes sont enregistrés dans la mémoire de l'appareil.", color = Muted) }
    }
}

@Composable
fun Field(label: String, value: String, secret: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.width(520.dp),
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
}

/** Version installée + recherche / installation d'une mise à jour. */
@Composable
fun UpdateRow() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf("Version installée : ${Updater.current(ctx)}") }
    var upd by remember { mutableStateOf<Update?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(msg, color = Muted)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("🔄  Rechercher une mise à jour", false) {
                if (busy) return@Pill
                busy = true; msg = "Recherche en cours…"
                scope.launch {
                    try {
                        val u = Updater.check(ctx); upd = u
                        msg = if (u == null) "À jour : version ${Updater.current(ctx)}." else "Version ${u.version} disponible (installée : ${Updater.current(ctx)})."
                    } catch (e: Exception) { msg = "Recherche impossible : ${e.message}" }
                    busy = false
                }
            }
            upd?.let { u ->
                Pill("⬇  Installer la ${u.version}", true) {
                    if (busy) return@Pill
                    busy = true
                    scope.launch {
                        try {
                            val f = Updater.download(ctx, u) { p -> msg = "Téléchargement… ${(p * 100).toInt()} %" }
                            msg = if (Updater.install(ctx, f)) "Installation lancée…" else "Autorise l'installation pour cette app, puis relance « Installer »."
                        } catch (e: Exception) { msg = "Échec : ${e.message}" }
                        busy = false
                    }
                }
            }
        }
    }
}

@Composable
fun FavsScreen(catalogs: Map<Kind, Catalog>, onOpen: (Kind, Item) -> Unit) {
    var later by remember { mutableStateOf(false) }
    val favs = (if (later) Library.later else Library.favs).filter { f -> catalogs[f.kind]?.isHidden(f.item) != true }
    val first = remember { FocusRequester() }
    LaunchedEffect(favs.isNotEmpty()) { if (favs.isNotEmpty()) runCatching { first.requestFocus() } }
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (later) "Plus tard" else "Favoris", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Pill("★  Favoris", !later) { later = false }
            Pill("🕒  Plus tard (${Library.later.size})", later) { later = true }
        }
        Text("Appui long sur OK pour retirer un titre.", color = Muted)
        Spacer(Modifier.height(8.dp))
        if (favs.isEmpty()) Text("Rien ici pour l'instant. Appui long sur OK sur une affiche pour en ajouter.", color = Muted)
        LazyVerticalGrid(GridCells.Adaptive(118.dp), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(favs.toList(), key = { _, f -> "${f.kind}${f.item.id}" }) { i, f ->
                ItemCard(f.item, f.kind == Kind.LIVE, if (i == 0) Modifier.focusRequester(first) else Modifier, onFocused = {}, kindOf = f.kind) { onOpen(f.kind, f.item) }
            }
        }
    }
}
