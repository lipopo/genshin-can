package com.teyvat.companion

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUiRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun navigatesTabsAndAddsUidAndOpensSaltSettings() {
        // 1. Verify initial Gacha screen and bottom tabs
        composeRule.onNodeWithText("抽卡记录分析").assertIsDisplayed()
        composeRule.onNodeWithText("抽卡").assertIsDisplayed()
        composeRule.onNodeWithText("角色").assertIsDisplayed()
        composeRule.onNodeWithText("深渊").assertIsDisplayed()
        composeRule.onNodeWithText("我的").assertIsDisplayed()

        // 2. Open and close Paste URL dialog
        composeRule.onNodeWithText("粘贴链接").performClick()
        composeRule.onNodeWithText("粘贴抽卡记录链接").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.waitForIdle()

        // 3. Navigate to Character tab
        composeRule.onNodeWithText("角色").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("刷新展柜").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText("角色与武器", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("同步全角色").assertIsDisplayed()

        // 4. Navigate to Abyss tab
        composeRule.onNodeWithText("深渊").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("深境螺旋配队归档").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("深境螺旋配队归档").assertIsDisplayed()

        // 5. Navigate to Account tab
        composeRule.onNodeWithText("我的").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("账号与工具").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("账号与工具").assertIsDisplayed()
        composeRule.onNodeWithText("米游社扫码登录 (推荐 · 支持一键抽卡)").assertIsDisplayed()

        // 6. Test DS salt settings dialog before adding UID (avoids snackbar overlap)
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("DS 盐值设置"))
        composeRule.onNodeWithText("DS 盐值设置").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("米游社版本与 DS 盐值").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("米游社版本与 DS 盐值").assertIsDisplayed()
        composeRule.onNodeWithText("2.71.1").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.waitForIdle()

        // 7. Open and close Shizuku Automation Center dialog before adding UID (avoids snackbar overlap)
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("打开自动化中枢"))
        composeRule.onNodeWithText("打开自动化中枢").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Shizuku 运行状态").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Shizuku 运行状态").assertIsDisplayed()
        composeRule.onAllNodes(hasScrollAction())[1].performScrollToNode(hasText("目标原神客户端"))
        composeRule.onNodeWithText("目标原神客户端").assertIsDisplayed()
        composeRule.onNode(androidx.compose.ui.test.hasContentDescription("关闭")).performClick()
        composeRule.waitForIdle()

        // 8. Scroll back to 仅添 UID, add UID-only account via dialog, and verify Room persistence + DailyNoteCard
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("仅添 UID"))
        composeRule.onNodeWithText("仅添 UID").performClick()
        composeRule.onNodeWithText("原神 UID").performTextInput("100000001")
        composeRule.onNodeWithText("添加").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("UID 100000001", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("UID 100000001", substring = true))
        composeRule.onAllNodesWithText("UID 100000001", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("实时便笺 / 树脂"))
        composeRule.onNodeWithText("实时便笺 / 树脂").assertIsDisplayed()
    }
}
