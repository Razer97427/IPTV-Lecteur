package com.iptvlecteur.tv

import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.launch

/** Catalogue conservé en mémoire entre les écrans. */
class Catalog {
    var movies by mutableStateOf<List<Movie>>(emptyList())
    var cats by mutableStateOf<List<Category>>(emptyList())
    var cat by mutableStateOf("")
    var loaded by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var gridIndex = 0
    fun clear() { movies = emptyList(); cats = emptyList(); cat = ""; loaded = false; error = null; gridIndex = 0 }
}

private val Accent = Color(0xFF8B6CFF)

/** Bordure et fond visibles quand l'élément a le focus de la télécommande. */
@Composable
fun Modifier.tvFocus(shape: RoundedCornerShape = RoundedCornerShape(12.dp), onClick: () -> Unit): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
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
fun HomeScreen(api: Xtream, cat: Catalog, onOpen: (Movie) -> Unit, onLogout: () -> Unit) {
    LaunchedEffect(Unit) {
        if (!cat.loaded) {
            try {
                cat.cats = api.categories()
                cat.movies = api.movies()
                cat.loaded = true
            } catch (e: Exception) { cat.error = e.message ?: "Erreur" }
        }
    }
    val shown = remember(cat.movies, cat.cat) { if (cat.cat.isEmpty()) cat.movies else cat.movies.filter { it.cat == cat.cat } }
    val grid = rememberLazyGridState(cat.gridIndex)
    LaunchedEffect(grid) { snapshotFlowIndex(grid) { cat.gridIndex = it } }

    Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Films", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (cat.loaded) "${shown.size} titres" else (cat.error ?: "Chargement du catalogue…"), color = Color(0xFFAAB0C5))
            Spacer(Modifier.weight(1f))
            Box(Modifier.background(Color(0xFF232942), RoundedCornerShape(10.dp)).tvFocus(RoundedCornerShape(10.dp), onLogout).padding(horizontal = 16.dp, vertical = 8.dp)) { Text("Se déconnecter", color = Color.White, fontSize = 14.sp) }
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 6.dp)) {
            item(key = "all") { Chip("Tout", cat.cat.isEmpty()) { cat.cat = "" } }
            items(cat.cats, key = { it.id }) { c -> Chip(c.name, cat.cat == c.id) { cat.cat = c.id } }
        }
        Spacer(Modifier.height(10.dp))
        LazyVerticalGrid(columns = GridCells.Adaptive(170.dp), state = grid, horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxSize()) {
            items(shown, key = { it.id }) { m -> MovieCard(m) { onOpen(m) } }
        }
    }
}

private suspend fun snapshotFlowIndex(grid: LazyGridState, set: (Int) -> Unit) {
    androidx.compose.runtime.snapshotFlow { grid.firstVisibleItemIndex }.collect { set(it) }
}

@Composable
fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (on) Accent else Color(0xFF232942), RoundedCornerShape(20.dp)).tvFocus(RoundedCornerShape(20.dp), onClick).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, color = Color.White, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
fun MovieCard(m: Movie, onClick: () -> Unit) {
    Column(Modifier.tvFocus(onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(Color(0xFF141826))) {
            AsyncImage(model = m.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            if (m.rating > 0) Text("★ ${"%.1f".format(m.rating)}", color = Color(0xFFFFD166), fontSize = 12.sp, modifier = Modifier.padding(6.dp).background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Text(m.name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(6.dp))
    }
}

@Composable
fun DetailScreen(api: Xtream, m: Movie, onPlay: () -> Unit) {
    var info by remember { mutableStateOf<MovieInfo?>(null) }
    LaunchedEffect(m.id) { info = try { api.info(m.id) } catch (e: Exception) { null } }
    Box(Modifier.fillMaxSize()) {
        info?.backdrop?.takeIf { it.isNotEmpty() }?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, alpha = 0.25f, modifier = Modifier.fillMaxSize())
        }
        Row(Modifier.fillMaxSize().padding(48.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            AsyncImage(model = m.icon, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.width(280.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(m.name, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
                val i = info
                Text(listOfNotNull(i?.year?.takeIf { it.isNotEmpty() }, if (m.rating > 0) "★ ${"%.1f".format(m.rating)}" else null, i?.duration?.takeIf { it.isNotEmpty() }, i?.genre?.takeIf { it.isNotEmpty() }).joinToString("  ·  "), color = Color(0xFFAAB0C5))
                Box(Modifier.width(240.dp).height(52.dp).background(Accent, RoundedCornerShape(12.dp)).tvFocus(onClick = onPlay), contentAlignment = Alignment.Center) {
                    Text("▶  Lire", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                }
                Text(i?.plot?.ifEmpty { null } ?: if (i == null) "Chargement…" else "Pas de description.", color = Color(0xFFD5D9E8), fontSize = 16.sp, maxLines = 8, overflow = TextOverflow.Ellipsis)
                if (!i?.director.isNullOrEmpty()) Text("Réalisateur : ${i!!.director}", color = Color(0xFFAAB0C5), fontSize = 14.sp)
                if (!i?.cast.isNullOrEmpty()) Text("Distribution : ${i!!.cast}", color = Color(0xFFAAB0C5), fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
