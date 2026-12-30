package jp.shuffle.wall

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.*

val Mint = Color(0xff92ead4)
val Dim = Color(0xffa9b5c5)
val Ember = Color(0xffffa98e)
val Ink = Color(0xff0c1118)
val Panel = Color(0xff161f2a)
val Line = Color(0xff2a3847)
val Corner = RoundedCornerShape(22.dp)

private val palette = darkColorScheme(
    primary = Mint, onPrimary = Color(0xff073832), background = Ink, surface = Panel,
    onSurface = Color(0xfff0f4f9), surfaceContainer = Panel, onSurfaceVariant = Dim,
    secondaryContainer = Color(0xff23433f), onSecondaryContainer = Mint, outline = Line,
    surfaceVariant = Line, error = Ember
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as ShuffleApp
        app.schedule()
        setContent { MaterialTheme(colorScheme = palette) { Root(this, app) } }
    }

    fun applyWallpaper(): Boolean {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(this, ShuffleService::class.java))
        return runCatching { startActivity(intent) }.isSuccess ||
            runCatching { startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) }.isSuccess
    }
}

class Ui(val app: ShuffleApp, val activity: MainActivity, private val scope: CoroutineScope) {
    val store = app.store
    val snacks = SnackbarHostState()
    var detail by mutableStateOf<String?>(null)
    var settings by mutableStateOf(false)
    var pick: () -> Unit = {}

    fun notice(text: String) {
        scope.launch {
            snacks.currentSnackbarData?.dismiss()
            snacks.showSnackbar(text, duration = SnackbarDuration.Short)
        }
    }

    fun action(work: suspend () -> String?) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { work() }?.let { notice(it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("操作を完了できませんでした。設定と空き容量を確認してください") }
        }
    }

    fun search(query: String) = action {
        store.query(query)
        store.ensureCurrent()
        val s = store.settings()
        when {
            s.query.isBlank() -> "自作画像だけを使います"
            !s.googleSearch && !s.wallSearch -> {
                app.enqueuePrefetch()
                "新しい検索はせず、保存済みの候補を使います"
            }
            else -> {
                app.enqueueSearch()
                if (app.unmetered()) "検索を予約しました" else "Wi-Fiなどの接続を待っています"
            }
        }
    }

    fun toggleSearch(src: String, enabled: Boolean) = action {
        store.setSearch(src, enabled)
        val s = store.settings()
        if (s.searches(src) && s.query.isNotBlank()) app.enqueueSearch(src)
        null
    }

    fun toggleRotation(src: String, enabled: Boolean) = action {
        store.setRotation(src, enabled)
        if (enabled && src != LOCAL) app.enqueuePrefetch()
        null
    }

    fun favorite(photo: Photo) = action {
        store.favorite(photo.hash)
        if (!photo.favorite && photo.bytes == 0L) {
            app.enqueuePrefetch()
            "お気に入りに追加しました。元画像は再取得待ちです"
        } else if (photo.favorite) "お気に入りから外しました" else "お気に入りに保存しました"
    }

    fun exclude(hashes: Set<String>, hidden: Boolean = true) = action {
        store.hide(hashes, hidden)
        if (hidden) "${hashes.size}枚をローテーションから除外しました" else "除外を解除しました"
    }
}

@Composable
private fun Root(activity: MainActivity, app: ShuffleApp) {
    val scope = rememberCoroutineScope()
    val ui = remember { Ui(app, activity, scope) }
    val a by ui.store.album.collectAsStateWithLifecycle()
    val balance by ui.store.vault.state.collectAsStateWithLifecycle()
    val targets by app.targets.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var imports by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { result ->
        imports = ArrayList(result.map { it.toString() })
    }
    run {
        ui.pick = { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
    }
    LaunchedEffect(ui.settings) { if (ui.settings) { settings = true; ui.settings = false } }
    val pages = listOf("ホーム", "履歴", "お気に入り", "管理")
    val icons = listOf(Icons.Default.Home, Icons.Default.DateRange, Icons.Default.Favorite, Icons.AutoMirrored.Filled.List)
    val title = if (settings) "設定" else if (tab == 0) "壁紙シャッフル" else pages[tab]
    BackHandler(enabled = settings || tab != 0) { if (settings) settings = false else tab = 0 }
    Scaffold(
        topBar = {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp).height(60.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (settings) IconButton({ settings = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") }
                else if (tab == 0) Image(painterResource(R.drawable.deck), null, Modifier.size(42.dp))
                else Spacer(Modifier.width(8.dp))
                Text(title, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (!settings) IconButton({ settings = true }) { Icon(Icons.Default.Settings, "設定", tint = Dim) }
            }
        },
        bottomBar = {
            if (!settings) NavigationBar(containerColor = Panel, tonalElevation = 0.dp) {
                pages.forEachIndexed { i, title ->
                    NavigationBarItem(selected = i == tab, onClick = { tab = i },
                        icon = { Icon(icons[i], null) },
                        label = { Text(title, fontSize = 11.sp, maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(selectedTextColor = Mint))
                }
            }
        },
        snackbarHost = { SnackbarHost(ui.snacks) }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                when {
                    settings -> Preferences(ui, a, balance, targets)
                    tab == 0 -> Home(ui, a, balance, targets)
                    else -> Gallery(ui, a, tab)
                }
            }
        }
    }
    ui.detail?.let { hash -> a.photos[hash]?.let { Detail(ui, a, it) } }
    imports.firstOrNull()?.let { path ->
        key(path) {
            ImportDialog(ui, Uri.parse(path), imports.size,
                next = { imports = ArrayList(imports.drop(1)) }, cancel = { imports = emptyList() })
        }
    }
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Panel, Corner).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
fun Hint(text: String, color: Color = Dim) = Text(text, fontSize = 13.sp, lineHeight = 20.sp, color = color)

@Composable
fun Toggle(label: String, checked: Boolean, hint: String = "", change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, fontSize = 15.sp)
            if (hint.isNotBlank()) Hint(hint)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
fun SourceControls(ui: Ui, a: Album, src: String, hasKey: Boolean = true) {
    val s = a.settings
    val search = s.searches(src)
    val rotate = s.rotates(src)
    val count = remember(a, src) {
        a.entries.count { it.src == src && it.query == s.query && !it.invalid && a.photos[it.hash]?.hidden != true }
    }
    Toggle("$src の自動検索", search, when {
        !hasKey -> "検索には設定でAPIキーの登録が必要です"
        !search -> "新しい検索は行いません"
        src == GOOGLE -> "約8時間ごと・SerpApi 無料枠限定"
        else -> "約8時間ごと・一般向けの縦長画像"
    }) { enabled ->
        if (enabled && !hasKey) ui.settings = true else ui.toggleSearch(src, enabled)
    }
    Toggle("$src のローテーション", rotate, when {
        !rotate -> "この取得元の壁紙を表示しません"
        !search -> "取得済みの候補だけを使用（${count}件）"
        else -> "現在の検索語の候補 ${count}件"
    }) { ui.toggleRotation(src, it) }
}

@Composable
fun BlockSymbol(color: Color = Ember) {
    Canvas(Modifier.size(22.dp)) {
        drawCircle(color, radius = size.width * .43f, style = Stroke(2.dp.toPx()))
        drawLine(color, Offset(size.width * .2f, size.height * .2f),
            Offset(size.width * .8f, size.height * .8f), 2.dp.toPx())
    }
}

@Composable
fun PhotoButtons(ui: Ui, photo: Photo) {
    IconButton({ ui.favorite(photo) }, Modifier.background(Line, CircleShape)) {
        if (photo.favorite) Icon(Icons.Default.Favorite, "お気に入りから外す", tint = Ember)
        else Icon(Icons.Default.FavoriteBorder, "お気に入りに保存")
    }
    TextButton({ ui.exclude(setOf(photo.hash), !photo.hidden) }) {
        if (!photo.hidden) BlockSymbol()
        Text(if (photo.hidden) "除外を解除" else " 除外", color = if (photo.hidden) Mint else Ember)
    }
}

@Composable
fun ApplyButton(ui: Ui, targets: Int) {
    val status = when (targets) {
        WallpaperManager.FLAG_SYSTEM -> "ホーム画面に適用中"
        WallpaperManager.FLAG_LOCK -> "ロック画面に適用中"
        3 -> "両方の画面に適用中"
        else -> "ライブ壁紙を設定"
    }
    OutlinedButton({
        if (!ui.activity.applyWallpaper()) ui.notice("端末の壁紙設定で「壁紙シャッフル」を選択してください")
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), border = BorderStroke(1.dp, Line)) {
        Text(status)
    }
}

@Composable
private fun Home(ui: Ui, a: Album, balance: Balance, targets: Int) {
    val s = a.settings
    val current = a.current
    val syncing by ui.app.syncing.collectAsStateWithLifecycle()
    var query by rememberSaveable(s.query) { mutableStateOf(s.query) }
    val focus = LocalFocusManager.current
    val search = { focus.clearFocus(); ui.search(query) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().clip(Corner).background(Panel)) {
            Box(Modifier.fillMaxWidth().height(if (current == null) 212.dp else 305.dp)
                .clickable(enabled = current != null) { ui.detail = current?.hash }) {
                if (current == null) {
                    Image(painterResource(R.drawable.landscape), "夕暮れの湖のサンプル",
                        Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    val file = ui.store.images.full(current.hash)
                    AsyncImage(file, null, Modifier.fillMaxSize().blur(25.dp), contentScale = ContentScale.Crop)
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(.36f)))
                    AsyncImage(file, "現在の壁紙を拡大", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                    listOf(Color.Transparent, if (current == null) Ink.copy(.91f) else Color.Transparent),
                    startY = 130f)))
                Text(current?.let { if (it.hash in a.localHashes) LOCAL else it.origin } ?: "サンプル",
                    Modifier.padding(14.dp).background(Ink.copy(.74f), CircleShape)
                        .padding(horizontal = 13.dp, vertical = 6.dp), fontSize = 12.sp, color = Color.White)
                if (current == null) Column(Modifier.align(Alignment.BottomStart).padding(18.dp)) {
                    Text("最初の壁紙を選ぼう", fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Hint("画像を検索するか、スマホの写真を追加できます。", Color.White)
                }
            }
            if (current != null) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Hint("${s.round} 周目", Mint)
                    Hint("${a.done} / ${a.thisRound.size} 枚を表示")
                }
                LinearProgressIndicator(progress = { a.done.toFloat() / a.thisRound.size.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape), trackColor = Line)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    PhotoButtons(ui, current)
                    Spacer(Modifier.weight(1f))
                    Button({ ui.action { if (ui.app.next()) null else "次の壁紙を準備中です。候補を確認してください" } }) {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                        Text(" 次の壁紙")
                    }
                }
            }
        }
        if (current != null && targets != 3) ApplyButton(ui, targets)
        Section("壁紙を探す") {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("例  NARUTO 壁紙 スマホ", fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = if (query.isEmpty()) null else ({ IconButton({ query = "" }) { Icon(Icons.Default.Close,"入力を消去") } }),
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }))
            Button(search, Modifier.fillMaxWidth().height(48.dp),
                enabled = (query.isNotBlank() && syncing.isBlank()) || query.trim() != s.query) {
                Text(when {
                    query.isBlank() && s.query.isNotBlank() -> "自作画像だけに切り替え"
                    !s.wallSearch && !s.googleSearch -> "取得済みの候補を表示"
                    else -> "検索・更新"
                })
            }
            OutlinedButton(ui.pick, Modifier.fillMaxWidth().heightIn(min = 48.dp), border = BorderStroke(1.dp, Line)) {
                Icon(Icons.Default.Add, null)
                Text(" 自作画像を追加")
            }
            if (syncing.isNotBlank()) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(syncing, Mint)
            }
            if (s.message.isNotBlank()) Hint(s.message, Ember)
            if (s.query.isNotBlank() && !ui.app.unmetered()) Hint("Wi-Fiなどの非従量制回線を待っています。")
            val sources = listOf(GOOGLE, WALL).filter { s.searches(it) }
            if (sources.isEmpty()) Hint("自動検索は停止中です。保存済みの検索語で絞り込めます。")
            else Hint("検索先  " + sources.joinToString(" ・ "))
            if (s.wallSearch && s.wallMessage.isNotBlank()) Hint("Wallhaven · ${s.wallMessage}")
            if (s.googleSearch && s.googleMessage.isNotBlank()) Hint("Google · ${s.googleMessage}")
        }
        Section("検索とローテーション") {
            SourceControls(ui, a, GOOGLE, balance.hasKey)
            HorizontalDivider(color = Line)
            SourceControls(ui, a, WALL)
            Hint("自動検索をオフにしても、取得済みの候補から画像を補充できます。検索回数は消費しません。")
        }
        Section("壁紙の切り替え") {
            Toggle("画面を消すたびに変更", s.automatic) { on ->
                ui.action { ui.store.edit { it.copy(automatic = on) }; null }
            }
            HorizontalDivider(color = Line)
            Toggle(LOCAL, s.local, "登録済み ${a.localHashes.size} 枚") { ui.toggleRotation(LOCAL, it) }
            Hint("未表示の保存済み画像 ${a.available.size} 枚  ·  次の周回で追加 ${a.active.size - a.thisRound.size} 枚")
            if (current == null || targets == 3) ApplyButton(ui, targets)
        }
        Spacer(Modifier.height(8.dp))
    }
}
