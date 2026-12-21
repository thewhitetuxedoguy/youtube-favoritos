package com.fotos.ytfav

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fotos.ytfav.ui.*

/**
 * Filtros da busca e da tela do canal. A duração é digitada (horas e minutos), com mínimo e máximo opcionais.
 * Na busca, o filtro de duração do YouTube mais próximo reduz os resultados e o app filtra o resto.
 */
data class Filters(
    val minSec: Int? = null, val maxSec: Int? = null,
    /** Busca: data de envio, tipo e ordem. Canal: só a ordem (0 recentes, 1 populares, 2 antigos). */
    val date: Int = 0, val type: Int = 0, val sort: Int = 0,
) {
    val hasDuration get() = minSec != null || maxSec != null
    /** Duração só vale para vídeos: canais e playlists ficam de fora quando ela está ligada. */
    fun fits(it: Browse.Item): Boolean {
        if (!hasDuration) return true
        if (it.isPlaylist || it.isChannel || it.isLive) return false
        val d = it.durationSec ?: return false
        return (minSec == null || d >= minSec) && (maxSec == null || d <= maxSec)
    }
    val keep: ((Browse.Item) -> Boolean)? get() = if (hasDuration) ::fits else null

    fun durationLabel(): String? = when {
        minSec != null && maxSec != null -> "de ${hm(minSec)} a ${hm(maxSec)}"
        minSec != null -> "${hm(minSec)} ou mais"
        maxSec != null -> "até ${hm(maxSec)}"
        else -> null
    }

    fun searchLabel(): String? = listOfNotNull(
        durationLabel(), DATES.getOrNull(date)?.takeIf { date > 0 }, TYPES.getOrNull(type)?.takeIf { type > 0 },
        SORTS.getOrNull(sort)?.takeIf { sort > 0 },
    ).joinToString(" · ").ifEmpty { null }

    fun channelLabel(): String? = listOfNotNull(durationLabel(), CH_SORTS.getOrNull(sort)?.takeIf { sort > 0 }).joinToString(" · ").ifEmpty { null }

    /** Código de filtro da página de resultados do YouTube (protobuf em base64). */
    fun sp(): String {
        val f = ArrayList<Int>()
        DATE_CODES.getOrNull(date)?.takeIf { it > 0 }?.let { f += listOf(0x08, it) }
        if (type in 1..3) f += listOf(0x10, type)
        if (hasDuration && type <= 1) {
            val lo = minSec ?: 0; val hi = maxSec ?: Int.MAX_VALUE
            // YouTube: menos de 4 min (1), mais de 20 min (2), de 4 a 20 min (3).
            val b = when { hi <= 240 -> 1; lo >= 1200 -> 2; lo >= 240 && hi <= 1200 -> 3; else -> 0 }
            if (b > 0) f += listOf(0x18, b)
        }
        val out = ArrayList<Int>()
        SORT_CODES.getOrNull(sort)?.takeIf { it > 0 }?.let { out += listOf(0x08, it) }
        if (f.isNotEmpty()) { out += 0x12; out += f.size; out += f }
        if (out.isEmpty()) return ""
        return Base64.encodeToString(ByteArray(out.size) { out[it].toByte() }, Base64.NO_WRAP)
            .replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
    }

    companion object {
        val DATES = listOf("Qualquer data", "Hoje", "Esta semana", "Este mês", "Este ano")
        private val DATE_CODES = listOf(0, 2, 3, 4, 5)
        val TYPES = listOf("Tudo", "Vídeos", "Canais", "Playlists")
        val SORTS = listOf("Relevância", "Mais novos", "Mais vistos")
        private val SORT_CODES = listOf(0, 2, 3)
        val CH_SORTS = listOf("Recentes", "Populares", "Antigos")

        fun hm(sec: Int): String { val h = sec / 3600; val m = sec % 3600 / 60
            return if (h == 0) "$m min" else if (m == 0) "$h h" else "$h h $m min" }

        private fun prefs() = App.app.getSharedPreferences("filtros", Context.MODE_PRIVATE)
        private fun read(k: String) = prefs().getInt(k, -1).takeIf { it >= 0 }

        /** Últimos filtros usados na busca. */
        fun loadSearch() = Filters(read("bMin"), read("bMax"), read("bDate") ?: 0, read("bType") ?: 0, read("bSort") ?: 0)
        fun saveSearch(f: Filters) = prefs().edit().putInt("bMin", f.minSec ?: -1).putInt("bMax", f.maxSec ?: -1)
            .putInt("bDate", f.date).putInt("bType", f.type).putInt("bSort", f.sort).apply()
        /** Última duração usada nos canais (a ordem volta para Recentes a cada canal). */
        fun loadChannel() = Filters(read("cMin"), read("cMax"))
        fun saveChannel(f: Filters) = prefs().edit().putInt("cMin", f.minSec ?: -1).putInt("cMax", f.maxSec ?: -1).apply()
    }
}

/** Linha com os filtros ativos, o botão Filtros e o Limpar. */
@Composable
fun FilterBar(label: String?, open: () -> Unit, clear: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BlockButton(if (label == null) "Filtros" else "Filtros ✓", open, variant = if (label == null) Btn.Ghost else Btn.Secondary, small = true)
        Spacer(Modifier.width(8.dp))
        Text(label ?: "Nenhum filtro", style = MaterialTheme.typography.bodySmall, color = if (label == null) Hud.textMuted else Hud.text,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (label != null) TextButton(clear) { Text("Limpar") }
    }
}

/** Horas e minutos digitados para uma duração (vazio = sem limite). */
@Composable
private fun DurationFields(title: String, h: String, m: String, setH: (String) -> Unit, setM: (String) -> Unit, enabled: Boolean) {
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val kb = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next)
        OutlinedTextField(h, { v -> setH(v.filter(Char::isDigit).take(2)) }, Modifier.weight(1f), enabled = enabled, singleLine = true,
            label = { Text("Horas") }, keyboardOptions = kb)
        OutlinedTextField(m, { v -> setM(v.filter(Char::isDigit).take(3)) }, Modifier.weight(1f), enabled = enabled, singleLine = true,
            label = { Text("Minutos") }, keyboardOptions = kb)
    }
}

private fun toSec(h: String, m: String): Int? {
    if (h.isBlank() && m.isBlank()) return null
    return (h.toIntOrNull() ?: 0) * 3600 + (m.toIntOrNull() ?: 0) * 60
}
private fun hPart(s: Int?) = s?.let { (it / 3600).takeIf { h -> h > 0 }?.toString() ?: "" } ?: ""
private fun mPart(s: Int?) = s?.let { (it % 3600 / 60).toString() } ?: ""

/** Janela de filtros. [search] mostra data, tipo e ordem da busca; senão, a ordem do canal. */
@Composable
fun FilterDialog(initial: Filters, search: Boolean, done: (Filters) -> Unit, dismiss: () -> Unit) {
    var minH by remember { mutableStateOf(hPart(initial.minSec)) }
    var minM by remember { mutableStateOf(mPart(initial.minSec)) }
    var maxH by remember { mutableStateOf(hPart(initial.maxSec)) }
    var maxM by remember { mutableStateOf(mPart(initial.maxSec)) }
    var date by remember { mutableIntStateOf(initial.date) }
    var type by remember { mutableIntStateOf(initial.type) }
    var sort by remember { mutableIntStateOf(initial.sort) }
    val durOk = !search || type <= 1
    val lo = toSec(minH, minM); val hi = toSec(maxH, maxM)
    val bad = durOk && lo != null && hi != null && hi < lo
    AlertDialog(onDismissRequest = dismiss, containerColor = Hud.surface,
        title = { Text(if (search) "Filtros da busca" else "Filtros do canal") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DurationFields("Duração mínima", minH, minM, { minH = it }, { minM = it }, durOk)
                DurationFields("Duração máxima (opcional)", maxH, maxM, { maxH = it }, { maxM = it }, durOk)
                Text(when {
                    !durOk -> "A duração vale só para vídeos."
                    bad -> "A máxima está menor que a mínima."
                    else -> "Deixe em branco para não limitar. Ex.: mínima 0 h 10 min, máxima 0 h 45 min."
                }, style = MaterialTheme.typography.bodySmall, color = if (bad) Hud.danger else Hud.textMuted, modifier = Modifier.padding(top = 4.dp))
                if (search) {
                    Text("Data de envio", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                    Segmented(listOf("Todas", "Hoje", "Semana", "Mês", "Ano"), date, { date = it }, Modifier.fillMaxWidth(), names = Filters.DATES)
                    Text("Tipo", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                    Segmented(Filters.TYPES, type, { type = it }, Modifier.fillMaxWidth())
                    Text("Ordem", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                    Segmented(listOf("Relevância", "Novos", "Vistos"), sort, { sort = it }, Modifier.fillMaxWidth(), names = Filters.SORTS)
                } else {
                    Text("Ordem", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                    Segmented(Filters.CH_SORTS, sort, { sort = it }, Modifier.fillMaxWidth())
                    if (sort == 2) Text("Para mostrar os mais antigos, o app lê a lista inteira do canal uma vez. Em canal grande demora um pouco.",
                        style = MaterialTheme.typography.bodySmall, color = Hud.textMuted, modifier = Modifier.padding(top = 4.dp))
                }
            }
        },
        confirmButton = { TextButton({
            done(Filters(if (durOk) lo?.takeIf { it > 0 } else null, if (durOk) hi?.takeIf { it > 0 } else null, date, type, sort))
        }, enabled = !bad) { Text("Aplicar") } },
        dismissButton = { TextButton(dismiss) { Text("Cancelar") } },
    )
}
