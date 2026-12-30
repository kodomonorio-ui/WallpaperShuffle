package jp.shuffle.wall

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.work.Data
import androidx.work.workDataOf
import java.io.File
import org.json.JSONObject
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoreTest {
    private lateinit var store: Store
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before fun prepare() {
        store = Store(context, scope, Room.inMemoryDatabaseBuilder(context, ShuffleDb::class.java).build())
    }
    @After fun close() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        store.db.close()
    }

    private fun asset(id: String) = Encoded(id, id.toByteArray(), id.toByteArray())

    @Test fun upgradeSplitsTheOldFlagsWithoutLosingHistory() = runBlocking {
        val dbJson = JSONObject(File("schemas/jp.shuffle.wall.ShuffleDb/1.json").readText()).getJSONObject("database")
        for (google in 0..1) {
            val name = "legacy-$google"
            val wall = 1 - google
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                val entities = dbJson.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val table = entities.getJSONObject(i)
                    fun create(def: JSONObject) {
                        db.execSQL(def.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                    }
                    create(table)
                    val indices = table.getJSONArray("indices")
                    for (j in 0 until indices.length()) create(indices.getJSONObject(j))
                }
                val setup = dbJson.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                db.execSQL("INSERT INTO Settings VALUES (1, '森', $wall, $google, 1, 1, 8, 42, 'one', '', '', '')")
                db.execSQL("INSERT INTO Photo VALUES ('one', 'Google', 8, 0, 1, 0)")
                db.execSQL("INSERT INTO Shown VALUES (1, 8, 'one', 12)")
                db.execSQL("INSERT INTO Cursor VALUES ('Google', '森', 6, 0, 1)")
                db.version = 1
            }
            val migrated = ShuffleDb.open(context, name)
            try {
                val dao = migrated.library()
                val s = dao.settings()!!
                assertEquals(google == 1, s.googleSearch)
                assertEquals(google == 1, s.googleRotation)
                assertEquals(wall == 1, s.wallSearch)
                assertEquals(wall == 1, s.wallRotation)
                assertEquals("森", s.query)
                assertEquals(8, s.round)
                assertEquals("one", dao.history().single().hash)
                assertTrue(dao.photo("one")!!.favorite)
                assertEquals(6, dao.cursor(GOOGLE, "森")!!.page)
            } finally { migrated.close() }
        }
    }

    @Test fun schedulingAndRotationAreIndependentForEachSource() = runBlocking {
        store.edit { it.copy(query = "森", googleSearch = true) }
        val manual = workDataOf("search" to true)
        val prefetch = workDataOf("search" to false)
        for (src in listOf(GOOGLE, WALL)) {
            val item = Entry(src, src, "森", "https://example.org/$src", "", 1)
            store.attach(item, asset(src))
            store.dao.save(item.copy(id = "$src-next", url = item.url + "/next"))
        }
        assertEquals(listOf(WALL), store.settings().searchTargets(workDataOf("source" to WALL)))
        assertTrue(store.settings().searchTargets(prefetch).isEmpty())
        store.setRotation(WALL, false)
        store.setSearch(GOOGLE, false)
        val a = store.snapshot()
        assertEquals(listOf(WALL), a.settings.searchTargets(Data.EMPTY))
        assertEquals(listOf(WALL), a.settings.searchTargets(manual))
        assertTrue(a.settings.searchTargets(workDataOf("source" to GOOGLE)).isEmpty())
        assertEquals(GOOGLE, a.settings.current)
        assertEquals(listOf(GOOGLE), a.prefetch(0).map { it.src })
        store.setSearch(WALL, false)
        store.setRotation(WALL, true)
        store.setRotation(GOOGLE, false)
        val b = store.snapshot()
        assertTrue(b.settings.searchTargets(Data.EMPTY).isEmpty())
        assertTrue(b.settings.searchTargets(manual).isEmpty())
        assertEquals(WALL, b.settings.current)
        assertEquals(listOf(WALL), b.prefetch(0).map { it.src })
        store.setRotation(GOOGLE, true)
        assertTrue(store.snapshot().active.any { it.src == GOOGLE })
        assertFalse(store.settings().googleSearch)
        assertFalse(store.vault.state.value.hasKey)
    }

    @Test fun onlyOneEngineClaimsEachScreenOff() {
        val prefs = context.getSharedPreferences("screen", Context.MODE_PRIVATE)
        val home = ScreenCycle(prefs)
        assertFalse(home.claim(true))
        home.off(false)
        assertFalse(home.claim(true))
        home.off(true)
        assertFalse(home.claim(false))
        val lockAfterRestart = ScreenCycle(prefs)
        assertTrue(lockAfterRestart.claim(true))
        assertFalse(home.claim(true))
        assertFalse(lockAfterRestart.claim(true))
    }

    @Test fun librarySurvivesReopening() = runBlocking {
        suspend fun <T> withLibrary(block: suspend (Store) -> T): T {
            val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val fileDb = Room.databaseBuilder(context, ShuffleDb::class.java, "persist-test").build()
            return try { block(Store(context, worker, fileDb)) }
            finally {
                worker.coroutineContext.job.cancelAndJoin()
                fileDb.close()
            }
        }
        val expected = withLibrary { lib ->
            listOf("a","b","c","d").forEach { lib.import(asset(it)) }
            lib.setSearch(WALL, false)
            lib.setRotation(GOOGLE, true)
            lib.favorite("a")
            lib.hide(setOf("d"), true)
            lib.advance()
            lib.snapshot()
        }
        val actual = withLibrary { it.snapshot() }
        assertEquals(expected.settings, actual.settings)
        assertEquals(expected.played, actual.played)
        assertEquals(expected.available, actual.available)
        assertTrue(actual.photos.getValue("d").hidden)
        assertTrue(actual.photos.getValue("a").favorite)
    }

    @Test fun localCyclesHistoryAndExclusion() = runBlocking {
        for (id in listOf("one","two","three","one")) store.import(asset(id))
        assertEquals(3, store.snapshot().active.size)
        assertEquals(1, store.snapshot().history.size)
        store.advance()
        store.advance()
        val a = store.snapshot()
        assertEquals(3, a.played.size)
        assertEquals(1, a.settings.round)
        store.advance()
        val b = store.snapshot()
        assertNotEquals(a.settings.current, b.settings.current)
        assertEquals(2, b.settings.round)
        store.favorite("one")
        store.hide(setOf("one", "two"), true)
        assertEquals("three", store.settings().current)
        assertFalse(store.advance())
        store.query("森")
        assertEquals(setOf("three"), store.snapshot().active.map { it.hash }.toSet())
        store.hide(setOf("two"), false)
        assertTrue(store.advance())
        assertEquals("two", store.settings().current)
        store.prune(true)
        assertTrue(store.images.full("one").exists())
        store.removeLocal("two")
        assertNotEquals("two", store.settings().current)
        assertFalse("two" in store.snapshot().localHashes)
        assertTrue(store.dao.photo("one")!!.favorite)
    }

    @Test fun stagesSearchResultsAndWaitsWhenOffline() = runBlocking {
        store.query("森")
        val remote = Entry("1", WALL, "森", "https://example.org/1", "", 1)
        store.dao.save(remote)
        store.import(asset("local"))
        store.attach(remote.copy(id = "2", url = "https://example.org/2", since = 2), asset("new"))
        assertFalse(store.advance())
        assertEquals("local", store.settings().current)
        store.attach(remote, asset("file"))
        store.attach(remote.copy(id = "3", src = GOOGLE, url = "https://example.org/3"), asset("file"))
        store.edit { it.copy(googleRotation = true) }
        assertEquals(2, store.snapshot().thisRound.size)
        assertTrue(store.advance())
        assertEquals("file", store.settings().current)
        store.edit { it.copy(automatic = false) }
        assertFalse(store.advance(automatic = true))
        assertTrue(store.advance())
        assertEquals(2, store.settings().round)
        store.hide(setOf("new","local","file"), true)
        assertEquals("", store.settings().current)
        assertFalse(store.advance())
    }

    @Test fun concurrentDrawsSerialize() = runBlocking {
        repeat(12) { store.import(asset("image$it")) }
        coroutineScope { repeat(11) { launch(Dispatchers.IO) { assertTrue(store.advance()) } } }
        assertEquals(12, store.snapshot().played.size)
        assertEquals(1, store.settings().round)
    }

    @Test fun evictionProtectsFavoritesAndLocal() = runBlocking {
        store.import(asset("local"))
        store.query("sky")
        repeat(2) {
            store.attach(Entry("web$it", WALL, "sky", "https://example.org/$it", "", 1), asset("web$it"))
        }
        store.favorite("web0")
        store.prune(true)
        assertTrue(store.images.full("local").exists())
        assertTrue(store.images.full("web0").exists())
        assertFalse(store.images.full("web1").exists())
        assertTrue(store.images.thumb("web1").exists())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cropsWithoutAlteringSource() {
        val bitmap = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        val ratio = 9f / 16
        val crop = Crop(2f, 1f, 0f)
        val encoded = store.images.cropped(bitmap, crop, ratio)
        store.images.write(encoded)
        val cut = store.images.read(encoded.hash)!!
        assertEquals(800, bitmap.width)
        assertTrue(cut.height > cut.width)
        assertEquals(200, cut.height)
        assertEquals(800, crop.frame(800, 400, ratio).right)
        assertEquals(encoded.hash, store.images.cropped(bitmap, crop, ratio).hash)
        assertThrows(InvalidPicture::class.java) { store.images.encode(bitmap) }
    }
}
