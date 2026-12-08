package dev.mibot.runtime

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.brain.*
import dev.mibot.runtime.brain.CloudKeyStore
import org.junit.*

/** No semantic request/cloud POST here: test secure one-time settings, lifecycle and sanitized export. */
class CloudConsoleWorkflowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val key = "synthetic-console-private-key"
    @Before fun open() {
        Assume.assumeTrue(android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        Assert.assertFalse("Never overwrite a pre-existing credential", CloudKeyStore(context).configured())
        context.getSharedPreferences("control-center", 0).edit().putBoolean("cameraEnabled", false).putBoolean("consoleOnLaunch", true).commit()
        context.getSharedPreferences("product-brain", 0).edit().putBoolean("enabled", false).commit()
        context.getSharedPreferences("cloud-brain-settings", 0).edit().putString("mode", "LOCAL").commit()
        context.getSharedPreferences("esp-local", 0).edit().putBoolean("autoConnect", false).commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithTag("mibot-nav-intelligence").performClick()
    }
    @After fun close() {
        if (::scenario.isInitialized) {
            scenario.onActivity { it.model.forgetCloudKey() }
            scenario.close()
            context.getSharedPreferences("cloud-brain-settings", 0).edit().clear().commit()
        }
    }
    @Test fun cloudSettingsSurviveBackgroundRecreationWithoutAnyApiCallsOrCredentialExport() {
        compose.onNodeWithTag("cloud-model-gpt-6-luna").performScrollTo().performClick()
        compose.onNodeWithTag("console-cloud-key").performScrollTo().performTextInput(key)
        compose.onNodeWithTag("console-cloud-save").performScrollTo().performClick()
        Assert.assertEquals("", compose.onNodeWithTag("console-cloud-key").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
        scenario.onActivity {
            Assert.assertEquals(BrainMode.AUTO, it.model.brainMode.value)
            Assert.assertEquals("gpt-6-luna", it.model.cloudModel.value)
            Assert.assertTrue(it.model.cloudConfigured.value)
            Assert.assertEquals(0, it.model.cloudCallState.value.calls)
        }
        scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
        scenario.recreate()
        scenario.onActivity {
            Assert.assertEquals(BrainMode.AUTO, it.model.brainMode.value)
            Assert.assertTrue(it.model.cloudConfigured.value)
            val diagnostics = it.model.exportDiagnostics().readText()
            val logs = it.model.exportLogs().readText()
            Assert.assertFalse(diagnostics.contains(key)); Assert.assertFalse(logs.contains(key))
            Assert.assertEquals(0, it.model.cloudCallState.value.calls)
        }
        compose.onNodeWithTag("mibot-nav-drive").performClick()
        compose.onNodeWithContentDescription("紧急停止").assertIsDisplayed().performClick()
    }
    @Test fun explicitCloudModeAndForgetNeverSilentlyChooseMock() {
        scenario.onActivity { Assert.assertTrue(it.model.configureCloud(CloudModels.DEFAULT, key)); it.model.setBrainMode(BrainMode.CLOUD) }
        compose.onNodeWithTag("console-cloud-forget").performScrollTo().performClick()
        scenario.onActivity {
            Assert.assertEquals(BrainMode.CLOUD, it.model.brainMode.value)
            Assert.assertFalse(it.model.cloudConfigured.value)
            Assert.assertTrue(it.model.runtime.router.local is AuxiliaryBrainProvider)
            Assert.assertEquals(0, it.model.cloudCallState.value.calls)
        }
        compose.onNodeWithTag("console-use-mock").performScrollTo().performClick()
        scenario.onActivity { Assert.assertEquals(BrainMode.LOCAL, it.model.brainMode.value); Assert.assertFalse(it.model.localRequested.value) }
    }
}
