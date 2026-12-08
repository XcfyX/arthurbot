package dev.mibot.runtime.esp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guard for the Wi-Fi auto-connect preference.
 *
 * B3 (#549 裁定「删除这个按钮」)：UI 上的「断开」按钮已移除，[EspWifiClient.disconnect] 的默认值
 * 由 `preservePreference = false` 改为 `true` —— 断开只结束当前会话，不再静默擦除 `autoConnect`。
 * 唯一允许清除持久化授权的是 `forgetConnection()`（显式解绑/忘掉连接）。
 * Internal lifecycle paths (body transport teardown, update/health prepare) must keep passing
 * `preservePreference = true` explicitly so the intent stays readable at the call site.
 *
 * The real classes need an Android Context, so this guard pins the call sites at source level.
 */
class WifiAutoConnectPersistenceTest {

    @Test
    fun bodyTransportTeardownKeepsAutoConnectPreference() {
        val source = sourceWithoutComments(sourceFile("esp/EspWifiBodyTransport.kt").readText())
        val disconnectLine = source.lineSequence().firstOrNull { it.contains("override fun disconnect()") }
            ?: throw AssertionError("EspWifiBodyTransport 里找不到 override fun disconnect()")
        assertTrue(
            "Body 传输层断开属于内部生命周期，不得擦除 autoConnect：$disconnectLine",
            disconnectLine.contains("preservePreference = true"),
        )
    }

    @Test
    fun updateHealthPrepareKeepsAutoConnectPreference() {
        val source = sourceWithoutComments(sourceFile("update/UpdateHealthProvider.kt").readText())
        val callSites = source.lines().filter { it.contains("esp?.disconnect(") }
        assertTrue("UpdateHealthProvider 里找不到 esp?.disconnect( 调用", callSites.isNotEmpty())
        callSites.forEach { line ->
            assertTrue(
                "更新/停机钩子不得擦除 autoConnect：$line",
                line.contains("preservePreference = true"),
            )
        }
    }

    @Test
    fun clientDefaultPreservesAutoConnectAndOnlyForgetClearsIt() {
        val source = sourceWithoutComments(sourceFile("esp/EspWifiClient.kt").readText())
        val signature = source.lineSequence().firstOrNull { it.contains("fun disconnect(preservePreference") }
            ?: throw AssertionError("EspWifiClient 里找不到 disconnect(preservePreference …) 签名")
        assertTrue(
            "B3（#549 裁定）：无参 disconnect() 只断当前会话，不得擦除 autoConnect：$signature",
            signature.contains("preservePreference: Boolean = true"),
        )
        // forgetConnection() 是唯一的持久化清除路径：它必须先断开，再把 autoConnect 置 false。
        val forgetBody = source.substringAfter("fun forgetConnection()", "").take(400)
        assertTrue("找不到 forgetConnection() 的实现", forgetBody.isNotBlank())
        assertTrue(
            "forgetConnection() 必须显式把 autoConnect 置回 false：$forgetBody",
            forgetBody.contains("\"autoConnect\", false"),
        )
    }

    /** Gradle 单元测试的工作目录是模块目录（:app → app/）；也兼容从仓库根目录运行。 */
    private fun sourceFile(relative: String): File {
        val candidates = listOf(
            File("src/main/kotlin/dev/mibot/runtime/$relative"),
            File("app/src/main/kotlin/dev/mibot/runtime/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("找不到 $relative，已尝试：${candidates.map { it.absolutePath }}")
    }

    private fun sourceWithoutComments(source: String): String =
        source.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lineSequence()
            .joinToString("\n") { it.substringBefore("//") }
}
