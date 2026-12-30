package jp.shuffle.wall

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlin.random.Random

const val LOCAL = "自作画像"
const val GOOGLE = "Google"
const val WALL = "Wallhaven"
const val BATCH = 20
const val CACHE_LIMIT = 500L * 1024 * 1024

@Entity
data class Settings(
    @PrimaryKey val id: Int = 1,
    val query: String = "",
    @ColumnInfo(name = "wall") val wallRotation: Boolean = true,
    @ColumnInfo(name = "google") val googleRotation: Boolean = true,
    @ColumnInfo(defaultValue = "1") val wallSearch: Boolean = true,
    @ColumnInfo(defaultValue = "0") val googleSearch: Boolean = false,
    val local: Boolean = true,
    val automatic: Boolean = true,
    val round: Int = 1,
    val seed: Long = Random.nextLong(),
    val current: String = "",
    val message: String = "",
    val wallMessage: String = "",
    val googleMessage: String = ""
) {
    fun searches(src: String) = when (src) {
        WALL -> wallSearch
        GOOGLE -> googleSearch
        else -> false
    }

    fun rotates(src: String) = when (src) {
        WALL -> wallRotation
        GOOGLE -> googleRotation
        LOCAL -> local
        else -> false
    }
}

// A source membership outlives eviction. Several URLs can point to the same Photo.
@Entity(indices = [Index("url"), Index("hash")])
data class Entry(
    @PrimaryKey val id: String,
    val src: String,
    val query: String,
    val url: String,
    val pageUrl: String,
    val since: Int,
    val hash: String = "",
    val invalid: Boolean = false,
    val failures: Int = 0,
    val retryAt: Long = 0
)

@Entity
data class Photo(
    @PrimaryKey val hash: String,
    val origin: String,
    val bytes: Long,
    val touched: Long,
    val favorite: Boolean = false,
    val hidden: Boolean = false
)

@Entity(indices = [Index(value = ["round", "hash"], unique = true)])
data class Shown(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val round: Int,
    val hash: String,
    val time: Long
)

@Entity(primaryKeys = ["src", "query"])
data class Cursor(
    val src: String, val query: String, val page: Int,
    val finished: Int = 0, val since: Int = 0
)

@Dao
interface Library {
    @Query("SELECT (SELECT COUNT(*) FROM Entry) + (SELECT COUNT(*) FROM Photo) + (SELECT COUNT(*) FROM Settings) + (SELECT COUNT(*) FROM Shown)")
    fun updates(): kotlinx.coroutines.flow.Flow<Int>
    @Query("SELECT * FROM Settings LIMIT 1") suspend fun settings(): Settings?
    @Upsert suspend fun save(settings: Settings)
    @Query("SELECT * FROM Entry") suspend fun entries(): List<Entry>
    @Query("SELECT * FROM Entry WHERE id = :id") suspend fun entry(id: String): Entry?
    @Query("SELECT * FROM Entry WHERE url = :url AND hash != '' LIMIT 1") suspend fun known(url: String): Entry?
    @Upsert suspend fun save(entry: Entry)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun add(entries: List<Entry>)
    @Query("DELETE FROM Entry WHERE src = :source AND hash = :hash")
    suspend fun remove(source: String, hash: String)
    @Query("SELECT * FROM Photo") suspend fun photos(): List<Photo>
    @Query("SELECT * FROM Photo WHERE hash = :hash") suspend fun photo(hash: String): Photo?
    @Upsert suspend fun save(photo: Photo)
    @Query("UPDATE Photo SET hidden = :hidden WHERE hash IN (:hashes)")
    suspend fun hide(hashes: List<String>, hidden: Boolean)
    @Query("SELECT * FROM Shown ORDER BY id DESC") suspend fun history(): List<Shown>
    @Insert suspend fun record(shown: Shown)
    @Query("SELECT * FROM Cursor WHERE src=:source AND query=:query")
    suspend fun cursor(source: String, query: String): Cursor?
    @Upsert suspend fun save(cursor: Cursor)
}

@Database(entities = [Settings::class, Entry::class, Photo::class, Shown::class, Cursor::class], version = 2)
abstract class ShuffleDb : RoomDatabase() {
    abstract fun library(): Library

    companion object {
        private val splitSourceSettings = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // The old flags already represent which images belong in the rotation.
                db.execSQL("ALTER TABLE Settings ADD COLUMN wallSearch INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE Settings ADD COLUMN googleSearch INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE Settings SET wallSearch = wall, googleSearch = google")
            }
        }

        fun open(context: Context, name: String = "shuffle.db") =
            Room.databaseBuilder(context, ShuffleDb::class.java, name)
                .addMigrations(splitSourceSettings).build()
    }
}

data class Album(
    val settings: Settings = Settings(),
    val entries: List<Entry> = emptyList(),
    val photos: Map<String, Photo> = emptyMap(),
    val history: List<Shown> = emptyList()
) {
    val localHashes = entries.filter { it.src == LOCAL }.mapTo(hashSetOf()) { it.hash }
    val current = photos[settings.current]
    val played = history.asSequence().takeWhile { it.round == settings.round }.map { it.hash }.toHashSet()
    val active = entries.filter {
        settings.rotates(it.src) && (it.src == LOCAL || it.query == settings.query) &&
            !it.invalid && photos[it.hash]?.hidden != true
    }.sortedBy { it.since }.distinctBy { it.hash.ifEmpty { it.url } }
    val thisRound = active.filter { it.since <= settings.round }
    val remaining = thisRound.filterNot { it.hash in played }
    val done = thisRound.size - remaining.size
    val cacheSize = photos.values.filterNot { it.favorite || it.hash in localHashes }.sumOf { it.bytes }

    fun ready(entry: Entry) = (photos[entry.hash]?.bytes ?: 0) > 0
    // Missing downloads still count toward the round. Never reset early when offline.
    val rollover = remaining.isEmpty() && (played.isNotEmpty() || active.isNotEmpty())
    // Shuffle the entire catalog, including files that are not on the device yet.
    // A stable per-round order lets the prefetch worker predict the next 20.
    private fun order(round: Int) = active.filter { it.since <= round }
        .shuffled(Random(settings.seed xor (round * -7046029254386353131L)))

    private val queue = if (rollover) order(settings.round + 1)
        else order(settings.round).filterNot { it.hash in played }
    val available = queue.filter { ready(it) && it.hash != settings.current }
    fun draw(): Photo? = available.firstOrNull()?.let { photos[it.hash] }

    fun prefetch(now: Long): List<Entry> {
        val upcoming = if (!rollover && queue.size < BATCH) queue + order(settings.round + 1) else queue
        return upcoming.asSequence().distinctBy { it.hash.ifEmpty { it.url } }
            .filter { it.retryAt <= now && (it.hash.isEmpty() || it.hash != settings.current) }
            .take(BATCH).filter { it.src != LOCAL && !ready(it) }.toList()
    }
}
