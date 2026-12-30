package jp.shuffle.wall

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Query
import java.io.IOException
import java.net.Inet6Address
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

fun ByteArray.digest(): String = java.util.HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(this)
)

fun wallQuery(term: String) = term.replace(Regex("(壁紙|スマホ|スマートフォン)"), " ")
    .trim().replace(Regex("\\s+"), " ")

interface Wallhaven {
    @GET("api/v1/search?purity=100&ratios=portrait&sorting=relevance")
    suspend fun search(@Query("q") query: String, @Query("page") page: Int): ResponseBody
}

interface SerpApi {
    @GET("account.json")
    suspend fun account(@Query("api_key") key: String): ResponseBody

    @GET("search.json?engine=google_images&safe=active&imgar=t&gl=jp&hl=ja")
    suspend fun search(@Query("api_key") key: String, @Query("q") query: String,
                       @Query("ijn") page: Int): ResponseBody
}

private val apiClient = OkHttpClient.Builder().callTimeout(35, TimeUnit.SECONDS)
    .followRedirects(false).retryOnConnectionFailure(false).build()

// Image hosts are supplied by third parties. No API credentials or cookies on these requests.
val imageClient: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(25, TimeUnit.SECONDS).followSslRedirects(false)
    .dns(object : Dns {
        override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).also { ips ->
            if (ips.any {
                    it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress ||
                        it.isSiteLocalAddress || it.isMulticastAddress ||
                        (it is Inet6Address && it.address[0].toInt() and 254 == 252)
                }) throw UnknownHostException("private host")
        }
    }).build()

private inline fun <reified T> remote(host: String): T = Retrofit.Builder()
    .baseUrl(host).client(apiClient).build().create(T::class.java)

fun networkMessage(e: Throwable): String = when (e) {
    is CancellationException -> throw e
    is HttpException -> when (e.code()) {
        401, 403 -> "認証エラー。接続設定を確認してください"
        429 -> "利用上限に達したため一時停止しました"
        else -> "接続先のエラー（${e.code()}）"
    }
    is IOException -> "接続できませんでした。後で再試行します"
    else -> "設定または応答を確認できないため停止しました"
}

data class Page(val items: List<Entry>, val end: Boolean)

fun parsePage(src: String, query: String, page: Int, since: Int, json: JSONObject): Page {
    require(!json.has("error"))
    val google = src == GOOGLE
    val array = json.getJSONArray(if (google) "images_results" else "data")
    val entries = buildList {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (!google && item.optString("purity") != "sfw") continue
            val width = item.optInt(if (google) "original_width" else "dimension_x")
            val height = item.optInt(if (google) "original_height" else "dimension_y")
            if (width > 0 && height > 0 && width >= height) continue
            val url = item.optString(if (google) "original" else "path").toHttpUrlOrNull() ?: continue
            if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) continue
            val original = url.newBuilder().fragment(null).build().toString()
            val pageUrl = item.optString(if (google) "link" else "url").takeIf { it.startsWith("https://") }.orEmpty()
            val id = "$src\u0000$query\u0000$original".toByteArray().digest()
            add(Entry(id, src, query, original, pageUrl, since))
        }
    }.distinctBy { it.id }
    val end = array.length() == 0 || if (google) {
        page >= 99 || json.optJSONObject("serpapi_pagination")?.optString("next").isNullOrBlank()
    } else page >= minOf(100, json.getJSONObject("meta").getInt("last_page"))
    return Page(entries, end)
}

class Sources(
    private val vault: AccountAccess,
    private val google: SerpApi = remote("https://serpapi.com/")
) {
    private val wall = remote<Wallhaven>("https://wallhaven.cc/")
    // Manual and scheduled requests share one gate, including the reservation and HTTP call.
    private val gate = Mutex()

    suspend fun wallPage(query: String, page: Int, since: Int): Page {
        val term = wallQuery(query)
        if (term.isEmpty()) return Page(emptyList(), true)
        val json = wall.search(term, page).use { JSONObject(it.string()) }
        return parsePage(WALL, query, page, since, json)
    }

    suspend fun key(value: String) = gate.withLock { vault.setKey(value) }
    suspend fun check() = gate.withLock { verify() }

    private suspend fun verify(): Pair<String, Allowance>? {
        fun stop(reason: String): Nothing? {
            vault.state.value = vault.state.value.copy(quota = null, status = reason)
            return null
        }
        if (!vault.state.value.hasKey) return stop("APIキーを設定してください")
        val key = runCatching { vault.read() }.getOrNull() ?: return stop("APIキーを再設定してください")
        return try {
            val json = google.account(key).use { JSONObject(it.string()) }
            val a = Allowance.verified(json, today()) ?: return stop("無料プランと残数を確認できないため停止中")
            val state = vault.state.value
            val reason = state.meter.reason(a, today(), System.currentTimeMillis())
            vault.state.value = state.copy(quota = a, status = reason ?: "無料プランを確認しました")
            key to a
        } catch (e: Exception) {
            stop(networkMessage(e))
        }
    }

    suspend fun googlePage(
        query: String, page: Int, since: Int, stillEnabled: suspend () -> Boolean
    ): Page? = gate.withLock {
        if (!stillEnabled()) return@withLock null
        val (key, allowance) = verify() ?: return@withLock null
        // The user may have disabled search while the free account check was in flight.
        if (!stillEnabled()) return@withLock null
        val date = today()
        val now = System.currentTimeMillis()
        val meter = vault.state.value.meter
        if (meter.reason(allowance, date, now) != null) return@withLock null
        // Reserve before sending. Even an ambiguous timeout costs one local slot.
        vault.persist(meter.reserve(allowance, date, now))
        val estimate = allowance.copy(left = allowance.left - 1, hourUsed = allowance.hourUsed + 1)
        vault.state.value = vault.state.value.copy(quota = estimate, status = "検索を送信しました（残数は推定）")
        try {
            val json = google.search(key, query, page).use { JSONObject(it.string()) }
            parsePage(GOOGLE, query, page, since, json)
        } catch (e: Exception) {
            if (e is HttpException && e.code() == 429)
                vault.persist(vault.state.value.meter.copy(pauseUntil = now + 3_600_000))
            vault.state.value = vault.state.value.copy(status = networkMessage(e))
            throw e
        }
    }
}
