package com.fotos.ytfav

import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.room.withTransaction
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import com.fotos.ytfav.ui.*
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter

internal val app get() = App.app

fun ago(ms: Long): String {
    if (ms <= 0) return ""
    val d = (System.currentTimeMillis() - ms) / 60_000
    return when {
        d < 1 -> "agora"
        d < 60 -> "há $d min"
        d < 24 * 60 -> "há ${d / 60} h"
        d < 48 * 60 -> "ontem"
        d < 7 * 24 * 60 -> "há ${d / 1440} dias"
        else -> DateTimeFormatter.ofPattern("dd/MM/yy").format(Instant.ofEpochMilli(ms).atZone(ZONE))
    }
}

fun dur(s: Int?): String? = s?.takeIf { it > 0 }?.let { if (it >= 3600) "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) else "%d:%02d".format(it / 60, it % 60) }

fun friendlyError(e: Throwable): String {
    if (isMembersOnly(e)) return "Este vídeo é só para membros do canal. Sem ser membro, o YouTube não deixa tocar nem baixar."
    if (isBotCheck(e)) return "O YouTube pediu para confirmar que não é um robô. Isso costuma passar sozinho em alguns minutos; toque em Tentar de novo daqui a pouco."
    val m = (e.message ?: e.toString()).lines().lastOrNull { it.contains("ERROR") } ?: (e.message ?: e.toString()).lines().lastOrNull { it.isNotBlank() } ?: "erro"
    return m.removePrefix("ERROR: ").take(300)
}

/* ---------------- Novidades ---------------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovidadesScreen(nav: NavHostController) {
    // Ao abrir a lista, já busca os links dos vídeos mais prováveis para eles abrirem rápido.
    LaunchedEffect(Unit) { app.scope.launch { Streams.prefetch(app) } }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var grp by rememberSaveable { mutableStateOf<String?>(null) }
    val all = mode == 1
    val groups by remember { app.db.channels().groups() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val list by remember(mode, grp) { if (mode == 2) app.db.videos().later() else app.db.videos().feed(all, grp) }.collectAsStateWithLifecycle(initialValue = null)
    val unseen by remember { app.db.videos().unseenCount() }.collectAsStateWithLifecycle(initialValue = 0)
    val unseenGrp by remember(grp) { grp?.let { app.db.videos().unseenCountIn(it) } ?: kotlinx.coroutines.flow.flowOf(0) }.collectAsStateWithLifecycle(initialValue = 0)
    val channels by remember { app.db.channels().all() }.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    var confirmAll by remember { mutableStateOf(false) }
    /** Mostra o aviso com Desfazer; se você tocar, roda undo. */
    fun undoable(msg: String, undo: suspend () -> Unit) = scope.launch {
        snack.currentSnackbarData?.dismiss()
        if (snack.showSnackbar(msg, "Desfazer", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) undo()
    }
    fun check() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            val r = Checker.run(app)
            refreshing = false
            snack.showSnackbar(when {
                r.failedAll -> "Não consegui ler os canais agora. Confira a internet."
                r.newVideos.isEmpty() -> "Nada novo" + if (r.errors > 0) " (${r.errors} canais não responderam)" else ""
                else -> "${r.newVideos.size} vídeos novos"
            })
        }
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            ScreenHeader("Novidades", if (unseen == 1) "1 não visto" else "$unseen não vistos") {
                if (mode == 0 && unseen > 0) BlockButton("Marcar tudo", { confirmAll = true }, variant = Btn.Ghost, small = true)
                SettingsButton()
            }
            Segmented(listOf("Não vistos", "Todos", "Depois"), mode, { mode = it }, Modifier.padding(horizontal = 20.dp).fillMaxWidth(), names = listOf("Não vistos", "Todos", "Assistir depois"))
            if (groups.isNotEmpty() && mode != 2) {
                Spacer(Modifier.height(8.dp))
                androidx.compose.foundation.lazy.LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { BlockButton("Todos os grupos", { grp = null }, variant = if (grp == null) Btn.Gold else Btn.Ghost, small = true) }
                    items(groups) { g -> BlockButton(g, { grp = if (grp == g) null else g }, variant = if (grp == g) Btn.Gold else Btn.Ghost, small = true) }
                }
            }
            // Um canal que você deixou de seguir não conta.
            val badChannels by Checker.failed.collectAsStateWithLifecycle()
            val bad = channels?.count { it.id in badChannels } ?: 0
            if (bad > 0 && mode != 2) Text(if (bad == 1) "1 canal não respondeu na última checagem. Pode faltar vídeo dele." else "$bad canais não responderam na última checagem. Pode faltar vídeo deles.",
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp))
            Spacer(Modifier.height(10.dp))
            PullToRefreshBox(refreshing, ::check, Modifier.fillMaxSize()) {
                val items = list
                when {
                    items == null -> {}
                    channels?.isEmpty() == true && (mode != 2 || items.isEmpty()) -> EmptyState(R.drawable.ic_channels, "Nenhum canal ainda", "Vá na aba Canais e cole o link ou o @ dos seus canais favoritos.")
                    items.isEmpty() -> LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            if (mode == 2) EmptyState(R.drawable.ic_notebook, "Nada em Assistir depois", "Toque em Assistir depois em um vídeo para guardar aqui.")
                            else EmptyState(R.drawable.ic_summary, if (all) "Nada por aqui" else "Tudo visto", "Puxe para baixo para checar agora.")
                        }
                    }
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(items, key = { it.v.id }) { row ->
                            val v = row.v
                            VideoCard(row, { nav.navigate("video/${v.id}") },
                                toggleSeen = {
                                    scope.launch { app.db.videos().setSeen(v.id, !v.seen) }
                                    if (!v.seen && mode == 0) undoable("Marcado como visto") { app.db.videos().setSeen(v.id, false) }
                                },
                                toggleLater = {
                                    val old = v.laterAt
                                    scope.launch { app.db.videos().setLater(v.id, if (old > 0) 0 else System.currentTimeMillis()) }
                                    if (old > 0 && mode == 2) undoable("Tirado de Assistir depois") { app.db.videos().setLater(v.id, old) }
                                })
                        }
                    }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
    /**
     * Fixa a lista de vídeos no momento da confirmação e marca só esses, numa transação, em blocos.
     * Um vídeo que chegar durante a operação continua não visto, e o Desfazer volta exatamente o mesmo lote.
     */
    fun markFeed(g: String?) = scope.launch {
        val dao = app.db.videos()
        val ids = dao.unseenFeedIds(g)
        if (ids.isEmpty()) return@launch
        app.db.withTransaction { ids.chunked(500).forEach { dao.markSeen(it) } }
        undoable("${ids.size} marcados como vistos") { app.db.withTransaction { ids.chunked(500).forEach { dao.unsee(it) } } }
    }
    if (confirmAll) {
        val g = grp
        val inGroup = g != null && unseenGrp > 0 && unseenGrp < unseen
        fun n(k: Int) = if (k == 1) "1 vídeo" else "$k vídeos"
        AlertDialog(onDismissRequest = { confirmAll = false }, containerColor = Hud.surface,
            title = { Text(if (inGroup) "Marcar como visto?" else "Marcar ${n(unseen)} como visto?", style = MaterialTheme.typography.titleLarge) },
            text = { Text(if (inGroup) "$g tem ${n(unseenGrp)} não vistos; todos os grupos somam ${n(unseen)}. Shorts e lives que você escondeu ficam de fora. Logo depois dá para desfazer."
                else "Todos os não vistos de Novidades, de todos os grupos. Shorts e lives que você escondeu ficam de fora. Logo depois dá para desfazer.",
                style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (inGroup) BlockButton("Só $g", { confirmAll = false; markFeed(g) }, variant = Btn.Ghost, small = true)
                    BlockButton(if (inGroup) "Todos" else "Marcar como vistos", { confirmAll = false; markFeed(null) }, small = true)
                }
            },
            dismissButton = { TextButton({ confirmAll = false }) { Text("Cancelar") } })
    }
}

/** Engrenagem que abre as Configurações; fica no cabeçalho de toda aba. */
@Composable
fun SettingsButton() {
    IconButton({ NavRequest.tab = "config" }, Modifier.size(44.dp)) {
        Icon(Icons.Default.Settings, "Configurações", tint = Hud.link, modifier = Modifier.size(26.dp))
    }
}

@Composable
fun VideoCard(row: VideoRow, open: () -> Unit, toggleSeen: () -> Unit, toggleLater: () -> Unit) {
    val v = row.v
    // Fundo sólido por baixo: o cartão de vídeo visto fica mais claro sem deixar aparecer o que está atrás.
    // Tela estreita ou letra grande: os dois botões descem para baixo do título, que ganha a largura toda.
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val compact = cfg.screenWidthDp < 400 || cfg.fontScale > 1.15f
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Hud.background)) {
    // Visto: só a miniatura fica mais clara; título, canal e data continuam legíveis.
    GameBox(Modifier.fillMaxWidth().clickable(onClick = open)
        .semantics { stateDescription = if (v.seen) "Visto" else "Não visto" }, double = !v.seen, pad = 10.dp) {
        Row {
            Box {
                AsyncImage(v.thumbnail, null, Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Hud.primaryLight)
                    .alpha(if (v.seen) 0.55f else 1f), contentScale = ContentScale.Crop)
                if (v.positionMs > 0) {
                    val frac = v.durationSec?.takeIf { it > 0 }?.let { (v.positionMs / 1000f / it).coerceIn(0f, 1f) } ?: 0.5f
                    Box(Modifier.align(Alignment.BottomStart).width(128.dp).height(4.dp).background(Color(0x66000000))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(Hud.secondary))
                    }
                }
                dur(v.durationSec)?.let {
                    Text(it, Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xCC000000)).padding(horizontal = 4.dp),
                        color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(row.channelName ?: "", style = MaterialTheme.typography.bodySmall, color = Hud.link, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ago(v.published), style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                    if (v.type == VType.SHORT) { Spacer(Modifier.width(6.dp)); Tag("SHORT", StateColor.short) }
                    if (v.type == VType.LIVE) { Spacer(Modifier.width(6.dp)); Tag("LIVE", StateColor.live) }
                    if (v.membersOnly) { Spacer(Modifier.width(6.dp)); Tag("SÓ MEMBROS", StateColor.members) }
                }
                if (compact) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardIcon(Icons.Default.Check, if (v.seen) "Desmarcar visto" else "Marcar como visto", v.seen, StateColor.seen, toggleSeen)
                        CardIcon(Icons.Default.DateRange, if (v.laterAt > 0) "Tirar de Assistir depois" else "Assistir depois", v.laterAt > 0, StateColor.later, toggleLater)
                    }
                }
            }
            if (!compact) {
                Spacer(Modifier.width(6.dp))
                // Dois botões pequenos ao lado da miniatura, em vez de dois botões largos embaixo.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CardIcon(Icons.Default.Check, if (v.seen) "Desmarcar visto" else "Marcar como visto", v.seen, StateColor.seen, toggleSeen)
                    CardIcon(Icons.Default.DateRange, if (v.laterAt > 0) "Tirar de Assistir depois" else "Assistir depois", v.laterAt > 0, StateColor.later, toggleLater)
                }
            }
        }
    }
    }
}

@Composable
private fun CardIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, color: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.size(48.dp).clip(shape).background(if (on) color else Hud.surface).border(2.dp, if (on) color else Hud.border, shape)
        .clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = if (on) onColor(color) else Hud.link, modifier = Modifier.size(22.dp))
    }
}

/* ---------------- Canais ---------------- */

@Composable
fun CanaisScreen(nav: NavHostController) {
    val list by remember { app.db.channels().all() }.collectAsStateWithLifecycle(initialValue = emptyList())
    // Canais que ficaram sem foto: busca a foto uma vez por abertura do app.
    LaunchedEffect(list.count { it.avatarUrl.isNullOrBlank() }) {
        if (list.any { it.avatarUrl.isNullOrBlank() } && !avatarsTried) { avatarsTried = true; runCatching { Youtube.fillMissingAvatars() } }
    }
    var input by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Channel?>(null) }
    var find by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ScreenHeader("Canais", "${list.size} canais") {
            BlockButton("Adicionar", { adding = true; msg = null }, small = true)
            SettingsButton()
        }
        msg?.takeIf { !adding }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted, modifier = Modifier.padding(horizontal = 20.dp)) }
        if (list.isEmpty()) EmptyState(R.drawable.ic_channels, "Nenhum canal ainda", "Toque em Adicionar e cole o link ou o @ de um canal.")
        // Procura entre os seus canais, por nome ou grupo, sem internet.
        if (list.size > 6) OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), singleLine = true,
            placeholder = { Text("Procurar nos seus canais") },
            trailingIcon = if (find.isNotEmpty()) { { IconButton({ find = "" }) { Icon(Icons.Default.Close, "Limpar", tint = Hud.link) } } } else null)
        Spacer(Modifier.height(10.dp))
        // Canais em grade de 2 colunas, separados por grupo.
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
            androidx.compose.foundation.lazy.grid.GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val q = find.trim().lowercase()
            val sorted = list.filter { q.isEmpty() || it.name.lowercase().contains(q) || it.groupName?.lowercase()?.contains(q) == true }.sortedWith(compareBy<Channel>({ it.groupName.isNullOrBlank() }, { it.groupName?.lowercase() }, { it.name.lowercase() }))
            val grouped = sorted.any { !it.groupName.isNullOrBlank() }
            sorted.groupBy { it.groupName?.takeIf { g -> g.isNotBlank() } }.forEach { (g, chs) ->
                if (grouped) item(key = "g:" + (g ?: ""), span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    Text(g ?: "Sem grupo", style = MaterialTheme.typography.titleMedium, color = Hud.link, modifier = Modifier.padding(top = 6.dp, start = 4.dp))
                }
                chs.forEach { ch -> item(key = ch.id) { ChannelTile(ch, { nav.navigate("channel/${ch.id}") }, { editing = ch }) } }
            }
        }
    }
    editing?.let { ch -> ChannelDialog(ch) { editing = null } }
    if (adding) AlertDialog(onDismissRequest = { if (!busy) adding = false }, containerColor = Hud.surface,
        title = { Text("Adicionar canal", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Link ou @ do canal") })
                msg?.let { Spacer(Modifier.height(6.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted) }
            }
        },
        confirmButton = {
            BlockButton(if (busy) "Procurando..." else "Adicionar", {
                if (input.isBlank()) return@BlockButton
                busy = true; msg = null
                scope.launch {
                    try {
                        val ch = Youtube.resolveChannel(input)
                        val old = app.db.channels().get(ch.id)
                        app.db.channels().upsert(old?.copy(name = ch.name, avatarUrl = ch.avatarUrl ?: old.avatarUrl) ?: ch)
                        msg = if (old != null) "${ch.name} já estava na lista." else "${ch.name} adicionado."
                        input = ""; adding = false
                        withContext(Dispatchers.IO) { runCatching { Checker.syncChannel(app, app.db.channels().get(ch.id)!!) } }
                    } catch (e: Throwable) { msg = friendlyError(e) }
                    busy = false
                }
            }, enabled = !busy, small = true)
        },
        dismissButton = { TextButton({ adding = false }, enabled = !busy) { Text("Cancelar") } })
}

@Composable
fun ChannelDialog(ch: Channel, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var c by remember { mutableStateOf(ch) }
    var confirm by remember { mutableStateOf(false) }
    val groups by remember { app.db.channels().groups() }.collectAsStateWithLifecycle(initialValue = emptyList())
    AlertDialog(onDismissRequest = close, containerColor = Hud.surface,
        title = { Text(c.name, style = MaterialTheme.typography.titleLarge) },
        text = {
            // Rola: com letra grande ou o teclado aberto, Salvar e Cancelar continuam alcançáveis.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SwitchRow("Vídeos normais", null, c.showVideos) { c = c.copy(showVideos = it) }
                SwitchRow("Shorts", null, c.showShorts) { c = c.copy(showShorts = it) }
                SwitchRow("Lives", "Transmissões ao vivo e as gravações delas", c.showLives) { c = c.copy(showLives = it) }
                SwitchRow("Canal VIP", "Checa este canal com frequência e avisa cada vídeo na hora", c.vip) { c = c.copy(vip = it) }
                MuteRow(c.mutedUntil) { c = c.copy(mutedUntil = it) }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(c.groupName ?: "", { c = c.copy(groupName = it.ifBlank { null }) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Grupo") }, placeholder = { Text("Ex.: games, estudo, música") })
                if (groups.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    groups.forEach { g -> BlockButton(g, { c = c.copy(groupName = g) }, variant = if (c.groupName == g) Btn.Gold else Btn.Ghost, small = true) }
                }
                Spacer(Modifier.height(12.dp))
                if (!confirm) BlockButton("Remover canal", { confirm = true }, Modifier.fillMaxWidth(), Btn.Ghost, small = true)
                else BlockButton("Confirmar: remover ${c.name}", {
                    scope.launch {
                        // Tudo junto: os vídeos com download (mesmo em andamento), histórico, playlist ou Depois ficam guardados.
                        app.db.withTransaction { app.db.videos().deleteChannel(ch.id); app.db.videos().detachChannel(ch.id); app.db.channels().delete(ch.id) }
                        Scheduler.syncVip(app); close()
                    }
                }, Modifier.fillMaxWidth(), Btn.Danger, small = true)
            }
        },
        confirmButton = { BlockButton("Salvar", {
            scope.launch {
                val new = c.copy(groupName = c.groupName?.trim()?.ifBlank { null })
                app.db.channels().upsert(new); Scheduler.syncVip(app)
                // Escondidos, os Shorts não são lidos: ao mostrar, busca na hora em vez de esperar a próxima checagem.
                if (new.showShorts && !ch.showShorts) app.scope.launch(Dispatchers.IO) { runCatching { Checker.syncChannel(app, new, full = true) } }
                close()
            }
        }, small = true) },
        dismissButton = { TextButton(close) { Text("Cancelar") } },
    )
}

/* ---------------- Vídeo ---------------- */

@Composable
fun VideoScreen(nav: NavHostController, id: String, fromPlaylist: Boolean = false) {
    val row by remember(id) { app.db.videos().watch(id) }.collectAsStateWithLifecycle(initialValue = null)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var picker by remember { mutableStateOf<List<Youtube.Choice>?>(null) }
    var pickerTitle by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<String?>(null) }
    val prefsNow by remember { app.prefs.flow }.collectAsStateWithLifecycle(initialValue = null)
    var npMissing by remember { mutableStateOf(false) }
    // Ao abrir, busca o vídeo em segundo plano: guarda o título original, descobre se é só para membros
    // e deixa o Assistir pronto. Se você tocar Assistir antes de terminar, ele espera essa mesma busca.
    // Vem antes do desenho da tela, para não esperar por ele.
    val here = remember(id) { java.util.concurrent.atomic.AtomicBoolean(true) }
    LaunchedEffect(id) {
        if (app.db.videos().get(id)?.membersOnly == true) return@LaunchedEffect
        // Saiu da tela antes de o link chegar, ou o vídeo abre no NewPipe: não gasta internet com o começo dele.
        app.scope.launch { runCatching { PlayerHolder.prepare(id) { here.get() && app.prefs.get().player != "newpipe" } } }
    }
    DisposableEffect(id) { onDispose { here.set(false) } }
    val r = row ?: return
    val v = r.v
    val useNewPipe = prefsNow?.player == "newpipe"

    fun play(audio: Boolean, fromStart: Boolean = false) {
        // Player escolhido nas Configurações: NewPipe. "Ouvir", filas e playlists seguem no player do app.
        if (!audio && useNewPipe) {
            if (!NewPipe.open(ctx, v.id, if (fromStart) 0 else (v.positionMs / 1000).toInt())) npMissing = true
            return
        }
        if (fromStart || !PlayerHolder.keepPlaying(v.id, audio)) PlayerHolder.open(v, r.channelName, audio, fromStart)
        nav.navigate("player")
    }
    fun pick(audio: Boolean) {
        busy = "Buscando as qualidades..."; error = null
        scope.launch {
            try {
                val (vids, auds) = Youtube.choices(v.id)
                pickerTitle = if (audio) "Baixar só o áudio" else "Baixar vídeo"
                picker = if (audio) auds else vids
            } catch (e: Throwable) { error = friendlyError(e) }
            busy = null
        }
    }

    // Saiu sem tocar este vídeo: para a busca antecipada, para ela não disputar com o próximo que você abrir.
    DisposableEffect(id) { onDispose { if (PlayerHolder.currentId() != id && PlayerHolder.queue.none { it.first.id == id }) Streams.kill("vs-$id") } }
    var dlChoice by remember { mutableStateOf(false) }
    var addTo by remember { mutableStateOf(false) }
    val toast = { m: String -> android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_SHORT).show() }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
        BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
        Spacer(Modifier.height(12.dp))
        // 1. O vídeo: imagem, título, dados e canal.
        GameBox(Modifier.fillMaxWidth()) {
            Box {
                AsyncImage(v.thumbnail, null, Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(Hud.primaryLight), contentScale = ContentScale.Crop)
                dur(v.durationSec)?.let { d ->
                    Text(d, Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xCC000000)).padding(horizontal = 5.dp),
                        color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
                val ds = v.durationSec ?: 0
                if (v.positionMs > 0 && ds > 0) {
                    val f = (v.positionMs / 1000f / ds).coerceIn(0f, 1f)
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(f).height(4.dp).background(Hud.secondary))
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(v.title, style = MaterialTheme.typography.titleLarge)
            Text(listOfNotNull(ago(v.published).ifBlank { null }, "Short".takeIf { v.type == VType.SHORT }, "Ao vivo".takeIf { v.type == VType.LIVE }).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted)
            if (v.membersOnly || v.seen || v.laterAt > 0) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (v.membersOnly) Tag("SÓ MEMBROS", StateColor.members)
                    if (v.seen) Tag("VISTO", StateColor.seen)
                    if (v.laterAt > 0) Tag("ASSISTIR DEPOIS", StateColor.later)
                }
            }
            if (v.channelId.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.channelName ?: "Canal", style = MaterialTheme.typography.titleMedium, color = Hud.link,
                        modifier = Modifier.weight(1f).clickable { nav.navigate("channel/${v.channelId}") })
                    if (r.channelName == null) FollowButton(v.channelId)
                }
            }
        }
        if (v.membersOnly) {
            Spacer(Modifier.height(10.dp))
            GameBox(Modifier.fillMaxWidth(), double = false, bg = Hud.primaryLight, pad = 12.dp) {
                Text("Só para membros do canal", style = MaterialTheme.typography.titleMedium, color = Hud.text)
                Text("Sem ser membro, o YouTube não deixa tocar nem baixar este vídeo.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            }
        }
        // 2. A ação principal.
        Spacer(Modifier.height(14.dp))
        val resume = v.positionMs > 0
        val plIndex = remember(id, fromPlaylist) { if (fromPlaylist) PlaylistCtx.indexOf(id) else -1 }
        if (plIndex >= 0) {
            // Veio de uma playlist: tocar dentro dela (segue para os próximos) ou só este vídeo.
            Text("Na playlist ${PlaylistCtx.name} · ${plIndex + 1} de ${PlaylistCtx.size}${if (PlaylistCtx.listId != null) "+" else ""}", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                fun inList(audio: Boolean) = scope.launch {
                    val q = PlaylistCtx.queue()
                    val at = q.indexOfFirst { it.first.id == id }.coerceAtLeast(0)
                    val t = PlayerHolder.playQueue(PlaylistCtx.name, q, at, audio = audio)
                    if (t >= 0) { nav.navigate("player"); PlaylistCtx.listId?.let { Browse.continueQueue(it, t) } }
                }
                BlockButton("Assistir na playlist", { inList(false) }, Modifier.weight(1.4f), enabled = busy == null)
                BlockButton("Ouvir na playlist", { inList(true) }, Modifier.weight(1f), Btn.Secondary, enabled = busy == null)
            }
            Spacer(Modifier.height(10.dp))
            SectionLabel("Fora da playlist, só este vídeo")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BlockButton(if (resume) "Continuar de ${dur((v.positionMs / 1000).toInt()) ?: "0:00"}" else "Assistir", { play(false) }, Modifier.weight(1.4f), enabled = busy == null)
            BlockButton("Ouvir", { play(true) }, Modifier.weight(1f), Btn.Secondary, enabled = busy == null)
        }
        if (resume) {
            Spacer(Modifier.height(6.dp))
            Text("Assistir do começo", Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = busy == null) { play(false, fromStart = true) }.padding(vertical = 8.dp, horizontal = 4.dp),
                style = MaterialTheme.typography.labelLarge, color = Hud.link)
        }
        // 3. Organizar: botões de liga e desliga, em grade.
        Spacer(Modifier.height(16.dp))
        SectionLabel("Organizar")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile("Tocar a seguir", "Logo depois do atual", false, Modifier.weight(1f)) { toast(PlayerHolder.enqueue(v, r.channelName, next = true)) }
            ActionTile("Pôr na fila", "No fim da fila do player", false, Modifier.weight(1f)) { toast(PlayerHolder.enqueue(v, r.channelName, next = false)) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionTile(if (v.laterAt > 0) "Em Assistir depois" else "Assistir depois", if (v.laterAt > 0) "Toque para tirar" else "Guarda para mais tarde", v.laterAt > 0, Modifier.weight(1f), StateColor.later) {
                scope.launch { app.db.videos().setLater(v.id, if (v.laterAt > 0) 0 else System.currentTimeMillis()) }
            }
            ActionTile(if (v.seen) "Visto" else "Marcar como visto", if (v.seen) "Toque para desmarcar" else "Sai das novidades", v.seen, Modifier.weight(1f), StateColor.seen) {
                scope.launch { app.db.videos().setSeen(v.id, !v.seen) }
            }
        }
        // 4. Guardar: playlist e download.
        Spacer(Modifier.height(16.dp))
        SectionLabel("Guardar")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BlockButton("Salvar em playlist", { addTo = true }, Modifier.weight(1f), Btn.Ghost, small = true)
            BlockButton("Baixar", { dlChoice = true }, Modifier.weight(1f), Btn.Ghost, enabled = busy == null && !v.membersOnly, small = true)
        }
        if (addTo) AddToPlaylistDialog(v.id) { addTo = false }
        Spacer(Modifier.height(6.dp))
        Text("Abrir no YouTube", Modifier.clip(RoundedCornerShape(6.dp)).clickable { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Youtube.watchUrl(v.id)))) } }.padding(vertical = 10.dp, horizontal = 4.dp),
            style = MaterialTheme.typography.labelLarge, color = Hud.link)
        // Com o player do app escolhido, o NewPipe fica como atalho (só aparece se estiver instalado).
        val npInstalled = remember(id) { NewPipe.installedVersion(ctx) != null }
        if (!useNewPipe && npInstalled)
            Text("Abrir no NewPipe", Modifier.clip(RoundedCornerShape(6.dp)).clickable { if (!NewPipe.open(ctx, v.id, (v.positionMs / 1000).toInt())) npMissing = true }.padding(vertical = 10.dp, horizontal = 4.dp),
                style = MaterialTheme.typography.labelLarge, color = Hud.link)
        if (npMissing) NewPipeMissingDialog(onClose = { npMissing = false }, onAppPlayer = { npMissing = false; PlayerHolder.open(v, r.channelName, false, false); nav.navigate("player") })
        busy?.let { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(22.dp), color = Hud.link); Spacer(Modifier.width(10.dp)); Text(it) } }
        info?.let { Text(it, color = Hud.successText, style = MaterialTheme.typography.bodyMedium) }
        error?.let { err ->
            Spacer(Modifier.height(10.dp))
            GameBox(Modifier.fillMaxWidth(), double = false, bg = Hud.dangerTint) {
                Text("O yt-dlp não conseguiu abrir este vídeo", style = MaterialTheme.typography.titleMedium, color = Hud.dangerText)
                Text(err, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text("Se o YouTube mudou algo, atualizar o yt-dlp costuma resolver.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                Spacer(Modifier.height(8.dp))
                BlockButton("Atualizar yt-dlp", {
                    busy = "Atualizando o yt-dlp..."
                    scope.launch {
                        val m = runCatching { app.manualYtUpdate() }
                        error = null; busy = null
                        info = m.fold({ "yt-dlp: ${if (it == YoutubeDL.UpdateStatus.DONE) "atualizado" else "já estava na última versão"}. Tente de novo." }, { "Não consegui atualizar: ${friendlyError(it)}" })
                    }
                }, small = true)
            }
        }
    }

    if (dlChoice) {
        AlertDialog(onDismissRequest = { dlChoice = false }, containerColor = Hud.surface,
            title = { Text("O que baixar?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BlockButton("Vídeo com som", { dlChoice = false; pick(false) }, Modifier.fillMaxWidth())
                    BlockButton("Só o áudio", { dlChoice = false; pick(true) }, Modifier.fillMaxWidth(), Btn.Secondary)
                    Text("Sempre no idioma original do vídeo. Você escolhe a qualidade em seguida.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                }
            },
            confirmButton = {}, dismissButton = { TextButton({ dlChoice = false }) { Text("Cancelar") } })
    }

    picker?.let { list ->
        AlertDialog(onDismissRequest = { picker = null }, containerColor = Hud.surface,
            title = { Text(pickerTitle, style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    list.forEach { ch ->
                        BlockButton(ch.label, {
                            picker = null
                            scope.launch { Downloads.start(ctx, v, ch); info = "Download começou. Acompanhe na Biblioteca, em Downloads." }
                        }, Modifier.fillMaxWidth(), Btn.Ghost, small = true)
                        if (ch.compact) Text("Arquivo bem menor, bom para fala (podcast, aula, conversa). Para música, escolha outra opção.",
                            style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                    }
                }
            },
            confirmButton = {}, dismissButton = { TextButton({ picker = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = Hud.textMuted, modifier = Modifier.padding(bottom = 6.dp, start = 2.dp))
}

/** Botão de liga e desliga da tela do vídeo: ligado fica com fundo claro e um ✓. */
@Composable
private fun ActionTile(title: String, sub: String, on: Boolean, modifier: Modifier = Modifier, color: Color = Hud.link, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(modifier.heightIn(min = 64.dp).clip(shape).background(if (on) color else Hud.surface)
        .border(2.dp, if (on) color else Hud.border, shape).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center) {
        val fg = if (on) onColor(color) else Hud.text
        Text((if (on) "✓ " else "") + title, style = MaterialTheme.typography.titleSmall, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, style = MaterialTheme.typography.bodySmall, color = if (on) fg.copy(alpha = 0.85f) else Hud.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/* ---------------- Downloads ---------------- */

@Composable
fun DownloadsScreen(nav: NavHostController, embedded: Boolean = false) {
    val list by remember { app.db.downloads().all() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var confirm by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<List<Download>>(emptyList()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) scope.launch { pendingDelete.forEach { app.db.downloads().delete(it.id) } }
        pendingDelete = emptyList()
    }
    fun delete(items: List<Download>) {
        scope.launch {
            val blocked = mutableListOf<Download>()
            items.forEach { d ->
                if (d.status == DStatus.RUNNING || d.status == DStatus.QUEUED) Downloads.cancel(ctx, d.id)
                if (Downloads.deleteFile(ctx, d.uri)) app.db.downloads().delete(d.id) else blocked += d
            }
            if (blocked.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
                pendingDelete = blocked
                val pi = MediaStore.createDeleteRequest(ctx.contentResolver, blocked.mapNotNull { it.uri?.let(Uri::parse) })
                launcher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            }
            selected = emptySet()
        }
    }
    Column(Modifier.fillMaxSize().then(if (embedded) Modifier else Modifier.statusBarsPadding())) {
        if (embedded) Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Pasta Download/${Downloads.FOLDER}", style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted, modifier = Modifier.weight(1f))
            if (selected.isNotEmpty()) BlockButton("Apagar ${selected.size}", { confirm = true }, variant = Btn.Danger, small = true)
        } else ScreenHeader("Downloads", "Pasta Download/${Downloads.FOLDER}") {
            if (selected.isNotEmpty()) BlockButton("Apagar ${selected.size}", { confirm = true }, variant = Btn.Danger, small = true)
        }
        if (list.isEmpty()) EmptyState(R.drawable.ic_library, "Nada baixado", "Abra um vídeo e toque em Baixar.")
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(list, key = { it.id }) { d ->
                val sel = d.id in selected
                GameBox(Modifier.fillMaxWidth(), double = sel, bg = if (sel) Hud.primaryLight else Hud.surface, pad = 10.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(sel, { selected = if (it) selected + d.id else selected - d.id }, colors = CheckboxDefaults.colors(checkedColor = Hud.primary))
                        PixelIcon(if (d.audioOnly) R.drawable.ic_audio else R.drawable.ic_video, 26.dp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val st = when (d.status) {
                                DStatus.DONE -> "%.1f MB".format(d.sizeBytes / 1_048_576.0)
                                DStatus.FAILED -> "Falhou: ${d.error ?: ""}"
                                DStatus.CANCELED -> "Cancelado"
                                DStatus.RUNNING -> d.error ?: "Baixando ${(d.progress.coerceIn(0f, 1f) * 100).toInt()}%"
                                else -> "Na fila"
                            }
                            Text("${d.label} · $st", style = MaterialTheme.typography.bodySmall, color = if (d.status == DStatus.FAILED) Hud.dangerText else Hud.textMuted, maxLines = 3)
                        }
                    }
                    if (d.status == DStatus.RUNNING || d.status == DStatus.QUEUED) {
                        Spacer(Modifier.height(6.dp))
                        // Convertendo, cortando ou juntando: o ffmpeg não informa o andamento, então a barra só anda.
                        if (d.status == DStatus.RUNNING && d.error != null) LinearProgressIndicator(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)), color = Hud.successFill, trackColor = Hud.primaryLight)
                        else LinearProgressIndicator({ d.progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)), color = Hud.successFill, trackColor = Hud.primaryLight)
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when (d.status) {
                            DStatus.DONE -> {
                                BlockButton("Tocar", { scope.launch { Downloads.ensureVideoRow(app, d); PlayerHolder.playFile(d, app.db.videos().get(d.videoId)?.positionMs ?: 0); nav.navigate("player") } }, small = true)
                                BlockButton("Abrir fora", {
                                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(d.uri), if (d.audioOnly) "audio/*" else "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                                    catch (_: ActivityNotFoundException) {}
                                }, variant = Btn.Ghost, small = true)
                            }
                            DStatus.FAILED, DStatus.CANCELED -> BlockButton(if (d.status == DStatus.CANCELED) "Baixar de novo" else "Tentar de novo", {
                                scope.launch {
                                    app.db.downloads().delete(d.id)
                                    Downloads.start(ctx, Video(d.videoId, "", d.title, 0, null, 0), Youtube.Choice(d.label, d.format, d.audioOnly, ""))
                                }
                            }, small = true)
                            else -> BlockButton("Cancelar", { Downloads.cancel(ctx, d.id) }, variant = Btn.Ghost, small = true)
                        }
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = Hud.surface,
        title = { Text("Apagar ${selected.size} arquivos?") },
        text = { Text("Os arquivos saem da pasta Downloads do celular. Isso não dá para desfazer.") },
        confirmButton = { BlockButton("Apagar", { confirm = false; delete(list.filter { it.id in selected }) }, variant = Btn.Danger, small = true) },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancelar") } })
}

/* ---------------- Configurações ---------------- */

@Composable
fun ConfigScreen(nav: NavHostController) {
    val s by remember { app.prefs.flow }.collectAsStateWithLifecycle(initialValue = Settings())
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ytVersion by remember { mutableStateOf<String?>(null) }
    var ytMsg by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    LaunchedEffect(Unit) { runCatching { app.ensureYtDlp(); ytVersion = YoutubeDL.getInstance().version(app) } }
    fun saveAndReschedule(block: suspend () -> Unit) = scope.launch { block(); Scheduler.scheduleNext(app); Scheduler.scheduleWeekly(app); Scheduler.syncVip(app) }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
            Spacer(Modifier.width(12.dp))
            Text("Configurações", style = MaterialTheme.typography.headlineMedium)
        }

        ConfigSection("Aparência")
        GameBox(Modifier.fillMaxWidth()) {
            Text("Tema", style = MaterialTheme.typography.titleMedium)
            Text("No escuro, o fundo fica grafite e as caixas, um degrau mais claras.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            Spacer(Modifier.height(8.dp))
            val themes = listOf("system", "light", "dark")
            Segmented(listOf("Do aparelho", "Claro", "Escuro"), themes.indexOf(s.theme).coerceAtLeast(0), { i -> scope.launch { app.prefs.setTheme(themes[i]) } }, Modifier.fillMaxWidth())
        }


        ConfigSection("Novidades e avisos")
        GameBox(Modifier.fillMaxWidth()) {
            Text("Horários das checagens", style = MaterialTheme.typography.titleMedium)
            Text("Horário de Brasília. Próxima: " + (Scheduler.nextTime(s.times)?.let { DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm").format(it) } ?: "nenhuma"),
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            Spacer(Modifier.height(8.dp))
            s.times.forEach { t ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(t, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton({ saveAndReschedule { app.prefs.setTimes(s.times - t) } }) { Text("Remover", color = Hud.dangerText) }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BlockButton("Adicionar horário", {
                    TimePickerDialog(ctx, { _, h, m -> saveAndReschedule { app.prefs.setTimes(s.times + "%02d:%02d".format(h, m)) } }, 12, 0, true).show()
                }, small = true)
                BlockButton("Voltar ao padrão", { saveAndReschedule { app.prefs.setTimes(DEFAULT_TIMES) } }, variant = Btn.Ghost, small = true)
            }
        }

        GameBox(Modifier.fillMaxWidth()) {
            Text("Canais VIP", style = MaterialTheme.typography.titleMedium)
            Text("Marque um canal como VIP em Editar, na aba Canais. Eles são checados a cada:", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            Spacer(Modifier.height(6.dp))
            val vs = listOf(15, 30, 60)
            Segmented(vs.map { "$it min" }, vs.indexOf(s.vipMinutes).coerceAtLeast(0), { i -> saveAndReschedule { app.prefs.setVipMinutes(vs[i]) } }, Modifier.fillMaxWidth())
            Text("O Android pode atrasar alguns minutos para poupar bateria. Quanto menor o intervalo, mais bateria gasta.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        }

        GameBox(Modifier.fillMaxWidth()) {
            Text("Resumo semanal", style = MaterialTheme.typography.titleMedium)
            SwitchRow("Avisar todo domingo", "Às %02d:00, com o que saiu e o que você assistiu".format(s.weeklyHour), s.weekly) { v -> saveAndReschedule { app.prefs.setWeekly(v) } }
            BlockButton("Mudar horário", {
                TimePickerDialog(ctx, { _, h, _ -> saveAndReschedule { app.prefs.setWeeklyHour(h) } }, s.weeklyHour, 0, true).show()
            }, variant = Btn.Ghost, small = true)
        }

        GameBox(Modifier.fillMaxWidth()) {
            Text("Economia de bateria", style = MaterialTheme.typography.titleMedium)
            SwitchRow("Checar só no Wi-Fi", "Sem Wi-Fi, a checagem espera até conectar", s.wifiOnly) { v -> saveAndReschedule { app.prefs.setWifi(v) } }
            SwitchRow("Pular com bateria baixa", "Espera a bateria sair do nível baixo", s.skipLowBattery) { v -> saveAndReschedule { app.prefs.setLow(v) } }
            SwitchRow("Horário exato", "Desligado, a checagem pode atrasar até 10 minutos e gasta menos", s.exact) { v -> saveAndReschedule { app.prefs.setExact(v) } }
        }

        ConfigSection("Player")
        NewPipeBox(s)
        GameBox(Modifier.fillMaxWidth()) {
            Text("Qualidade", style = MaterialTheme.typography.titleMedium)
            Text("Automática começa rápido, em qualidade média. Escolher outra no player também muda o padrão daquela rede. " +
                "O app separa pela conexão: Wi-Fi marcado como limitado no celular conta como dados móveis.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            var qTick by remember { mutableIntStateOf(0) }
            key(qTick) {
                listOf(true to "No Wi-Fi (conexão sem limite)", false to "Nos dados móveis (conexão com limite)").forEach { (wifi, label) ->
                    // A resolução escolhida no player aparece mesmo fora das cinco de sempre (ex.: 1440p).
                    val saved = Streams.savedQuality(wifi)
                    val base = listOf("360", "480", "720", "1080")
                    val qs = listOf("auto") + (if (saved != "auto" && saved !in base) (base + saved).sortedBy { it.toIntOrNull() ?: 0 } else base)
                    val ql = qs.map { if (it == "auto") "Auto" else "${it}p" }
                    Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                    Segmented(ql, qs.indexOf(saved).coerceAtLeast(0), { i -> Streams.saveQuality(qs[i], wifi); qTick++ }, Modifier.fillMaxWidth())
                }
            }
        }
        GameBox(Modifier.fillMaxWidth()) {
            Text("Som e gestos", style = MaterialTheme.typography.titleMedium)
            val fxNow by AudioFx.status.collectAsStateWithLifecycle()
            SwitchRow("Volume estável", "Segura os estouros: vídeo com áudio alto do nada ou mais alto que os outros fica no mesmo nível. Desligado, nada dele age, nem o modo noite; suas escolhas ficam guardadas. Também dá para mudar no player.", s.steadyVolume) { v -> scope.launch { app.prefs.setSteady(v) } }
            SwitchRow("Modo noite", if (s.nightMode && !s.steadyVolume) "Pausado enquanto o Volume estável está desligado." else "Um toque só: compressão forte, graves cortados e picos mais segurados. Liga o volume estável junto.",
                s.nightMode && s.steadyVolume) { v -> scope.launch { if (v) { app.prefs.setNight(true); app.prefs.setSteady(true) } else app.prefs.setNight(false) } }
            if (s.steadyVolume) SteadyOptions(s, Hud.textMuted)
            SwitchRow("Realce de voz", "Deixa as falas mais claras e tira o grave abafado. Bom para podcast e no modo só áudio. Funciona mesmo com o Volume estável desligado.", s.voiceBoost) { v -> scope.launch { app.prefs.setVoice(v) } }
            if (s.steadyVolume || s.voiceBoost) fxNow.line()?.let { Text("Som agora: $it", color = Hud.accent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
            SwitchRow("Gestos no player", "Dois toques nas laterais voltam ou avançam 10 s. Deslizar na direita muda o volume, na esquerda o brilho.", s.gestures) { v -> scope.launch { app.prefs.setGestures(v) } }
        }
        GameBox(Modifier.fillMaxWidth()) {
            Text("Pular patrocínios", style = MaterialTheme.typography.titleMedium)
            SwitchRow("SponsorBlock", "Pula sozinho os trechos marcados pela comunidade, no player e nos downloads", s.sbOn) { v -> scope.launch { app.prefs.setSbOn(v) } }
            if (s.sbOn) {
                Text("O que pular:", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 6.dp))
                SponsorBlock.CATEGORIES.forEach { (key, name) ->
                    SwitchRow(name, null, key in s.sbCats) { v -> scope.launch { app.prefs.setSbCats(if (v) s.sbCats + key else s.sbCats - key) } }
                }
                Text("Vale para o que você tocar ou baixar daqui pra frente. Os downloads saem já sem esses trechos.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            }
        }


        ConfigSection("Sistema")
        key(tick) { PermissionsBox(ctx) }
        GameBox(Modifier.fillMaxWidth()) {
            Text("Diagnóstico de bateria", style = MaterialTheme.typography.titleMedium)
            Text("Quanto processador cada parte do app usou desde que ele abriu. Se a bateria cair de novo, um print daqui mostra o culpado.",
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            Text(remember(tick) { runCatching { CpuDiag.text() }.getOrDefault("Não consegui ler agora.") },
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
        }
        BackupBox()
        AppUpdateBox(s)

        GameBox(Modifier.fillMaxWidth()) {
            Text("yt-dlp", style = MaterialTheme.typography.titleMedium)
            Text("Versão: ${ytVersion ?: "carregando..."}", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            BlockButton("Atualizar yt-dlp", {
                ytMsg = "Atualizando..."
                scope.launch {
                    ytMsg = runCatching { app.manualYtUpdate() }
                        .fold({ if (it == YoutubeDL.UpdateStatus.DONE) "Atualizado." else "Já está na última versão." }, { "Não consegui: ${friendlyError(it)}" })
                    ytVersion = YoutubeDL.getInstance().version(app)
                }
            }, small = true)
            ytMsg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }

        Text("YouTube Favoritos ${BuildConfigCompat.version(ctx)}", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
    }
}

@Composable
private fun ConfigSection(title: String) {
    Text(title.uppercase(), style = MaterialTheme.typography.labelLarge, color = Hud.link, modifier = Modifier.padding(top = 6.dp, start = 2.dp))
}

@Composable
private fun PermissionsBox(ctx: Context) {
    val notif = Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val exact = Scheduler.canExact(ctx)
    val battery = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    GameBox(Modifier.fillMaxWidth()) {
        Text("Permissões do Android", style = MaterialTheme.typography.titleMedium)
        Text("No Xiaomi, as três primeiras e o início automático evitam que as checagens sejam canceladas.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        Spacer(Modifier.height(6.dp))
        PermRow("Notificações", notif) {
            ctx.startActivity(Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, ctx.packageName))
        }
        PermRow("Alarmes e lembretes", exact) {
            if (Build.VERSION.SDK_INT >= 31) ctx.startActivity(Intent(AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
        }
        PermRow("Bateria sem restrições", battery) {
            runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))) }
                .onFailure { ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }
        }
        PermRow("Início automático (Xiaomi)", null) {
            val miui = Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
            runCatching { ctx.startActivity(miui) }.onFailure { ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }
        }
    }
}

@Composable
private fun PermRow(title: String, ok: Boolean?, fix: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(when (ok) { true -> "Liberado"; false -> "Desligado"; null -> "Confira na tela do Xiaomi" }, style = MaterialTheme.typography.bodySmall,
                color = when (ok) { true -> Hud.successText; false -> Hud.dangerText; null -> Hud.textMuted })
        }
        if (ok != true) BlockButton("Abrir", { runCatching(fix) }, variant = Btn.Ghost, small = true)
    }
}

object BuildConfigCompat {
    fun version(ctx: Context): String = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
}

/* ---------------- Resumo e estatísticas ---------------- */

@Composable
fun ResumoScreen() {
    var range by rememberSaveable { mutableIntStateOf(0) }
    val days = listOf(7, 30, 3650)[range]
    val from = java.time.LocalDate.now(ZONE).minusDays(days - 1L)
    val fromDay = from.toEpochDay()
    val total by remember(range) { app.db.stats().total(fromDay) }.collectAsStateWithLifecycle(initialValue = 0L)
    val vids by remember(range) { app.db.stats().videos(fromDay) }.collectAsStateWithLifecycle(initialValue = 0)
    val chans by remember(range) { app.db.stats().byChannel(fromDay) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val perDay by remember(range) { app.db.stats().byDay(fromDay) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val released by produceState(0, range) { value = app.db.videos().publishedSince(from.atStartOfDay(ZONE).toInstant().toEpochMilli()) }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
        ScreenHeader("Resumo", "O que saiu e o que você assistiu") { SettingsButton() }
        Segmented(listOf("7 dias", "30 dias", "Tudo"), range, { range = it }, Modifier.padding(horizontal = 20.dp).fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatBox("Assistido", Checker.hm(total), Modifier.weight(1f))
            StatBox("Vídeos vistos", "$vids", Modifier.weight(1f))
            StatBox("Saíram", "$released", Modifier.weight(1f))
        }
        if (range < 2) {
            Spacer(Modifier.height(12.dp))
            GameBox(Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
                Text("Por dia", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val map = perDay.associate { it.day to it.ms }
                val max = (map.values.maxOrNull() ?: 0L).coerceAtLeast(60_000L)
                Row(Modifier.fillMaxWidth().height(110.dp), horizontalArrangement = Arrangement.spacedBy(if (days <= 7) 8.dp else 2.dp), verticalAlignment = Alignment.Bottom) {
                    (0 until days).forEach { i ->
                        val d = fromDay + i
                        val ms = map[d] ?: 0L
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                            Box(Modifier.fillMaxWidth().height((90f * ms / max).dp.coerceAtLeast(2.dp)).clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)).background(if (ms > 0) Hud.primary else Hud.border))
                            if (days <= 7) Text(java.time.LocalDate.ofEpochDay(d).dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale("pt", "BR")).take(3),
                                style = MaterialTheme.typography.labelMedium, color = Hud.textMuted)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        GameBox(Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
            Text("Por canal", style = MaterialTheme.typography.titleMedium)
            if (chans.isEmpty()) Text("Ainda não há tempo assistido neste período.", style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted)
            val max = chans.maxOfOrNull { it.ms }?.coerceAtLeast(1) ?: 1
            chans.forEach { c ->
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name ?: "Outros", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${Checker.hm(c.ms)} · ${c.videos} ${if (c.videos == 1) "vídeo" else "vídeos"}", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                }
                Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Hud.primaryLight)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(c.ms.toFloat() / max).background(Hud.successFill))
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun StatBox(label: String, value: String, modifier: Modifier) {
    GameBox(modifier, double = false, pad = 10.dp) {
        Text(value, style = MaterialTheme.typography.titleLarge, color = Hud.primaryDark, maxLines = 1)
        Text(label, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
    }
}

/** Silenciar os avisos de um canal por um tempo. Os vídeos continuam entrando nas Novidades. */
@Composable
fun MuteRow(until: Long, onChange: (Long) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val now = System.currentTimeMillis()
    val on = until > now
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Avisos de vídeo novo", style = MaterialTheme.typography.titleSmall)
            Text(if (on) "Silenciados até " + java.time.Instant.ofEpochMilli(until).atZone(ZONE)
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm")) else "Ligados",
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        }
        if (on) BlockButton("Reativar", { onChange(0) }, variant = Btn.Ghost, small = true)
        else BlockButton("Silenciar", { open = true }, variant = Btn.Ghost, small = true)
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, containerColor = Hud.surface,
        title = { Text("Silenciar avisos por", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Os vídeos novos continuam aparecendo nas Novidades, só não chega notificação.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
                listOf("1 dia" to 1, "3 dias" to 3, "1 semana" to 7, "1 mês" to 30).chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (t, d) -> BlockButton(t, { onChange(System.currentTimeMillis() + d * 86_400_000L); open = false }, Modifier.weight(1f), Btn.Ghost, small = true) }
                    }
                }
            }
        },
        confirmButton = {}, dismissButton = { TextButton({ open = false }) { Text("Cancelar") } })
}


/** Ajustes do volume estável: força, reforço de volume e reação. Usado no player e nas Configurações. */
@Composable
fun SteadyOptions(s: Settings, muted: androidx.compose.ui.graphics.Color, titleColor: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified) {
    val scope = rememberCoroutineScope()
    val prefs = App.app.prefs
    val levelHelp = listOf(
        "Leve: só corta os picos mais altos, o resto fica como veio.",
        "Média: segura estouros e aproxima o volume entre vídeos.",
        "Forte: fala baixa sobe e grito desce, quase tudo no mesmo nível.",
        "Máxima: tudo fica praticamente no mesmo volume. Bom para ouvir baixinho à noite.",
    )
    val speedHelp = listOf(
        "Suave: muda o volume devagar, mais natural para música.",
        "Normal: equilíbrio entre natural e rápido.",
        "Rápida: segura na hora um barulho de repente, como uma explosão ou um grito.",
    )
    val night = s.steadyVolume && s.nightMode
    val lvl = AudioFx.effectiveLevel(s)
    val boost = AudioFx.effectiveBoost(s)
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text("Força", color = titleColor, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 4.dp))
        // Com o modo noite, Leve e Média não valem: a força usada é pelo menos Forte.
        Segmented(listOf("Leve", "Média", "Forte", "Máxima"), lvl, { i -> scope.launch { prefs.setSteadyLevel(i) } }, Modifier.fillMaxWidth(),
            enabled = List(4) { !night || it >= 2 })
        Text(levelHelp[lvl] + (if (night && s.steadyLevel < 2) " O modo noite usa pelo menos Forte." else ""),
            color = muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))

        Text("Reforço de volume", color = titleColor, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
        val boosts = listOf(0, 3, 6, 9, 12)
        // Com o teto ligado, +9 e +12 não valem: o reforço aplicado é no máximo +6.
        Segmented(listOf("Nenhum", "+3", "+6", "+9", "+12"), boosts.indexOf(boost).coerceAtLeast(0), { i -> scope.launch { prefs.setSteadyBoost(boosts[i]) } }, Modifier.fillMaxWidth(),
            enabled = boosts.map { !s.ceilingOn || it <= 6 })
        Text(
            if (boost == 0) "Sem reforço. Suba aqui se o som ficar baixo mesmo com o volume do celular no máximo. O limitador reduz picos fortes."
            else "Som +$boost dB mais alto" + (if (boost < s.steadyBoost) " (o teto limita o reforço a +6)" else "") + ". Se começar a soar abafado ou apertado, baixe um nível.",
            color = muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
        )

        Text("Reação", color = titleColor, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
        Segmented(listOf("Suave", "Normal", "Rápida"), s.steadySpeed, { i -> scope.launch { prefs.setSteadySpeed(i) } }, Modifier.fillMaxWidth())
        Text(speedHelp[s.steadySpeed], color = muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))

        Text("Opções", color = titleColor, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 14.dp))
        FxRow("Volume igual entre vídeos", "Mede a altura de cada vídeo como as TVs e acerta devagar, para um não ficar bem mais alto ou mais baixo que o outro. Vê os picos uns milissegundos antes, para não distorcer.",
            s.steadyTarget, titleColor, muted) { v -> scope.launch { prefs.setTarget(v) } }
        FxRow("Grave, voz e agudo separados", "Segura cada faixa sozinha: uma explosão no grave não abafa a fala.",
            s.steadyMulti, titleColor, muted) { v -> scope.launch { prefs.setMulti(v) } }
        FxRow("Foco na voz", "Comprime mais a faixa da fala e baixa um pouco o resto: dá para ouvir o diálogo baixinho sem a música estourar.",
            s.voiceFocus, titleColor, muted) { v -> scope.launch { prefs.setFocus(v) } }
        FxRow("Teto de segurança", "Reduz picos fortes, mesmo com reforço. Bom para fone de ouvido.",
            s.ceilingOn, titleColor, muted) { v -> scope.launch { prefs.setCeilingOn(v) } }
        if (s.ceilingOn) {
            Segmented(listOf("Alto −3 dB", "Médio −6 dB", "Baixo −10 dB"), s.ceilingLevel, { i -> scope.launch { prefs.setCeiling(i) } }, Modifier.fillMaxWidth().padding(top = 2.dp))
            Text("Com o teto ligado, o reforço vai no máximo até +6." + (if (night && s.ceilingLevel == 0) " O modo noite usa −6 dB." else ""),
                color = muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        } else if (night) Text("O modo noite reduz picos a partir de −6 dB.", color = muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 4.dp))
        FxRow("Também nos downloads", "Usa os mesmos ajustes quando você toca um vídeo ou áudio baixado aqui no app. Em Abrir fora, quem toca é o outro app.",
            s.fxDownloads, titleColor, muted) { v -> scope.launch { prefs.setFxDownloads(v) } }
    }
}

/** Linha de liga e desliga que serve no fundo escuro do player e nas Configurações. */
@Composable
private fun FxRow(title: String, sub: String, on: Boolean, titleColor: androidx.compose.ui.graphics.Color, muted: androidx.compose.ui.graphics.Color, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { set(!on) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor, style = MaterialTheme.typography.bodyLarge)
            Text(sub, color = muted, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Switch(on, set, colors = SwitchDefaults.colors(checkedTrackColor = Hud.accent, checkedThumbColor = OnGold))
    }
}


private var avatarsTried = false

/** Um canal na grade: foto grande, nome, o que aparece nas Novidades e o Editar. */
@Composable
private fun ChannelTile(ch: Channel, open: () -> Unit, edit: () -> Unit) {
    GameBox(Modifier.fillMaxWidth().clickable(onClick = open), double = ch.vip, pad = 10.dp) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(Hud.primaryLight), contentAlignment = Alignment.Center) {
                if (ch.avatarUrl.isNullOrBlank()) Text(ch.name.take(1).uppercase(), style = MaterialTheme.typography.headlineSmall, color = onColor(Hud.primaryLight))
                else AsyncImage(ch.avatarUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            Spacer(Modifier.height(8.dp))
            Text(ch.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            val kinds = listOfNotNull("vídeos".takeIf { ch.showVideos }, "Shorts".takeIf { ch.showShorts }, "lives".takeIf { ch.showLives })
            Text(if (kinds.isEmpty()) "tudo escondido" else kinds.joinToString(", "), style = MaterialTheme.typography.bodySmall,
                color = Hud.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val muted = ch.mutedUntil > System.currentTimeMillis()
            if (ch.vip || muted) Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (ch.vip) Tag("VIP", StateColor.vip)
                if (muted) Tag("SEM AVISOS", StateColor.muted)
            }
            Text("Editar", Modifier.padding(top = 4.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = edit).padding(horizontal = 14.dp, vertical = 10.dp),
                style = MaterialTheme.typography.labelLarge, color = Hud.link)
        }
    }
}

/* ---------------- Backup ---------------- */

@Composable
private fun BackupBox() {
    val msg by Backup.status.collectAsStateWithLifecycle()
    val busy by Backup.busy.collectAsStateWithLifecycle()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> if (uri != null) Backup.export(app, uri) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) Backup.import(app, uri) }
    GameBox(Modifier.fillMaxWidth()) {
        Text("Backup", style = MaterialTheme.typography.titleMedium)
        Text("Salva num arquivo seus canais, playlists, histórico, Assistir depois e Configurações. Os vídeos baixados não entram. " +
            "Importar junta com o que já está no app, sem apagar nada; canais repetidos e as Configurações ficam como no arquivo.",
            style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BlockButton("Exportar", { save.launch(Backup.fileName()) }, Modifier.weight(1f), enabled = !busy, small = true)
            // Alguns gerenciadores de arquivos não reconhecem .json: mostra todos.
            BlockButton("Importar", { open.launch(arrayOf("*/*")) }, Modifier.weight(1f), Btn.Ghost, enabled = !busy, small = true)
        }
        msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
    }
}

/* ---------------- Atualização do próprio app ---------------- */

@Composable
private fun AppUpdateBox(s: Settings) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val msg by SelfUpdate.status.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val canInstall = remember(tick) { NewPipe.canInstall(ctx) }
    var busy by remember { mutableStateOf(false) }
    GameBox(Modifier.fillMaxWidth()) {
        Text("Atualização do app", style = MaterialTheme.typography.titleMedium)
        Text("Versão instalada: ${SelfUpdate.currentVersion()}. As versões novas saem no GitHub do projeto (${SelfUpdate.REPO}), " +
            "compiladas sozinhas quando o extrator do NewPipe muda.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        if (!canInstall) {
            Spacer(Modifier.height(6.dp))
            Text("Para o app se atualizar, o Android pede que você permita este app instalar apps (uma vez só).",
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            BlockButton("Permitir instalar apps", { NewPipe.openInstallPermission(ctx) }, Modifier.padding(top = 6.dp), Btn.Ghost, small = true)
        }
        Spacer(Modifier.height(8.dp))
        BlockButton("Procurar atualização agora", {
            busy = true
            scope.launch { SelfUpdate.checkAndInstall(ctx); busy = false }
        }, enabled = !busy, small = true)
        msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
        val pending by SelfUpdate.fallback.collectAsStateWithLifecycle()
        if (pending != null && !busy) BlockButton("Abrir no instalador do Android", {
            if (!SelfUpdate.openSystemInstaller(ctx)) SelfUpdate.status.value = "O arquivo baixado sumiu. Toque em Procurar atualização agora."
        }, Modifier.padding(top = 6.dp), Btn.Ghost, small = true)
        SwitchRow("Atualizar o app sozinho", "Procura versão nova uma vez por dia, no Wi-Fi, e só instala com o app fechado. " +
            "Cada versão tem uns 95 MB. Na primeira vez o Android pede confirmação; depois, no Android 12 ou mais novo, costuma instalar sem perguntar.",
            s.appAuto) { v -> scope.launch { app.prefs.setAppAuto(v) } }
    }
}

/* ---------------- NewPipe ---------------- */

@Composable
private fun NewPipeBox(s: Settings) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val changed by NewPipe.changed.collectAsStateWithLifecycle()
    val msg by NewPipe.status.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val have = remember(changed, tick) { NewPipe.installedVersion(ctx) }
    val canInstall = remember(tick) { NewPipe.canInstall(ctx) }
    var busy by remember { mutableStateOf(false) }
    GameBox(Modifier.fillMaxWidth()) {
        Text("Busca do vídeo", style = MaterialTheme.typography.titleMedium)
        Text("Com o NewPipe, o app acha os links do vídeo sem o Python do yt-dlp e começa bem mais rápido. Continua tocando no player do app, " +
            "com volume estável, SponsorBlock, gestos, timer de dormir e progresso. Se o NewPipe falhar num vídeo, o yt-dlp entra sozinho.",
            style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        Spacer(Modifier.height(8.dp))
        val srcs = listOf("newpipe", "ytdlp")
        Segmented(listOf("NewPipe (rápido)", "yt-dlp"), srcs.indexOf(s.source).coerceAtLeast(0), { i -> scope.launch { app.prefs.setSource(srcs[i]) } }, Modifier.fillMaxWidth())
        val last = remember(tick) { if (Streams.lastFetchMs > 0 && Streams.lastSource.isNotBlank()) "Último vídeo: %.1f s pelo %s".format(Streams.lastFetchMs / 1000f, Streams.lastSource) else null }
        Text(listOfNotNull("Extrator do NewPipe ${NpExtract.VERSION}, atualiza junto com o app",
            "pausado por falhas seguidas, usando o yt-dlp por enquanto".takeIf { s.source == "newpipe" && Streams.npPaused() }, last).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.padding(top = 6.dp))
    }
    GameBox(Modifier.fillMaxWidth()) {
        Text("Onde assistir", style = MaterialTheme.typography.titleMedium)
        Text(if (s.player == "newpipe") "Assistir abre o vídeo no app NewPipe. Lá não valem o volume estável, o SponsorBlock, os gestos nem o timer, e o progresso não volta para cá. Ouvir, filas e playlists continuam no player do app."
            else "Assistir toca no player do app, com todos os recursos.", style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        Spacer(Modifier.height(8.dp))
        val opts = listOf("app", "newpipe")
        Segmented(listOf("Player do app", "App NewPipe"), opts.indexOf(s.player).coerceAtLeast(0), { i -> scope.launch { app.prefs.setPlayer(opts[i]) } }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))
        Text(if (have != null) "NewPipe instalado: versão $have" else "NewPipe não está instalado neste aparelho.", style = MaterialTheme.typography.bodyMedium)
        if (!canInstall) {
            Spacer(Modifier.height(6.dp))
            Text("Para instalar e atualizar o NewPipe por aqui, o Android pede que você permita este app instalar apps (uma vez só).",
                style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
            BlockButton("Permitir instalar apps", { NewPipe.openInstallPermission(ctx) }, Modifier.padding(top = 6.dp), Btn.Ghost, small = true)
        }
        Spacer(Modifier.height(8.dp))
        BlockButton(if (have == null) "Instalar NewPipe" else "Procurar atualização", {
            busy = true
            scope.launch { NewPipe.checkAndInstall(ctx); busy = false }
        }, enabled = !busy, small = true)
        msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
        SwitchRow("Atualizar o NewPipe sozinho", "Procura versão nova uma vez por dia, no Wi-Fi, no GitHub oficial do NewPipe. " +
            "Se foi este app que instalou o NewPipe, no Android 12 ou mais novo a atualização costuma ir sem perguntar; senão, chega uma notificação para você confirmar.",
            s.newpipeAuto) { v -> scope.launch { app.prefs.setNewpipeAuto(v) } }
    }
}

@Composable
fun NewPipeMissingDialog(onClose: () -> Unit, onAppPlayer: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val msg by NewPipe.status.collectAsStateWithLifecycle()
    var started by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onClose,
        title = { Text("NewPipe não encontrado") },
        text = {
            Column {
                Text("O player escolhido é o NewPipe, mas ele não está instalado. Posso baixar a versão oficial do GitHub do NewPipe e pedir ao Android para instalar.")
                if (started) msg?.let { Text(it, Modifier.padding(top = 8.dp), color = Hud.textMuted) }
            }
        },
        confirmButton = {
            BlockButton("Instalar NewPipe", {
                if (!NewPipe.canInstall(ctx)) { NewPipe.openInstallPermission(ctx); NewPipe.status.value = "Permita instalar apps e toque de novo em Instalar NewPipe."; started = true }
                else { started = true; scope.launch { NewPipe.checkAndInstall(ctx) } }
            }, small = true)
        },
        dismissButton = { TextButton(onAppPlayer) { Text("Tocar no app") } })
}
