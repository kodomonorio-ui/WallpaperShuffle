package jp.shuffle.wall

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class Store(
    context: Context, scope: CoroutineScope,
    val db: ShuffleDb = ShuffleDb.open(context)
) {
    val dao = db.library()
    val images = Images(context)
    val vault = Vault(context)
    val sources = Sources(vault)
    val album = dao.updates().conflate().map { snapshot() }.flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Eagerly, Album())

    suspend fun settings() = dao.settings() ?: Settings()
    suspend fun snapshot() = db.withTransaction {
        Album(settings(), dao.entries(), dao.photos().associateBy { it.hash }, dao.history())
    }
    suspend fun edit(change: (Settings) -> Settings) = db.withTransaction { dao.save(change(settings())) }

    suspend fun query(text: String) = edit {
        if (text.trim() == it.query) it
        else it.copy(query = text.trim(), round = if (it.current.isEmpty()) it.round else it.round + 1,
            wallMessage = "", googleMessage = "", message = "")
    }

    suspend fun setSearch(src: String, enabled: Boolean) = edit {
        when (src) {
            WALL -> it.copy(wallSearch = enabled, wallMessage = "")
            GOOGLE -> it.copy(googleSearch = enabled && vault.state.value.hasKey, googleMessage = "")
            else -> error("Unknown search source")
        }
    }

    suspend fun setRotation(src: String, enabled: Boolean) = db.withTransaction {
        edit {
            when (src) {
                WALL -> it.copy(wallRotation = enabled)
                LOCAL -> it.copy(local = enabled)
                GOOGLE -> it.copy(googleRotation = enabled)
                else -> error("Unknown rotation source")
            }
        }
        ensureCurrent()
    }

    // All engines and UI controls draw from one transactional deck.
    suspend fun advance(automatic: Boolean = false): Boolean = db.withTransaction {
        val a = snapshot()
        if (automatic && !a.settings.automatic) return@withTransaction false
        val winner = a.draw() ?: return@withTransaction false
        val round = a.settings.round + if (a.rollover) 1 else 0
        val now = System.currentTimeMillis()
        dao.record(Shown(round = round, hash = winner.hash, time = now))
        dao.save(winner.copy(touched = now))
        dao.save(a.settings.copy(current = winner.hash, round = round))
        true
    }

    suspend fun ensureCurrent() = db.withTransaction {
        val a = snapshot()
        val hash = a.settings.current
        if (hash.isEmpty() || a.current?.hidden != false || a.active.none { it.hash == hash }) {
            if (!advance() && hash.isNotEmpty() && (a.current?.hidden != false ||
                    a.entries.none { it.hash == hash && a.settings.rotates(it.src) })) {
                dao.save(a.settings.copy(current = ""))
            }
        }
    }

    suspend fun hide(hashes: Set<String>, hidden: Boolean) = db.withTransaction {
        hashes.chunked(500).forEach { dao.hide(it, hidden) }
        ensureCurrent()
    }

    suspend fun favorite(hash: String) = db.withTransaction {
        val photo = dao.photo(hash) ?: return@withTransaction
        dao.save(photo.copy(favorite = !photo.favorite))
    }

    suspend fun removeLocal(hash: String) = db.withTransaction {
        dao.remove(LOCAL, hash)
        ensureCurrent()
        val p = dao.photo(hash)
        if (p != null && !p.favorite && dao.entries().none { it.hash == hash }) {
            images.full(hash).delete()
            dao.save(p.copy(bytes = 0))
        }
    }

    suspend fun import(data: Encoded) = db.withTransaction {
        val entry = Entry("local-${data.hash}", LOCAL, "", "", "", settings().round, hash = data.hash)
        val old = dao.entry(entry.id)
        attach(entry, data)
        if (settings().local) ensureCurrent()
        when {
            dao.photo(data.hash)?.hidden == true -> "除外済みです。管理画面から解除できます"
            old != null -> "登録済みの画像です"
            else -> "自作画像を追加しました"
        }
    }

    suspend fun attach(entry: Entry, data: Encoded) = db.withTransaction {
        val now = System.currentTimeMillis()
        val p = dao.photo(data.hash) ?: Photo(data.hash, entry.src, 0, now)
        if (!p.hidden || entry.src == LOCAL || p.favorite) {
            images.write(data)
            dao.save(p.copy(bytes = data.image.size.toLong(), touched = now))
        }
        dao.save(entry.copy(hash = data.hash, failures = 0, retryAt = 0))
    }

    suspend fun savePage(cursor: Cursor, page: Page, round: Int) = db.withTransaction {
        val list = page.items.map { entry ->
            val old = dao.known(entry.url)
            if (old != null) entry.copy(hash = old.hash) else entry
        }
        dao.add(list)
        dao.save(cursor.copy(page = cursor.page + 1, finished = if (page.end) round else 0))
    }

    suspend fun prune(clear: Boolean = false) = db.withTransaction {
        val a = snapshot()
        var bytes = a.cacheSize
        val limit = if (clear) 0L else CACHE_LIMIT
        for (p in a.photos.values.sortedBy { it.touched }) {
            if (bytes <= limit) break
            if (p.bytes <= 0 || p.favorite || p.hash in a.localHashes || p.hash == a.settings.current) continue
            if (!images.full(p.hash).exists() || images.full(p.hash).delete()) {
                bytes -= p.bytes
                dao.save(p.copy(bytes = 0))
            }
        }
    }
}
