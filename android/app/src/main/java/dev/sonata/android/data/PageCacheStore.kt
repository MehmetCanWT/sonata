/*
 * Unified stale-while-revalidate (SWR) page cache store combining a fast L1 LRU RAM map
 * with a durable L2 backend (SQLite WAL on Android, in-memory map on JVM unit tests).
 *
 * Keys are strictly partitioned by provider, signed-in state, language, cache kind, and item id
 * so cross-provider or account-switch leaks cannot happen.
 */
package dev.sonata.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.system.Os
import kotlinx.coroutines.CompletableDeferred
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class PageCacheKind(
    val freshTtlMs: Long,
    val staleMaxMs: Long,
    val maxEntries: Int,
) {
    HOME(10L * 60_000L, 24L * 3_600_000L, 12),
    EXPLORE(10L * 60_000L, 24L * 3_600_000L, 12),
    MIX(10L * 60_000L, 24L * 3_600_000L, 12),
    ARTIST(30L * 60_000L, 7L * 24L * 3_600_000L, 64),
    ALBUM(30L * 60_000L, 7L * 24L * 3_600_000L, 64),
    PLAYLIST(5L * 60_000L, 24L * 3_600_000L, 64),
    MOOD_CATEGORY(6L * 3_600_000L, 7L * 24L * 3_600_000L, 48),
    SEARCH(5L * 60_000L, 30L * 60_000L, 30),
}

enum class CacheFreshness {
    FRESH,
    STALE,
    MISS,
}

data class PageCacheRecord(
    val cacheKey: String,
    val kind: String,
    val provider: String,
    val payload: String,
    val payloadHash: String,
    val fetchedAtMs: Long,
    val lastAccessedAtMs: Long,
    val sizeBytes: Int,
)

data class PageCacheEntry(
    val payload: String,
    val payloadHash: String,
    val fetchedAtMs: Long,
    val freshness: CacheFreshness,
)

data class PageCachePutResult(
    val payloadHash: String,
    val changed: Boolean,
)

interface PageCacheBackend {
    fun get(key: String): PageCacheRecord?
    fun touch(key: String, nowMs: Long)
    fun put(record: PageCacheRecord, maxKindEntries: Int, maxTotalBytes: Long)
    fun delete(key: String)
    fun deleteByKind(kind: String, provider: String? = null)
    fun deleteByProvider(provider: String)
    fun clearAll()
    fun totalBytes(): Long
}

class InMemoryPageCacheBackend : PageCacheBackend {
    private val lock = Any()
    private val records = LinkedHashMap<String, PageCacheRecord>()

    override fun get(key: String): PageCacheRecord? = synchronized(lock) {
        records[key]
    }

    override fun touch(key: String, nowMs: Long) {
        synchronized(lock) {
            val existing = records[key] ?: return
            records[key] = existing.copy(lastAccessedAtMs = nowMs)
        }
    }

    override fun put(record: PageCacheRecord, maxKindEntries: Int, maxTotalBytes: Long) {
        synchronized(lock) {
            if (maxKindEntries <= 0 || maxTotalBytes <= 0L) {
                records.remove(record.cacheKey)
                return
            }
            records[record.cacheKey] = record

            while (records.values.count { it.kind == record.kind } > maxKindEntries) {
                val oldestKey = records.values
                    .asSequence()
                    .filter { it.kind == record.kind }
                    .minByOrNull { it.lastAccessedAtMs }
                    ?.cacheKey
                    ?: break
                records.remove(oldestKey)
            }

            var bytes = records.values.sumOf { it.sizeBytes.toLong() }
            while (bytes > maxTotalBytes) {
                val oldest = records.values.minByOrNull { it.lastAccessedAtMs } ?: break
                records.remove(oldest.cacheKey)
                bytes -= oldest.sizeBytes.toLong()
            }
        }
    }

    override fun delete(key: String) {
        synchronized(lock) {
            records.remove(key)
        }
    }

    override fun deleteByKind(kind: String, provider: String?) {
        synchronized(lock) {
            val iterator = records.entries.iterator()
            while (iterator.hasNext()) {
                val record = iterator.next().value
                if (record.kind == kind && (provider == null || record.provider == provider)) {
                    iterator.remove()
                }
            }
        }
    }

    override fun deleteByProvider(provider: String) {
        synchronized(lock) {
            val iterator = records.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.provider == provider) {
                    iterator.remove()
                }
            }
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            records.clear()
        }
    }

    override fun totalBytes(): Long = synchronized(lock) {
        records.values.sumOf { it.sizeBytes.toLong() }
    }
}

class SqlitePageCacheBackend(
    private val context: Context,
    private val dbName: String = DEFAULT_DB_NAME,
) : PageCacheBackend {
    private val helper = PageCacheSqliteHelper(context.applicationContext ?: context, dbName)

    @Volatile
    private var permissionsHardened = false

    private fun writableDbOrNull(): SQLiteDatabase? = runCatching {
        val db = helper.writableDatabase
        hardenDatabasePermissions(db.path)
        db
    }.getOrNull()

    private fun readableDbOrNull(): SQLiteDatabase? = runCatching {
        val db = helper.readableDatabase
        hardenDatabasePermissions(db.path)
        db
    }.getOrNull()

    private fun hardenDatabasePermissions(dbPath: String?) {
        if (permissionsHardened || dbPath.isNullOrBlank()) return
        permissionsHardened = true
        runCatching { Os.chmod(dbPath, FILE_MODE_OWNER_RW) }
        runCatching { Os.chmod("$dbPath-wal", FILE_MODE_OWNER_RW) }
        runCatching { Os.chmod("$dbPath-shm", FILE_MODE_OWNER_RW) }
    }

    override fun get(key: String): PageCacheRecord? {
        val db = readableDbOrNull() ?: return null
        return runCatching {
            db.query(
                TABLE_NAME,
                ALL_COLUMNS,
                "$COL_CACHE_KEY = ?",
                arrayOf(key),
                null,
                null,
                null,
                "1",
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                PageCacheRecord(
                    cacheKey = cursor.getString(0),
                    kind = cursor.getString(1),
                    provider = cursor.getString(2),
                    payload = cursor.getString(3),
                    payloadHash = cursor.getString(4),
                    fetchedAtMs = cursor.getLong(5),
                    lastAccessedAtMs = cursor.getLong(6),
                    sizeBytes = cursor.getInt(7),
                )
            }
        }.getOrNull()
    }

    override fun touch(key: String, nowMs: Long) {
        val db = writableDbOrNull() ?: return
        runCatching {
            val values = ContentValues(1).apply {
                put(COL_LAST_ACCESSED_AT_MS, nowMs)
            }
            db.update(TABLE_NAME, values, "$COL_CACHE_KEY = ?", arrayOf(key))
        }
    }

    override fun put(record: PageCacheRecord, maxKindEntries: Int, maxTotalBytes: Long) {
        val db = writableDbOrNull() ?: return
        runCatching {
            db.beginTransaction()
            try {
                if (maxKindEntries <= 0 || maxTotalBytes <= 0L) {
                    db.delete(TABLE_NAME, "$COL_CACHE_KEY = ?", arrayOf(record.cacheKey))
                    db.setTransactionSuccessful()
                    return@runCatching
                }
                val values = ContentValues(8).apply {
                    put(COL_CACHE_KEY, record.cacheKey)
                    put(COL_KIND, record.kind)
                    put(COL_PROVIDER, record.provider)
                    put(COL_PAYLOAD, record.payload)
                    put(COL_PAYLOAD_HASH, record.payloadHash)
                    put(COL_FETCHED_AT_MS, record.fetchedAtMs)
                    put(COL_LAST_ACCESSED_AT_MS, record.lastAccessedAtMs)
                    put(COL_SIZE_BYTES, record.sizeBytes)
                }
                db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_REPLACE)

                evictKindOverflow(db, record.kind, maxKindEntries)
                evictTotalBytesOverflow(db, maxTotalBytes)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun evictKindOverflow(db: SQLiteDatabase, kind: String, maxKindEntries: Int) {
        val count = db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_NAME WHERE $COL_KIND = ?",
            arrayOf(kind),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        val excess = count - maxKindEntries
        if (excess <= 0) return

        val keysToDelete = ArrayList<String>(excess)
        db.rawQuery(
            "SELECT $COL_CACHE_KEY FROM $TABLE_NAME WHERE $COL_KIND = ? " +
                "ORDER BY $COL_LAST_ACCESSED_AT_MS ASC, $COL_CACHE_KEY ASC LIMIT ?",
            arrayOf(kind, excess.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                keysToDelete.add(cursor.getString(0))
            }
        }
        for (key in keysToDelete) {
            db.delete(TABLE_NAME, "$COL_CACHE_KEY = ?", arrayOf(key))
        }
    }

    private fun evictTotalBytesOverflow(db: SQLiteDatabase, maxTotalBytes: Long) {
        var total = queryTotalBytes(db)
        while (total > maxTotalBytes) {
            val batch = ArrayList<Pair<String, Int>>(EVICT_BATCH_SIZE)
            db.rawQuery(
                "SELECT $COL_CACHE_KEY, $COL_SIZE_BYTES FROM $TABLE_NAME " +
                    "ORDER BY $COL_LAST_ACCESSED_AT_MS ASC, $COL_CACHE_KEY ASC LIMIT ?",
                arrayOf(EVICT_BATCH_SIZE.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    batch.add(cursor.getString(0) to cursor.getInt(1))
                }
            }
            if (batch.isEmpty()) break
            for ((key, sizeBytes) in batch) {
                if (total <= maxTotalBytes) break
                db.delete(TABLE_NAME, "$COL_CACHE_KEY = ?", arrayOf(key))
                total -= sizeBytes.toLong()
            }
        }
    }

    private fun queryTotalBytes(db: SQLiteDatabase): Long =
        db.rawQuery("SELECT COALESCE(SUM($COL_SIZE_BYTES), 0) FROM $TABLE_NAME", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }

    override fun delete(key: String) {
        val db = writableDbOrNull() ?: return
        runCatching {
            db.delete(TABLE_NAME, "$COL_CACHE_KEY = ?", arrayOf(key))
        }
    }

    override fun deleteByKind(kind: String, provider: String?) {
        val db = writableDbOrNull() ?: return
        runCatching {
            if (provider == null) {
                db.delete(TABLE_NAME, "$COL_KIND = ?", arrayOf(kind))
            } else {
                db.delete(
                    TABLE_NAME,
                    "$COL_KIND = ? AND $COL_PROVIDER = ?",
                    arrayOf(kind, provider),
                )
            }
        }
    }

    override fun deleteByProvider(provider: String) {
        val db = writableDbOrNull() ?: return
        runCatching {
            db.delete(TABLE_NAME, "$COL_PROVIDER = ?", arrayOf(provider))
        }
    }

    override fun clearAll() {
        val db = writableDbOrNull() ?: return
        runCatching {
            db.delete(TABLE_NAME, null, null)
        }
    }

    override fun totalBytes(): Long {
        val db = readableDbOrNull() ?: return 0L
        return runCatching { queryTotalBytes(db) }.getOrDefault(0L)
    }

    private class PageCacheSqliteHelper(
        context: Context,
        dbName: String,
    ) : SQLiteOpenHelper(context, dbName, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.enableWriteAheadLogging() }
            runCatching { db.rawQuery("PRAGMA synchronous = NORMAL", null).use { it.moveToFirst() } }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                    $COL_CACHE_KEY TEXT PRIMARY KEY,
                    $COL_KIND TEXT NOT NULL,
                    $COL_PROVIDER TEXT NOT NULL,
                    $COL_PAYLOAD TEXT NOT NULL,
                    $COL_PAYLOAD_HASH TEXT NOT NULL,
                    $COL_FETCHED_AT_MS INTEGER NOT NULL,
                    $COL_LAST_ACCESSED_AT_MS INTEGER NOT NULL,
                    $COL_SIZE_BYTES INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_page_cache_provider_kind " +
                    "ON $TABLE_NAME($COL_PROVIDER, $COL_KIND)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_page_cache_lru " +
                    "ON $TABLE_NAME($COL_LAST_ACCESSED_AT_MS)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
            onCreate(db)
        }
    }

    companion object {
        const val DEFAULT_DB_NAME = "sonata_page_cache.db"
        private const val DB_VERSION = 1
        private const val TABLE_NAME = "page_cache"
        private const val COL_CACHE_KEY = "cache_key"
        private const val COL_KIND = "kind"
        private const val COL_PROVIDER = "provider"
        private const val COL_PAYLOAD = "payload"
        private const val COL_PAYLOAD_HASH = "payload_hash"
        private const val COL_FETCHED_AT_MS = "fetched_at_ms"
        private const val COL_LAST_ACCESSED_AT_MS = "last_accessed_at_ms"
        private const val COL_SIZE_BYTES = "size_bytes"
        private const val EVICT_BATCH_SIZE = 32
        private const val FILE_MODE_OWNER_RW = 384 // 0o600
        private val ALL_COLUMNS = arrayOf(
            COL_CACHE_KEY,
            COL_KIND,
            COL_PROVIDER,
            COL_PAYLOAD,
            COL_PAYLOAD_HASH,
            COL_FETCHED_AT_MS,
            COL_LAST_ACCESSED_AT_MS,
            COL_SIZE_BYTES,
        )
    }
}

class PageCacheStore(
    private val backend: PageCacheBackend,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val l1MaxEntries: Int = 64,
    private val maxTotalBytes: Long = DEFAULT_MAX_DISK_BYTES,
) {
    private val l1Lock = Any()
    private val l1 = LinkedHashMap<String, PageCacheRecord>(l1MaxEntries.coerceAtLeast(1), 0.75f, true)

    fun get(key: String, kind: PageCacheKind): PageCacheEntry? {
        val now = clockMs()
        val record = synchronized(l1Lock) { l1[key] }
            ?: backend.get(key)?.also { loaded -> putInL1(loaded) }
            ?: return null

        val ageMs = (now - record.fetchedAtMs).coerceAtLeast(0L)
        if (record.fetchedAtMs <= 0L || ageMs > kind.staleMaxMs) {
            synchronized(l1Lock) { l1.remove(key) }
            backend.delete(key)
            return null
        }

        val freshness = if (ageMs <= kind.freshTtlMs) CacheFreshness.FRESH else CacheFreshness.STALE
        if (now > record.lastAccessedAtMs) {
            val touched = record.copy(lastAccessedAtMs = now)
            putInL1(touched)
            backend.touch(key, now)
        }
        return PageCacheEntry(
            payload = record.payload,
            payloadHash = record.payloadHash,
            fetchedAtMs = record.fetchedAtMs,
            freshness = freshness,
        )
    }

    fun put(
        key: String,
        kind: PageCacheKind,
        provider: String,
        payload: String,
    ): PageCachePutResult {
        val now = clockMs()
        val normalizedProvider = normalizeProvider(provider)
        val payloadHash = sha256Hex(payload)
        val previousHash = synchronized(l1Lock) { l1[key]?.payloadHash }
            ?: backend.get(key)?.payloadHash
        val changed = previousHash != payloadHash
        val record = PageCacheRecord(
            cacheKey = key,
            kind = kind.name,
            provider = normalizedProvider,
            payload = payload,
            payloadHash = payloadHash,
            fetchedAtMs = now,
            lastAccessedAtMs = now,
            sizeBytes = payload.toByteArray(Charsets.UTF_8).size,
        )
        putInL1(record)
        backend.put(record, kind.maxEntries, maxTotalBytes)
        return PageCachePutResult(payloadHash = payloadHash, changed = changed)
    }

    fun invalidate(key: String) {
        synchronized(l1Lock) { l1.remove(key) }
        backend.delete(key)
    }

    fun invalidateKind(kind: PageCacheKind, provider: String? = null) {
        val normalizedProvider = provider?.let(::normalizeProvider)
        synchronized(l1Lock) {
            val iterator = l1.entries.iterator()
            while (iterator.hasNext()) {
                val record = iterator.next().value
                if (record.kind == kind.name && (normalizedProvider == null || record.provider == normalizedProvider)) {
                    iterator.remove()
                }
            }
        }
        backend.deleteByKind(kind.name, normalizedProvider)
    }

    fun invalidateProvider(provider: String) {
        val normalizedProvider = normalizeProvider(provider)
        synchronized(l1Lock) {
            val iterator = l1.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.provider == normalizedProvider) {
                    iterator.remove()
                }
            }
        }
        backend.deleteByProvider(normalizedProvider)
    }

    fun clearAll() {
        synchronized(l1Lock) { l1.clear() }
        backend.clearAll()
    }

    fun totalDiskBytes(): Long = backend.totalBytes()

    private fun putInL1(record: PageCacheRecord) {
        if (l1MaxEntries <= 0) return
        synchronized(l1Lock) {
            l1[record.cacheKey] = record
            while (l1.size > l1MaxEntries) {
                val iterator = l1.entries.iterator()
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                } else {
                    break
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_DISK_BYTES = 32L * 1024L * 1024L

        private val NON_KEY_CHARS = Regex("[^a-z0-9_-]")

        @Volatile
        private var instance: PageCacheStore? = null

        fun getInstance(context: Context): PageCacheStore =
            instance ?: synchronized(this) {
                instance ?: PageCacheStore(
                    backend = SqlitePageCacheBackend(context.applicationContext ?: context),
                ).also { instance = it }
            }

        fun normalizeProvider(provider: String): String {
            val clean = provider.trim().lowercase()
            if (clean.isEmpty()) return "ytm"
            return when (clean) {
                "ytm", "youtube", "youtube_music", "youtube music", "youtubemusic" -> "ytm"
                "deezer", "tidal", "qobuz", "jiosaavn", "local", "smb", "jellyfin", "subsonic", "webdav" -> clean
                else -> NON_KEY_CHARS.replace(clean, "_").ifEmpty { "ytm" }
            }
        }

        fun buildKey(
            provider: String,
            signedIn: Boolean,
            langCode: String,
            kind: PageCacheKind,
            id: String = "",
        ): String {
            val normProvider = normalizeProvider(provider)
            val normLang = langCode.trim().lowercase().ifEmpty { "en" }
            val normId = id.trim()
            return "v1|$normProvider|${if (signedIn) "1" else "0"}|$normLang|${kind.name}|$normId"
        }

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            val chars = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val byte = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[byte ushr 4]
                chars[i * 2 + 1] = hex[byte and 0x0F]
            }
            return String(chars)
        }
    }
}

/**
 * Deduplicates concurrent suspend calls sharing the same key so only one [loader] runs at a time.
 * Entries are always removed on completion, failure, or cancellation so failures never poison retries.
 */
class InFlightCoalescer<K : Any, V> {
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    suspend fun getOrAwait(key: K, loader: suspend () -> V): V {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                return existing.await()
            }
            val created = CompletableDeferred<V>()
            if (inFlight.putIfAbsent(key, created) != null) {
                continue
            }
            try {
                val value = loader()
                inFlight.remove(key, created)
                created.complete(value)
                return value
            } catch (t: Throwable) {
                inFlight.remove(key, created)
                created.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(key, created)
            }
        }
    }
}
