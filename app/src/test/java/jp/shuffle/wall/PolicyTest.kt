package jp.shuffle.wall

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class PolicyTest {
    private val today = LocalDate.parse("2026-01-01")
    private val free = """{
        "account_status":"Active","plan_id":"free","plan_name":"Free Plan",
        "plan_monthly_price":0.0,"plan_searches_left":250,"searches_per_month":250,
        "plan_renewal_date":"2026-01-31","total_searches_left":250,
        "account_rate_limit_per_hour":50,"this_hour_searches":0
    }"""

    @Test fun verifyBeforeSearch() {
        val a = Allowance.verified(JSONObject(free), today)!!
        assertEquals(250, a.left)
        for (name in JSONObject(free).keys()) {
            val missing = JSONObject(free).also { it.remove(name) }
            assertNull(name, Allowance.verified(missing, today))
        }
        for ((name, value) in mapOf("account_status" to "Closed", "plan_monthly_price" to 0.1,
            "extra_credits" to 1, "total_searches_left" to 260, "plan_name" to "Developer", "plan_id" to "starter", "plan_searches_left" to -1,
            "plan_renewal_date" to "2025-10-10")) {
            assertNull(Allowance.verified(JSONObject(free).put(name, value), today))
        }
        assertNull(Meter().reason(a, today, 0))
        assertNotNull(Meter().reason(a.copy(left = 0), today, 0))
        assertNotNull(Meter().reason(a.copy(hourUsed = 50), today, 0))
        assertNotNull(Meter(pauseUntil = 1000).reason(a, today, 100))
    }

    @Test fun capsAndSpacesRequests() {
        for (limit in listOf(250, 100, 50, 30, 10, 1, 0)) {
            var a = Allowance(limit, limit, today.plusDays(30), 50, 0)
            var meter = Meter()
            val days = mutableListOf<Int>()
            repeat(30) { d ->
                val day = today.plusDays(d.toLong())
                while (meter.reason(a, day, 100) == null) {
                    meter = meter.reserve(a, day, 100)
                    days += d
                    assertTrue(meter.count <= 3)
                    a = a.copy(left = a.left - 1)
                    assertTrue(a.left >= 0)
                }
            }
            assertEquals(minOf(limit, 90), days.size)
            if (limit == 10) assertEquals((0..27 step 3).toList(), days)
        }
    }

    @Test fun everySearchRechecksAndReservesBeforeSending() = runBlocking {
        val memory = object : AccountAccess {
            override val state = MutableStateFlow(Balance(true, Meter()))
            override fun setKey(value: String) = Unit
            override fun read() = "test"
            override fun persist(meter: Meter) { state.value = state.value.copy(meter = meter) }
        }
        val json = JSONObject(free).put("plan_renewal_date", jp.shuffle.wall.today().plusDays(30).toString())
        var checks = 0
        var calls = 0
        val api = object : SerpApi {
            override suspend fun account(key: String) = json.toString().toResponseBody().also { checks++ }
            override suspend fun search(key: String, query: String, page: Int): okhttp3.ResponseBody {
                assertEquals(calls + 1, memory.state.value.meter.count)
                calls++
                return """{"images_results":[{"original":"https://example.org/tall.jpg"}]}""".toResponseBody()
            }
        }
        val client = Sources(memory, api)
        assertNull(client.googlePage("森", 0, 1) { false })
        assertEquals(0, checks)
        // Turn off between account verification and sending the search request.
        assertNull(client.googlePage("森", 0, 1) { checks == 0 })
        assertEquals(1, checks)
        assertEquals(0, memory.state.value.meter.count)
        assertNotNull(client.check())
        assertEquals(0, calls)
        assertEquals(1, client.googlePage("森", 0, 1) { true }!!.items.size)
        json.put("plan_monthly_price", 10)
        assertNull(client.googlePage("森", 1, 1) { true })
        json.put("plan_monthly_price", 0).put("plan_searches_left", 0).put("total_searches_left", 0)
        assertNull(client.googlePage("森", 1, 1) { true })
        json.remove("plan_id")
        assertNull(client.googlePage("森", 1, 1) { true })
        assertEquals(6, checks)
        assertEquals(1, calls)
        assertEquals(1, memory.state.value.meter.count)
    }

    @Test fun usesWholeResultAndValidatesPortrait() {
        assertEquals("NARUTO", wallQuery("NARUTO 壁紙 スマホ"))
        val list = (1..100).joinToString { """{"original":"https://example.org/$it","original_width":9,"original_height":16}""" }
        val json = JSONObject("""{"images_results":[$list,
            {"original":"https://example.org/1"},
            {"original":"https://example.org/square","original_width":1,"original_height":1},
            {"original":"http://example.org/plain"}],"serpapi_pagination":{"next":"page2"}}""")
        val page = parsePage(GOOGLE, "山", 0, 4, json)
        assertEquals(100, page.items.size)
        assertFalse(page.end)
        assertTrue(page.items.all { it.since == 4 })
        assertTrue(parsePage(GOOGLE, "山", 99, 4, json).end)
        val wall = JSONObject("""{"data":[{"purity":"sfw","path":"https://example.org/1"},
            {"purity":"unknown","path":"https://example.org/2"}],"meta":{"last_page":1}}""")
        assertEquals(1, parsePage(WALL, "山", 1, 1, wall).items.size)
    }
}
