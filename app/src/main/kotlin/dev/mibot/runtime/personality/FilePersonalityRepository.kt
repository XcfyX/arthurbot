package dev.mibot.runtime.personality

import dev.mibot.core.personality.DynamicSkillEngine
import dev.mibot.core.personality.PersonalityStore
import java.io.File

/**
 * 本地持久化存储：把演化性格档案、长期记忆、自创技能库与能力愿望单
 * 原子落盘到 App 私有目录，确保重启与断网后全部保留。
 */
class FilePersonalityRepository(private val rootDir: File) {
    private val personalityFile = File(rootDir, "personality_state.json")
    private val skillsFile = File(rootDir, "dynamic_skills.json")

    fun loadInto(personalityStore: PersonalityStore, skillEngine: DynamicSkillEngine) {
        if (personalityFile.isFile) {
            runCatching { personalityFile.readText(Charsets.UTF_8) }
                .getOrNull()
                ?.let { personalityStore.loadFromJson(it) }
        }
        if (skillsFile.isFile) {
            runCatching { skillsFile.readText(Charsets.UTF_8) }
                .getOrNull()
                ?.let { skillEngine.loadFromJson(it) }
        }
    }

    fun save(personalityStore: PersonalityStore, skillEngine: DynamicSkillEngine) {
        if (!rootDir.exists()) rootDir.mkdirs()
        atomicWrite(personalityFile, personalityStore.toJson())
        atomicWrite(skillsFile, skillEngine.toJson())
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
