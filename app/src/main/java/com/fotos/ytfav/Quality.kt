package com.fotos.ytfav

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fotos.ytfav.ui.*

/** Nome da qualidade que está tocando agora. */
fun currentQualityLabel(): String {
    val s = PlayerHolder.stream ?: return ""
    val f = PlayerHolder.pickId?.let { id -> s.fmts.firstOrNull { it.id == id } }
    return when (PlayerHolder.mode) {
        "pick" -> f?.let { Streams.label(it) } ?: "${s.height}p"
        "audio" -> "Só áudio" + (f?.let { " · ${Streams.label(it)}" } ?: "")
        "fast" -> "Automática (rápida, ${s.fastHeight}p)"
        else -> PlayerHolder.autoFmt?.let { "Automática (${Streams.label(it)})" } ?: "Automática (até ${s.height}p)"
    }
}

/** Linha do player com a qualidade atual e o botão que abre o seletor. */
@Composable
fun QualityRow() {
    val s = PlayerHolder.stream ?: return
    if (s.hls != null) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            Text("Ao vivo", color = Color.White, style = MaterialTheme.typography.titleMedium)
            Text("A qualidade se ajusta sozinha à internet", color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Qualidade", color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
            Text(currentQualityLabel(), color = Color.White, style = MaterialTheme.typography.titleMedium)
            fun s(ms: Long) = String.format(java.util.Locale("pt", "BR"), "%.1f s", ms / 1000.0)
            Text(((PlayerHolder.openMs?.let { "abriu em ${s(it)} · " } ?: "") + (PlayerHolder.linkMs?.let { "link do YouTube em ${s(it)}" } ?: "link já estava guardado")).replaceFirstChar { it.uppercase() },
                color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
        }
        BlockButton("Trocar", { open = true; if (s.fmts.isEmpty()) PlayerHolder.loadFormats() }, variant = Btn.Ghost, small = true)
    }
    if (open) QualityDialog { open = false }
}

@Composable
private fun QualityDialog(close: () -> Unit) {
    val s = PlayerHolder.stream ?: return
    val wifi = remember { Streams.onWifi() }
    val vids = remember(s) { Streams.videoOptions(s) }
    val auds = remember(s) { Streams.audioOptions(s) }
    val cur = when (PlayerHolder.mode) {
        "pick" -> "v:${PlayerHolder.pickId}"
        "audio" -> PlayerHolder.pickId?.let { "a:$it" } ?: "a:"
        else -> "auto"
    }
    fun pick(c: String) { PlayerHolder.select(c); close() }
    AlertDialog(
        onDismissRequest = close, containerColor = Hud.surface,
        title = { Text("Qualidade do vídeo", style = MaterialTheme.typography.titleLarge) },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    QRow("Automática", "Abre mais rápido, em até ${Streams.autoMax(wifi)}p nesta rede.", cur == "auto") { pick("auto") }
                }
                if (s.fmts.isEmpty()) item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (PlayerHolder.loadingFormats) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = Hud.link, strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Buscando as qualidades deste vídeo...", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            Text("Não veio a lista de qualidades.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            BlockButton("Buscar", { PlayerHolder.loadFormats() }, variant = Btn.Ghost, small = true)
                        }
                    }
                }
                if (vids.isNotEmpty()) item { Header("Vídeo") }
                items(vids, key = { "v" + it.id }) { f ->
                    val size = Streams.sizeText(Streams.sizeBytes(f, s.duration) + (Streams.bestAudio(s)?.let { Streams.sizeBytes(it, s.duration) } ?: 0))
                    val sub = listOfNotNull(f.codec, if (f.kbps > 0) "${f.kbps} kbps" else null, size.takeIf { it.isNotEmpty() }?.let { "~$it" }).joinToString(" · ")
                    QRow(Streams.label(f), sub, cur == "v:${f.id}") { pick("v:${f.id}") }
                }
                if (auds.isNotEmpty()) item { Header("Só áudio") }
                items(auds, key = { "a" + it.id }) { f ->
                    val size = Streams.sizeText(Streams.sizeBytes(f, s.duration))
                    QRow(Streams.label(f), size.takeIf { it.isNotEmpty() }?.let { "~$it, a tela fica com a capa" } ?: "A tela fica com a capa", cur == "a:${f.id}") { pick("a:${f.id}") }
                }
                item {
                    val w = Streams.savedQuality(true).let { if (it == "auto") "Automática" else "${it}p" }
                    val m = Streams.savedQuality(false).let { if (it == "auto") "Automática" else "${it}p" }
                    Text(
                        "Você está ${if (wifi) "no Wi-Fi" else "nos dados móveis"}. A qualidade de vídeo que escolher vira o padrão dessa rede.\nPadrão no Wi-Fi: $w · Nos dados móveis: $m",
                        style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {}, dismissButton = { TextButton(close) { Text("Fechar") } },
    )
}

@Composable
private fun Header(t: String) = Text(t, style = MaterialTheme.typography.titleSmall, color = Hud.link, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun QRow(title: String, sub: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(if (selected) Hud.primaryLight else Hud.surface)
            .border(1.dp, if (selected) Hud.link else Hud.border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Hud.text)
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        }
    }
}

/** Linha da fila no player: onde está, Anterior/Próximo e a lista completa. */
@Composable
fun QueueRow() {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { open = true }) {
            Text(PlayerHolder.queueName ?: "Fila", color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text("${PlayerHolder.queueIndex + 1} de ${PlayerHolder.queue.size} · ver fila", color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
        }
        BlockButton("Anterior", { PlayerHolder.previous() }, variant = Btn.Ghost, small = true, enabled = PlayerHolder.queueIndex > 0)
        Spacer(Modifier.width(6.dp))
        BlockButton("Próximo", { PlayerHolder.next() }, variant = Btn.Gold, small = true, enabled = PlayerHolder.hasNext())
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, containerColor = Hud.surface,
        title = { Text(PlayerHolder.queueName ?: "Fila", style = MaterialTheme.typography.titleLarge) },
        text = {
            val q = PlayerHolder.queue
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(q.size) { i ->
                    val (v, ch) = q[i]
                    val cur = i == PlayerHolder.queueIndex
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .background(if (cur) Hud.primaryLight else Hud.surface)
                        .border(1.dp, if (cur) Hud.link else Hud.border, RoundedCornerShape(8.dp))
                        .clickable(enabled = !cur) { PlayerHolder.jump(i); open = false }
                        .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}", style = MaterialTheme.typography.titleSmall, color = if (cur) Hud.link else Hud.textMuted, modifier = Modifier.width(26.dp))
                        Column(Modifier.weight(1f)) {
                            Text(v.title, style = MaterialTheme.typography.bodyMedium, color = Hud.text, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            Text(if (cur) "Tocando agora" else (ch ?: ""), style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, maxLines = 1)
                        }
                        if (!cur) {
                            TextButton({ PlayerHolder.moveItem(i, -1) }, enabled = i > 0, contentPadding = PaddingValues(4.dp)) { Text("↑") }
                            TextButton({ PlayerHolder.moveItem(i, 1) }, enabled = i < q.size - 1, contentPadding = PaddingValues(4.dp)) { Text("↓") }
                            TextButton({ PlayerHolder.removeAt(i) }, contentPadding = PaddingValues(4.dp)) { Text("✕", color = Hud.dangerText) }
                        }
                    }
                }
            }
        },
        confirmButton = {}, dismissButton = { TextButton({ open = false }) { Text("Fechar") } })
}
