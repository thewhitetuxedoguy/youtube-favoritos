package com.fotos.ytfav

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test fun guardaUmArquivoPorVideo() {
        val dir = File(tmp.root, "links"); val f = LinkFiles(dir)
        assertNull(f.read("a", now))
        f.write("aaaaaaaaaaa", "um", now + 5_000); f.write("AAAAAAAAAAA", "dois", now + 5_000); f.write("aaaaaaaaaaa", "três", now + 9_000)
        assertEquals("três", f.read("aaaaaaaaaaa", now)); assertEquals("dois", f.read("AAAAAAAAAAA", now))
        assertNull("vencido", f.read("AAAAAAAAAAA", now + 6_000))
        f.delete("aaaaaaaaaaa"); assertNull(f.read("aaaaaaaaaaa", now))
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun naoSaiDaPasta() {
        val f = LinkFiles(File(tmp.root, "links"))
        f.write("../fora", "x", now + 5_000)
        assertNull(f.read("../fora", now)); assertFalse(File(tmp.root, "fora.json").exists())
    }

    @Test fun limpaVencidosESobras() {
        val dir = File(tmp.root, "links"); val f = LinkFiles(dir, max = 3)
        (1..6).forEach { f.write("v$it", "$it", now + it * 10_000L) }
        File(dir, "v9.tmp").writeText("metade")
        f.prune(now + 25_000) // v1 e v2 venceram; dos outros quatro, ficam os três que vencem mais tarde
        assertEquals(listOf("v4.json", "v5.json", "v6.json"), dir.list()!!.sorted())
        LinkFiles(File(tmp.root, "nao-existe")).prune(now)
    }
}
