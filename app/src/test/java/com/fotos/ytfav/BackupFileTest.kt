package com.fotos.ytfav

import org.junit.Assert.*
import org.junit.Test

class BackupFileTest {
    private val ch = Channel("UC" + "a".repeat(22), "Canal \"A\" & ção", null, "@a", showShorts = true, addedAt = 5, vip = true, groupName = "games", mutedUntil = 9)
    private val v = Video("jNQXAC9IVRw", ch.id, "Título\nduplo", 1, null, VType.LIVE, true, 19, 2, 3, 4, true, true, 6)
    private val data = BackupData(listOf(ch), listOf(v, v.copy(id = "dQw4w9WgXcQ", durationSec = null, thumbnail = "https://x/y.jpg")),
        listOf(BackupData.PlaylistCopy(Playlist(0, "Minha", 7, "PL123"), listOf("dQw4w9WgXcQ", "jNQXAC9IVRw")), BackupData.PlaylistCopy(Playlist(0, "Vazia", 8, null), emptyList())),
        listOf(WatchLog(v.id, 20000, ch.id, 60000)), mapOf("theme" to "dark", "wifiOnly" to true))

    @Test fun vaiEVoltaIgual() = assertEquals(data, BackupFile.read(BackupFile.write(data)))

    @Test fun recusaArquivoErrado() {
        for (t in listOf("", "oi", "{}", "[]", "{\"app\":\"outro\"}", "{\"app\":\"youtube-favoritos\",\"format\":99}"))
            assertTrue(t, runCatching { BackupFile.read(t) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun ignoraIdsInvalidos() {
        val bad = data.copy(channels = listOf(ch.copy(id = "x/y")), videos = listOf(v.copy(id = "../config")), watch = listOf(WatchLog("", 1, "", 1)))
        val r = BackupFile.read(BackupFile.write(bad))
        assertTrue(r.channels.isEmpty() && r.videos.isEmpty() && r.watch.isEmpty())
    }
}
