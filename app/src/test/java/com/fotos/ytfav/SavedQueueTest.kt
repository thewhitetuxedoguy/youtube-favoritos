package com.fotos.ytfav

import org.junit.Assert.*
import org.junit.Test

class SavedQueueTest {
    private fun v(i: Int) = Video("video%06d".format(i), "canal", "Título \"$i\"", 5, if (i % 2 == 0) null else "https://x/$i.jpg", VType.VIDEO, durationSec = if (i % 3 == 0) null else i, foundAt = 1, external = true)
    private fun list(n: Int) = (0 until n).map { v(it) to (if (it % 2 == 0) null else "Canal $it") }

    @Test fun vaiEVoltaIgual() {
        for (q in listOf(SavedQueue("Minha", 2, true, list(5)), SavedQueue(null, 0, false, list(1)))) {
            val r = SavedQueue.parse(q.toJson())!!
            assertEquals(q, r.copy(items = r.items.map { (v, c) -> v.copy(foundAt = 1) to c }))
        }
    }

    @Test fun filaGrandeGuardaEmVoltaDoAtual() {
        for (at in listOf(0, 10, 700, 1999)) {
            val q = SavedQueue.of("F", at, false, list(2000))
            assertEquals(SavedQueue.MAX, q.items.size)
            assertEquals(v(at).id, q.items[q.index].first.id)
        }
        assertEquals(list(3), SavedQueue.of("F", 2, false, list(3)).items)
    }

    @Test fun arquivoEstragadoNaoAtrapalha() {
        for (t in listOf("", "{}", "{\"index\":3,\"items\":[]}", SavedQueue("F", 1, false, list(2)).toJson().dropLast(9))) assertNull(t, SavedQueue.parse(t))
    }
}
