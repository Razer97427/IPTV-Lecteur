package com.iptvlecteur.tv

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.delay

/**
 * Fenêtre par-dessus l'écran, qui garde le focus. Quand elle s'ouvre par un appui (long) sur OK, la touche est
 * encore enfoncée : on ignore cet appui pour ne pas valider aussitôt le premier choix.
 */
@Composable
fun TvDialog(onClose: () -> Unit, align: Alignment = Alignment.Center, dim: Float = .7f, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val view = LocalView.current
        SideEffect { (view.parent as? DialogWindowProvider)?.window?.setDimAmount(dim) }
        val armed = remember { booleanArrayOf(false) }
        Box(Modifier.fillMaxSize().onPreviewKeyEvent { k: androidx.compose.ui.input.key.KeyEvent ->
            val e = k.nativeKeyEvent
            val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (ok && e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) armed[0] = true
            ok && !armed[0]
        }, contentAlignment = align) { content() }
    }
}

class Act(val label: String, val run: () -> Unit)

/** Petit menu d'actions. */
@Composable
fun MenuBox(title: String, sub: String = "", acts: List<Act>, onClose: () -> Unit) {
    val f = remember { FocusRequester() }
    TvDialog(onClose) {
        LaunchedEffect(Unit) { delay(60); runCatching { f.requestFocus() } }
        Column(Modifier.width(430.dp).background(Sheet, RoundedCornerShape(14.dp)).padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, color = Muted, fontSize = 13.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(6.dp), modifier = Modifier.heightIn(max = 330.dp)) {
                itemsIndexed(acts) { i, a -> MenuRow(a.label, false, if (i == 0) Modifier.focusRequester(f) else Modifier) { onClose(); a.run() } }
            }
        }
    }
}

@Composable
fun MenuRow(label: String, on: Boolean, m: Modifier = Modifier, onClick: () -> Unit) {
    Btn((if (on) "✓  " else "") + label, m.fillMaxWidth(), on = on, size = 15, fill = true, onClick = onClick)
}

fun isWebUrl(t: String) = runCatching { java.net.URI(t.trim()).let { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrEmpty() } }.getOrDefault(false)

/** Saisie d'un nom court ou d'une adresse. */
@Composable
fun NameBox(title: String, initial: String, onClose: () -> Unit, max: Int = 20, address: Boolean = false, onOk: (String) -> Unit) {
    var t by remember { mutableStateOf(initial) }
    val f = remember { FocusRequester() }
    TvDialog(onClose, Alignment.TopCenter) {
        LaunchedEffect(Unit) { delay(60); runCatching { f.requestFocus() } }
        Column(Modifier.padding(top = 60.dp).background(Sheet, RoundedCornerShape(14.dp)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(t, { t = it.take(max) }, singleLine = true, modifier = Modifier.width(if (address) 620.dp else 420.dp).focusRequester(f),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = if (address) androidx.compose.ui.text.input.KeyboardType.Uri else androidx.compose.ui.text.input.KeyboardType.Text, imeAction = androidx.compose.ui.text.input.ImeAction.Done))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Pill("Valider", true) { if (if (address) isWebUrl(t) else t.isNotBlank()) { onClose(); onOk(t.trim()) } }
                Pill("Annuler", false, onClose)
            }
        }
    }
}

/** Menu ouvert par un appui long sur une affiche ou une chaîne. */
object ItemMenu {
    class Target(val kind: Kind, val item: Item, val hist: Hist?)
    var target by mutableStateOf<Target?>(null)
    fun open(k: Kind, i: Item, h: Hist? = null) { target = Target(k, i, h) }
}

@Composable
fun ItemMenuHost(onOpen: (Kind, Item) -> Unit, onProgramme: (Item) -> Unit) {
    val t = ItemMenu.target ?: return
    val (k, i) = t.kind to t.item
    val acts = buildList {
        if (k == Kind.LIVE) add(Act(if (i.archive > 0) "🗓  Programme et replay (${i.archive} j)" else "🗓  Programme") { onProgramme(i) })
        add(Act(if (Library.isFav(k, i)) "★  Retirer des favoris" else "☆  Ajouter aux favoris") { Library.toggleFav(k, i) })
        if (k != Kind.LIVE) {
            add(Act(if (Library.isLater(k, i)) "✓  Retirer de « Plus tard »" else "🕒  Voir plus tard") { Library.toggleLater(k, i) })
            add(Act("Ouvrir la fiche") { onOpen(k, i) })
        }
        t.hist?.let { h -> add(Act("✕  Retirer de la reprise") { Library.removeHist(h) }) }
    }
    MenuBox(i.name, acts = acts) { ItemMenu.target = null }
}
