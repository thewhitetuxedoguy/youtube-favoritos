package com.fotos.ytfav

import kotlinx.coroutines.flow.map
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.border
import androidx.room.withTransaction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import com.fotos.ytfav.ui.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/* ---------------- Lista que carrega mais ao rolar ---------------- */

/** Estado de uma lista paginada do YouTube; fica guardado enquanto a tela existir. */
class Pager(
    private val quick: (suspend () -> List<Browse.Item>)? = null,
    /** Filtro feito no app (ex.: duração digitada): só entra o que passa, e a leitura continua até achar. */
    val keep: ((Browse.Item) -> Boolean)? = null,
    private val load: suspend (start: Int) -> Browse.Page,
) {
    /** Quantos itens do YouTube já foram vistos (com filtro, mostra o quanto procurou). */
    var scanned by mutableIntStateOf(0)
    var items by mutableStateOf<List<Browse.Item>>(emptyList())
    /** O que aparece enquanto a primeira página não chega (vídeos já guardados ou do RSS). */
    var preview by mutableStateOf<List<Browse.Item>>(emptyList())
    private var quickDone = false
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var hasMore by mutableStateOf(true)
    var page by mutableStateOf<Browse.Page?>(null)
    private var cursor = 0

    /**
     * A leitura roda num escopo do próprio Pager, e não no da tela: rolar, recompor ou a lista crescer
     * no meio da procura não cancela a leitura (antes isso virava o erro "scope left the composition").
     */
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    /** A tela saiu: para a leitura em andamento. */
    fun close() { scope.cancel() }

    /** Pede mais itens; se já estiver lendo, não faz nada. */
    fun load() { if (!loading && hasMore) scope.launch { more() } }

    private suspend fun more() {
        if (loading || !hasMore) return
        loading = true; error = null
        val q = quick
        if (!quickDone && items.isEmpty() && q != null && keep == null) {
            quickDone = true
            runCatching { q() }.getOrNull()?.let { preview = it }
        }
        try {
            // O ponto de leitura no YouTube anda pelo que veio, não pelo que aparece:
            // vídeos repetidos somem da grade sem fazer a lista parar.
            val known = items.map { it.id }.toHashSet()
            val add = ArrayList<Browse.Item>()
            var tries = 0
            while (true) {
                val p = load(cursor)
                if (page == null) page = p
                cursor += p.items.size
                scanned = cursor
                val k = keep
                p.items.forEach { if ((k == null || k(it)) && known.add(it.id)) add += it }
                hasMore = p.hasMore && p.items.isNotEmpty()
                // Com filtro, continua lendo até juntar uns vídeos que caibam (até 8 leituras por vez).
                if (k == null) { if (add.isNotEmpty() || !hasMore || ++tries >= 3) break }
                else {
                    if (add.size >= 6 || !hasMore || ++tries >= 8) break
                    if (add.isNotEmpty()) { items = items + add; add.forEach { known.add(it.id) }; add.clear() }
                }
            }
            items = items + add
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Cancelamento não é erro: não mostra mensagem.
        } catch (e: Throwable) { error = friendlyError(e) }
        finally { loading = false }
    }
}

@Composable
private fun LoadingRow(text: String) {
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(22.dp), color = Hud.link)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted)
    }
}

@Composable
private fun ErrorRow(err: String, retry: () -> Unit) {
    GameBox(Modifier.fillMaxWidth().padding(8.dp), double = false) {
        Text("Não consegui carregar: $err", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        BlockButton("Tentar de novo", retry, variant = Btn.Gold, small = true)
    }
}

/** Grade de 2 colunas, como no YouTube, que pede mais itens quando chega perto do fim. */
@Composable
fun PagedGrid(pager: Pager, loadingText: String, header: @Composable () -> Unit = {}, emptyText: String = "Essa lista está vazia.", onItem: (Browse.Item) -> Unit) {
    val scope = rememberCoroutineScope()
    val state = rememberLazyGridState()
    LaunchedEffect(pager) { if (pager.items.isEmpty()) pager.load() }
    val nearEnd by remember { derivedStateOf { (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= state.layoutInfo.totalItemsCount - 6 } }
    LaunchedEffect(nearEnd, pager.items.size) { if (nearEnd && pager.items.isNotEmpty()) pager.load() }
    val shown = if (pager.items.isEmpty()) pager.preview else pager.items
    val seenIds by remember { app.db.videos().seenIds().map { it.toHashSet() } }.collectAsStateWithLifecycle(initialValue = emptySet())
    LazyVerticalGrid(GridCells.Fixed(2), state = state, contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(span = { GridItemSpan(2) }) { header() }
        itemsIndexed(shown, key = { _, it -> it.id }) { _, it -> GridTile(it, seen = !it.isChannel && !it.isPlaylist && it.id in seenIds) { onItem(it) } }
        if (pager.loading) item(span = { GridItemSpan(2) }) { LoadingRow(if (pager.keep != null && pager.scanned > 0) "Procurando vídeos que caibam no filtro... (${pager.scanned} vistos)"
            else if (shown.isEmpty()) loadingText else if (pager.items.isEmpty()) "Buscando a lista completa..." else "Carregando mais...") }
        pager.error?.let { e -> item(span = { GridItemSpan(2) }) { ErrorRow(e) { pager.load() } } }
        if (!pager.loading && pager.error == null && shown.isEmpty() && !pager.hasMore)
            item(span = { GridItemSpan(2) }) { EmptyState(R.drawable.ic_summary, "Nada aqui", if (pager.keep != null) "Nenhum vídeo nessa duração entre os ${pager.scanned} vistos. Ajuste os filtros." else emptyText) }
    }
}

@Composable
private fun GridTile(it: Browse.Item, seen: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)) {
        Box {
            AsyncImage(it.thumb, null, Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Hud.primaryLight), contentScale = ContentScale.Crop)
            val badge = if (it.isChannel) "Canal" else if (it.isPlaylist) (it.count?.let { c -> "$c vídeos" } ?: "Playlist") else dur(it.durationSec)
            badge?.let { b ->
                Text(b, Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xCC000000)).padding(horizontal = 4.dp),
                    color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
            if (it.membersOnly) Box(Modifier.align(Alignment.TopStart).padding(4.dp)) { Tag("SÓ MEMBROS", StateColor.members) }
            // Visto: etiqueta verde no canto oposto ao de só membros.
            if (seen) Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) { Tag("VISTO", StateColor.seen) }
        }
        Spacer(Modifier.height(4.dp))
        Text(it.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Browse.views(it.views)?.let { v -> Text(v, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted) }
    }
}

private fun NavHostController.openItem(scope: kotlinx.coroutines.CoroutineScope, it: Browse.Item) {
    if (it.isChannel) navigate("channel/${it.id}")
    else if (it.isPlaylist) navigate("ytlist/${it.id}?t=${Uri.encode(it.title)}")
    else scope.launch { val v = Browse.ensureVideo(it); navigate("video/${v.id}") }
}

/* ---------------- Botão de seguir canal ---------------- */

@Composable
fun FollowButton(channelId: String) {
    val followed by remember(channelId) { app.db.channels().watch(channelId) }.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    if (followed != null) { Tag("SEGUINDO", Hud.success); return }
    Column(horizontalAlignment = Alignment.End) {
        BlockButton(if (busy) "Seguindo..." else "Seguir canal", {
            busy = true; msg = null
            scope.launch { try { Browse.follow(channelId) } catch (e: Throwable) { msg = friendlyError(e) }; busy = false }
        }, variant = Btn.Gold, small = true, enabled = !busy)
        msg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Hud.danger) }
    }
}

/* ---------------- Tela do canal ---------------- */

@Composable
fun ChannelScreen(nav: NavHostController, channelId: String) {
    val ch by remember(channelId) { app.db.channels().watch(channelId) }.collectAsStateWithLifecycle(initialValue = null)
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var filt by remember { mutableStateOf(Filters.loadChannel()) }
    var showFilters by remember { mutableStateOf(false) }
    var oldN by remember { mutableIntStateOf(0) }
    val videos = remember(channelId, filt) {
        val f = filt
        when (f.sort) {
            1 -> Pager(keep = f.keep) { Browse.popular(channelId, it) }
            2 -> Pager(keep = f.keep) { Browse.oldest(channelId, it) { n -> oldN = n } }
            else -> Pager({ Browse.quickVideos(channelId) }, f.keep) { Browse.list(Browse.channelVideosUrl(channelId), it) }
        }
    }
    val shorts = remember(channelId) { Pager { Browse.list(Browse.channelShortsUrl(channelId), it) } }
    val lists = remember(channelId) { Pager { Browse.list(Browse.channelPlaylistsUrl(channelId), it) } }
    // Trocou o filtro ou saiu da tela: a leitura para, em vez de seguir em segundo plano.
    DisposableEffect(videos) { onDispose { videos.close() } }
    DisposableEffect(shorts, lists) { onDispose { shorts.close(); lists.close() } }
    val name = ch?.name ?: videos.page?.channelName ?: videos.items.firstOrNull()?.channelName ?: "Canal"
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
            Spacer(Modifier.width(10.dp))
            ch?.avatarUrl?.let { AsyncImage(it, null, Modifier.size(36.dp).clip(CircleShape)); Spacer(Modifier.width(8.dp)) }
            Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (ch != null) BlockButton("Editar", { editing = true }, variant = Btn.Ghost, small = true) else FollowButton(channelId)
        }
        Segmented(listOf("Vídeos", "Shorts", "Playlists"), tab, { tab = it }, Modifier.padding(horizontal = 12.dp).fillMaxWidth())
        val pager = when (tab) { 0 -> videos; 1 -> shorts; else -> lists }
        if (tab == 0) FilterBar(filt.channelLabel(), { showFilters = true }, { filt = Filters(); Filters.saveChannel(filt) },
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        key(tab, pager) {
            PagedGrid(pager, when (tab) {
                0 -> if (filt.sort == 2) "Lendo todos os vídeos do canal para pôr os antigos primeiro...${if (oldN > 0) " ($oldN)" else ""}" else "Buscando os vídeos do canal..."
                1 -> "Buscando os shorts..."; else -> "Buscando as playlists..." }) { nav.openItem(scope, it) }
        }
    }
    if (showFilters) FilterDialog(filt, false, { f -> filt = f; Filters.saveChannel(f); showFilters = false }) { showFilters = false }
    if (editing) ch?.let { c -> ChannelDialog(c) { editing = false } }
}

/* ---------------- Playlist publicada no YouTube ---------------- */

@Composable
fun RemotePlaylistScreen(nav: NavHostController, listId: String, title: String) {
    val scope = rememberCoroutineScope()
    val pager = remember(listId) { Pager { Browse.list(Browse.playlistUrl(listId), it, 50) } }
    DisposableEffect(pager) { onDispose { pager.close() } }
    var saving by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
            Spacer(Modifier.width(10.dp))
            Text(pager.page?.title ?: title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        if (pager.items.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun playAll(audio: Boolean) = scope.launch {
                val q = Browse.videosFor(pager.items)
                val t = PlayerHolder.playQueue(pager.page?.title ?: title, q, audio = audio)
                if (t >= 0) { nav.navigate("player"); if (pager.hasMore) Browse.continueQueue(listId, t) }
            }
            BlockButton("Tocar tudo", { playAll(false) }, Modifier.weight(1f), small = true)
            BlockButton("Ouvir tudo", { playAll(true) }, Modifier.weight(1f), Btn.Secondary, small = true)
            BlockButton(saving ?: "Salvar", { scope.launch {
                saving = "Salvando..."
                saving = runCatching { Browse.importPlaylist(listId, pager.page?.title ?: title) { n -> saving = "Salvando $n..." } }
                    .fold({ "Salva (${it.second})" }, { "Não salvou" })
            } }, variant = Btn.Ghost, small = true, enabled = saving == null)
        }
        PagedGrid(pager, "Buscando os vídeos da playlist...") { item ->
            if (item.isPlaylist) nav.openItem(scope, item)
            else scope.launch {
                // Só o vídeo escolhido vai para o banco agora; a fila é montada se você tocar na playlist.
                Browse.ensureVideo(item)
                PlaylistCtx.setRemote(pager.page?.title ?: title, pager.items, if (pager.hasMore) listId else null)
                nav.navigate("video/${item.id}?pl=1")
            }
        }
    }
}

/* ---------------- Pesquisa ---------------- */

/** Fica guardado ao trocar de aba, para a pesquisa não se perder. */
object SearchState {
    var query by mutableStateOf("")
    var pager by mutableStateOf<Pager?>(null)
    var filters by mutableStateOf(Filters.loadSearch())
    private val prefs get() = App.app.getSharedPreferences("busca", android.content.Context.MODE_PRIVATE)
    /** Pesquisas recentes, guardadas no celular (continuam depois de fechar o app). */
    var history by mutableStateOf(prefs.getString("recentes", "")!!.split("\n").filter { it.isNotBlank() })
        private set
    fun remember(t: String) { history = (listOf(t) + history.filter { it != t }).take(8); prefs.edit().putString("recentes", history.joinToString("\n")).apply() }
    fun clear() { history = emptyList(); prefs.edit().remove("recentes").apply() }
}

@Composable
fun SearchScreen(nav: NavHostController) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var text by rememberSaveable { mutableStateOf(SearchState.query) }
    fun go(q: String = text) {
        val t = q.trim(); if (t.isEmpty()) return
        text = t; focus.clearFocus()
        SearchState.query = t
        SearchState.remember(t)
        val f = SearchState.filters
        val sp = f.sp()
        SearchState.pager?.close()
        SearchState.pager = Pager(keep = f.keep) { start -> Browse.search(t, start, sp = sp) }
    }
    var showFilters by remember { mutableStateOf(false) }
    fun setFilters(f: Filters) {
        SearchState.filters = f; Filters.saveSearch(f)
        if (SearchState.query.isNotBlank() && SearchState.pager != null) go(SearchState.query)
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ScreenHeader("Busca", "Pesquise no YouTube inteiro") { SettingsButton() }
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(text, { text = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Pesquisar vídeos") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { go() }),
                // Limpar volta para as pesquisas recentes.
                trailingIcon = if (text.isNotEmpty() || SearchState.pager != null) { {
                    IconButton({ text = ""; SearchState.query = ""; SearchState.pager?.close(); SearchState.pager = null }) {
                        Icon(Icons.Default.Close, "Limpar a busca", tint = Hud.link)
                    }
                } } else null)
            Spacer(Modifier.width(8.dp))
            BlockButton("Buscar", { go() }, small = true)
        }
        FilterBar(SearchState.filters.searchLabel(), { showFilters = true }, { setFilters(Filters()) }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        if (showFilters) FilterDialog(SearchState.filters, true, { f -> showFilters = false; setFilters(f) }) { showFilters = false }
        val p = SearchState.pager
        if (p == null) {
            if (SearchState.history.isNotEmpty()) Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pesquisas recentes", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton({ SearchState.clear() }) { Text("Limpar") }
                }
                SearchState.history.forEach { h ->
                    Text(h, style = MaterialTheme.typography.bodyLarge, color = Hud.link, modifier = Modifier.fillMaxWidth().clickable { go(h) }.padding(horizontal = 20.dp, vertical = 12.dp))
                }
            } else EmptyState(R.drawable.ic_news, "Pesquise qualquer vídeo", "Os resultados ficam só aqui e não entram nas Novidades.")
            return@Column
        }
        key(p) { SearchResults(nav, p) }
    }
}

@Composable
private fun SearchResults(nav: NavHostController, pager: Pager) {
    val scope = rememberCoroutineScope()
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(pager) { if (pager.items.isEmpty()) pager.load() }
    val nearEnd by remember { derivedStateOf { (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= state.layoutInfo.totalItemsCount - 4 } }
    LaunchedEffect(nearEnd, pager.items.size) { if (nearEnd && pager.items.isNotEmpty()) pager.load() }
    val shown = if (pager.items.isEmpty()) pager.preview else pager.items
    LazyColumn(state = state, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(pager.items, key = { _, it -> it.id }) { _, it -> ResultRow(nav, it) { nav.openItem(scope, it) } }
        if (pager.loading) item { LoadingRow(if (pager.keep != null && pager.scanned > 0) "Procurando vídeos que caibam no filtro... (${pager.scanned} vistos)"
            else if (pager.items.isEmpty()) "Pesquisando no YouTube..." else "Carregando mais...") }
        pager.error?.let { e -> item { ErrorRow(e) { pager.load() } } }
        if (!pager.loading && pager.error == null && shown.isEmpty() && !pager.hasMore)
            item { EmptyState(R.drawable.ic_summary, "Nada encontrado", if (pager.keep != null) "Nenhum vídeo nessa duração entre os ${pager.scanned} vistos. Ajuste os filtros." else "Tente outras palavras.") }
    }
}

@Composable
private fun ResultRow(nav: NavHostController, it: Browse.Item, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)) {
        Box {
            AsyncImage(it.thumb, null, Modifier.width(150.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Hud.primaryLight), contentScale = ContentScale.Crop)
            (if (it.isChannel) "Canal" else if (it.isPlaylist) "Playlist" else dur(it.durationSec))?.let { d ->
                Text(d, Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xCC000000)).padding(horizontal = 4.dp),
                    color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(it.title, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            it.channelName?.let { c ->
                Text(c, style = MaterialTheme.typography.bodySmall, color = Hud.link, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = it.channelId != null) { nav.navigate("channel/${it.channelId}") }.padding(vertical = 2.dp))
            }
            Browse.views(it.views)?.let { v -> Text(v, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted) }
        }
    }
}

/* ---------------- Biblioteca: suas playlists e downloads ---------------- */

@Composable
fun BibliotecaScreen(nav: NavHostController) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ScreenHeader("Biblioteca", "Histórico, suas playlists e downloads") { SettingsButton() }
        Segmented(listOf("Histórico", "Playlists", "Downloads"), tab, { tab = it }, Modifier.padding(horizontal = 16.dp).fillMaxWidth())
        when (tab) { 0 -> HistoryPane(nav); 1 -> PlaylistsPane(nav); else -> DownloadsScreen(nav, embedded = true) }
    }
}

/** Em cima o que ficou pela metade, embaixo o que você já assistiu, do mais recente para o mais antigo. */
@Composable
private fun HistoryPane(nav: NavHostController) {
    val going by remember { app.db.videos().inProgress() }.collectAsStateWithLifecycle(initialValue = null)
    val done by remember { app.db.videos().history() }.collectAsStateWithLifecycle(initialValue = null)
    val g = going ?: return; val d = done ?: return
    if (g.isEmpty() && d.isEmpty()) {
        EmptyState(R.drawable.ic_notebook, "Nada assistido ainda", "Os vídeos que você começar aparecem aqui, para continuar de onde parou.")
        return
    }
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    Box(Modifier.fillMaxSize()) {
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (g.isNotEmpty()) {
            item(key = "h1") { HistoryHeader("Continuar de onde parou", g.size) }
            items(g, key = { "c" + it.v.id }) { r -> HistoryRow(r, true, { nav.navigate("video/${r.v.id}") }) {
                val v = r.v
                scope.launch {
                    app.db.videos().complete(v.id, System.currentTimeMillis())
                    snack.currentSnackbarData?.dismiss()
                    // Desfazer devolve o ponto em que parou.
                    if (snack.showSnackbar("Marcado como completo", "Desfazer", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed)
                        app.db.videos().restoreProgress(v.id, v.seen, v.positionMs, v.watchedAt)
                }
            } }
        }
        item(key = "h2") { HistoryHeader("Histórico", d.size) }
        if (d.isEmpty()) item(key = "h2e") { Text("Os vídeos que você terminar ou marcar como completos aparecem aqui.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted) }
        items(d, key = { "h" + it.v.id }) { r -> HistoryRow(r, false, { nav.navigate("video/${r.v.id}") }, null) }
    }
    SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun HistoryHeader(title: String, n: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.Bottom) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        Text("$n", style = MaterialTheme.typography.labelLarge, color = Hud.textMuted)
    }
}

@Composable
private fun HistoryRow(r: VideoRow, going: Boolean, open: () -> Unit, complete: (() -> Unit)?) {
    val v = r.v
    GameBox(Modifier.fillMaxWidth().clickable(onClick = open), double = false, pad = 8.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Hud.primaryLight)) {
                AsyncImage(v.thumbnail, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                val ds = v.durationSec ?: 0
                if (going && ds > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth((v.positionMs / 1000f / ds).coerceIn(0.03f, 1f)).height(4.dp).background(Hud.secondary))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                r.channelName?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Hud.link, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                val sub = if (going) {
                    val at = dur((v.positionMs / 1000).toInt()) ?: "0:00"
                    v.durationSec?.let { "Parou em $at de ${dur(it)}" } ?: "Parou em $at"
                } else "Assistido ${ago(v.watchedAt).ifBlank { "" }}".trim()
                Text(sub, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, maxLines = 1)
            }
            complete?.let {
                Spacer(Modifier.width(4.dp))
                // Ícone de 48 dp no lugar do botão largo: o título ganha espaço. Dá para desfazer.
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).border(2.dp, StateColor.seen, RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "Marcar como completo", onClick = it).semantics { contentDescription = "Marcar como completo" },
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Check, null, tint = StateColor.seen, modifier = Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun PlaylistsPane(nav: NavHostController) {
    val lists by remember { app.db.playlists().all() }.collectAsStateWithLifecycle(initialValue = null)
    var creating by remember { mutableStateOf(false) }
    var pasting by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BlockButton("Colar link do YouTube", { pasting = true }, Modifier.weight(1.4f), small = true)
            BlockButton("Nova playlist", { creating = true }, Modifier.weight(1f), Btn.Ghost, small = true)
        }
        val l = lists ?: return@Column
        if (l.isEmpty()) {
            EmptyState(R.drawable.ic_notebook, "Nenhuma playlist ainda", "Cole o link de uma playlist do YouTube, crie uma aqui ou toque em Salvar em playlist na tela de um vídeo.")
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(l, key = { _, it -> it.id }) { _, p ->
                GameBox(Modifier.fillMaxWidth().clickable { nav.navigate("playlist/${p.id}") }, double = false, pad = 10.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AsyncImage(p.thumb, null, Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Hud.primaryLight), contentScale = ContentScale.Crop)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${p.count} ${if (p.count == 1) "vídeo" else "vídeos"}", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                        }
                    }
                }
            }
        }
    }
    if (creating) NameDialog("Nova playlist", "", { creating = false }) { name -> app.scope.launch { app.db.playlists().create(Playlist(name = name)) } }
    if (pasting) PastePlaylistDialog { pasting = false }
}

/** Cola o link de uma playlist do YouTube e copia todos os vídeos dela para uma playlist sua. */
@Composable
private fun PastePlaylistDialog(close: () -> Unit) {
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    var text by remember { mutableStateOf(clip.getText()?.text?.takeIf { Browse.playlistIdFrom(it) != null } ?: "") }
    var busy by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (busy == null) close() }, containerColor = Hud.surface,
        title = { Text("Adicionar playlist do YouTube", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                OutlinedTextField(text, { text = it; msg = null }, Modifier.fillMaxWidth(), singleLine = true, enabled = busy == null && !done,
                    placeholder = { Text("Link da playlist") })
                Text("No YouTube, abra a playlist, toque em Compartilhar e em Copiar link.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.padding(top = 6.dp))
                busy?.let { Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), color = Hud.link); Spacer(Modifier.width(8.dp)); Text(it) } }
                msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (done) Hud.successText else Hud.dangerText, modifier = Modifier.padding(top = 10.dp)) }
            }
        },
        confirmButton = {
            if (done) BlockButton("Fechar", close, small = true)
            else BlockButton("Adicionar", {
                val id = Browse.playlistIdFrom(text)
                if (id == null) { msg = "Esse link não é de uma playlist. Ele precisa ter list= no endereço."; return@BlockButton }
                busy = "Buscando a playlist..."; msg = null
                app.scope.launch {
                    runCatching { Browse.importPlaylist(id) { n -> busy = "Adicionando... $n vídeos" } }
                        .onSuccess { (name, n) -> msg = "$name entrou nas suas playlists, com $n ${if (n == 1) "vídeo" else "vídeos"}."; done = true }
                        .onFailure { msg = friendlyError(it) }
                    busy = null
                }
            }, enabled = busy == null, small = true)
        },
        dismissButton = { if (!done) TextButton(close, enabled = busy == null) { Text("Cancelar") } })
}

@Composable
fun NameDialog(title: String, initial: String, close: () -> Unit, save: (String) -> Unit) {
    var t by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = close, containerColor = Hud.surface,
        title = { Text(title) },
        text = { OutlinedTextField(t, { t = it }, singleLine = true, placeholder = { Text("Nome") }) },
        confirmButton = { BlockButton("Salvar", { if (t.isNotBlank()) { save(t.trim()); close() } }, small = true) },
        dismissButton = { TextButton(close) { Text("Cancelar") } })
}

@Composable
fun MyPlaylistScreen(nav: NavHostController, id: Long) {
    val pl by remember(id) { app.db.playlists().watch(id) }.collectAsStateWithLifecycle(initialValue = null)
    val items by remember(id) { app.db.playlists().items(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshMsg by remember { mutableStateOf<String?>(null) }
    var askLink by remember { mutableStateOf(false) }
    val name = pl?.name ?: ""
    fun doRefresh(listId: String) {
        refreshing = true; refreshMsg = "Lendo a playlist no YouTube..."
        app.scope.launch {
            refreshMsg = runCatching { Browse.refreshPlaylist(id, listId) { n -> refreshMsg = "Lendo a playlist no YouTube... $n vídeos" } }
                .fold({ n -> if (n == 0) "Nenhum vídeo novo. A ordem segue a do YouTube." else if (n == 1) "1 vídeo novo entrou." else "$n vídeos novos entraram." }, { friendlyError(it) })
            refreshing = false
        }
    }
    val snack = remember { SnackbarHostState() }
    fun undoable(msg: String, undo: suspend () -> Unit) = scope.launch {
        snack.currentSnackbarData?.dismiss()
        if (snack.showSnackbar(msg, "Desfazer", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) undo()
    }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
            Spacer(Modifier.width(10.dp))
            Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).clickable { renaming = true })
            BlockButton("Apagar", { deleting = true }, variant = Btn.Ghost, small = true)
        }
        if (items.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BlockButton("Tocar tudo", { PlayerHolder.playQueue(name, items.map { it.v to it.channelName }); nav.navigate("player") }, Modifier.weight(1f), small = true)
            BlockButton("Ouvir tudo", { PlayerHolder.playQueue(name, items.map { it.v to it.channelName }, audio = true); nav.navigate("player") }, Modifier.weight(1f), Btn.Secondary, small = true)
        }
        // Atualizar: busca no YouTube os vídeos novos da playlist original.
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(refreshMsg ?: "${items.size} vídeos", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.weight(1f))
            BlockButton(if (refreshing) "Atualizando..." else "Atualizar", {
                val yt = pl?.ytListId
                if (yt == null) askLink = true else doRefresh(yt)
            }, variant = Btn.Ghost, small = true, enabled = !refreshing)
        }
        if (items.isEmpty()) EmptyState(R.drawable.ic_notebook, "Playlist vazia", "Na tela de um vídeo, toque em Salvar em playlist.")
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(items, key = { _, it -> it.v.id }) { i, row ->
                GameBox(Modifier.fillMaxWidth(), double = false, pad = 8.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clickable {
                                // Abre a tela do vídeo, com a opção de assistir dentro ou fora da playlist.
                                val q = items.map { it.v to it.channelName }
                                PlaylistCtx.set(name, q)
                                nav.navigate("video/${row.v.id}?pl=1")
                            },
                            verticalAlignment = Alignment.CenterVertically) {
                            AsyncImage(row.v.thumbnail, null, Modifier.width(84.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Hud.primaryLight), contentScale = ContentScale.Crop)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.v.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(row.channelName, dur(row.v.durationSec)).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, maxLines = 1)
                            }
                        }
                        Column {
                            SmallIconText("↑", "Mover para cima", i > 0) { scope.launch { swap(id, items[i].v.id, items[i - 1].v.id) } }
                            SmallIconText("↓", "Mover para baixo", i < items.size - 1) { scope.launch { swap(id, items[i].v.id, items[i + 1].v.id) } }
                        }
                        Spacer(Modifier.width(4.dp))
                        SmallIconText("✕", "Remover da playlist", true) {
                            scope.launch {
                                val d = app.db.playlists()
                                val pos = d.posOf(id, row.v.id) ?: return@launch
                                d.remove(id, row.v.id)
                                // Volta para o mesmo lugar da lista.
                                undoable("Tirado da playlist") { d.add(PlaylistItem(id, row.v.id, pos)) }
                            }
                        }
                    }
                }
            }
        }
    }
    SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
    if (renaming) NameDialog("Renomear playlist", name, { renaming = false }) { n -> app.scope.launch { app.db.playlists().rename(id, n) } }
    if (askLink) {
        val clip = androidx.compose.ui.platform.LocalClipboardManager.current
        var link by remember { mutableStateOf(clip.getText()?.text?.takeIf { Browse.playlistIdFrom(it) != null } ?: "") }
        AlertDialog(onDismissRequest = { askLink = false }, containerColor = Hud.surface,
            title = { Text("De qual playlist do YouTube?") },
            text = {
                Column {
                    Text("Esta lista foi salva antes de o app guardar o link. Cole o link da playlist no YouTube uma vez e daí em diante é só tocar em Atualizar.",
                        style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Link da playlist") })
                }
            },
            confirmButton = { BlockButton("Atualizar", {
                val lid = Browse.playlistIdFrom(link)
                if (lid == null) refreshMsg = "Esse link não parece de uma playlist do YouTube."
                else { askLink = false; doRefresh(lid) }
            }, small = true) },
            dismissButton = { TextButton({ askLink = false }) { Text("Cancelar") } })
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, containerColor = Hud.surface,
        title = { Text("Apagar a playlist?") },
        text = { Text("Os vídeos continuam no app e nos downloads. Só a lista \"$name\" some.") },
        confirmButton = { BlockButton("Apagar", { scope.launch { app.db.playlists().get(id)?.ytListId?.let { Browse.stopImport(it) }; app.db.playlists().clear(id); app.db.playlists().deleteList(id); deleting = false; nav.popBackStack() } }, variant = Btn.Danger, small = true) },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancelar") } })
}

private suspend fun swap(list: Long, a: String, b: String) = app.db.withTransaction {
    val d = app.db.playlists()
    val pa = d.posOf(list, a) ?: return@withTransaction; val pb = d.posOf(list, b) ?: return@withTransaction
    d.setPos(list, a, pb); d.setPos(list, b, pa)
}

/** Botão de 48 dp com nome para o leitor de tela. */
@Composable
private fun SmallIconText(t: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClickLabel = label, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Text(t, style = MaterialTheme.typography.titleMedium, color = if (enabled) Hud.link else Hud.border)
    }
}

/** Escolher em quais playlists o vídeo fica. */
@Composable
fun AddToPlaylistDialog(videoId: String, close: () -> Unit) {
    val lists by remember { app.db.playlists().all() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val inLists by remember(videoId) { app.db.playlists().listsOf(videoId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var creating by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, containerColor = Hud.surface,
        title = { Text("Salvar em playlist") },
        text = {
            Column(Modifier.heightIn(max = 360.dp)) {
                if (lists.isEmpty()) Text("Você ainda não tem playlists.", color = Hud.textMuted)
                LazyColumn {
                    itemsIndexed(lists, key = { _, it -> it.id }) { _, p ->
                        val on = p.id in inLists
                        Row(Modifier.fillMaxWidth().clickable {
                            app.scope.launch {
                                if (on) app.db.playlists().remove(p.id, videoId)
                                else app.db.playlists().add(PlaylistItem(p.id, videoId, app.db.playlists().nextPos(p.id)))
                            }
                        }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, null)
                            Text(p.name, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        },
        confirmButton = { BlockButton("Pronto", close, small = true) },
        dismissButton = { BlockButton("Nova playlist", { creating = true }, variant = Btn.Ghost, small = true) })
    if (creating) NameDialog("Nova playlist", "", { creating = false }) { name ->
        app.scope.launch {
            val id = app.db.playlists().create(Playlist(name = name))
            app.db.playlists().add(PlaylistItem(id, videoId, 1))
        }
    }
}


/** Playlist de onde você abriu um vídeo: a tela do vídeo oferece assistir dentro ou fora dela. */
/**
 * A playlist de onde você abriu um vídeo. Guarda só os IDs na ordem; os vídeos da fila
 * só são montados quando você escolhe tocar dentro dela.
 */
object PlaylistCtx {
    var name: String = ""; private set
    var ids: List<String> = emptyList(); private set
    /** Playlist do YouTube: de onde ler o resto, se ainda há páginas não abertas. */
    var listId: String? = null; private set
    private var local: List<Pair<Video, String?>> = emptyList()
    private var remote: List<Browse.Item> = emptyList()
    fun set(name: String, items: List<Pair<Video, String?>>) {
        this.name = name; local = items; remote = emptyList(); listId = null; ids = items.map { it.first.id }
    }
    fun setRemote(name: String, items: List<Browse.Item>, listId: String?) {
        val list = items.filter { !it.isPlaylist }.distinctBy { it.id }
        this.name = name; remote = list; local = emptyList(); this.listId = listId; ids = list.map { it.id }
    }
    val size get() = ids.size
    fun indexOf(videoId: String) = ids.indexOf(videoId)
    suspend fun queue(): List<Pair<Video, String?>> = if (remote.isNotEmpty()) Browse.videosFor(remote) else local
}
