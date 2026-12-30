package jp.shuffle.wall

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun Preferences(ui: Ui, a: Album, balance: Balance, targets: Int) {
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    fun update(newKey: String? = null) {
        busy = true
        ui.action {
            try {
                if (newKey != null) {
                    ui.store.sources.key(newKey)
                    if (newKey.isBlank()) {
                        ui.store.setSearch(GOOGLE, false)
                        return@action "APIキーを削除しました"
                    }
                }
                if (!ui.app.unmetered()) return@action "Wi-Fi接続時に利用状況を更新してください"
                ui.store.sources.check()
                ui.store.vault.state.value.status
            } finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Section("Google 画像検索") {
            Hint("SerpApi の無料枠限定", Mint)
            Hint("検索語を SerpApi に送信します。検索前に無料プランと残数を確認し、確認できない場合は停止します。自作画像は送信しません。")
            OutlinedTextField(key, { key = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(if (balance.hasKey) "APIキー（登録済み）" else "SerpApi のAPIキー") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation())
            Button({ update(key.trim()); key = "" }, Modifier.fillMaxWidth(), enabled = !busy && key.isNotBlank()) {
                Text("保存して無料プランを確認")
            }
            if (balance.hasKey) {
                SourceControls(ui, a, GOOGLE)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ update() }, enabled = !busy) { Text("利用状況を更新") }
                    TextButton({ update("") }, enabled = !busy) { Text("キーを削除", color = Ember) }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Hint(balance.status.ifBlank { if (balance.hasKey) "未確認" else "キーは端末内で暗号化して保存します。" },
                if (balance.hasKey && balance.quota == null) Ember else Dim)
            balance.quota?.let { q ->
                val used = balance.meter.used(today())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Free", color = Mint)
                    Text("残り ${q.left} / ${q.limit} 回")
                }
                LinearProgressIndicator(progress = { (q.limit - q.left).toFloat() / q.limit.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth(), trackColor = Line)
                Hint("次回更新日  ${q.renewal}\n本日の検索  $used 回  ·  本日の上限 ${maxOf(used, q.daily(today(), used))} 回（UTC）")
            }
            Hint("1日最大3検索。残りが少ないときは間隔を空けます。手動検索も同じ枠を使用します。")
        }
        Section("壁紙と通信") {
            Hint("適用画面で「ホーム画面とロック画面」を選択してください。端末によって選択肢は異なります。")
            ApplyButton(ui, targets)
            Hint("検索と画像の取得は Wi-Fi などの非従量制回線で行います。接続がないときは保存済み画像で続けます。")
            HorizontalDivider(color = Line)
            Text("画像キャッシュ  ${a.cacheSize / 1024 / 1024} / 500 MB")
            Hint("現在の壁紙、自作画像、お気に入り、履歴のサムネイルを残して、一時保存した画像を削除します。")
            OutlinedButton({ clear = true }) { Text("キャッシュを削除") }
        }
        Section("画像の取り扱い") {
            Hint("Wallhaven は一般向け、Google はセーフサーチを有効にしています。検索結果の分類には誤りが含まれる場合があります。画像は利用条件を確認し、個人でお楽しみください。")
        }
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text("キャッシュを削除しますか？") },
        text = { Text("次の壁紙の準備には再ダウンロードが必要になることがあります。") },
        confirmButton = { TextButton({ clear = false; ui.action { ui.store.prune(true); "削除しました" } }) { Text("削除") } },
        dismissButton = { TextButton({ clear = false }) { Text("キャンセル") } })
}
