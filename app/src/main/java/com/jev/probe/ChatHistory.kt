package com.jev.probe

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal data class ChatLine(val side: String, val text: String) {
    val rendered: String get() = if (side == "我方") "我方：$text" else text
}

internal data class ChatBinding(val name: String, val app: String, val title: String, val automatic: Boolean)
internal data class FollowUp(val id: Long, val text: String, val quote: String)
internal data class RecordedLine(val id: Long, val line: ChatLine)

internal class ChatHistory private constructor(context: Context) : SQLiteOpenHelper(context, "chat_history.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE bindings(name TEXT PRIMARY KEY, app TEXT NOT NULL, title TEXT NOT NULL, automatic INTEGER NOT NULL)")
        db.execSQL("CREATE UNIQUE INDEX unique_automatic ON bindings(app,title) WHERE automatic=1")
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY, name TEXT NOT NULL, side TEXT NOT NULL, body TEXT NOT NULL, normal TEXT NOT NULL, seen INTEGER NOT NULL, original_normal TEXT, UNIQUE(name,side,normal))")
        db.execSQL("CREATE INDEX recent_messages ON messages(name,id)")
        db.execSQL("CREATE TABLE followups(id INTEGER PRIMARY KEY, name TEXT NOT NULL, body TEXT NOT NULL, quote TEXT NOT NULL, done INTEGER NOT NULL DEFAULT 0, UNIQUE(name,body,quote))")
        createIgnored(db)
        createChoices(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createIgnored(db)
        if (oldVersion < 3) {
            createChoices(db)
            db.execSQL("ALTER TABLE messages ADD COLUMN original_normal TEXT")
        }
    }

    private fun createIgnored(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE ignored_lines(name TEXT NOT NULL, normal TEXT NOT NULL, PRIMARY KEY(name,normal))")
    }

    private fun createChoices(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE memory_choices(app TEXT NOT NULL, title TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(app,title))")
    }

    fun chooseMemory(app: String, title: String, id: String) {
        if (title.isBlank()) return
        writableDatabase.execSQL("INSERT OR REPLACE INTO memory_choices(app,title,name) VALUES(?,?,?)", arrayOf(app, title, id))
    }

    fun chosenMemory(app: String, title: String): String? = readableDatabase.rawQuery(
        "SELECT name FROM memory_choices WHERE app=? AND title=?", arrayOf(app, title)
    ).use { rows -> if (rows.moveToFirst()) rows.getString(0) else null }

    fun bindings(): Map<String, ChatBinding> = readableDatabase.rawQuery(
        "SELECT name,app,title,automatic FROM bindings", null
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                val name = rows.getString(0)
                put(name, ChatBinding(name, rows.getString(1), rows.getString(2), rows.getInt(3) == 1))
            }
        }
    }

    fun bind(name: String, app: String, title: String, automatic: Boolean): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val known = bindings().values
            val existing = known.find { it.name == name }
            if (existing != null && existing.app != app) return false
            val other = title.isNotBlank() && known.any { it.app == app && it.title == title && it.name != name }
            if (automatic && (title.isBlank() || other)) return false
            if (other) {
                db.execSQL("UPDATE bindings SET automatic=0 WHERE app=? AND title=?", arrayOf(app, title))
            }
            val values = ContentValues().apply {
                put("name", name)
                put("app", app)
                put("title", title)
                put("automatic", if (automatic) 1 else 0)
            }
            db.replaceOrThrow("bindings", null, values)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun markAmbiguous(app: String, title: String, selected: String) {
        writableDatabase.execSQL("UPDATE bindings SET automatic=0 WHERE app=? AND title=? AND name<>?", arrayOf(app, title, selected))
    }

    fun append(name: String, lines: List<ChatLine>): Int {
        val db = writableDatabase
        var added = 0
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val corrected = db.rawQuery("SELECT original_normal FROM messages WHERE name=? AND original_normal IS NOT NULL", arrayOf(name))
                .use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }
            for (line in lines) {
                val normalized = normal(line.text)
                if (normalized.isEmpty() || normalized in corrected) continue
                if (line.side == "我方") {
                    db.execSQL("UPDATE OR IGNORE messages SET side='我方' WHERE name=? AND side='' AND normal=?", arrayOf(name, normalized))
                } else if (DatabaseUtils.longForQuery(db,
                        "SELECT count(*) FROM messages WHERE name=? AND side='我方' AND normal=?", arrayOf(name, normalized)) > 0) {
                    continue
                }
                val values = ContentValues().apply {
                    put("name", name)
                    put("side", line.side)
                    put("body", line.text)
                    put("normal", normalized)
                    put("seen", now)
                }
                if (db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    fun recent(name: String, limit: Int, ownOnly: Boolean = false): List<ChatLine> =
        recorded(name, limit, ownOnly = ownOnly).map(RecordedLine::line).asReversed()

    fun recorded(name: String, limit: Int, before: Long = Long.MAX_VALUE, ownOnly: Boolean = false): List<RecordedLine> {
        val query = "SELECT id,side,body FROM messages WHERE name=? AND id<?" +
            (if (ownOnly) " AND side='我方'" else "") + " ORDER BY id DESC LIMIT ?"
        return readableDatabase.rawQuery(query, arrayOf(name, before.toString(), limit.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) add(RecordedLine(rows.getLong(0), ChatLine(rows.getString(1), rows.getString(2))))
            }
        }
    }

    fun editRecorded(name: String, id: Long, text: String): Boolean {
        val normalized = normal(text)
        if (normalized.isBlank()) return false
        return writableDatabase.compileStatement(
            "UPDATE OR IGNORE messages SET body=?,normal=?,original_normal=COALESCE(original_normal,normal) WHERE name=? AND id=?"
        ).use { statement ->
            statement.bindString(1, text)
            statement.bindString(2, normalized)
            statement.bindString(3, name)
            statement.bindLong(4, id)
            statement.executeUpdateDelete() > 0
        }
    }

    fun addFollowUp(name: String, text: String, quote: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO followups(name,body,quote) VALUES(?,?,?)", arrayOf(name, text, quote))
    }

    fun followUps(name: String): List<FollowUp> = readableDatabase.rawQuery(
        "SELECT id,body,quote FROM followups WHERE name=? AND done=0 ORDER BY id DESC", arrayOf(name)
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) add(FollowUp(rows.getLong(0), rows.getString(1), rows.getString(2)))
        }
    }

    fun finishFollowUp(name: String, id: Long) {
        writableDatabase.execSQL("UPDATE followups SET done=1 WHERE name=? AND id=?", arrayOf(name, id))
    }

    fun ignoreLine(name: String, line: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO ignored_lines(name,normal) VALUES(?,?)", arrayOf(name, normal(line.removePrefix("我方："))))
    }

    fun ignoredLines(name: String): Set<String> = readableDatabase.rawQuery(
        "SELECT normal FROM ignored_lines WHERE name=?", arrayOf(name)
    ).use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    fun delete(name: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (table in listOf("bindings", "messages", "followups", "ignored_lines", "memory_choices")) db.delete(table, "name=?", arrayOf(name))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private val spaces = Regex("\\s+")
        private val sentenceEnd = Regex("[。！？!?，,]+$")
        // shortcut: identical text on the same side is indexed once; use message IDs if the app exposes them.
        fun normal(text: String): String = text.lowercase().replace(spaces, "").replace(sentenceEnd, "")

        @Volatile private var instance: ChatHistory? = null

        fun open(context: Context): ChatHistory = instance ?: synchronized(this) {
            instance ?: ChatHistory(context.applicationContext).also { instance = it }
        }
    }
}
