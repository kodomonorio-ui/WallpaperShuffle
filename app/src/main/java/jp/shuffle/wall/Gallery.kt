package jp.shuffle.wall

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage

@Composable
fun Gallery(ui: Ui, a: Album, tab: Int) {
    var hidden by rememberSaveable { mutableStateOf(false) }
    var selection by remember(tab) { mutableStateOf<Set<String>?>(null) }
    BackHandler(enabled = selection != null) { selection = null }
    val sections = remember(a, tab, hidden) {
        when (tab) {
            1 -> a.history.groupBy { it.round }.map { (number, shown) ->
                "$number 周目" to shown.mapNotNull { a.photos[it.hash] }
            }
            else -> listOf("" to a.photos.values.filter {
                if (tab == 2) it.favorite else if (hidden) it.hidden else it.hash in a.localHashes
            }.sortedByDescending { it.touched })
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (tab == 3) Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(!hidden, { hidden = false }, label = { Text("自作画像") })
            FilterChip(hidden, { hidden = true }, label = { Text("除外中") })
            if (!hidden) {
                Spacer(Modifier.weight(1f))
                TextButton(ui.pick) { Icon(Icons.Default.Add, null); Text("追加") }
            }
        }
        if (tab == 1 && sections.isNotEmpty()) Row(Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            val selected = selection
            if (selected == null) {
                Text("除外すると自動表示から外れます", style = MaterialTheme.typography.bodySmall,
                    color = Dim, modifier = Modifier.weight(1f))
                TextButton({ selection = emptySet() }) { Text("複数選択") }
            } else {
                TextButton({ selection = null }) { Text("キャンセル") }
                Button({ ui.exclude(selected); selection = null }, enabled = selected.isNotEmpty()) {
                    Text("${selected.size} 枚を除外")
                }
            }
        }
        if (sections.all { it.second.isEmpty() }) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Hint(when (tab) {
                1 -> "表示した壁紙がここに並びます。"
                2 -> "ハートを押すと、ここに保存されます。"
                else -> if (hidden) "除外中の壁紙はありません。" else "「追加」から自作画像を選べます。"
            })
        } else key(tab, hidden) {
            LazyVerticalGrid(GridCells.Adaptive(98.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 10.dp)) {
                sections.forEach { (title, photos) ->
                    if (title.isNotBlank()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text("$title  ·  ${photos.size} 枚", color = Mint, modifier = Modifier.padding(vertical = 8.dp))
                    }
                    items(photos, key = { "$title-${it.hash}" }) { photo ->
                        val id = photo.hash
                        val selected = selection?.contains(id) == true
                        val selecting = selection != null
                        fun toggleSelection() {
                            val set = selection ?: return
                            if (!photo.hidden) selection = if (selected) set - id else set + id
                        }
                        Column {
                            Thumbnail(ui, photo, selected, enabled = !selecting || !photo.hidden) {
                                if (selecting) toggleSelection() else ui.detail = id
                            }
                            if (tab == 1) {
                                HistoryAction(photo.hidden, selecting, selected) {
                                    if (selecting) toggleSelection()
                                    else ui.exclude(setOf(id), !photo.hidden)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Thumbnail(ui: Ui, photo: Photo, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.fillMaxWidth().aspectRatio(.59f).clip(shape).background(Panel)
        .border(if (selected) 3.dp else 0.dp, if (selected) Mint else Line, shape)
        .clickable(enabled = enabled, onClick = onClick)) {
        AsyncImage(ui.store.images.thumb(photo.hash), "壁紙 · ${photo.origin}", Modifier.fillMaxSize(),
            alpha = if (photo.hidden) .5f else 1f, contentScale = ContentScale.Crop)
        if (selected || photo.hidden || photo.favorite) {
            Box(Modifier.align(Alignment.TopEnd).padding(7.dp)
                .background(Ink.copy(.85f), CircleShape).padding(horizontal = 8.dp, vertical = 5.dp)) {
                when {
                    selected -> Icon(Icons.Default.Check, "選択中", Modifier.size(20.dp), tint = Mint)
                    photo.hidden -> Hint("除外中", Ember)
                    else -> Icon(Icons.Default.Favorite, "お気に入り", Modifier.size(19.dp), tint = Ember)
                }
            }
        }
    }
}

@Composable
private fun HistoryAction(hidden: Boolean, selecting: Boolean, selected: Boolean, onClick: () -> Unit) {
    val disabled = selecting && hidden
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
        .clickable(enabled = !disabled, role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        when {
            disabled -> Hint("除外済み")
            selecting -> Hint(if (selected) "選択を解除" else "選択する", Mint)
            hidden -> Hint("除外を解除", Mint)
            else -> {
                BlockSymbol()
                Hint("除外", Ember)
            }
        }
    }
}

@Composable
fun Detail(ui: Ui, a: Album, photo: Photo) {
    var confirm by remember { mutableStateOf(false) }
    val hash = photo.hash
    val source = a.entries.firstOrNull { it.hash == hash && it.pageUrl.isNotBlank() }
    Dialog(onDismissRequest = { ui.detail = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Ink).safeDrawingPadding().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ ui.detail = null }) { Icon(Icons.Default.Close, "閉じる") }
                Hint(if (hash in a.localHashes) LOCAL else photo.origin)
                Spacer(Modifier.weight(1f))
                if (source != null) TextButton({
                    runCatching { ui.activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(source.pageUrl))) }
                }) { Text("掲載元") }
            }
            AsyncImage(ui.store.images.display(hash), "壁紙", Modifier.fillMaxWidth().weight(1f),
                contentScale = ContentScale.Fit)
            if (photo.bytes == 0L) Hint("サムネイルのみ保存されています。")
            Row(verticalAlignment = Alignment.CenterVertically) {
                PhotoButtons(ui, photo)
                if (hash in a.localHashes) TextButton({ confirm = true }) { Text("登録解除") }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("自作画像の登録を解除しますか？") },
        text = { Text("スマホの元画像は削除されません。") },
        confirmButton = { TextButton({
            ui.detail = null
            ui.action { ui.store.removeLocal(hash); "登録を解除しました" }
        }) { Text("登録解除") } },
        dismissButton = { TextButton({ confirm = false }) { Text("キャンセル") } })
}
