package jp.shuffle.wall

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

class ShuffleApp : Application(), Configuration.Provider {
    override val workManagerConfiguration get() = Configuration.Builder().build()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store by lazy { Store(this, scope) }
    val syncing = MutableStateFlow("")
    val targets = MutableStateFlow(0)
    val syncLock = Mutex()
    private val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED).setRequiresStorageNotLow(true).build()

    fun schedule() {
        val periodic = PeriodicWorkRequestBuilder<SyncWorker>(8, TimeUnit.HOURS)
            .setInitialDelay(8, TimeUnit.HOURS).setConstraints(constraints).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "periodic", ExistingPeriodicWorkPolicy.KEEP, periodic
        )
    }

    fun enqueueSearch(onlySource: String? = null) {
        // Enabling Wallhaven must not cause an extra SerpApi lookup, or vice versa.
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints)
            .setInputData(workDataOf("search" to true, "source" to onlySource)).build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            onlySource?.let { "search-$it" } ?: "search", ExistingWorkPolicy.REPLACE, request
        )
    }

    fun enqueuePrefetch() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints)
            .setInputData(workDataOf("search" to false)).build()
        WorkManager.getInstance(this).enqueueUniqueWork("prefetch", ExistingWorkPolicy.KEEP, request)
    }

    fun unmetered(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        return cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }

    suspend fun next(automatic: Boolean = false): Boolean {
        val changed = store.advance(automatic)
        val a = store.snapshot()
        val missing = a.prefetch(System.currentTimeMillis()).size
        if (missing >= BATCH / 2 || (missing > 0 && a.available.size <= BATCH / 2)) enqueuePrefetch()
        return changed
    }
}

// Work queued by older versions has no source. Periodic work has no input data.
internal fun Settings.searchTargets(input: Data): List<String> {
    if (!input.getBoolean("search", true) || query.isBlank()) return emptyList()
    val only = input.getString("source")
    return listOf(GOOGLE, WALL).filter { (only == null || only == it) && searches(it) }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext as ShuffleApp
    private val store = app.store

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        app.syncLock.withLock {
            try {
                store.edit { it.copy(message = "") }
                val s = store.settings()
                for (src in s.searchTargets(inputData)) {
                    try { search(s, src) }
                    catch (e: Exception) { status(src, networkMessage(e)) }
                }
                fill()
                store.ensureCurrent()
                store.prune()
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                store.edit { it.copy(message = "画像を保存できませんでした。空き容量と通信を確認してください") }
                Result.failure()
            } finally { app.syncing.value = "" }
        }
    }

    private suspend fun status(src: String, text: String) = store.edit {
        if (src == WALL) it.copy(wallMessage = text) else it.copy(googleMessage = text)
    }

    private suspend fun search(s: Settings, src: String) {
        val old = store.dao.cursor(src, s.query)
        // Refresh a completed result set only once the deck enters a new round.
        if (old != null && old.finished >= s.round) return
        val initial = old == null || old.finished != 0
        val since = if (old == null) s.round else s.round + 1
        var cursor = if (initial) Cursor(src, s.query, if (src == WALL) 1 else 0, since = since)
            else checkNotNull(old)
        var count = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val setting = store.settings()
            if (!setting.searches(src) || setting.query != s.query || !app.unmetered()) return
            val number = cursor.page + if (src == GOOGLE) 1 else 0
            app.syncing.value = "$src を検索中 · ${number}ページ目"
            val result = if (src == WALL) store.sources.wallPage(s.query, cursor.page, cursor.since)
                else store.sources.googlePage(s.query, cursor.page, since) {
                    val latest = store.settings()
                    latest.googleSearch && latest.query == s.query && app.unmetered()
                }
            if (result == null) {
                if (store.settings().searches(src)) status(src, store.vault.state.value.status)
                return
            }
            store.savePage(cursor, result, s.round)
            count += result.items.size
            status(src, if (count == 0) "縦長の画像がありません。別の語句を試してください"
                else "${number}ページ目まで確認 · 今回の候補 ${count}件")
            if (result.end || src == GOOGLE) break
            cursor = cursor.copy(page = cursor.page + 1)
            delay(1500) // Wallhaven API v1 allows 45 requests per minute.
        }
    }

    private suspend fun fill() {
        val a = store.snapshot()
        val restore = a.photos.values.filter { it.favorite && it.bytes == 0L }.mapNotNull { photo ->
            a.entries.firstOrNull { it.hash == photo.hash && it.src != LOCAL && !it.invalid }
        }
        val tasks = (restore + a.prefetch(System.currentTimeMillis())).distinctBy { it.id }
        var errors = 0
        for ((index, item) in tasks.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!app.unmetered()) break
            app.syncing.value = "画像を準備中 · ${index + 1} / ${tasks.size}"
            val e = store.dao.entry(item.id) ?: continue
            val s = store.settings()
            val currentPhoto = store.dao.photo(e.hash)
            if (currentPhoto?.favorite != true && (!s.rotates(e.src) || e.query != s.query)) continue
            if ((currentPhoto?.bytes ?: 0L) > 0L) continue
            val bytes = try { store.images.download(e.url) } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                errors++
                val attempts = e.failures + 1
                store.dao.save(e.copy(invalid = ex is InvalidPicture || attempts >= 3,
                    failures = attempts, retryAt = System.currentTimeMillis() + 3_600_000L))
                continue
            }
            currentCoroutineContext().ensureActive()
            if (e.hash.isNotEmpty() && bytes.hash != e.hash) {
                // An old URL must not silently change the content of a favorite or a past display.
                store.dao.save(e.copy(invalid = true))
                errors++
                continue
            }
            store.attach(e, bytes)
            if (s.current.isEmpty()) store.ensureCurrent()
        }
        if (errors != 0) store.edit { it.copy(message = "${errors}件を取得できなかったためスキップしました") }
    }
}
