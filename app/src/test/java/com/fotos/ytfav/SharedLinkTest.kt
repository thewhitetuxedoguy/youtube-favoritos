package com.fotos.ytfav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedLinkTest {
    private val id = "jNQXAC9IVRw"
    private val list = "PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf"

    @Test fun videos() {
        for (u in listOf("https://youtu.be/$id", "https://youtu.be/$id?si=abc_1&t=30", "https://www.youtube.com/watch?v=$id", "https://m.youtube.com/watch?app=desktop&v=$id",
            "https://youtube.com/shorts/$id?feature=share", "https://www.youtube.com/live/$id?si=x", "https://music.youtube.com/watch?v=$id&list=$list",
            "Me at the zoo https://youtu.be/$id via @YouTube", "veja: http://www.youtube.com/watch?v=$id\ntchau"))
            assertEquals(u, SharedLink.OfVideo(id), SharedLink.parse(u))
    }

    @Test fun playlistsECanais() {
        assertEquals(SharedLink.OfPlaylist(list), SharedLink.parse("https://youtube.com/playlist?list=$list&si=abc"))
        val uc = "UC" + "a".repeat(22)
        assertEquals(SharedLink.OfChannel("https://www.youtube.com/@canal"), SharedLink.parse("https://youtube.com/@canal?si=abc"))
        assertEquals(SharedLink.OfChannel("https://www.youtube.com/channel/$uc"), SharedLink.parse("https://www.youtube.com/channel/$uc/videos"))
        assertEquals(SharedLink.OfChannel("https://www.youtube.com/c/Nome"), SharedLink.parse("https://www.youtube.com/c/Nome"))
    }

    @Test fun oResto() {
        for (t in listOf(null, "", "oi", "https://example.com/watch?v=$id", "https://www.youtube.com/", "https://youtu.be/curto", "https://www.youtube.com.golpe.com/watch?v=$id"))
            assertNull(t, SharedLink.parse(t))
        // Um link de fora antes não atrapalha.
        assertEquals(SharedLink.OfVideo(id), SharedLink.parse("https://example.com/a https://youtu.be/$id"))
    }
}
