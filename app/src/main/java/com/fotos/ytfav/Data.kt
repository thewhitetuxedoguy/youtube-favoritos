package com.fotos.ytfav

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@Entity(tableName = "channels")
data class Channel(
    @PrimaryKey val id: String,           // UC...
    val name: String,
    val avatarUrl: String?,
    val handle: String?,
    val showVideos: Boolean = true,
    val showShorts: Boolean = false,
    val showLives: Boolean = true,
    val addedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val vip: Boolean = false,
    val groupName: String? = null,
    /** Avisos de vídeo novo pausados até esse instante (0 = avisando normalmente). */
    @ColumnInfo(defaultValue = "0") val mutedUntil: Long = 0,
)

object VType { const val VIDEO = 0; const val SHORT = 1; const val LIVE = 2 }

@Entity(tableName = "videos", indices = [Index("channelId"), Index("published"),
    // Continuar e Histórico: a primeira coluna separa os dois filtros, as datas já vêm na ordem da tela.
    Index(value = ["positionMs", "watchedAt", "foundAt"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
    Index("laterAt"),
    Index(value = ["seen", "external", "channelId", "type"])])
data class Video(
    @PrimaryKey val id: String,
    val channelId: String,
    val title: String,
    val published: Long,
    val thumbnail: String?,
    val type: Int,
    val seen: Boolean = false,
    val durationSec: Int? = null,
    val foundAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val positionMs: Long = 0,
    @ColumnInfo(defaultValue = "0") val laterAt: Long = 0,
    /** 1 = veio da pesquisa, da grade de um canal ou de uma playlist; não entra nas Novidades. */
    @ColumnInfo(defaultValue = "0") val external: Boolean = false,
    /** 1 = o YouTube só deixa membros do canal assistirem. */
    @ColumnInfo(defaultValue = "0") val membersOnly: Boolean = false,
    /** Última vez que você assistiu (0 = nunca). Alimenta o Histórico da Biblioteca. */
    @ColumnInfo(defaultValue = "0") val watchedAt: Long = 0,
)

@Entity(tableName = "playlists")
data class Playlist(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String, val createdAt: Long = System.currentTimeMillis(),
    /** ID da playlist no YouTube, quando veio de lá (para o botão Atualizar). */
    val ytListId: String? = null,
)

@Entity(tableName = "playlist_items", primaryKeys = ["playlistId", "videoId"], indices = [Index("videoId"), Index(value = ["playlistId", "pos"])])
data class PlaylistItem(val playlistId: Long, val videoId: String, val pos: Long, val addedAt: Long = System.currentTimeMillis())

data class PlaylistInfo(val id: Long, val name: String, val count: Int, val thumb: String?)

@Dao
interface PlaylistDao {
    @Query("""SELECT p.id AS id, p.name AS name, COUNT(i.videoId) AS count,
        (SELECT v.thumbnail FROM playlist_items i2 JOIN videos v ON v.id = i2.videoId WHERE i2.playlistId = p.id ORDER BY i2.pos LIMIT 1) AS thumb
        FROM playlists p LEFT JOIN playlist_items i ON i.playlistId = p.id GROUP BY p.id ORDER BY p.createdAt DESC""")
    fun all(): Flow<List<PlaylistInfo>>
    @Query("SELECT * FROM playlists WHERE id = :id") fun watch(id: Long): Flow<Playlist?>
    @Query("SELECT * FROM playlists WHERE id = :id") suspend fun get(id: Long): Playlist?
    @Query("UPDATE playlists SET ytListId = :listId WHERE id = :id") suspend fun setYtList(id: Long, listId: String)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addAll(items: List<PlaylistItem>): List<Long>
    @Query("SELECT videoId FROM playlist_items WHERE playlistId = :id") suspend fun videoIds(id: Long): List<String>
    @Insert suspend fun create(p: Playlist): Long
    @Query("UPDATE playlists SET name = :name WHERE id = :id") suspend fun rename(id: Long, name: String)
    @Query("DELETE FROM playlists WHERE id = :id") suspend fun deleteList(id: Long)
    @Query("DELETE FROM playlist_items WHERE playlistId = :id") suspend fun clear(id: Long)
    @Query("""SELECT videos.*, channels.name AS channelName FROM playlist_items i JOIN videos ON videos.id = i.videoId
        LEFT JOIN channels ON channels.id = videos.channelId WHERE i.playlistId = :id ORDER BY i.pos""")
    fun items(id: Long): Flow<List<VideoRow>>
    @Query("SELECT COALESCE(MAX(pos), 0) + 1 FROM playlist_items WHERE playlistId = :id") suspend fun nextPos(id: Long): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(i: PlaylistItem): Long
    @Query("DELETE FROM playlist_items WHERE playlistId = :id AND videoId = :videoId") suspend fun remove(id: Long, videoId: String)
    @Query("SELECT * FROM playlists ORDER BY createdAt") suspend fun listAll(): List<Playlist>
    @Query("SELECT * FROM playlist_items ORDER BY playlistId, pos") suspend fun allItems(): List<PlaylistItem>
    @Query("SELECT playlistId FROM playlist_items WHERE videoId = :videoId") fun listsOf(videoId: String): Flow<List<Long>>
    @Query("SELECT pos FROM playlist_items WHERE playlistId = :id AND videoId = :videoId") suspend fun posOf(id: Long, videoId: String): Long?
    @Query("UPDATE playlist_items SET pos = :pos WHERE playlistId = :id AND videoId = :videoId") suspend fun setPos(id: Long, videoId: String, pos: Long)
}

/** Tempo assistido por vídeo e por dia (para estatísticas e resumo semanal). */
@Entity(tableName = "watch_log", primaryKeys = ["videoId", "day"], indices = [Index("day"), Index("channelId")])
data class WatchLog(val videoId: String, val day: Long, val channelId: String, val ms: Long)

data class ChannelTime(val channelId: String, val name: String?, val ms: Long, val videos: Int)

data class VideoRow(
    @Embedded val v: Video,
    val channelName: String?,
)

object DStatus { const val QUEUED = 0; const val RUNNING = 1; const val DONE = 2; const val FAILED = 3; const val CANCELED = 4 }

@Entity(tableName = "downloads")
data class Download(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val videoId: String,
    val title: String,
    val audioOnly: Boolean,
    val format: String,
    val label: String,
    val status: Int = DStatus.QUEUED,
    val progress: Float = 0f,
    val uri: String? = null,
    val sizeBytes: Long = 0,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Dao
interface ChannelDao {
    @Query("SELECT * FROM channels ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<Channel>>
    @Query("SELECT * FROM channels")
    suspend fun list(): List<Channel>
    @Query("SELECT * FROM channels WHERE id = :id")
    suspend fun get(id: String): Channel?
    @Upsert suspend fun upsert(c: Channel)
    @Query("SELECT * FROM channels WHERE id = :id") fun watch(id: String): Flow<Channel?>
    @Query("DELETE FROM channels WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM channels WHERE vip = 1") suspend fun vips(): List<Channel>
    @Query("UPDATE channels SET mutedUntil = :until WHERE id = :id") suspend fun setMuted(id: String, until: Long)
    @Query("UPDATE channels SET avatarUrl = :url WHERE id = :id") suspend fun setAvatar(id: String, url: String)
    @Query("SELECT DISTINCT groupName FROM channels WHERE groupName IS NOT NULL AND groupName != '' ORDER BY groupName COLLATE NOCASE")
    fun groups(): Flow<List<String>>
}

@Dao
/** "Vídeos vistos" em todo lugar: o tempo somado de cada vídeo no período chega a 30 s. O tempo total conta tudo. */
interface StatsDao {
    @Query("INSERT OR IGNORE INTO watch_log(videoId, day, channelId, ms) VALUES(:v, :day, :ch, 0)") suspend fun ensure(v: String, day: Long, ch: String)
    @Query("UPDATE watch_log SET ms = ms + :ms WHERE videoId = :v AND day = :day") suspend fun add(v: String, day: Long, ms: Long)
    @Query("SELECT * FROM watch_log") suspend fun listAll(): List<WatchLog>
    /** Fica o maior dos dois tempos: importar o mesmo backup duas vezes não soma em dobro. */
    @Query("UPDATE watch_log SET ms = MAX(ms, :ms) WHERE videoId = :v AND day = :day") suspend fun atLeast(v: String, day: Long, ms: Long)
    @Query("SELECT COALESCE(SUM(ms), 0) FROM watch_log WHERE day >= :from") fun total(from: Long): Flow<Long>
    @Query("SELECT COUNT(*) FROM (SELECT videoId FROM watch_log WHERE day >= :from GROUP BY videoId HAVING SUM(ms) >= 30000)") fun videos(from: Long): Flow<Int>
    @Query("""SELECT w.channelId AS channelId, c.name AS name, SUM(w.ms) AS ms, SUM(w.ms >= 30000) AS videos
        FROM (SELECT videoId, channelId, SUM(ms) AS ms FROM watch_log WHERE day >= :from GROUP BY videoId, channelId) w
        LEFT JOIN channels c ON c.id = w.channelId
        GROUP BY w.channelId ORDER BY ms DESC LIMIT 30""")
    fun byChannel(from: Long): Flow<List<ChannelTime>>
    @Query("SELECT day, SUM(ms) AS ms FROM watch_log WHERE day >= :from GROUP BY day ORDER BY day") fun byDay(from: Long): Flow<List<DayTime>>
    @Query("SELECT COALESCE(SUM(ms), 0) FROM watch_log WHERE day >= :from") suspend fun totalNow(from: Long): Long
    @Query("SELECT COUNT(*) FROM (SELECT videoId FROM watch_log WHERE day >= :from GROUP BY videoId HAVING SUM(ms) >= 30000)") suspend fun videosNow(from: Long): Int
    @Query("""SELECT w.channelId AS channelId, c.name AS name, SUM(w.ms) AS ms, SUM(w.ms >= 30000) AS videos
        FROM (SELECT videoId, channelId, SUM(ms) AS ms FROM watch_log WHERE day >= :from GROUP BY videoId, channelId) w
        LEFT JOIN channels c ON c.id = w.channelId
        GROUP BY w.channelId ORDER BY ms DESC LIMIT 3""")
    suspend fun topNow(from: Long): List<ChannelTime>
}

data class DayTime(val day: Long, val ms: Long)

@Dao
interface VideoDao {
    @Query("UPDATE videos SET title = :title WHERE id = :id AND title != :title") suspend fun setTitle(id: String, title: String)
    @Query("UPDATE videos SET membersOnly = :on WHERE id = :id") suspend fun setMembersOnly(id: String, on: Boolean)
    @Query("SELECT * FROM videos WHERE id IN (:ids)") suspend fun getMany(ids: List<String>): List<Video>
    @Query("SELECT * FROM videos WHERE channelId = :ch AND type = :type AND external = 0 ORDER BY published DESC LIMIT :n")
    suspend fun latestOf(ch: String, type: Int, n: Int): List<Video>
    @Query("""SELECT videos.*, channels.name AS channelName FROM videos
        JOIN channels ON channels.id = videos.channelId
        WHERE (:all OR seen = 0) AND videos.external = 0
          AND (:grp IS NULL OR channels.groupName = :grp)
          AND ((videos.type = 0 AND channels.showVideos) OR (videos.type = 1 AND channels.showShorts) OR (videos.type = 2 AND channels.showLives))
        ORDER BY published DESC LIMIT 500""")
    fun feed(all: Boolean, grp: String?): Flow<List<VideoRow>>
    @Query("""SELECT videos.*, channels.name AS channelName FROM videos LEFT JOIN channels ON channels.id = videos.channelId
        WHERE laterAt > 0 ORDER BY laterAt ASC""")
    fun later(): Flow<List<VideoRow>>
    @Query("UPDATE videos SET laterAt = :at WHERE id = :id") suspend fun setLater(id: String, at: Long)
    @Query("UPDATE videos SET positionMs = :ms WHERE id = :id") suspend fun setPosition(id: String, ms: Long)
    @Query("SELECT COUNT(*) FROM videos JOIN channels ON channels.id = videos.channelId WHERE published >= :since AND videos.external = 0 AND ((videos.type = 0 AND channels.showVideos) OR (videos.type = 1 AND channels.showShorts) OR (videos.type = 2 AND channels.showLives))")
    suspend fun publishedSince(since: Long): Int
    @Query("SELECT COUNT(*) FROM videos JOIN channels ON channels.id = videos.channelId WHERE seen = 0 AND videos.external = 0 AND ((videos.type = 0 AND channels.showVideos) OR (videos.type = 1 AND channels.showShorts) OR (videos.type = 2 AND channels.showLives))")
    fun unseenCount(): Flow<Int>
    @Query("SELECT videos.*, channels.name AS channelName FROM videos LEFT JOIN channels ON channels.id = videos.channelId WHERE videos.id = :id")
    fun watch(id: String): Flow<VideoRow?>
    @Query("SELECT * FROM videos WHERE id = :id") suspend fun get(id: String): Video?
    @Query("SELECT id FROM videos WHERE channelId = :ch AND external = 0") suspend fun idsOf(ch: String): List<String>
    @Query("SELECT id FROM videos WHERE channelId = :ch AND external = 1") suspend fun externalIdsOf(ch: String): List<String>
    @Query("UPDATE videos SET external = 0 WHERE id IN (:ids)") suspend fun adopt(ids: List<String>)
    @Query("SELECT EXISTS(SELECT 1 FROM videos WHERE channelId = :ch AND external = 0)") suspend fun hasAny(ch: String): Boolean
    /** Só os IDs que o RSS trouxe: em vez de reler todos os vídeos do canal a cada checagem. */
    @Query("SELECT id FROM videos WHERE id IN (:ids)") suspend fun presentAmong(ids: List<String>): List<String>
    /** Vídeos marcados como vistos, para a etiqueta VISTO nas grades de canal, playlist e pesquisa. */
    @Query("SELECT id FROM videos WHERE seen = 1") fun seenIds(): Flow<List<String>>
    @Query("SELECT id FROM videos WHERE id IN (:ids) AND (channelId = :ch OR channelId = '') AND external = 1") suspend fun externalAmong(ch: String, ids: List<String>): List<String>
    /** Vídeo que você abriu pela busca e agora apareceu no RSS: ganha a data, o canal e o tipo de lá, sem perder posição, visto ou playlists. */
    @Query("UPDATE videos SET external = 0, channelId = :ch, published = :published, type = :type, thumbnail = COALESCE(:thumb, thumbnail), foundAt = :now WHERE id = :id")
    suspend fun adoptFrom(id: String, ch: String, published: Long, type: Int, thumb: String?, now: Long = System.currentTimeMillis())
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertNew(v: List<Video>): List<Long>
    @Query("UPDATE videos SET title = :title, thumbnail = :thumb WHERE id = :id") suspend fun refresh(id: String, title: String, thumb: String?)
    @Query("UPDATE videos SET seen = :seen WHERE id = :id") suspend fun setSeen(id: String, seen: Boolean)
    @Query("UPDATE videos SET seen = 1, positionMs = 0, laterAt = 0 WHERE id = :id") suspend fun finished(id: String)
    /** Os mesmos vídeos que o contador de Novidades conta (sem Shorts ocultos, busca ou playlist de fora). */
    @Query("""SELECT videos.id FROM videos JOIN channels ON channels.id = videos.channelId
        WHERE seen = 0 AND videos.external = 0 AND (:grp IS NULL OR channels.groupName = :grp)
          AND ((videos.type = 0 AND channels.showVideos) OR (videos.type = 1 AND channels.showShorts) OR (videos.type = 2 AND channels.showLives))""")
    suspend fun unseenFeedIds(grp: String?): List<String>
    @Query("""SELECT COUNT(*) FROM videos JOIN channels ON channels.id = videos.channelId
        WHERE seen = 0 AND videos.external = 0 AND channels.groupName = :grp
          AND ((videos.type = 0 AND channels.showVideos) OR (videos.type = 1 AND channels.showShorts) OR (videos.type = 2 AND channels.showLives))""")
    fun unseenCountIn(grp: String): Flow<Int>
    @Query("UPDATE videos SET seen = 1 WHERE seen = 0 AND id IN (:ids)") suspend fun markSeen(ids: List<String>)
    @Query("UPDATE videos SET seen = 0 WHERE id IN (:ids)") suspend fun unsee(ids: List<String>)
    @Query("UPDATE videos SET watchedAt = :at WHERE id = :id") suspend fun setWatched(id: String, at: Long)
    /** Posição e data numa gravação só; a data só muda se houve tempo assistido. */
    @Query("UPDATE videos SET positionMs = :pos, watchedAt = CASE WHEN :watched THEN :now ELSE watchedAt END WHERE id = :id")
    suspend fun savePlay(id: String, pos: Long, watched: Boolean, now: Long)
    @Query("SELECT channelId FROM videos WHERE id = :id") suspend fun channelOf(id: String): String?
    /** Marcar como completo: sai de Continuar de onde parou e vai para o Histórico. */
    @Query("UPDATE videos SET seen = 1, positionMs = 0, watchedAt = CASE WHEN watchedAt = 0 THEN :now ELSE watchedAt END WHERE id = :id")
    suspend fun complete(id: String, now: Long)
    @Query("UPDATE videos SET seen = :seen, positionMs = :pos, watchedAt = :watchedAt WHERE id = :id")
    suspend fun restoreProgress(id: String, seen: Boolean, pos: Long, watchedAt: Long)
    @Query("""SELECT videos.*, channels.name AS channelName FROM videos LEFT JOIN channels ON channels.id = videos.channelId
        WHERE positionMs > 0 ORDER BY watchedAt DESC, foundAt DESC LIMIT 100""")
    fun inProgress(): Flow<List<VideoRow>>
    @Query("""SELECT videos.*, channels.name AS channelName FROM videos LEFT JOIN channels ON channels.id = videos.channelId
        WHERE watchedAt > 0 AND positionMs = 0 ORDER BY watchedAt DESC LIMIT 300""")
    fun history(): Flow<List<VideoRow>>
    /** Vídeo que chegou só pelo link (Compartilhar): completa o canal quando ele é descoberto. */
    @Query("UPDATE videos SET channelId = :ch WHERE id = :id AND channelId = ''") suspend fun fillChannel(id: String, ch: String)
    @Query("UPDATE videos SET durationSec = :d WHERE id = :id") suspend fun setDuration(id: String, d: Int)
    @Query("""DELETE FROM videos WHERE channelId = :ch AND laterAt = 0 AND watchedAt = 0 AND positionMs = 0 AND id NOT IN (SELECT videoId FROM playlist_items) AND id NOT IN (SELECT videoId FROM downloads)""")
    suspend fun deleteChannel(ch: String)
    /** O que vale guardar num backup: vistos, em andamento, histórico, Depois e o que está em playlists. */
    @Query("SELECT * FROM videos WHERE seen = 1 OR laterAt > 0 OR watchedAt > 0 OR positionMs > 0 OR id IN (SELECT videoId FROM playlist_items)")
    suspend fun forBackup(): List<Video>
    /** Junta um vídeo do backup com o que já está aqui: vale o que foi assistido por último, e nada se perde. */
    @Query("""UPDATE videos SET seen = MAX(seen, :seen), external = MIN(external, :external),
        positionMs = CASE WHEN :watchedAt > watchedAt THEN :pos ELSE positionMs END,
        laterAt = CASE WHEN laterAt = 0 THEN :later ELSE laterAt END,
        watchedAt = MAX(watchedAt, :watchedAt) WHERE id = :id""")
    suspend fun mergeBackup(id: String, seen: Boolean, external: Boolean, pos: Long, later: Long, watchedAt: Long)
    @Query("UPDATE videos SET external = 1 WHERE channelId = :ch") suspend fun detachChannel(ch: String)
}

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC") fun all(): Flow<List<Download>>
    @Query("SELECT * FROM downloads WHERE id = :id") suspend fun get(id: Long): Download?
    @Insert suspend fun insert(d: Download): Long
    @Update suspend fun update(d: Download)
    /** O progresso só vale para download ativo: nunca tira um cancelado ou concluído desse estado. */
    @Query("UPDATE downloads SET progress = :p, status = 1 WHERE id = :id AND status IN (0, 1)") suspend fun progress(id: Long, p: Float)
    /** Passo depois de baixar (converter, cortar, juntar), guardado no campo de erro enquanto o download anda. */
    @Query("UPDATE downloads SET error = :s WHERE id = :id AND status = 1") suspend fun setStage(id: Long, s: String?)
    /** Começa só se ainda estiver na fila. Devolve 0 se já foi cancelado. */
    @Query("UPDATE downloads SET status = 1, error = NULL WHERE id = :id AND status = 0") suspend fun markRunning(id: Long): Int
    @Query("UPDATE downloads SET status = 4, error = NULL WHERE id = :id AND status IN (0, 1)") suspend fun markCanceled(id: Long): Int
    /** O Android parou o trabalho (rede caiu, por exemplo): volta para a fila. Não mexe em cancelado ou concluído. */
    @Query("UPDATE downloads SET status = 0, error = NULL WHERE id = :id AND status = 1") suspend fun requeue(id: Long): Int
    @Query("SELECT status FROM downloads WHERE id = :id") suspend fun status(id: Long): Int?
    @Query("SELECT DISTINCT videoId FROM downloads") suspend fun videoIds(): List<String>
    @Query("DELETE FROM downloads WHERE id = :id") suspend fun delete(id: Long)
}

@Database(entities = [Channel::class, Video::class, Download::class, WatchLog::class, Playlist::class, PlaylistItem::class], version = 8, exportSchema = true)
abstract class AppDb : RoomDatabase() {
    abstract fun playlists(): PlaylistDao
    abstract fun stats(): StatsDao
    abstract fun channels(): ChannelDao
    abstract fun videos(): VideoDao
    abstract fun downloads(): DownloadDao
}

/* ---------------- Configurações ---------------- */

private val Context.store by preferencesDataStore("config")

data class Settings(
    val times: List<String> = DEFAULT_TIMES,
    val wifiOnly: Boolean = false,
    val skipLowBattery: Boolean = false,
    val exact: Boolean = true,
    val streamHeight: Int = 720,
    val vipMinutes: Int = 30,
    val weekly: Boolean = true,
    val weeklyHour: Int = 18,
    val sbOn: Boolean = true,
    val fastStart: Boolean = true,
    val steadyVolume: Boolean = true,
    val voiceBoost: Boolean = false,
    /** Volume estável: força 0 leve, 1 média, 2 forte, 3 máxima. */
    val steadyLevel: Int = 1,
    /** Volume estável: reforço de volume em dB (0, 3, 6, 9, 12). */
    val steadyBoost: Int = 0,
    /** Volume estável: reação 0 suave, 1 normal, 2 rápida. */
    val steadySpeed: Int = 1,
    /** Opções do volume estável. */
    val steadyTarget: Boolean = false,
    val steadyMulti: Boolean = false,
    val nightMode: Boolean = false,
    val voiceFocus: Boolean = false,
    val ceilingOn: Boolean = false,
    val ceilingLevel: Int = 1,
    val fxDownloads: Boolean = true,
    val gestures: Boolean = true,
    /** Aparência: "system" (do aparelho), "light" ou "dark". */
    val theme: String = "system",
    val sbCats: Set<String> = setOf("sponsor"),
    /** Onde o "Assistir" abre o vídeo: "app" (player do app) ou "newpipe". */
    val player: String = "app",
    /** Atualizar o NewPipe sozinho, uma vez por dia no Wi-Fi. */
    val newpipeAuto: Boolean = true,
    /** Atualizar o próprio app sozinho (versões do GitHub do projeto), uma vez por dia no Wi-Fi. */
    val appAuto: Boolean = true,
    /** Quem busca os links para o player do app: "newpipe" (extrator embutido, com o yt-dlp de reserva) ou "ytdlp". */
    val source: String = "newpipe",
)
val DEFAULT_TIMES = listOf("12:00", "16:00", "20:00")

class Prefs(private val ctx: Context) {
    private val kTimes = stringPreferencesKey("times")
    private val kWifi = booleanPreferencesKey("wifiOnly")
    private val kLow = booleanPreferencesKey("skipLowBattery")
    private val kExact = booleanPreferencesKey("exact")
    private val kHeight = stringPreferencesKey("streamHeight")
    private val kVip = stringPreferencesKey("vipMinutes")
    private val kWeekly = booleanPreferencesKey("weekly")
    private val kWeeklyHour = stringPreferencesKey("weeklyHour")
    private val kSbOn = booleanPreferencesKey("sbOn")
    private val kFast = booleanPreferencesKey("fastStart")
    private val kSbCats = stringPreferencesKey("sbCats")
    private val kSteady = booleanPreferencesKey("steadyVolume")
    private val kVoice = booleanPreferencesKey("voiceBoost")
    private val kSteadyLevel = stringPreferencesKey("steadyLevel")
    private val kSteadyBoost = stringPreferencesKey("steadyBoost")
    private val kSteadySpeed = stringPreferencesKey("steadySpeed")
    private val kTarget = booleanPreferencesKey("steadyTarget")
    private val kMulti = booleanPreferencesKey("steadyMulti")
    private val kNight = booleanPreferencesKey("nightMode")
    private val kFocus = booleanPreferencesKey("voiceFocus")
    private val kCeilOn = booleanPreferencesKey("ceilingOn")
    private val kCeil = stringPreferencesKey("ceilingLevel")
    private val kFxDl = booleanPreferencesKey("fxDownloads")
    private val kGest = booleanPreferencesKey("gestures")
    private val kTheme = stringPreferencesKey("theme")
    private val kPlayer = stringPreferencesKey("player")
    private val kNpAuto = booleanPreferencesKey("newpipeAuto")
    private val kAppAuto = booleanPreferencesKey("appAuto")
    private val kSource = stringPreferencesKey("source")

    val flow: Flow<Settings> = ctx.store.data.map { p ->
        Settings(
            times = p[kTimes]?.split(",")?.filter { it.isNotBlank() } ?: DEFAULT_TIMES,
            wifiOnly = p[kWifi] ?: false,
            skipLowBattery = p[kLow] ?: false,
            exact = p[kExact] ?: true,
            streamHeight = p[kHeight]?.toIntOrNull() ?: 720,
            vipMinutes = p[kVip]?.toIntOrNull() ?: 30,
            weekly = p[kWeekly] ?: true,
            weeklyHour = p[kWeeklyHour]?.toIntOrNull()?.coerceIn(0, 23) ?: 18,
            sbOn = p[kSbOn] ?: true,
            fastStart = p[kFast] ?: true,
            steadyVolume = p[kSteady] ?: true,
            voiceBoost = p[kVoice] ?: false,
            steadyLevel = p[kSteadyLevel]?.toIntOrNull()?.coerceIn(0, 3) ?: 1,
            steadyBoost = p[kSteadyBoost]?.toIntOrNull()?.coerceIn(0, 12) ?: 0,
            steadySpeed = p[kSteadySpeed]?.toIntOrNull()?.coerceIn(0, 2) ?: 1,
            steadyTarget = p[kTarget] ?: false,
            steadyMulti = p[kMulti] ?: false,
            nightMode = p[kNight] ?: false,
            voiceFocus = p[kFocus] ?: false,
            ceilingOn = p[kCeilOn] ?: false,
            ceilingLevel = p[kCeil]?.toIntOrNull()?.coerceIn(0, 2) ?: 1,
            fxDownloads = p[kFxDl] ?: true,
            gestures = p[kGest] ?: true,
            theme = p[kTheme] ?: "system",
            player = p[kPlayer] ?: "app",
            newpipeAuto = p[kNpAuto] ?: true,
            appAuto = p[kAppAuto] ?: true,
            source = p[kSource] ?: "newpipe",
            sbCats = p[kSbCats]?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: setOf("sponsor"),
        )
    }
    suspend fun get() = flow.first()

    private val textKeys = listOf(kTimes, kHeight, kVip, kWeeklyHour, kSbCats, kSteadyLevel, kSteadyBoost, kSteadySpeed, kCeil, kTheme, kPlayer, kSource)
    private val switchKeys = listOf(kWifi, kLow, kExact, kWeekly, kSbOn, kFast, kSteady, kVoice, kTarget, kMulti, kNight, kFocus, kCeilOn, kFxDl, kGest, kNpAuto, kAppAuto)
    /** As Configurações que você mudou, para o backup. */
    suspend fun export(): Map<String, Any> = ctx.store.data.first().asMap().entries.associate { it.key.name to it.value }
    /** Só entram opções conhecidas e com o tipo certo. */
    suspend fun import(m: Map<String, Any>) = ctx.store.edit { p ->
        textKeys.forEach { k -> (m[k.name] as? String)?.let { p[k] = it } }
        switchKeys.forEach { k -> (m[k.name] as? Boolean)?.let { p[k] = it } }
    }
    suspend fun setTimes(t: List<String>) = ctx.store.edit { it[kTimes] = t.distinct().sorted().joinToString(",") }
    suspend fun setWifi(v: Boolean) = ctx.store.edit { it[kWifi] = v }
    suspend fun setLow(v: Boolean) = ctx.store.edit { it[kLow] = v }
    suspend fun setExact(v: Boolean) = ctx.store.edit { it[kExact] = v }
    suspend fun setHeight(v: Int) = ctx.store.edit { it[kHeight] = v.toString() }
    suspend fun setVipMinutes(v: Int) = ctx.store.edit { it[kVip] = v.toString() }
    suspend fun setWeekly(v: Boolean) = ctx.store.edit { it[kWeekly] = v }
    suspend fun setWeeklyHour(v: Int) = ctx.store.edit { it[kWeeklyHour] = v.toString() }
    suspend fun setSbOn(v: Boolean) = ctx.store.edit { it[kSbOn] = v }
    suspend fun setFastStart(v: Boolean) = ctx.store.edit { it[kFast] = v }
    suspend fun setSteady(v: Boolean) = ctx.store.edit { it[kSteady] = v }
    suspend fun setVoice(v: Boolean) = ctx.store.edit { it[kVoice] = v }
    suspend fun setSteadyLevel(v: Int) = ctx.store.edit { it[kSteadyLevel] = v.toString() }
    suspend fun setSteadyBoost(v: Int) = ctx.store.edit { it[kSteadyBoost] = v.toString() }
    suspend fun setSteadySpeed(v: Int) = ctx.store.edit { it[kSteadySpeed] = v.toString() }
    suspend fun setTarget(v: Boolean) = ctx.store.edit { it[kTarget] = v }
    suspend fun setMulti(v: Boolean) = ctx.store.edit { it[kMulti] = v }
    suspend fun setNight(v: Boolean) = ctx.store.edit { it[kNight] = v }
    suspend fun setFocus(v: Boolean) = ctx.store.edit { it[kFocus] = v }
    suspend fun setCeilingOn(v: Boolean) = ctx.store.edit { it[kCeilOn] = v }
    suspend fun setCeiling(v: Int) = ctx.store.edit { it[kCeil] = v.toString() }
    suspend fun setFxDownloads(v: Boolean) = ctx.store.edit { it[kFxDl] = v }
    suspend fun setGestures(v: Boolean) = ctx.store.edit { it[kGest] = v }
    suspend fun setTheme(v: String) = ctx.store.edit { it[kTheme] = v }
    suspend fun setPlayer(v: String) = ctx.store.edit { it[kPlayer] = v }
    suspend fun setNewpipeAuto(v: Boolean) = ctx.store.edit { it[kNpAuto] = v }
    suspend fun setAppAuto(v: Boolean) = ctx.store.edit { it[kAppAuto] = v }
    suspend fun setSource(v: String) = ctx.store.edit { it[kSource] = v }
    suspend fun setSbCats(v: Set<String>) = ctx.store.edit { it[kSbCats] = v.joinToString(",") }
}

/** Da 1.0 para a 1.1: só acrescenta colunas e uma tabela, sem tocar nos dados. */
val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE channels ADD COLUMN vip INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE channels ADD COLUMN groupName TEXT")
        db.execSQL("ALTER TABLE videos ADD COLUMN positionMs INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE videos ADD COLUMN laterAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE IF NOT EXISTS `watch_log` (`videoId` TEXT NOT NULL, `day` INTEGER NOT NULL, `channelId` TEXT NOT NULL, `ms` INTEGER NOT NULL, PRIMARY KEY(`videoId`, `day`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_log_day` ON `watch_log` (`day`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_log_channelId` ON `watch_log` (`channelId`)")
    }
}

/** Da 1.3 para a 1.4: playlists e marca de vídeo "de fora" (pesquisa, canal, playlist). Não mexe nos dados. */
val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE channels ADD COLUMN mutedUntil INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN external INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE IF NOT EXISTS `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `playlist_items` (`playlistId` INTEGER NOT NULL, `videoId` TEXT NOT NULL, `pos` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`playlistId`, `videoId`))")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_items_videoId` ON `playlist_items` (`videoId`)")
    }
}

val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN membersOnly INTEGER NOT NULL DEFAULT 0")
    }
}

/** Histórico: guarda quando cada vídeo foi assistido. Os antigos ganham a data do registro de tempo assistido. */
val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN watchedAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE videos SET watchedAt = (SELECT MAX(day) FROM watch_log WHERE watch_log.videoId = videos.id) * 86400000 + 54000000 WHERE id IN (SELECT videoId FROM watch_log WHERE ms > 0)")
    }
}

/** Playlist lembra de qual playlist do YouTube veio, para o botão Atualizar. */
val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE playlists ADD COLUMN ytListId TEXT")
    }
}

/** 1.19: índices para Continuar, Histórico, Assistir depois, não vistos e playlists grandes. Só cria índices, não mexe nos dados. */
val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_positionMs_watchedAt_foundAt` ON `videos` (`positionMs` ASC, `watchedAt` DESC, `foundAt` DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_laterAt` ON `videos` (`laterAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_seen_external_channelId_type` ON `videos` (`seen`, `external`, `channelId`, `type`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_items_playlistId_pos` ON `playlist_items` (`playlistId`, `pos`)")
    }
}
