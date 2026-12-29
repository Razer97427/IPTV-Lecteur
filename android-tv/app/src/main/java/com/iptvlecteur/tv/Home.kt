package com.iptvlecteur.tv

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Une rangée de l'accueil. more : onglet et catégorie ouverts par « Tout voir ». */
data class HomeRow(val id: String, val title: String, val kind: Kind, val items: List<Item>, val more: String? = null)

/** Ce que montre le grand bandeau : l'affiche sélectionnée. */
data class Spot(val kind: Kind, val item: Item, val hist: Hist? = null, val tag: String = "")

/** État de l'accueil, conservé quand on ouvre une fiche ou le lecteur. */
class HomeState {
    val list = LazyListState()
    val rows = HashMap<String, LazyListState>()
    var catalogRows by mutableStateOf<List<HomeRow>>(emptyList())
    var spot by mutableStateOf<Spot?>(null)
    var lastKey = ""
    /** À l'affiche : un film récent au hasard parmi les six derniers. */
    fun feature() { catalogRows.firstOrNull { it.kind == Kind.VOD }?.items?.take(6)?.randomOrNull()?.let { spot = Spot(Kind.VOD, it, tag = "À l'affiche") } }
    fun clear() { rows.clear(); catalogRows = emptyList(); spot = null; lastKey = "" }
}

private fun histKey(h: Hist) = "hist:${h.kind}:${h.item.id}"

fun hms(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun Progress(f: Float) {
    Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(3.dp).background(Track)) {
        Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).fillMaxHeight().background(Accent))
    }
}

private const val ROW = 24

/** Nouveautés, mieux notés et rangées par catégorie. Un même titre proposé en plusieurs versions n'apparaît qu'une fois. */
private fun buildRows(vod: List<Item>, vodCats: List<Category>, series: List<Item>, seriesCats: List<Category>): List<HomeRow> {
    fun List<Item>.pick() = asSequence().filter { it.icon.isNotEmpty() }.distinctBy { norm(cleanTitle(it.name)) }.take(ROW).toList()
    val newVod = vod.sortedByDescending { it.added }
    val newSeries = series.sortedByDescending { it.added }
    // les notes de 10 pile viennent presque toujours d'un seul vote : elles fausseraient le classement
    fun List<Item>.top() = filter { it.rating > 0f && it.rating < 9.8f }.sortedByDescending { it.rating }.pick()
    fun byCat(kind: Kind, sorted: List<Item>, cats: List<Category>, seen: List<Item>): List<HomeRow> {
        val groups = sorted.groupBy { it.cat }
        val known = seen.map { it.id }.toHashSet()
        return cats.asSequence().map { c -> c to groups[c.id].orEmpty().pick() }
            // une catégorie qui répète la rangée des nouveautés n'apporte rien
            .filter { (_, l) -> l.size >= 6 && l.count { it.id in known } < l.size / 2 }
            .take(4).map { (c, l) -> HomeRow("${kind.name}-${c.id}", c.name.replace(Regex("^\\[[^]]*]\\s*"), "") + " · " + kind.label, kind, l, c.id) }.toList()
    }
    val rv = newVod.pick(); val rs = newSeries.pick()
    val cv = byCat(Kind.VOD, newVod, vodCats, rv); val cs = byCat(Kind.SERIES, newSeries, seriesCats, rs)
    val out = mutableListOf(
        HomeRow("new-vod", "Nouveaux films", Kind.VOD, rv, ""),
        HomeRow("new-series", "Séries récentes", Kind.SERIES, rs, ""),
        HomeRow("top-vod", "Films les mieux notés", Kind.VOD, vod.top()),
        HomeRow("top-series", "Séries les mieux notées", Kind.SERIES, series.top()),
    )
    for (i in 0 until maxOf(cv.size, cs.size)) { cv.getOrNull(i)?.let { out += it }; cs.getOrNull(i)?.let { out += it } }
    return out.filter { it.items.isNotEmpty() }
}

/**
 * Accueil : un grand bandeau décrit l'affiche sélectionnée (fond, résumé, note, durée, genre),
 * au-dessus des rangées reprises, favoris, nouveautés, mieux notés et catégories.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    api: Xtream, catalogs: Map<Kind, Catalog>, st: HomeState,
    onResume: (Hist) -> Unit, onOpen: (Kind, Item) -> Unit, onPlayLive: (Item) -> Unit, onPlayMovie: (Item) -> Unit, onMore: (Kind, String) -> Unit,
) {
    val ctx = LocalContext.current
    val vod = catalogs.getValue(Kind.VOD); val series = catalogs.getValue(Kind.SERIES); val live = catalogs.getValue(Kind.LIVE)
    LaunchedEffect(api) { listOf(Kind.VOD, Kind.SERIES, Kind.LIVE).forEach { k -> launch { catalogs.getValue(k).ensure(ctx, api, k) } } }
    LaunchedEffect(vod.items, series.items) {
        if (vod.items.isEmpty() && series.items.isEmpty()) { st.catalogRows = emptyList(); return@LaunchedEffect }
        val (a, b) = vod.items to series.items; val (c, d) = vod.cats to series.cats
        st.catalogRows = withContext(Dispatchers.Default) { buildRows(a, c, b, d) }
    }

    fun ok(k: Kind, i: Item) = catalogs[k]?.isHidden(i) != true
    val hist = Library.history.filter { ok(it.kind, it.item) }.distinctBy { it.kind to it.item.id } // une série : son dernier épisode
    val favs = Library.favs.filter { ok(it.kind, it.item) }
    val rows = buildList {
        fun fav(k: Kind, t: String) { val l = favs.filter { it.kind == k }.map { it.item }; if (l.isNotEmpty()) add(HomeRow("fav-$k", t, k, l)) }
        fav(Kind.LIVE, "Mes chaînes favorites")
        Library.recentLive.filter { ok(Kind.LIVE, it) }.let { if (it.isNotEmpty()) add(HomeRow("recent-live", "Chaînes regardées récemment", Kind.LIVE, it)) }
        Library.later.filter { ok(it.kind, it.item) }.let { l ->
            for (k in listOf(Kind.VOD, Kind.SERIES)) l.filter { it.kind == k }.map { it.item }.let { if (it.isNotEmpty()) add(HomeRow("later-$k", if (k == Kind.VOD) "Films à voir plus tard" else "Séries à voir plus tard", k, it)) }
        }
        addAll(st.catalogRows.take(2))
        fav(Kind.VOD, "Mes films favoris"); fav(Kind.SERIES, "Mes séries favorites")
        addAll(st.catalogRows.drop(2))
    }

    // à l'affiche : un film récent au hasard parmi les six derniers
    LaunchedEffect(st.catalogRows) {
        if (st.spot == null) st.feature()
    }

    // les rangées arrivent l'une après l'autre : tant qu'on n'est pas descendu dans la liste, on reste tout en haut
    LaunchedEffect(rows.map { it.id }, hist.isNotEmpty()) { if (st.lastKey.isEmpty()) st.list.scrollToItem(0) }

    val play = remember { FocusRequester() }
    val restore = remember { FocusRequester() }
    var placed by remember { mutableStateOf(false) }
    val ready = st.spot != null
    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        // retour d'une fiche ou du lecteur : on revient sur l'affiche quittée
        if (st.lastKey.isNotEmpty()) repeat(12) { if (!placed) { runCatching { restore.requestFocus() }; delay(50) } }
        if (!placed) runCatching { play.requestFocus() }
    }

    // la lecture sélectionnée vient d'être retirée : on revient au bandeau, plutôt que de perdre la sélection
    val gone = st.lastKey.startsWith("hist:") && hist.none { histKey(it) == st.lastKey }
    val scope = rememberCoroutineScope() // hors de l'effet : « gone » repasse à faux aussitôt, ce qui annulerait l'attente
    LaunchedEffect(gone) { if (gone) { st.lastKey = ""; st.feature(); scope.launch { delay(300); runCatching { play.requestFocus() } } } }

    val dens = androidx.compose.ui.platform.LocalDensity.current
    val pinRow = remember { PinSpec(with(dens) { 34.dp.toPx() }) }
    Banner(api, st.spot, vod.error ?: series.error, play, onResume, onOpen, onPlayLive, onPlayMovie) { placed = true; st.lastKey = "" }
    Box(Modifier.fillMaxSize().padding(start = RAIL), contentAlignment = Alignment.BottomStart) {
        // une rangée à la fois : celle qui est sélectionnée se cale en haut de la zone
        CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides pinRow) {
        LazyColumn(state = st.list, modifier = Modifier.height(ROWS).fillMaxWidth(), contentPadding = PaddingValues(start = 8.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (hist.isNotEmpty()) item(key = "hist") {
                RowTitle("Reprendre la lecture", "appui long : options")
                SideRow(state = st.rows.getOrPut("hist") { LazyListState() }, horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                    itemsIndexed(hist, key = { _, h -> h.url }) { _, h ->
                        val key = histKey(h)
                        Column(Modifier.width(CARD)) {
                            ItemCard(h.item, false, (if (key == st.lastKey) Modifier.focusRequester(restore) else Modifier).fillMaxWidth(),
                                onFocused = { placed = true; st.lastKey = key; st.spot = Spot(h.kind, h.item, h, "Reprendre") }, kindOf = h.kind, onLong = { ItemMenu.open(h.kind, h.item, h) }) { onResume(h) }
                            Progress(h.pos.toFloat() / h.dur.coerceAtLeast(1))
                            Text(h.title.substringAfterLast(" · ", "").ifEmpty { "reste ${hms((h.dur - h.pos).coerceAtLeast(0))}" }, color = Muted, fontSize = 10.sp, maxLines = 1)
                        }
                    }
                }
            }
            items(rows.size, key = { rows[it].id }) { r ->
                val row = rows[r]
                RowTitle(row.title)
                SideRow(state = st.rows.getOrPut(row.id) { LazyListState() }, horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                    itemsIndexed(row.items, key = { _, m -> m.id }) { _, m ->
                        val key = "${row.id}:${m.id}"
                        val isLive = row.kind == Kind.LIVE
                        ItemCard(m, isLive, (if (key == st.lastKey) Modifier.focusRequester(restore) else Modifier).width(if (isLive) 160.dp else CARD),
                            onFocused = { placed = true; st.lastKey = key; st.spot = Spot(row.kind, m, tag = row.title) }, kindOf = row.kind) { if (isLive) onPlayLive(m) else onOpen(row.kind, m) }
                    }
                    if (row.more != null) item(key = "more") {
                        Box(Modifier.width(CARD).aspectRatio(2f / 3f).tvFocus(RoundedCornerShape(8.dp)) { onMore(row.kind, row.more) }.background(Panel), contentAlignment = Alignment.Center) {
                            Text("Tout voir", color = Color.White, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
        }
    }
}

private val CARD = 100.dp
/** Hauteur de la zone des rangées, en bas de l'écran. */
private val ROWS = 266.dp

@Composable
private fun RowTitle(t: String, hint: String = "") {
    Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(t, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        if (hint.isNotEmpty()) Text(hint, color = Muted, fontSize = 11.sp)
    }
}

/** Infos chargées pour le bandeau. */
private data class SpotInfo(val item: Item, val info: Info? = null, val seasons: Int = 0, val progs: List<Programme> = emptyList())

@Composable
private fun Banner(
    api: Xtream, spot: Spot?, error: String?, play: FocusRequester,
    onResume: (Hist) -> Unit, onOpen: (Kind, Item) -> Unit, onPlayLive: (Item) -> Unit, onPlayMovie: (Item) -> Unit, onFocus: () -> Unit,
) {
    var data by remember { mutableStateOf<SpotInfo?>(null) }
    LaunchedEffect(spot?.kind, spot?.item?.id) {
        val s = spot ?: return@LaunchedEffect
        delay(350) // on laisse passer les défilements rapides
        data = try {
            when (s.kind) {
                Kind.VOD -> SpotInfo(s.item, Tmdb.fill(Kind.VOD, s.item, api.vodInfo(s.item.id)))
                Kind.SERIES -> api.seriesInfo(s.item.id).let { SpotInfo(s.item, Tmdb.fill(Kind.SERIES, s.item, it.info), it.seasons.size) }
                else -> SpotInfo(s.item, progs = NowCache.complete(api, s.item, NowCache.get(api, s.item.id)))
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { SpotInfo(s.item) }
    }
    val d = data?.takeIf { it.item.id == spot?.item?.id }
    Backdrop(d?.info?.backdrop.orEmpty())
    Box(Modifier.fillMaxWidth().padding(start = RAIL).height(274.dp)) {
        if (spot == null) {
            Text(if (error != null) "Chargement impossible : $error" else "Chargement du catalogue…", color = Muted, fontSize = 16.sp, modifier = Modifier.align(Alignment.CenterStart).padding(28.dp))
            return@Box
        }
        Column(Modifier.fillMaxHeight().fillMaxWidth(.66f).padding(start = 16.dp, top = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (spot.tag.isNotEmpty()) Text(spot.tag, color = Soft, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            Text(spot.item.name, color = Color.White, fontSize = 32.sp, lineHeight = 37.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val i = d?.info
            val n = d?.seasons ?: 0
            val meta = metaLine(if (spot.kind == Kind.SERIES) i?.copy(duration = "") else i, spot.item.rating, if (n > 0) "$n saison" + (if (n > 1) "s" else "") else "",
                spot.hist?.let { "reste " + shortTime(hms((it.dur - it.pos).coerceAtLeast(60_000)).let { t -> if (t.count { c -> c == ':' } == 1) "0:$t" else t }) }.orEmpty())
            if (meta.isNotEmpty()) Text(meta, color = Soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val text = if (spot.kind == Kind.LIVE) {
                val f = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
                d?.progs?.take(2)?.joinToString("\n") { "${f.format(Date(it.start * 1000))}  ${it.title}" }.orEmpty().ifEmpty { if (d != null) "Pas de programme pour cette chaîne." else "" }
            } else i?.plot?.trim().orEmpty().ifEmpty { if (d != null) "Aucune description fournie pour ce titre." else "" }
            Text(text, color = Soft, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val label = when { spot.hist != null -> "▶  Reprendre"; spot.kind == Kind.SERIES -> "Voir les épisodes"; spot.kind == Kind.LIVE -> "▶  Regarder"; else -> "▶  Lire" }
                HeroButton(label, true, Modifier.focusRequester(play), onFocus) {
                    when { spot.hist != null -> onResume(spot.hist); spot.kind == Kind.SERIES -> onOpen(Kind.SERIES, spot.item); spot.kind == Kind.LIVE -> onPlayLive(spot.item); else -> onPlayMovie(spot.item) }
                }
                if (spot.kind == Kind.VOD || spot.hist != null && spot.kind == Kind.SERIES) HeroButton("Détails", false, Modifier, onFocus) { onOpen(spot.kind, spot.item) }
                val fav = Library.isFav(spot.kind, spot.item)
                HeroButton(if (fav) "★  Favori" else "☆  Favori", false, Modifier, onFocus) { Library.toggleFav(spot.kind, spot.item) }
            }
        }
    }
}

@Composable
private fun HeroButton(label: String, main: Boolean, m: Modifier, onFocus: () -> Unit, onClick: () -> Unit) = Btn(label, m, on = main, size = 15, onFocused = onFocus, onClick = onClick)

/** Rangée horizontale : l'affiche choisie reste vers la gauche, une affiche déjà passée restant visible. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SideRow(state: LazyListState, horizontalArrangement: Arrangement.Horizontal, contentPadding: PaddingValues, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val d = androidx.compose.ui.platform.LocalDensity.current
    val pin = remember { PinSpec(with(d) { 122.dp.toPx() }) }
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides pin) { LazyRow(state = state, horizontalArrangement = horizontalArrangement, contentPadding = contentPadding, content = content) }
}
