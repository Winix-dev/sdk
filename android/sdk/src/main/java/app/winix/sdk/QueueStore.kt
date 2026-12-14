package app.winix.sdk

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import org.json.JSONObject
import java.io.File

internal data class QueuedMessage(val id: String, val kind: String, val body: JSONObject, val attempts: Int, val createdAt: Long, val bytes: Int = 0)

internal class QueueStore(context: Context, private val options: WinixOptions) : SQLiteOpenHelper(
    context, location(context, options).absolutePath, null, SCHEMA,
) {
    init {
        val file = location(context, options)
        if (!SchemaGuard.safe(file)) SQLiteDatabase.deleteDatabase(file)
        if (Build.VERSION.SDK_INT >= 28) {
            setOpenParams(SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).setSynchronousMode("FULL").build())
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        if (Build.VERSION.SDK_INT < 28) db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY,value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,bytes INTEGER NOT NULL,created_at INTEGER NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,next_at INTEGER NOT NULL DEFAULT 0,delay INTEGER NOT NULL DEFAULT 0)")
        createTrace(db)
        probe(db, SHAPES)
        INDEXES.forEach(db::execSQL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createTrace(db)
        probe(db, SHAPES.map { it.replace(",delay FROM", " FROM") })
        if (oldVersion < 3) {
            if (!hasColumn(db, "outbox", "delay")) db.execSQL("ALTER TABLE outbox ADD COLUMN delay INTEGER NOT NULL DEFAULT 0")
            INDEXES.forEach(db::execSQL)
        }
        if (oldVersion < 4) migrateMessages(db)
    }

    private fun migrateMessages(db: SQLiteDatabase) {
        val rows = mutableListOf<Triple<Long, String, Pair<String, Long>>>()
        db.rawQuery("SELECT sequence,kind,body,created_at FROM outbox ORDER BY sequence", null).use { cursor ->
            while (cursor.moveToNext()) rows += Triple(cursor.getLong(0), cursor.getString(1).orEmpty(), (cursor.getString(2).orEmpty()) to cursor.getLong(3))
        }
        var failed = 0L
        for ((sequence, kind, content) in rows) {
            val (text, createdAt) = content
            val body = runCatching { JSONObject(text) }.getOrNull()
            if (body != null && !Wire.legacy(kind, body)) continue
            db.delete("outbox", "sequence=?", arrayOf(sequence.toString()))
            val messages = runCatching { Wire.convert(kind, requireNotNull(body), createdAt) }.getOrNull()
            if (messages == null) { failed++; continue }
            for (message in messages) {
                val encoded = message.toString()
                db.insertWithOnConflict("outbox", null, ContentValues().apply {
                    put("id", message.getString("id")); put("kind", message.getString("type")); put("body", encoded)
                    put("bytes", encoded.toByteArray(Charsets.UTF_8).size); put("created_at", createdAt)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
        }
        if (failed > 0) {
            val current = db.rawQuery("SELECT value FROM meta WHERE key='rejected'", null).use { if (it.moveToFirst()) it.getString(0)?.toLongOrNull() ?: 0 else 0 }
            db.insertWithOnConflict("meta", null, ContentValues().apply { put("key", "rejected"); put("value", (current.coerceAtLeast(0) + failed).toString()) }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        probe(db, SHAPES)
    }

    private fun schemaError(error: SQLiteException) = error.javaClass == SQLiteException::class.java

    private fun probe(db: SQLiteDatabase, shapes: List<String>) {
        for (shape in shapes) {
            try {
                db.rawQuery(shape, null).close()
            } catch (error: SQLiteException) {
                if (schemaError(error)) throw SQLiteDatabaseCorruptException("schema_mismatch") else throw error
            }
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String) = try {
        db.rawQuery("SELECT $column FROM $table LIMIT 0", null).close()
        true
    } catch (error: SQLiteException) {
        if (schemaError(error)) false else throw error
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (table in listOf("outbox", "trace", "meta")) db.execSQL("DROP TABLE IF EXISTS $table")
        onCreate(db)
    }

    private fun createTrace(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS trace (sequence INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,body TEXT NOT NULL,bytes INTEGER NOT NULL)")
    }

    private var swept = false

    var onExpired: ((Int) -> Unit)? = null
    var onCorrupt: ((Int) -> Unit)? = null

    fun traceInsert(id: String, body: JSONObject, maxRecords: Int = 500, maxBytes: Long = 131072): Int {
        val encoded = body.toString()
        val size = Wire.encodedSize(body)
        if (size > 4096) return 1
        return transaction {
            writableDatabase.insertWithOnConflict("trace", null, ContentValues().apply { put("id", id); put("body", encoded); put("bytes", size) }, SQLiteDatabase.CONFLICT_IGNORE)
            var dropped = 0
            repeat(maxRecords + 2) {
                val (count, bytes) = traceStats()
                if (count <= maxRecords && bytes <= maxBytes) return@transaction dropped
                val excess = maxOf(1, count - maxRecords)
                val removed = writableDatabase.delete("trace", "sequence IN (SELECT sequence FROM trace ORDER BY sequence LIMIT ?)", arrayOf(excess.toString()))
                if (removed == 0) return@transaction dropped
                dropped += removed
            }
            dropped
        }
    }

    fun traceBatch(limit: Int): List<Pair<String, JSONObject>> {
        val rows = mutableListOf<Pair<String, JSONObject>>()
        val poisoned = mutableListOf<Long>()
        readableDatabase.rawQuery("SELECT id,body,sequence FROM trace ORDER BY sequence LIMIT ?", arrayOf(limit.coerceIn(1, 100).toString())).use { cursor ->
            while (cursor.moveToNext()) {
                val sequence = cursor.getLong(2)
                val parsed = runCatching { requireNotNull(cursor.getString(0)) to JSONObject(requireNotNull(cursor.getString(1))).put("seq", sequence) }.getOrNull()
                if (parsed == null) poisoned += sequence else rows += parsed
            }
        }
        if (poisoned.isNotEmpty()) {
            transaction { poisoned.forEach { writableDatabase.delete("trace", "sequence=?", arrayOf(it.toString())) } }
            onCorrupt?.invoke(poisoned.size)
        }
        return rows
    }

    fun traceHead(): Long? = readableDatabase.rawQuery("SELECT body FROM trace ORDER BY sequence LIMIT 1", null).use {
        if (it.moveToFirst()) runCatching { JSONObject(requireNotNull(it.getString(0))).getLong("at") }.getOrDefault(0L) else null
    }

    fun traceAcknowledge(ids: Collection<String>) {
        transaction { ids.forEach { writableDatabase.delete("trace", "id=?", arrayOf(it)) } }
    }

    fun traceStats(): Pair<Int, Long> = readableDatabase.rawQuery("SELECT COUNT(*),COALESCE(SUM(MIN(MAX(bytes,0),4096)),0) FROM trace", null).use {
        it.moveToFirst()
        it.getInt(0) to it.getLong(1)
    }

    fun traceClear() {
        writableDatabase.delete("trace", null, null)
    }

    fun meta(key: String): String? = readableDatabase.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(key)).use {
        if (it.moveToFirst()) runCatching { it.getString(0) }.getOrNull() else null
    }

    fun meta(key: String, value: String) {
        writableDatabase.insertWithOnConflict("meta", null, ContentValues().apply { put("key", key); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun claim(key: String, candidate: String): String = transaction {
        writableDatabase.insertWithOnConflict("meta", null, ContentValues().apply { put("key", key); put("value", candidate) }, SQLiteDatabase.CONFLICT_IGNORE)
        meta(key)?.takeIf { it.isNotBlank() } ?: candidate.also { meta(key, it) }
    }

    fun increment(key: String, by: Long = 1) {
        val current = (meta(key)?.toLongOrNull() ?: 0).coerceAtLeast(0)
        meta(key, (if (current > Long.MAX_VALUE - by.coerceAtLeast(0)) Long.MAX_VALUE else current + by.coerceAtLeast(0)).toString())
    }

    fun nextSequence(): Long {
        val current = (meta("sequence")?.toLongOrNull() ?: 0).coerceAtLeast(0)
        val value = if (current == Long.MAX_VALUE) current else current + 1
        meta("sequence", value.toString())
        return value
    }

    fun enqueue(id: String, kind: String, body: JSONObject): Boolean {
        expire()
        val encoded = body.toString()
        val bytes = encoded.toByteArray(Charsets.UTF_8).size
        val stats = stats()
        val limit = if (kind == "event") options.maxEvents else options.maxEvents + 200
        val count = if (kind == "event") readableDatabase.rawQuery(EVENT_COUNT, null).use { it.moveToFirst(); it.getInt(0) } else stats.first
        val byteLimit = options.maxQueueBytes - if (kind == "event") minOf(65536L, options.maxQueueBytes / 8) else 0
        if (count >= limit || stats.second.coerceAtLeast(0) > byteLimit - bytes || bytes > 240000) {
            increment("rejected")
            return false
        }
        writableDatabase.insertOrThrow("outbox", null, ContentValues().apply {
            put("id", id); put("kind", kind); put("body", encoded); put("bytes", bytes); put("created_at", Wire.now())
        })
        return true
    }

    private fun parse(cursor: android.database.Cursor) = runCatching {
        val id = requireNotNull(cursor.getString(1))
        val kind = requireNotNull(cursor.getString(2))
        val body = requireNotNull(cursor.getString(3))
        require(kind in KINDS && body.length <= 240000)
        val parsed = JSONObject(body)
        require(parsed.optString("id") == id && parsed.optString("type") == kind && parsed.optJSONObject("data") != null && parsed.opt("created_at") is Number)
        val size = body.toByteArray(Charsets.UTF_8).size
        QueuedMessage(id, kind, parsed, cursor.getLong(4).coerceIn(0, 1000000).toInt(), cursor.getLong(5), size) to size
    }.getOrNull()

    fun batch(limit: Int = MAX_BATCH, budget: Int = MAX_BATCH_BYTES): List<QueuedMessage> {
        expire()
        val now = Wire.now()
        writableDatabase.execSQL(HEAL, arrayOf<Any>(now, now + CLOCK_TOLERANCE_MILLIS, now + CLOCK_TOLERANCE_MILLIS))
        val rows = mutableListOf<QueuedMessage>()
        val poisoned = linkedSetOf<Long>()
        var bytes = 0
        val capacity = limit.coerceIn(1, MAX_BATCH)
        val strays = if (swept) 0 else writableDatabase.delete("outbox", STRAY, null).also { swept = true }
        for (query in listOf(URGENT_DUE, EVENT_DUE)) {
            if (rows.size >= capacity) break
            readableDatabase.rawQuery(query, arrayOf(now.toString(), (capacity - rows.size).toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    val parsed = parse(cursor)
                    if (parsed == null) {
                        poisoned += cursor.getLong(0)
                        continue
                    }
                    val (message, size) = parsed
                    if (rows.isNotEmpty() && bytes + size > budget) break
                    bytes += size
                    rows += message
                }
            }
        }
        if (poisoned.isNotEmpty() || strays > 0) {
            transaction {
                poisoned.forEach { writableDatabase.delete("outbox", "sequence=?", arrayOf(it.toString())) }
                increment("rejected", poisoned.size.toLong() + strays)
            }
            onCorrupt?.invoke(poisoned.size + strays)
        }
        return rows
    }

    fun eventHead(): Pair<Long, Long>? = readableDatabase.rawQuery(EVENT_HEAD, null).use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }

    fun acknowledge(ids: Collection<String>) {
        transaction {
            ids.forEach { writableDatabase.delete("outbox", "id=?", arrayOf(it)) }
        }
    }

    fun retry(messages: List<QueuedMessage>, delay: Long) {
        val bounded = delay.coerceIn(0, MAX_DELAY_MILLIS)
        transaction {
            messages.forEach { row ->
                writableDatabase.execSQL("UPDATE outbox SET attempts=min(attempts,1000000)+1,next_at=?,delay=? WHERE id=?", arrayOf<Any>(Wire.now() + bounded, bounded, row.id))
            }
        }
    }

    fun hasPending(kind: String): Boolean {
        expire()
        return readableDatabase.rawQuery("SELECT 1 FROM outbox WHERE kind=? LIMIT 1", arrayOf(kind)).use { it.moveToFirst() }
    }

    fun nextDelay(): Long? {
        val next = readableDatabase.rawQuery(HEAD_NEXT, null).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        val now = Wire.now()
        return if (next <= now) 0L else minOf(next - now, MAX_DELAY_MILLIS)
    }

    fun urgentDelay(): Long? {
        val next = readableDatabase.rawQuery(URGENT_NEXT, null).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        val now = Wire.now()
        return if (next <= now) 0L else minOf(next - now, MAX_DELAY_MILLIS)
    }

    fun stats(): Pair<Int, Long> = readableDatabase.rawQuery(STATS, null).use {
        it.moveToFirst()
        it.getInt(0) to it.getLong(1)
    }

    private fun expire() {
        val cutoff = Wire.now() - options.retentionMillis.coerceIn(1, MAX_RETENTION_MILLIS)
        val links = writableDatabase.compileStatement(EXPIRED_LINK).use {
            it.bindLong(1, cutoff)
            it.simpleQueryForLong()
        }
        val statement = writableDatabase.compileStatement(EXPIRE)
        val count = statement.use {
            it.bindLong(1, cutoff)
            it.executeUpdateDelete()
        }
        if (count > 0) {
            increment("expired", count.toLong())
            if (links > 0) writableDatabase.delete("meta", "key='last_link_hash'", null)
            onExpired?.invoke(count)
        }
    }

    fun forgetLink(hash: String) {
        writableDatabase.delete("meta", "key='last_link_hash' AND value=?", arrayOf(hash))
    }

    fun expedite(ids: Collection<String>) {
        val now = Wire.now()
        transaction {
            ids.forEach { writableDatabase.execSQL("UPDATE outbox SET next_at=?,delay=0 WHERE id=? AND next_at>?", arrayOf<Any>(now, it, now)) }
        }
    }

    fun purgeAdvertising(): Int = writableDatabase.delete("outbox", "kind='signal' AND instr(body,'\"kind\":\"advertising_id\"')>0", null)

    fun purgeQueues() {
        transaction {
            writableDatabase.delete("outbox", null, null)
            writableDatabase.delete("trace", null, null)
            writableDatabase.delete("meta", "key IN ('open_queued','last_link_hash')", null)
        }
    }

    fun disable() {
        transaction {
            meta("enabled", "false")
            writableDatabase.delete("outbox", null, null)
            writableDatabase.delete("trace", null, null)
            writableDatabase.delete("meta", "key IN ('open_queued','last_link_hash')", null)
        }
    }

    fun reset(installation: String) {
        transaction {
            writableDatabase.delete("outbox", null, null)
            writableDatabase.delete("meta", null, null)
            writableDatabase.delete("trace", null, null)
            writableDatabase.execSQL("DELETE FROM sqlite_sequence WHERE name IN ('outbox','trace')")
            meta("enabled", "false")
            meta("installation", installation)
        }
    }

    fun clear() {
        transaction {
            writableDatabase.delete("outbox", null, null)
            writableDatabase.delete("meta", null, null)
            writableDatabase.delete("trace", null, null)
        }
    }

    private var depth = 0

    val inTransaction get() = depth > 0

    fun <T> transaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        depth++
        return try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            depth--
            db.endTransaction()
        }
    }

    companion object {
        const val SCHEMA = 4
        const val MAX_BATCH = 500
        const val MAX_BATCH_BYTES = 524288
        private val SHAPES = listOf(
            "SELECT key,value FROM meta LIMIT 0",
            "SELECT sequence,id,kind,body,bytes,created_at,attempts,next_at,delay FROM outbox LIMIT 0",
            "SELECT sequence,id,body,bytes FROM trace LIMIT 0",
        )
        private val INDEXES = listOf(
            "CREATE INDEX IF NOT EXISTS outbox_created ON outbox(created_at)",
            "CREATE INDEX IF NOT EXISTS outbox_next ON outbox(next_at)",
            "CREATE INDEX IF NOT EXISTS outbox_kind ON outbox(kind,sequence)",
            "CREATE INDEX IF NOT EXISTS outbox_bytes ON outbox(bytes)",
        )
        const val HEAL = "UPDATE outbox SET next_at=? WHERE next_at>? AND next_at-MIN(MAX(delay,0),86400000)>?"
        const val URGENT_DUE = "SELECT sequence,id,kind,body,attempts,created_at,next_at FROM outbox WHERE kind IN ('install','signal','link') AND next_at<=? ORDER BY sequence LIMIT ?"
        const val EVENT_DUE = "SELECT sequence,id,kind,body,attempts,created_at,next_at FROM outbox WHERE kind='event' AND next_at<=? ORDER BY sequence LIMIT ?"
        const val URGENT_NEXT = "SELECT next_at FROM outbox WHERE kind IN ('install','signal','link') ORDER BY next_at LIMIT 1"
        const val HEAD_NEXT = "SELECT next_at FROM outbox ORDER BY next_at LIMIT 1"
        const val STRAY = "kind NOT IN ('install','signal','link','event')"
        const val EVENT_HEAD = "SELECT created_at,next_at FROM outbox WHERE kind='event' ORDER BY sequence LIMIT 1"
        const val EVENT_COUNT = "SELECT COUNT(*) FROM outbox WHERE kind='event'"
        const val EXPIRE = "DELETE FROM outbox WHERE created_at<?"
        const val EXPIRED_LINK = "SELECT COUNT(*) FROM (SELECT 1 FROM outbox WHERE created_at<? AND kind='link' LIMIT 1)"
        const val STATS = "SELECT COUNT(*),COALESCE(SUM(MIN(MAX(bytes,0),262144)),0) FROM outbox"
        const val MAX_DELAY_MILLIS = 86_400_000L
        const val CLOCK_TOLERANCE_MILLIS = 60_000L
        const val MAX_RETENTION_MILLIS = 315_360_000_000L
        private val KINDS = Wire.TYPES

        fun location(context: Context, options: WinixOptions) = File(context.noBackupFilesDir, "winix-${options.appId}-${options.environment}.sqlite")

        fun consentFile(context: Context, options: WinixOptions) = File(context.noBackupFilesDir, "winix-${options.appId}-${options.environment}.consent")

        fun destroy(context: Context, options: WinixOptions) {
            runCatching { SQLiteDatabase.deleteDatabase(location(context, options)) }
        }
    }
}
