package com.fotos.ytfav

import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class RegrasTest {
    @Test fun comparaVersoes() {
        assertTrue(NewPipe.newer("1.40", "1.39")); assertTrue(NewPipe.newer("0.28.1", "0.28")); assertTrue(NewPipe.newer("1.10", "1.9"))
        assertFalse(NewPipe.newer("1.39", "1.39")); assertFalse(NewPipe.newer("1.9", "1.10")); assertTrue(NewPipe.newer("1.0", null))
    }

    @Test fun proximoHorario() {
        fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 12, 21, h, m, 0, 0, ZONE)
        val t = listOf("20:00", "12:00", "16:00")
        assertEquals(at(12, 0), Scheduler.nextTime(t, at(9, 0)))
        assertEquals(at(16, 0), Scheduler.nextTime(t, at(12, 0)))
        assertEquals(at(12, 0).plusDays(1), Scheduler.nextTime(t, at(21, 0)))
        assertNull(Scheduler.nextTime(emptyList(), at(9, 0)))
        assertNull(Scheduler.nextTime(listOf("lixo"), at(9, 0)))
    }

    @Test fun linkDePlaylist() {
        val id = "PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf"
        assertEquals(id, Browse.playlistIdFrom(" https://www.youtube.com/playlist?list=$id&si=abc "))
        assertEquals(id, Browse.playlistIdFrom("https://youtu.be/jNQXAC9IVRw?list=$id"))
        assertEquals(id, Browse.playlistIdFrom(id))
        assertNull(Browse.playlistIdFrom("https://www.youtube.com/watch?v=jNQXAC9IVRw"))
    }
}
