package com.fotos.ytfav

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Tudo que vai num arquivo de backup. Os arquivos baixados ficam de fora. */
data class BackupData(
    val channels: List<Channel>, val videos: List<Video>, val playlists: List<PlaylistCopy>,
    val watch: List<WatchLog>, val settings: Map<String, Any>,
) {
    /** Uma playlist com os vídeos na ordem. */
    data class PlaylistCopy(val list: Playlist, val videoIds: List<String>)
}

/** O arquivo em si: JSON, com a versão do formato. Sem Android no meio, para dar para testar no computador. */
object BackupFile {
    private const val APP = "youtube-favoritos"
    private const val FORMAT = 1
    private val VIDEO = Regex("[\\w-]{11}")
    private val CHANNEL = Regex("UC[\\w-]{22}")

    private fun <T> arr(l: List<T>, f: (T) -> Any) = JSONArray().apply { l.forEach { put(f(it)) } }
    private fun <T> JSONObject.list(k: String, f: (JSONObject) -> T?): List<T> {
        val a = optJSONArray(k) ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(f) }
    }
    private fun JSONObject.text(k: String): String? = if (isNull(k)) null else optString(k).ifBlank { null }

    fun write(d: BackupData): String = JSONObject().put("app", APP).put("format", FORMAT)
        .put("channels", arr(d.channels) { c ->
            JSONObject().put("id", c.id).put("name", c.name).putOpt("avatar", c.avatarUrl).putOpt("handle", c.handle).putOpt("group", c.groupName)
                .put("videos", c.showVideos).put("shorts", c.showShorts).put("lives", c.showLives).put("vip", c.vip).put("muted", c.mutedUntil).put("added", c.addedAt)
        })
        .put("videos", arr(d.videos) { v ->
            JSONObject().put("id", v.id).put("ch", v.channelId).put("title", v.title).put("pub", v.published).putOpt("thumb", v.thumbnail).put("type", v.type)
                .put("seen", v.seen).putOpt("dur", v.durationSec).put("found", v.foundAt).put("pos", v.positionMs).put("later", v.laterAt)
                .put("ext", v.external).put("members", v.membersOnly).put("watched", v.watchedAt)
        })
        .put("playlists", arr(d.playlists) { p ->
            JSONObject().put("name", p.list.name).put("created", p.list.createdAt).putOpt("yt", p.list.ytListId).put("items", arr(p.videoIds) { it })
        })
        .put("watch", arr(d.watch) { w -> JSONObject().put("v", w.videoId).put("day", w.day).put("ch", w.channelId).put("ms", w.ms) })
        .put("settings", JSONObject().apply { d.settings.forEach { (k, v) -> put(k, v) } })
        .toString()

    /** Lê o arquivo; dá erro com uma frase para a tela se ele não for um backup deste app. */
    fun read(text: String): BackupData {
        val j = runCatching { JSONObject(text) }.getOrNull()
        if (j == null || j.optString("app") != APP) error("Este arquivo não é um backup do YouTube Favoritos.")
        if (j.optInt("format") > FORMAT) error("Este backup é de uma versão mais nova do app. Atualize o app e tente de novo.")
        val s = j.optJSONObject("settings")
        return BackupData(
            channels = j.list("channels") { c ->
                val id = c.optString("id").takeIf(CHANNEL::matches) ?: return@list null
                Channel(id, c.text("name") ?: id, c.text("avatar"), c.text("handle"), c.optBoolean("videos", true), c.optBoolean("shorts"), c.optBoolean("lives", true),
                    c.optLong("added"), c.optBoolean("vip"), c.text("group"), c.optLong("muted"))
            },
            videos = j.list("videos") { v ->
                val id = v.optString("id").takeIf(VIDEO::matches) ?: return@list null
                Video(id, v.optString("ch"), v.optString("title"), v.optLong("pub"), v.text("thumb"), v.optInt("type").coerceIn(0, 2), v.optBoolean("seen"),
                    if (v.has("dur")) v.optInt("dur") else null, v.optLong("found"), v.optLong("pos"), v.optLong("later"), v.optBoolean("ext"), v.optBoolean("members"), v.optLong("watched"))
            },
            playlists = j.list("playlists") { p ->
                val a = p.optJSONArray("items") ?: JSONArray()
                BackupData.PlaylistCopy(Playlist(0, p.text("name") ?: "Playlist", p.optLong("created"), p.text("yt")),
                    (0 until a.length()).map { a.optString(it) }.filter(VIDEO::matches).distinct())
            },
            watch = j.list("watch") { w ->
                val v = w.optString("v").takeIf(VIDEO::matches) ?: return@list null
                WatchLog(v, w.optLong("day"), w.optString("ch"), w.optLong("ms"))
            },
            settings = if (s == null) emptyMap() else s.keys().asSequence().associateWith { s.get(it) },
        )
    }
}

/** Exporta e importa canais, playlists, histórico e Configurações. */
object Backup {
    /** O que aconteceu, para a tela de Configurações. */
    val status = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)

    fun fileName() = "youtube-favoritos-backup-${java.time.LocalDate.now(ZONE)}.json"

    // Roda no escopo do app: sair da tela no meio não interrompe.
    private fun job(start: String, work: suspend () -> String) {
        if (!busy.compareAndSet(false, true)) return
        status.value = start
        App.app.scope.launch(Dispatchers.IO) {
            try { status.value = work() }
            catch (e: Throwable) { android.util.Log.w("Backup", "falhou", e); status.value = "Não deu certo: ${e.message ?: "erro ao ler ou gravar o arquivo"}" }
            finally { busy.value = false }
        }
    }

    fun export(ctx: Context, uri: Uri) = job("Exportando...") {
        val app = App.app; val db = app.db
        val d = db.withTransaction {
            val items = db.playlists().allItems().groupBy { it.playlistId }
            BackupData(db.channels().list(), db.videos().forBackup(),
                db.playlists().listAll().map { p -> BackupData.PlaylistCopy(p, items[p.id].orEmpty().map { it.videoId }) }, db.stats().listAll(), emptyMap())
        }.copy(settings = app.prefs.export())
        val out = ctx.contentResolver.openOutputStream(uri, "wt") ?: error("não consegui criar o arquivo")
        out.use { it.write(BackupFile.write(d).toByteArray()) }
        "Backup salvo: ${count(d)}."
    }

    fun import(ctx: Context, uri: Uri) = job("Importando...") {
        val text = (ctx.contentResolver.openInputStream(uri) ?: error("não consegui abrir o arquivo")).use { it.readBytes().decodeToString() }
        val d = BackupFile.read(text)
        merge(d)
        val app = App.app
        Scheduler.scheduleNext(app); Scheduler.scheduleWeekly(app); Scheduler.syncVip(app)
        "Backup importado: ${count(d)}."
    }

    private fun count(d: BackupData) = "${d.channels.size} canais, ${d.playlists.size} playlists e ${d.videos.size} vídeos"

    /** Junta com o que já está no app, sem apagar nada. Ou entra tudo, ou nada. */
    private suspend fun merge(d: BackupData) = withContext(Dispatchers.IO) {
        val app = App.app; val db = app.db
        db.withTransaction {
            d.channels.forEach { db.channels().upsert(it) }
            d.videos.chunked(500).forEach { l ->
                db.videos().insertNew(l).forEachIndexed { i, row ->
                    if (row == -1L) l[i].let { db.videos().mergeBackup(it.id, it.seen, it.external, it.positionMs, it.laterAt, it.watchedAt) }
                }
            }
            // A mesma playlist: a que veio da mesma lista do YouTube ou, senão, a de mesmo nome.
            val here = db.playlists().listAll().toMutableList()
            d.playlists.forEach { p ->
                val same = here.firstOrNull { p.list.ytListId != null && it.ytListId == p.list.ytListId } ?: here.firstOrNull { it.name == p.list.name }
                if (same != null) here.remove(same)
                val id = same?.id ?: db.playlists().create(p.list)
                val have = db.playlists().videoIds(id).toHashSet()
                val next = db.playlists().nextPos(id)
                db.playlists().addAll(p.videoIds.filter { it !in have }.mapIndexed { i, v -> PlaylistItem(id, v, next + i) })
            }
            d.watch.forEach { db.stats().ensure(it.videoId, it.day, it.channelId); db.stats().atLeast(it.videoId, it.day, it.ms) }
        }
        app.prefs.import(d.settings)
    }
}
