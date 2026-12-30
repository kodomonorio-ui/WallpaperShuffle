package jp.shuffle.wall

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.security.KeyStore
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.min

fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

data class Allowance(
    val limit: Int, val left: Int, val renewal: LocalDate, val hourly: Int, val hourUsed: Int
) {
    fun days(date: LocalDate) = ChronoUnit.DAYS.between(date, renewal).toInt()
    fun daily(date: LocalDate, used: Int): Int {
        val days = days(date)
        if (days <= 0 || left <= 0) return 0
        return min(3, (left + used + days - 1) / days)
    }

    companion object {
        // Unknown formats and plan names are unsafe. Never infer a free plan from a balance.
        fun verified(json: JSONObject, date: LocalDate): Allowance? = runCatching {
            fun number(name: String): Int {
                val raw = json.get(name) as Number
                return raw.toInt().also { require(it in 0..1_000_000 && raw.toDouble() == it.toDouble()) }
            }
            require(json.getString("account_status").equals("Active", true))
            require(json.getString("plan_id").lowercase() in setOf("free", "free_plan", "free_trial"))
            require(json.getString("plan_name").lowercase() in setOf("free", "free plan", "free trial", "free trial plan"))
            require(number("plan_monthly_price") == 0)
            val limit = number("searches_per_month")
            val remaining = number("plan_searches_left")
            val renewal = LocalDate.parse(json.getString("plan_renewal_date"))
            require(remaining <= limit && number("total_searches_left") == remaining)
            if (json.has("extra_credits")) require(number("extra_credits") == 0)
            require(renewal.isAfter(date) && !renewal.isAfter(date.plusDays(32)))
            Allowance(limit, remaining, renewal, number("account_rate_limit_per_hour"), number("this_hour_searches"))
        }.getOrNull()
    }
}

data class Meter(
    val date: LocalDate = LocalDate.MIN, val count: Int = 0,
    val next: LocalDate = LocalDate.MIN, val pauseUntil: Long = 0
) {
    fun used(now: LocalDate) = if (date == now) count else 0
    fun reason(a: Allowance, now: LocalDate, millis: Long): String? = when {
        a.days(now) <= 0 -> "更新日を確認できません"
        a.left <= 0 -> "今月の無料枠を使い切りました"
        a.hourUsed >= a.hourly || pauseUntil > millis -> "一時停止中です。時間をおいて再確認します"
        now < date || now < next -> "次回の検索は ${next} 以降です（UTC）"
        used(now) >= a.daily(now, used(now)) -> "本日の検索枠を使い切りました"
        else -> null
    }

    fun reserve(a: Allowance, now: LocalDate, millis: Long): Meter {
        check(reason(a, now, millis) == null)
        val interval = if (a.left < a.days(now)) a.days(now) / a.left else 0
        return Meter(now, used(now) + 1, now.plusDays(interval.toLong()))
    }
}

data class Balance(val hasKey: Boolean, val meter: Meter, val quota: Allowance? = null, val status: String = "")

interface AccountAccess {
    val state: MutableStateFlow<Balance>
    fun setKey(value: String)
    fun read(): String
    fun persist(meter: Meter)
}

class Vault(context: Context) : AccountAccess {
    private val prefs = context.getSharedPreferences("quota", Context.MODE_PRIVATE)
    private val alias = "wallpaper-search"
    private val algorithm = "AES/GCM/NoPadding"
    override val state = MutableStateFlow(Balance(prefs.contains("secret"), Meter(
        LocalDate.parse(prefs.getString("day", LocalDate.MIN.toString())),
        prefs.getInt("spent", 0), LocalDate.parse(prefs.getString("next", LocalDate.MIN.toString())),
        prefs.getLong("pause", 0)
    )))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        ).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    override fun setKey(value: String) {
        val editor = prefs.edit()
        if (value.isBlank()) editor.remove("secret")
        else {
            val cipher = Cipher.getInstance(algorithm).apply { init(Cipher.ENCRYPT_MODE, key()) }
            val bytes = cipher.iv + cipher.doFinal(value.trim().toByteArray())
            editor.putString("secret", Base64.getEncoder().encodeToString(bytes))
        }
        check(editor.commit())
        // Changing or deleting a key must not reset the local daily limit.
        state.value = Balance(value.isNotBlank(), state.value.meter)
    }

    override fun read(): String {
        val bytes = Base64.getDecoder().decode(checkNotNull(prefs.getString("secret", null)))
        val cipher = Cipher.getInstance(algorithm)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    override fun persist(meter: Meter) {
        check(prefs.edit().putString("day", meter.date.toString()).putInt("spent", meter.count)
            .putString("next", meter.next.toString()).putLong("pause", meter.pauseUntil).commit())
        state.value = state.value.copy(meter = meter)
    }
}
