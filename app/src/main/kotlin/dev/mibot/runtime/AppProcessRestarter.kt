package dev.mibot.runtime

import android.content.Context
import android.content.Intent
import android.os.Process
import kotlin.system.exitProcess

/**
 * 整进程重启：先落盘（调用方已完成），再关闭运行资源、停掉前台服务，最后经 `:restart` 跳板
 * 重新拉起主 Activity 并杀掉当前进程。
 *
 * 本体偏好在进程构造期绑定，写盘后不重启不会生效；这里的每一步都失败可见：
 * - 取不到本应用的启动 Intent（包管理器异常）→ 直接返回 false，什么都不动；
 * - 跳板 Activity 拉不起来 → 返回 false（此时资源已关闭，界面按“手动完全关闭应用”文案提示）。
 */
object AppProcessRestarter {
    @Suppress("UNREACHABLE_CODE")
    fun restart(context: Context, beforeStopAndKill: () -> Unit): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        // 启动 Intent 必须真的能解析到本应用入口，否则重启只会静默失败。
        if (launch.resolveActivity(context.packageManager) == null) return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        // ViewModel 的资源关闭是幂等的；先执行它，前台服务随后销毁触发的 onCleared 是空操作。
        runCatching { beforeStopAndKill() }
        // 显式 stopService 清掉 START_STICKY 标记，系统不会在我们杀进程后再拉起旧服务。
        runCatching { context.stopService(Intent(context, RobotRuntimeService::class.java)) }

        val jump = Intent(context, ProcessRestartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ProcessRestartActivity.EXTRA_NEXT_INTENT, launch)
            .putExtra(ProcessRestartActivity.EXTRA_OLD_PID, Process.myPid())
        if (runCatching { context.startActivity(jump) }.isFailure) return false

        Process.killProcess(Process.myPid())
        exitProcess(0)
        // 进程已退出，这里不可达；保留返回值只为让调用方看到“已发起”的语义。
        return true
    }
}
