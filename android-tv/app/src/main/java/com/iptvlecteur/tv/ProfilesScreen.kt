package com.iptvlecteur.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val COLORS = listOf(Color(0xFF4A6572), Color(0xFF7A4B50), Color(0xFF4B6B57), Color(0xFF7A6638), Color(0xFF55587A), Color(0xFF6B5A4C))

/** « Qui regarde ? » : choix, ajout, renommage et suppression des profils. */
@Composable
fun ProfilesScreen(onPick: (Profile) -> Unit, onLogin: (Profile?) -> Unit) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf<Profile?>(null) }
    var rename by remember { mutableStateOf<Profile?>(null) }
    var del by remember { mutableStateOf<Profile?>(null) }
    var adding by remember { mutableStateOf(false) }
    var phone by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    val f = remember { FocusRequester() }
    val list = Profiles.list.toList()
    LaunchedEffect(list.size) { delay(80); runCatching { f.requestFocus() } }
    // le profil actif, sinon n'importe lequel qui a un abonnement utilisable
    val base = Profiles.active?.takeIf { it.ready } ?: list.firstOrNull { it.ready }
    Column(Modifier.fillMaxSize().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(26.dp, Alignment.CenterVertically)) {
        Text("Qui regarde ?", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(10.dp)) {
            itemsIndexed(list, key = { _, p -> p.id }) { i, p ->
                val sel = p.id == Profiles.activeId || (i == 0 && Profiles.active == null)
                Tile(p.name, p.name.take(1).uppercase(), COLORS[i % COLORS.size], if (p.ready) "" else "mot de passe à saisir", if (sel) Modifier.focusRequester(f) else Modifier, { menu = p }) { if (p.ready) onPick(p) else onLogin(p) }
            }
            item(key = "add") { Tile("Ajouter", "+", Panel, "", if (list.isEmpty()) Modifier.focusRequester(f) else Modifier, null) { adding = true } }
        }
        Text("Chaque profil a ses favoris, sa liste et son historique.  Appui long : renommer ou supprimer.", color = Muted, fontSize = 14.sp)
    }
    if (adding) MenuBox("Ajouter un profil", acts = buildList {
        if (base != null) add(Act("Avec le même abonnement") { naming = true })
        add(Act("Avec un autre abonnement") { onLogin(null) })
        add(Act("📱  Depuis le téléphone") { phone = true })
    }) { adding = false }
    if (naming && base != null) NameBox("Nom du profil", "", { naming = false }) { Profiles.put(base.copy(id = Profiles.newId(), name = it)) }
    if (phone) PhoneDialog { phone = false }
    menu?.let { p -> MenuBox(p.name, acts = listOf(Act("Renommer") { rename = p }, Act("Modifier l'abonnement") { onLogin(p) }, Act("Supprimer ce profil") { del = p })) { menu = null } }
    rename?.let { p -> NameBox("Nouveau nom", p.name, { rename = null }) { n -> Profiles.list.firstOrNull { it.id == p.id }?.let { Profiles.put(it.copy(name = n)) } } }
    del?.let { p ->
        ConfirmBox("Supprimer « ${p.name} » ?", "Ses favoris, sa liste et son historique seront effacés.", "Supprimer", { del = null }) {
            if (p.ready && Profiles.list.none { it.id != p.id && it.server == p.server && it.user == p.user }) Catalog.deleteCaches(ctx, p.api().id)
            Profiles.remove(ctx, p.id)
        }
    }
}

@Composable
private fun Tile(name: String, letter: String, c: Color, sub: String, m: Modifier, onLong: (() -> Unit)?, onClick: () -> Unit) {
    val s = RoundedCornerShape(14.dp)
    Column(m.width(150.dp).tvFocus(s, onLongClick = onLong, onClick = onClick).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(96.dp).background(c, CircleShape), contentAlignment = Alignment.Center) { Text(letter, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.SemiBold) }
        Text(name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (sub.isNotEmpty()) Text(sub, color = Color(0xFFFFD166), fontSize = 11.sp)
    }
}
