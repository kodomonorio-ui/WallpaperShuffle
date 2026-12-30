package jp.shuffle.wall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.max

/** Called only on main, shared by the lock and home engines. */
class ScreenCycle(private val state: SharedPreferences) {
    fun off(enabled: Boolean) { state.edit().putBoolean("next", enabled).apply() }
    fun claim(interactive: Boolean): Boolean {
        if (!interactive || !state.getBoolean("next", false)) return false
        state.edit().putBoolean("next", false).apply()
        return true
    }
}

class ShuffleService : WallpaperService() {
    private val app get() = application as ShuffleApp
    private val engines = mutableSetOf<Frame>()
    private val cycle by lazy { ScreenCycle(getSharedPreferences("display", MODE_PRIVATE)) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val main = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (engines.isEmpty()) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> cycle.off(app.store.album.value.settings.automatic)
                Intent.ACTION_SCREEN_ON -> consume()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }, RECEIVER_NOT_EXPORTED)
    }

    // Lifecycle callbacks and the receiver run on main. Claim one pending change
    // before launching I/O so lock, home and repeated visibility callbacks agree.
    private fun consume() {
        if (engines.isEmpty() || !cycle.claim(power.isInteractive)) return
        app.scope.launch { runCatching { app.next(automatic = true) } }
    }

    private fun targets() {
        app.targets.value = engines.fold(0) { flags, frame -> flags or frame.wallpaperFlags }
    }

    override fun onDestroy() {
        unregisterReceiver(screen)
        main.cancel()
        app.targets.value = 0
        super.onDestroy()
    }

    override fun onCreateEngine(): Engine = Frame()

    inner class Frame : Engine() {
        private var image: Bitmap? = null
        private var observation: Job? = null
        private var valid = false
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setOffsetNotificationsEnabled(false)
            if (!isPreview) {
                engines += this
                targets()
            }
            observation = main.launch {
                app.store.album.map { it.settings.current }.distinctUntilChanged().collect { id ->
                    val decoded = if (id.isEmpty()) null else withContext(Dispatchers.IO) {
                        app.store.images.read(id)
                    }
                    image?.recycle()
                    image = decoded
                    if (isVisible) render()
                }
            }
        }

        override fun onWallpaperFlagsChanged(which: Int) { targets() }
        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) {
                if (!isPreview) consume()
                render()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            valid = true
            render()
        }

        override fun onSurfaceRedrawNeeded(holder: SurfaceHolder) { render() }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) { valid = false }

        private fun render() {
            if (!valid || !surfaceHolder.surface.isValid) return
            val canvas = runCatching { surfaceHolder.lockCanvas() }.getOrNull() ?: return
            try {
                val bitmap = image
                if (bitmap == null) {
                    val art = getDrawable(R.drawable.landscape) ?: return
                    art.setBounds(0, 0, canvas.width, canvas.height)
                    art.draw(canvas)
                } else {
                    val scale = max(canvas.width.toFloat() / bitmap.width, canvas.height.toFloat() / bitmap.height)
                    canvas.translate((canvas.width - scale * bitmap.width) / 2f,
                        (canvas.height - scale * bitmap.height) / 2f)
                    canvas.scale(scale, scale)
                    canvas.drawBitmap(bitmap, 0f, 0f, paint)
                }
            } finally {
                surfaceHolder.unlockCanvasAndPost(canvas)
            }
        }

        override fun onDestroy() {
            observation?.cancel()
            engines.remove(this)
            targets()
            image?.recycle()
            image = null
            super.onDestroy()
        }
    }
}
