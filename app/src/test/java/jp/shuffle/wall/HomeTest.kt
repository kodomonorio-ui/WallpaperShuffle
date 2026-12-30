package jp.shuffle.wall

import android.graphics.Bitmap
import android.graphics.Canvas
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ja-rJP-w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun screenshot(name: String) {
        val bitmap = compose.runOnIdle { compose.activity.window.decorView.drawToBitmap() }
        File("build/reports/$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun excludeAndRestoreFromHistoryWithoutOpeningDetails() {
        val app = compose.activity.application as ShuffleApp
        val store = app.store
        val art = checkNotNull(app.getDrawable(R.drawable.landscape))
        val original = runBlocking {
            for (tint in listOf(0, 0x66411C67, 0x66319071)) {
                val bitmap = Bitmap.createBitmap(270, 480, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                art.setBounds(0, 0, bitmap.width, bitmap.height)
                art.draw(canvas)
                canvas.drawColor(tint)
                store.import(store.images.encode(bitmap))
                bitmap.recycle()
            }
            assertTrue(store.advance())
            store.settings().current.also { store.favorite(it) }
        }
        compose.waitUntil(10_000) { store.album.value.history.size == 2 }
        compose.onNodeWithText("履歴").performClick()
        compose.onAllNodesWithText("除外").assertCountEquals(2)[0].performClick()
        compose.waitUntil(10_000) { store.album.value.photos[original]?.hidden == true }
        val excluded = store.album.value
        assertNotEquals(original, excluded.settings.current)
        assertTrue(excluded.photos.getValue(original).favorite)
        assertFalse(excluded.active.any { it.hash == original })
        assertEquals(3, excluded.history.size)
        compose.onNodeWithText("除外中").assertIsDisplayed()
        compose.onNodeWithContentDescription("閉じる").assertDoesNotExist()
        screenshot("history")

        compose.onNodeWithText("複数選択").performClick()
        compose.onNodeWithText("除外済み").assertIsNotEnabled()
        compose.onAllNodesWithText("選択する").assertCountEquals(2)[0].performClick()
        compose.onNodeWithText("選択する").performClick()
        compose.onNodeWithText("2 枚を除外").performClick()
        compose.waitUntil(10_000) { store.album.value.active.isEmpty() }
        compose.onAllNodesWithText("除外を解除").assertCountEquals(3)[1].performClick()
        compose.waitUntil(10_000) { store.album.value.active.singleOrNull()?.hash == original }
        compose.onAllNodesWithText("除外").assertCountEquals(2)[0].assertIsDisplayed()
        compose.onAllNodesWithText("除外を解除").assertCountEquals(2)
    }

    @Test fun independentSourceSwitches() {
        val app = compose.activity.application as ShuffleApp
        val auto = compose.onNodeWithText("Wallhaven の自動検索")
        val rotate = compose.onNodeWithText("Wallhaven のローテーション")
        val google = compose.onNodeWithText("Google のローテーション")
        auto.performScrollTo().assertIsOn().performClick()
        compose.waitUntil(10_000) { !app.store.album.value.settings.wallSearch }
        auto.assertIsOff()
        rotate.performScrollTo().assertIsOn()
        google.performScrollTo().assertIsOn().performClick()
        compose.waitUntil(10_000) { !app.store.album.value.settings.googleRotation }
        google.assertIsOff().performClick()
        compose.waitUntil(10_000) { app.store.album.value.settings.googleRotation }
        compose.onNodeWithText("Google の自動検索").performScrollTo().assertIsOff()
        compose.onNodeWithText("取得済みの候補を表示").assertExists()
        screenshot("sources")
        rotate.performScrollTo().performClick()
        compose.waitUntil(10_000) { !app.store.album.value.settings.wallRotation }
        auto.performScrollTo().performClick()
        compose.waitUntil(10_000) { app.store.album.value.settings.wallSearch }
        auto.assertIsOn()
        rotate.assertIsOff()
    }

    @Test fun homeAndNavigation() {
        compose.onNodeWithText("壁紙シャッフル").assertIsDisplayed()
        compose.onNodeWithText("自作画像を追加", substring = true).assertIsDisplayed()
        screenshot("home")
        compose.onNodeWithContentDescription("設定").performClick()
        compose.onNodeWithText("SerpApi の無料枠限定").assertIsDisplayed()
        compose.onNodeWithContentDescription("戻る").performClick()
        compose.onNodeWithText("履歴").performClick()
        compose.onNodeWithText("表示した壁紙がここに並びます。").assertIsDisplayed()
        compose.onNodeWithText("管理").performClick()
        compose.onNodeWithText("除外中").performClick()
        compose.onNodeWithText("除外中の壁紙はありません。").assertIsDisplayed()
    }
}
