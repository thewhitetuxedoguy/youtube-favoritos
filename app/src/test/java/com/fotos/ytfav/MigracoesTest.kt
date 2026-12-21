package com.fotos.ytfav

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Banco criado em cada versão antiga e migrado até a atual tem que ficar igual ao banco criado do zero. */
class MigracoesTest {
    private val all: List<Migration> = listOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
    private val last = all.last().endVersion

    private fun create(version: Int): Connection {
        val c = DriverManager.getConnection("jdbc:sqlite::memory:")
        val ents = JSONObject(File("schemas/com.fotos.ytfav.AppDb/$version.json").readText()).getJSONObject("database").getJSONArray("entities")
        for (i in 0 until ents.length()) {
            val e = ents.getJSONObject(i); val table = e.getString("tableName")
            fun run(o: JSONObject) = c.createStatement().use { it.execute(o.getString("createSql").replace("\${TABLE_NAME}", table)) }
            run(e)
            e.optJSONArray("indices")?.let { ix -> for (k in 0 until ix.length()) run(ix.getJSONObject(k)) }
        }
        return c
    }

    private fun Connection.rows(sql: String, vararg cols: String): List<List<String?>> = createStatement().use { s ->
        s.executeQuery(sql).use { r -> buildList { while (r.next()) add(cols.map { r.getString(it) }) } }
    }

    /** Colunas e índices de cada tabela, sem depender da ordem. */
    private fun Connection.shape(): Map<String, Any> = rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", "name").map { it[0]!! }.associateWith { t ->
        val cols = rows("PRAGMA table_info(`$t`)", "name", "type", "notnull", "dflt_value", "pk").toSet()
        val idx = rows("PRAGMA index_list(`$t`)", "name").map { it[0]!! }.filter { !it.startsWith("sqlite_") }
            .associateWith { rows("PRAGMA index_xinfo(`$it`)", "name", "desc", "key") }
        cols to idx
    }

    @Test fun todasAsVersoesAntigasChegamNaAtual() {
        val want = create(last).shape()
        for (from in 1 until last) {
            val c = create(from)
            val db = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, m, args ->
                if (m.name != "execSQL") error("a migração usou ${m.name}")
                c.createStatement().use { it.execute(args[0] as String) }; null
            } as SupportSQLiteDatabase
            all.filter { it.startVersion >= from }.forEach { it.migrate(db) }
            assertEquals("da $from para a $last", want, c.shape())
        }
    }
}
