package com.fotos.ytfav

import java.io.File

/**
 * Links guardados no celular, um arquivo por vídeo. Antes era um arquivo só com até 30 vídeos (quase 1 MB), regravado inteiro
 * a cada busca e lido inteiro a cada abertura. A data de modificação do arquivo é a hora em que o link vence.
 */
class LinkFiles(private val dir: File, private val max: Int = 30) {
    private fun file(id: String) = File(dir, "$id.json").takeIf { ID.matches(id) }

    @Synchronized fun write(id: String, text: String, expireAt: Long) {
        val f = file(id) ?: return
        runCatching {
            dir.mkdirs()
            // Grava ao lado e troca: se o app fechar no meio, não fica um arquivo pela metade.
            val tmp = File(dir, "$id.tmp")
            tmp.writeText(text)
            tmp.setLastModified(expireAt)
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    @Synchronized fun read(id: String, now: Long = System.currentTimeMillis()): String? =
        runCatching { file(id)?.takeIf { it.isFile && it.lastModified() > now }?.readText() }.getOrNull()

    @Synchronized fun delete(id: String) { runCatching { file(id)?.delete() } }

    /** Tira os vencidos, o que sobrou de gravações interrompidas e o que passar dos [max] que vencem mais tarde. */
    @Synchronized fun prune(now: Long = System.currentTimeMillis()) {
        val (good, bad) = (dir.listFiles() ?: return).partition { it.name.endsWith(".json") && it.lastModified() > now }
        bad.forEach { it.delete() }
        good.map { it to it.lastModified() }.sortedByDescending { it.second }.drop(max).forEach { it.first.delete() }
    }

    private companion object { val ID = Regex("[\\w-]{1,32}") }
}
