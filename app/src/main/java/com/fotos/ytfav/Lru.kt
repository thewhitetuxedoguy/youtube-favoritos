package com.fotos.ytfav

import java.util.concurrent.ConcurrentHashMap

/** Guarda no máximo [max] itens; quando passa, sai o menos usado. Seguro entre threads. */
class Lru<K, V>(private val max: Int) {
    private val m = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<K, V>?) = size > max
    }
    @Synchronized operator fun get(k: K): V? = m[k]
    @Synchronized operator fun set(k: K, v: V) { m[k] = v }
    @Synchronized fun remove(k: K) { m.remove(k) }
}

/** Tira das páginas guardadas as vencidas e, se ainda passar de [max], as mais antigas. */
fun <K, T> ConcurrentHashMap<K, T>.trim(max: Int, at: (T) -> Long, expired: (T) -> Boolean) {
    entries.removeIf { expired(it.value) }
    if (size <= max) return
    entries.sortedBy { at(it.value) }.take(size - max).forEach { remove(it.key) }
}
