package dev.mibot.runtime

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.core.content.IntentCompat
import java.io.File
import kotlin.system.exitProcess

/**
 * `:restart` 进程的跳板：等旧进程消失后，用主进程传来的启动 Intent 重新拉起 App，然后自毁。
 *
 * 旧进程此时已执行过 [AppProcessRestarter] 的关闭链，这里只做“等它真的退出再拉起”这件事，
 * 避免新旧两个进程同时持有 ESP/相机/前台服务。等不到（15×20ms）也照样拉起，不让重启卡死。
 * 本进程没有自定义 Application，因此这里不写任何“重启中”进程级状态。
 */
class ProcessRestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val next = IntentCompat.getParcelableExtra(intent, EXTRA_NEXT_INTENT, Intent::class.java)
        if (next == null) {
            finishAndRemoveTask()
            return
        }
        val oldPid = intent.getIntExtra(EXTRA_OLD_PID, -1)
        // 20ms 级轮询放在后台线程：既不卡跳板主线程，也不会让旧进程多活过重启窗口。
        Thread {
            waitForOldProcessGone(oldPid)
            runOnUiThread {
                next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                runCatching { startActivity(next) }
                finishAndRemoveTask()
                Process.killProcess(Process.myPid())
                exitProcess(0)
            }
        }.start()
    }

    private fun waitForOldProcessGone(oldPid: Int) {
        if (oldPid <= 0 || oldPid == Process.myPid()) return
        repeat(15) {
            if (!File("/proc/$oldPid").exists()) return
            runCatching { Process.killProcess(oldPid) }
            Thread.sleep(20L)
        }
    }

    companion object {
        const val EXTRA_NEXT_INTENT = "dev.mibot.runtime.extra.NEXT_INTENT"
        const val EXTRA_OLD_PID = "dev.mibot.runtime.extra.OLD_PID"
    }
}
