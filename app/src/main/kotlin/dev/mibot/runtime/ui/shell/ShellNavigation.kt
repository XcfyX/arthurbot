package dev.mibot.runtime.ui.shell

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.mibot.runtime.ui.design.MiBotThemeMode

enum class ShellModule(
    val label: String,
    val tagKey: String,
) {
    DRIVE("操控", "drive"),
    INTELLIGENCE("智能", "intelligence"),
    CONNECTION("连接", "connection"),
    MAINTENANCE("维护", "maintenance"),
}

enum class MaintenanceSection(
    val label: String,
    val tagKey: String,
) {
    HARDWARE("车体硬件与标定", "hardware"),
    AI_CONFIG("AI 与云端配置", "ai-config"),
    SYSTEM("系统、外观与日志", "system"),
}

@Stable
class ShellNavigator(
    initialModule: ShellModule = ShellModule.DRIVE,
    initialMaintenanceSection: MaintenanceSection = MaintenanceSection.HARDWARE,
) {
    var currentModule: ShellModule by mutableStateOf(initialModule)
        private set

    var maintenanceSection: MaintenanceSection by mutableStateOf(initialMaintenanceSection)
        private set

    fun selectModule(module: ShellModule) {
        currentModule = module
    }

    fun openMaintenance(section: MaintenanceSection) {
        maintenanceSection = section
        currentModule = ShellModule.MAINTENANCE
    }
}

@Composable
fun rememberShellNavigator(): ShellNavigator = remember { ShellNavigator() }

object ShellThemeStore {
    private const val PREF_FILE = "mibot-ui-v1"
    private const val KEY_THEME_MODE = "theme-mode"

    fun read(context: Context): MiBotThemeMode {
        val raw = context.getSharedPreferences(PREF_FILE, 0)
            .getString(KEY_THEME_MODE, MiBotThemeMode.LIGHT.name)
        return runCatching { MiBotThemeMode.valueOf(raw ?: MiBotThemeMode.LIGHT.name) }
            .getOrDefault(MiBotThemeMode.LIGHT)
    }

    fun write(context: Context, mode: MiBotThemeMode) {
        context.getSharedPreferences(PREF_FILE, 0)
            .edit()
            .putString(KEY_THEME_MODE, mode.name)
            .apply()
    }
}
