package dev.mibot.runtime.config

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 设置的持久化接口：由 App 实现（SharedPreferences + AndroidKeyStore），单测直接替换成内存实现，
 * 因此"保存 → 立刻可读"这条语义不需要真机也能验证。
 */
interface ConfigStore {
    fun read(): SettingsSnapshot
    fun write(snapshot: SettingsSnapshot, keys: Set<String>)
    /** 秘密字段指纹：null 表示没有值；只返回脱敏串，绝不解密给页面。 */
    fun secretFingerprint(key: String): String?
    /** 写入秘密字段；[value] 为空表示保留原值（不覆盖）。返回是否真的写入。 */
    fun writeSecret(key: String, value: String): Boolean
    fun forgetSecret(key: String): Boolean
}

/**
 * 配置写入的唯一路径：持久化 + 运行时热更新 + 状态流同步。
 *
 * 每一笔写入都按「先落盘、再热更新、最后推状态」的顺序执行，因此页面拿到的
 * `readConfig()` 永远等于刚刚提交的值（不需要重启 App，也没有中间态）。
 * 云台的 `gimbal/recenter`、`gimbal/zero` 也走这里，保证网页按钮与手机上按同一套判断。
 */
class ConfigState(
    private val store: ConfigStore,
    /** 持久化之后的运行时副作用（重建 provider、切换模式、推送云台限位等）。 */
    private val applyRuntime: (SettingsSnapshot, Set<String>) -> Unit = { _, _ -> },
    /** 提供给 `gimbal.recenter` / `gimbal.zero` 的实现；云台不可用时应返回失败结果而不是抛。 */
    private val recenterGimbal: () -> dev.mibot.host.remoteconfig.GimbalJson = {
        dev.mibot.host.remoteconfig.GimbalJson(false, 0.0, "云台不可用")
    },
    private val zeroGimbal: () -> dev.mibot.host.remoteconfig.GimbalJson = {
        dev.mibot.host.remoteconfig.GimbalJson(false, 0.0, "云台不可用")
    },
    /** 当前估算角，用于 `readConfig()` 的只读字段。 */
    private val yawDeg: () -> Double = { 0.0 },
    private val log: (String) -> Unit = {},
) {
    private val mutableState = MutableStateFlow(store.read())
    /** 响应式配置快照流，供 UI 订阅并在设置写入、密钥变更或刷新后即时重组。 */
    val state: StateFlow<SettingsSnapshot> = mutableState.asStateFlow()

    fun snapshot(): SettingsSnapshot = mutableState.value

    private fun safeYawDeg(): Double = runCatching { yawDeg() }.getOrDefault(0.0)

    private fun readFreshLocked(): SettingsSnapshot =
        store.read().copy(gimbalYawDeg = safeYawDeg())

    /** 回读持久层并结合实时估算角刷新一次快照，与 apply/forgetSecret 同锁防竞态。 */
    @Synchronized
    fun refresh(): SettingsSnapshot {
        val fresh = readFreshLocked()
        mutableState.value = fresh
        return fresh
    }

    /**
     * 应用一批更新：每个键独立校验，部分成功也按成功项落盘。
     * 持久化或运行时热更新抛异常时会写入 [SettingsCatalog.ApplyResult.errors]，不再假报 ok。
     *
     * @return 变更键列表与错误文案；调用方（HTTP 层）按 `ok = errors.isEmpty()` 输出。
     */
    @Synchronized
    fun apply(updates: Map<String, String>): SettingsCatalog.ApplyResult {
        var current = store.read().copy(gimbalYawDeg = 0.0)
        val changed = mutableListOf<String>()
        val errors = mutableListOf<String>()

        val secrets = updates.filterKeys { it in SettingsCatalog.SECRET_KEYS }
        for ((key, value) in secrets) {
            if (value.isBlank()) continue // 空值保留原值，不算变更
            val written = runCatching { store.writeSecret(key, value) }.getOrDefault(false)
            if (written) changed += key else errors += "$key：密钥格式非法或安全存储不可用"
        }

        val normal = updates.filterKeys { it !in SettingsCatalog.SECRET_KEYS }
        if (normal.isNotEmpty()) {
            val result = SettingsCatalog.apply(current, normal)
            current = result.snapshot
            changed += result.changed
            errors += result.errors
        }

        if (changed.isNotEmpty()) {
            val writeFailure = runCatching { store.write(current, changed.toSet()) }.exceptionOrNull()
            val persisted = readFreshLocked() // 回读而不是信任内存：磁盘写入失败时页面看到的仍是真值
            mutableState.value = persisted
            if (writeFailure != null) {
                errors += "持久化写入失败：${writeFailure.javaClass.simpleName}"
                log("store write failed: ${writeFailure.javaClass.simpleName}")
            } else {
                runCatching { applyRuntime(persisted, changed.toSet()) }.onFailure {
                    errors += "运行时热更新失败：${it.javaClass.simpleName}"
                    log("runtime apply failed: ${it.javaClass.simpleName}")
                }
                log("settings changed: ${changed.joinToString(",")}")
            }
        }
        return SettingsCatalog.ApplyResult(mutableState.value, changed, errors)
    }

    /** 经由配置中心单一写路径删除受管秘密字段，同步回读快照流并触发运行时热更新。 */
    @Synchronized
    fun forgetSecret(key: String): SettingsCatalog.ApplyResult {
        val changed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        if (key !in SettingsCatalog.SECRET_KEYS) {
            errors += "$key：不是受管理的秘密字段"
            return SettingsCatalog.ApplyResult(mutableState.value, changed, errors)
        }
        val forgotten = runCatching { store.forgetSecret(key) }.getOrDefault(false)
        if (!forgotten) {
            errors += "$key：删除密钥失败"
            return SettingsCatalog.ApplyResult(mutableState.value, changed, errors)
        }
        changed += key
        val persisted = readFreshLocked()
        mutableState.value = persisted
        runCatching { applyRuntime(persisted, setOf(key)) }.onFailure {
            errors += "运行时热更新失败：${it.javaClass.simpleName}"
            log("runtime apply failed: ${it.javaClass.simpleName}")
        }
        log("secret forgotten: $key")
        return SettingsCatalog.ApplyResult(persisted, changed, errors)
    }

    fun recenter(): dev.mibot.host.remoteconfig.GimbalJson =
        runCatching { recenterGimbal() }
            .getOrElse { dev.mibot.host.remoteconfig.GimbalJson(false, safeYawDeg(), "云台不可用：${it.javaClass.simpleName}") }

    fun zero(): dev.mibot.host.remoteconfig.GimbalJson =
        runCatching { zeroGimbal() }
            .getOrElse { dev.mibot.host.remoteconfig.GimbalJson(false, safeYawDeg(), "云台不可用：${it.javaClass.simpleName}") }
}
