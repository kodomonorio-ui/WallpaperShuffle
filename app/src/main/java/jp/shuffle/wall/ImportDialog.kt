package jp.shuffle.wall

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun ImportDialog(ui: Ui, uri: Uri, remaining: Int, next: () -> Unit, cancel: () -> Unit) {
    val bounds = ui.activity.windowManager.maximumWindowMetrics.bounds
    val ratio = (minOf(bounds.width(), bounds.height()).toFloat() / maxOf(bounds.width(), bounds.height()))
        .let { if (it >= .95f) 9f / 16f else it }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var crop by remember { mutableStateOf(Crop()) }
    var save by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(uri, save) {
        try {
            val result = withContext(Dispatchers.IO) {
                val bitmap = image ?: ui.store.images.local(uri)
                when {
                    save -> ui.store.import(ui.store.images.cropped(bitmap, crop, ratio))
                    bitmap.height > bitmap.width -> ui.store.import(ui.store.images.encode(bitmap))
                    else -> { image = bitmap; null }
                }
            }
            if (result != null) {
                if (remaining == 1 || result != "自作画像を追加しました") ui.notice(result)
                next()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }

    Dialog(onDismissRequest = cancel) {
        Surface(shape = Corner) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(19.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val bitmap = image
                when {
                    error -> Text("この画像を取り込めませんでした。別の静止画を選んでください。")
                    bitmap == null || save -> {
                        Text("画像を登録中 · 残り $remaining 枚")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    else -> {
                        Text("縦長に切り抜く", style = MaterialTheme.typography.titleLarge)
                        Hint("元の画像はそのまま残ります。")
                        val preview = remember(bitmap) { bitmap.asImageBitmap() }
                        Canvas(Modifier.height(245.dp).aspectRatio(ratio)) {
                            val r = crop.frame(bitmap.width, bitmap.height, ratio)
                            drawImage(preview, srcOffset = IntOffset(r.left, r.top),
                                srcSize = IntSize(r.width(), r.height()),
                                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
                        }
                        Hint("拡大率  ${(crop.zoom * 100).roundToInt()}%")
                        Slider(crop.zoom, { crop = crop.copy(zoom = it) }, valueRange = 1f..4f)
                        Hint("左右の位置")
                        Slider(crop.x, { crop = crop.copy(x = it) })
                        Hint("上下の位置")
                        Slider(crop.y, { crop = crop.copy(y = it) }, enabled = crop.zoom > 1f)
                        Button({ save = true }, Modifier.fillMaxWidth()) { Text("切り抜いて登録") }
                    }
                }
                Row {
                    TextButton(cancel) { Text("取り込みを終了") }
                    if (error || (image != null && !save)) TextButton(next) { Text("スキップ") }
                }
            }
        }
    }
}
