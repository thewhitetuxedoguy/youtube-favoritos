package com.fotos.ytfav

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Diagnóstico de bateria: quanto processador cada parte do app usou desde que ele abriu.
 * Lê o /proc do próprio app: as linhas de execução (threads) dele e os processos que ele abriu (Python do yt-dlp,
 * ffmpeg). Não grava nada e não roda sozinho: só quando a tela de Configurações pede.
 */
object CpuDiag {
    data class Part(val name: String, val ms: Long)
    data class Report(val totalMs: Long, val endedChildrenMs: Long, val threads: List<Part>, val children: List<Part>)

    private val tick: Long by lazy { runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1) }

    /** Campos depois do nome entre parênteses: o nome pode ter espaços. */
    private fun fields(stat: String): Pair<String, List<String>>? {
        val a = stat.indexOf('('); val b = stat.lastIndexOf(')')
        if (a < 0 || b < a) return null
        return stat.substring(a + 1, b) to stat.substring(b + 2).trim().split(' ')
    }

    private fun ms(ticks: Long) = ticks * 1000 / tick

    /** utime + stime (campos 14 e 15 do stat; aqui, contando depois do nome, índices 11 e 12). */
    private fun own(f: List<String>) = (f.getOrNull(11)?.toLongOrNull() ?: 0) + (f.getOrNull(12)?.toLongOrNull() ?: 0)

    fun report(): Report {
        val me = android.os.Process.myPid()
        val threads = File("/proc/self/task").listFiles().orEmpty().mapNotNull { t ->
            val (name, f) = runCatching { fields(File(t, "stat").readText()) }.getOrNull() ?: return@mapNotNull null
            Part(name, ms(own(f)))
        }.groupBy { it.name.replace(Regex("[-#:]?\\d+$"), "") }
            .map { (n, l) -> Part(n, l.sumOf { it.ms }) }
            .sortedByDescending { it.ms }
        val self = runCatching { fields(File("/proc/self/stat").readText()) }.getOrNull()?.second
        // Processos filhos que já terminaram (o Python de cada busca ou download, o ffmpeg).
        val ended = ms((self?.getOrNull(13)?.toLongOrNull() ?: 0) + (self?.getOrNull(14)?.toLongOrNull() ?: 0))
        val children = File("/proc").listFiles { f -> f.name.all { it.isDigit() } }.orEmpty().mapNotNull { p ->
            val (name, f) = runCatching { fields(File(p, "stat").readText()) }.getOrNull() ?: return@mapNotNull null
            if (f.getOrNull(1)?.toIntOrNull() != me) return@mapNotNull null
            Part("$name (ainda aberto)", ms(own(f)))
        }.sortedByDescending { it.ms }
        return Report(android.os.Process.getElapsedCpuTime(), ended, threads, children)
    }

    fun fmt(ms: Long): String = when {
        ms >= 3600_000 -> "%dh%02d".format(ms / 3600_000, ms / 60_000 % 60)
        ms >= 60_000 -> "${ms / 60_000} min"
        else -> "${ms / 1000} s"
    }

    /** Texto curto para a tela de Configurações (e para um print). */
    fun text(): String {
        val r = report()
        val sb = StringBuilder()
        sb.append("Desde que o app abriu: ${fmt(r.totalMs)} de processador no app, ${fmt(r.endedChildrenMs)} no yt-dlp e no ffmpeg que já fecharam")
        sb.append(", ${Streams.fetches.get()} buscas de link.")
        r.children.take(3).forEach { sb.append("\n• ${it.name}: ${fmt(it.ms)}") }
        r.threads.take(5).forEach { sb.append("\n• ${it.name}: ${fmt(it.ms)}") }
        return sb.toString()
    }
}
