package dev.mibot.core.personality

/**
 * 微信远程「宿舍替身」快捷指令解析器：
 * 让主人在外面直接通过微信 ClawBot 毫秒级遥控与管理阿瑟：
 * - `/look [back|both]`（拍照看宿舍）
 * - `/who`（环视并比对参考照看谁在宿舍）
 * - `/find <物品>`（查地图标点 + 朝向拍照确认）
 * - `/patrol`（立刻多点巡检宿舍并发图文报告）
 * - `/status`（综合状态）
 * - `/say <内容>`（在宿舍开口喊话，`/say!` 忽略勿扰）
 * - `/sentry on|off`（开关看门哨兵）
 * - `/messages`（查看舍友留言）
 * - `/people`（查看已建档舍友及声纹/人脸状态）
 * - `/faces`（查看自创表情与小剧场）
 * - `/rules`（查看主人硬规矩）
 * - `/play <名称>`（远程点播小剧场或表情表演）
 * - `/help`（指令菜单）
 */
sealed interface WechatRemoteCommand {
    data class Look(val camera: CameraChoice = CameraChoice.FRONT) : WechatRemoteCommand
    data object Who : WechatRemoteCommand
    data class FindObject(val query: String) : WechatRemoteCommand
    data object Patrol : WechatRemoteCommand
    data object Status : WechatRemoteCommand
    data class SayAloud(val text: String, val urgent: Boolean = false) : WechatRemoteCommand
    data class SetSentry(val enabled: Boolean) : WechatRemoteCommand
    data object ListMessages : WechatRemoteCommand
    data object ListPeople : WechatRemoteCommand
    data object ListFaces : WechatRemoteCommand
    data object ListRules : WechatRemoteCommand
    data class PlayShow(val query: String) : WechatRemoteCommand
    data object Help : WechatRemoteCommand
}

object WechatCommandRouter {

    fun parse(rawText: String?): WechatRemoteCommand? {
        val text = rawText?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val lower = text.lowercase()
        val isSlash = lower.startsWith("/") || lower.startsWith("／")
        if (!isSlash) return null
        val normalized = text.drop(1).trim()
        val normLower = normalized.lowercase()

        return when {
            normLower == "help" || normLower == "菜单" || normLower == "指令" -> WechatRemoteCommand.Help
            normLower == "look" || normLower == "拍照" || normLower == "看一眼" -> WechatRemoteCommand.Look(CameraChoice.FRONT)
            normLower == "look back" || normLower == "look rear" || normLower == "后拍" -> WechatRemoteCommand.Look(CameraChoice.BACK)
            normLower == "look both" || normLower == "双拍" -> WechatRemoteCommand.Look(CameraChoice.BOTH)
            normLower == "who" || normLower == "谁在" || normLower == "宿舍有谁" -> WechatRemoteCommand.Who
            normLower == "patrol" || normLower == "巡检" -> WechatRemoteCommand.Patrol
            normLower == "status" || normLower == "状态" -> WechatRemoteCommand.Status
            normLower == "messages" || normLower == "msg" || normLower == "留言" -> WechatRemoteCommand.ListMessages
            normLower == "people" || normLower == "舍友" || normLower == "认人" -> WechatRemoteCommand.ListPeople
            normLower == "faces" || normLower == "表情" || normLower == "小剧场" -> WechatRemoteCommand.ListFaces
            normLower == "rules" || normLower == "规矩" -> WechatRemoteCommand.ListRules
            normLower.startsWith("find ") || normLower.startsWith("找 ") -> {
                val q = normalized.substringAfter(" ").trim()
                if (q.isNotBlank()) WechatRemoteCommand.FindObject(q.take(32)) else WechatRemoteCommand.Help
            }
            normLower.startsWith("play ") || normLower.startsWith("表演 ") -> {
                val q = normalized.substringAfter(" ").trim()
                if (q.isNotBlank()) WechatRemoteCommand.PlayShow(q.take(32)) else WechatRemoteCommand.ListFaces
            }
            normLower.startsWith("say! ") || normLower.startsWith("喊! ") -> {
                val content = normalized.substringAfter(" ").trim()
                if (content.isNotBlank()) WechatRemoteCommand.SayAloud(content.take(180), urgent = true) else WechatRemoteCommand.Help
            }
            normLower.startsWith("say ") || normLower.startsWith("喊 ") -> {
                val content = normalized.substringAfter(" ").trim()
                if (content.isNotBlank()) WechatRemoteCommand.SayAloud(content.take(180), urgent = false) else WechatRemoteCommand.Help
            }
            normLower.startsWith("sentry") || normLower.startsWith("看门") -> {
                val arg = normLower.substringAfter(" ", "").trim()
                val enable = arg !in setOf("off", "0", "false", "关", "关闭", "撤防")
                WechatRemoteCommand.SetSentry(enable)
            }
            else -> null
        }
    }

    fun helpMenu(): String = buildString {
        appendLine("🤖 阿瑟微信远程替身指令：")
        appendLine("• /look [back|both] — 立刻拍宿舍现场照回传")
        appendLine("• /who — 拍照比对舍友参考照，看谁在宿舍")
        appendLine("• /find 物品名 — 查地图标点并转头拍实景回传")
        appendLine("• /patrol — 立刻多点巡检宿舍并发报告")
        appendLine("• /status — 查电量/底盘/地图/看门/留言状态")
        appendLine("• /say 话语 — 让阿瑟立刻在宿舍喊话（/say! 强制发声）")
        appendLine("• /sentry on|off — 一键开关看门哨兵")
        appendLine("• /messages — 查看舍友留言")
        appendLine("• /people | /faces | /rules — 查看舍友档案/表情/硬规矩")
        append("• /play 剧场名 — 远程让阿瑟在宿舍表演小剧场")
    }
}
