/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.db

import android.content.ContextWrapper
import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.concurrent.Executors

/*
 * The app's Room database, in memory, on sqlite-jdbc (issue #199): the
 * repositories run in the JVM tests, without a phone. Only what Room calls
 * is there; anything else fails by name.
 */
object RoomJvm {
	fun open(): ActivityTrackDatabase {
		/* one thread, as the one connection: a transaction never interleaves with another */
		val io = Executors.newSingleThreadExecutor { r -> Thread(r, "room-jvm").apply { isDaemon = true } }
		return Room.inMemoryDatabaseBuilder(ContextWrapper(null), ActivityTrackDatabase::class.java)
			.openHelperFactory { Helper(it) }
			.allowMainThreadQueries()
			.setQueryExecutor(io)
			.setTransactionExecutor(io)
			.build()
	}

	private class Helper(private val config: SupportSQLiteOpenHelper.Configuration) : SupportSQLiteOpenHelper {
		private val db: SupportSQLiteDatabase by lazy {
			Database(DriverManager.getConnection("jdbc:sqlite::memory:")).proxy.also {
				config.callback.onConfigure(it)
				config.callback.onCreate(it)
				it.version = config.callback.version
				config.callback.onOpen(it)
			}
		}
		override val databaseName: String? = null
		override val writableDatabase get() = db
		override val readableDatabase get() = db
		override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
		override fun close() = db.close()
	}

	private fun <T> sql(block: () -> T): T = try {
		block()
	} catch (e: SQLException) {
		if (e.message.orEmpty().contains("CONSTRAINT")) throw Constraint(e.message.orEmpty()) else throw IllegalStateException(e.message, e)
	}

	/* the android stub keeps no message */
	private class Constraint(override val message: String) : SQLiteConstraintException(message)

	private inline fun <reified T> stub(crossinline call: (String, Array<Any?>) -> Any?): T =
		Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { p, m, args ->
			when (m.name) {
				"hashCode" -> System.identityHashCode(p)
				"equals" -> p === args[0]
				"toString" -> T::class.java.simpleName
				else -> call(m.name, args ?: emptyArray())
			}
		} as T

	private fun PreparedStatement.set(name: String, a: Array<Any?>): Boolean {
		when (name) {
			"bindNull" -> setObject(a[0] as Int, null)
			"bindLong", "bindDouble", "bindString", "bindBlob" -> setObject(a[0] as Int, a[1])
			"clearBindings" -> clearParameters()
			else -> return false
		}
		return true
	}

	private class Database(private val c: Connection) {
		private var depth = 0
		private var failed = false
		private var marked = false

		private fun run(q: String, args: Array<out Any?> = emptyArray()) = sql {
			c.prepareStatement(q).use { s ->
				args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
				s.execute()
			}
		}

		private fun long(q: String): Long = c.createStatement().use { s -> s.executeQuery(q).use { r -> if (r.next()) r.getLong(1) else 0 } }

		private fun statement(q: String): SupportSQLiteStatement {
			val s = sql { c.prepareStatement(q) }
			return stub { name, a ->
				if (s.set(name, a)) return@stub null
				sql {
					when (name) {
						"execute" -> null.also { s.execute() }
						"executeInsert" -> { s.execute(); long("SELECT last_insert_rowid()") }
						"executeUpdateDelete" -> { s.execute(); long("SELECT changes()").toInt() }
						"close" -> null.also { s.close() }
						else -> error("statement.$name")
					}
				}
			}
		}

		private fun query(q: String, bind: (PreparedStatement) -> Unit): Cursor = sql {
			c.prepareStatement(q).use { s ->
				bind(s)
				/* a PRAGMA that sets something has no rows */
				if (!s.execute()) return@use cursor(emptyArray(), emptyList())
				s.resultSet.use { r ->
					val names = Array(r.metaData.columnCount) { r.metaData.getColumnLabel(it + 1) }
					val rows = buildList { while (r.next()) add(names.indices.map { r.getObject(it + 1) }) }
					cursor(names, rows)
				}
			}
		}

		private fun cursor(names: Array<String>, rows: List<List<Any?>>): Cursor {
			var at = -1
			return stub { name, a ->
				fun value() = rows[at][a[0] as Int]
				when (name) {
					"moveToNext" -> ++at < rows.size
					"moveToFirst" -> { at = 0; rows.isNotEmpty() }
					"getCount" -> rows.size
					"getColumnCount" -> names.size
					"getColumnNames" -> names
					"getColumnName" -> names[a[0] as Int]
					"getColumnIndex" -> names.indexOf(a[0])
					"isNull" -> value() == null
					"getLong" -> (value() as Number?)?.toLong() ?: 0L
					"getInt" -> (value() as Number?)?.toInt() ?: 0
					"getDouble" -> (value() as Number?)?.toDouble() ?: 0.0
					"getString" -> value()?.toString()
					"getBlob" -> value()
					"getType" -> when (value()) {
						null -> Cursor.FIELD_TYPE_NULL
						is Int, is Long -> Cursor.FIELD_TYPE_INTEGER
						is Float, is Double -> Cursor.FIELD_TYPE_FLOAT
						is ByteArray -> Cursor.FIELD_TYPE_BLOB
						else -> Cursor.FIELD_TYPE_STRING
					}
					"close" -> null
					else -> error("cursor.$name")
				}
			}
		}

		@Suppress("UNCHECKED_CAST")
		val proxy: SupportSQLiteDatabase = stub { name, a ->
			when (name) {
				"execSQL" -> null.also { run(a[0] as String, (a.getOrNull(1) as Array<Any?>?) ?: emptyArray()) }
				"compileStatement" -> statement(a[0] as String)
				"query" -> when (val q = a[0]) {
					is SupportSQLiteQuery -> query(q.sql) { s -> q.bindTo(stub<SupportSQLiteProgram> { n, b -> null.also { check(s.set(n, b)) { n } } }) }
					else -> query(q as String) { s -> (a.getOrNull(1) as Array<Any?>?)?.forEachIndexed { i, v -> s.setObject(i + 1, v) } }
				}
				"beginTransaction", "beginTransactionNonExclusive", "beginTransactionReadOnly" -> {
					if (depth++ == 0) {
						failed = false
						run("BEGIN")
					}
					marked = false
					null
				}
				"setTransactionSuccessful" -> null.also { marked = true }
				"endTransaction" -> {
					if (!marked) failed = true
					marked = false
					if (--depth == 0) run(if (failed) "ROLLBACK" else "COMMIT")
					null
				}
				"inTransaction" -> depth > 0
				"getVersion" -> long("PRAGMA user_version").toInt()
				"setVersion" -> null.also { run("PRAGMA user_version = ${a[0]}") }
				"isOpen" -> !c.isClosed
				"isReadOnly", "isWriteAheadLoggingEnabled", "enableWriteAheadLogging", "isDbLockedByCurrentThread" -> false
				"setForeignKeyConstraintsEnabled" -> null.also { run("PRAGMA foreign_keys = ${if (a[0] as Boolean) "ON" else "OFF"}") }
				"disableWriteAheadLogging" -> null
				"getPath" -> ":memory:"
				"close" -> null.also { c.close() }
				else -> error("database.$name")
			}
		}
	}
}
