package com.fotos.ytfav

import android.system.Os
import android.util.Log
import java.io.File

/**
 * Processos que o yt-dlp abre (o ffmpeg que junta, converte e corta) continuam rodando quando o Python que os abriu é
 * encerrado: ficam órfãos, gastando processador e bateria sem o app saber. Aqui eles são achados e encerrados.
 */
object Procs {
    private const val TAG = "Procs"

    private data class P(val pid: Int, val ppid: Int, val name: String)

    private fun list(): List<P> {
        val uid = android.os.Process.myUid()
        return File("/proc").listFiles { f -> f.name.all { it.isDigit() } }.orEmpty().mapNotNull { d ->
            runCatching {
                if (Os.stat(d.path).st_uid != uid) return@runCatching null
                val s = File(d, "stat").readText()
                val a = s.indexOf('('); val b = s.lastIndexOf(')')
                val f = s.substring(b + 2).trim().split(' ')
                P(d.name.toInt(), f[1].toInt(), s.substring(a + 1, b))
            }.getOrNull()
        }
    }

    /** Encerra os processos do app que ficaram sem o processo que os abriu (Python ou ffmpeg órfãos). Devolve quantos. */
    fun killOrphans(): Int {
        val me = android.os.Process.myPid()
        val all = runCatching { list() }.getOrDefault(emptyList())
        val pids = all.map { it.pid }.toSet()
        // Órfão: o pai não é mais um processo do app (foi adotado pelo sistema). O próprio app e os filhos dele ficam.
        val orphans = all.filter { it.pid != me && it.ppid != me && it.ppid !in pids }
        orphans.forEach { p ->
            Log.w(TAG, "encerrando processo órfão ${p.name} (${p.pid})")
            runCatching { android.os.Process.killProcess(p.pid) }
        }
        return orphans.size
    }
}
