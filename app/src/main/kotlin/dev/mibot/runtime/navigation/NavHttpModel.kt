package dev.mibot.runtime.navigation

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * NAV-HTTP/1 的纯逻辑模型与解析器（docs/contracts/system-contract.md §16）。
 *
 * 只做两件事：**把设备返回的信封解析成只读快照**、**构造三个 POST 的请求体**。
 * 不发起任何网络请求（那在 [NavHttpClient]），也不引用 Android 类型，所以可以在 JVM 单测里
 * 直接喂字符串复核字段映射与失败码。契约要求“未知就是缺字段或 null，客户端不补 0”：
 * 解析器对缺失/非有限的数值一律返回 null，绝不以 0 冒充真实位姿或路径。
 */

const val NAV_HTTP_VERSION = "NAV-HTTP/1"

/** §12.3 导航相位；未知值落到 [UNKNOWN]，由界面标“未知”而不是猜成 IDLE。 */
enum class NavStatus {
    IDLE, MAPPING, NAVIGATING, BLOCKED, REPLANNING, STUCK, UNKNOWN;

    companion object {
        fun parse(raw: String?): NavStatus = when (raw?.uppercase()) {
            "IDLE" -> IDLE
            "MAPPING" -> MAPPING
            "NAVIGATING" -> NAVIGATING
            "BLOCKED" -> BLOCKED
            "REPLANNING" -> REPLANNING
            "STUCK" -> STUCK
            else -> UNKNOWN
        }
    }
}

/** 世界坐标点（米）。 */
data class WorldPoint(val x: Double, val y: Double)

/** 规划路线上的一个路点（格心世界坐标，米）。 */
data class Waypoint(val x: Double, val y: Double)

/** 位姿（米 / 弧度）。任一分量非有限即整体作废，由调用方保持 null。 */
data class WorldPose(val x: Double, val y: Double, val yaw: Double) {
    val finite: Boolean get() = x.isFinite() && y.isFinite() && yaw.isFinite()
}

/** `/api/nav/state` 的 `map` 块。 */
data class NavMapGeometry(
    val width: Int,
    val height: Int,
    val resolutionM: Double,
    /** 地图原点世界坐标（米）；设备没给就是 null，绝不补 0。 */
    val originXM: Double?,
    val originYM: Double?,
    val observedFraction: Double,
    val revision: Long,
    val boot: Long?,
    val originId: Long?,
)

data class NavFrontier(
    val x: Double,
    val y: Double,
    val cellCount: Int,
    val score: Double,
    /** null = 设备没报告可达性（未知），不是“可达”。 */
    val reachable: Boolean?,
)

data class NavBlockage(
    val status: String,
    /** null = 设备没报告阻塞状态（未知），不是“不阻塞”。 */
    val blocked: Boolean?,
    val nearestRangeM: Double?,
    val halfWindowRad: Double?,
)

data class NavPlanFailure(val code: String, val detail: String, val atMs: Long)

/**
 * 只读导航快照。每个字段都只是设备原样报告的值；缺失保持 null 并渲染成“未知”。
 * 注意 `navigationAuthority` 恒为 false（§16.4）：这里的 `path` 是路线建议，绝不是驾驶许可。
 */
data class NavSnapshot(
    val status: NavStatus,
    val pose: WorldPose?,
    val poseAtMs: Long?,
    val map: NavMapGeometry?,
    val path: List<Waypoint>?,
    val goal: WorldPoint?,
    val frontier: NavFrontier?,
    val frontierReason: String?,
    val blockage: NavBlockage?,
    val recovery: String,
    val lastPlanFailure: NavPlanFailure?,
    /** 设备自报的 `navigationAuthority`；null = 设备没写（合法），true = 违反 §16.4。 */
    val reportedNavigationAuthority: Boolean? = null,
) {
    /** 契约固定字段：本客户端从不把路线当驾驶许可。 */
    val navigationAuthority: Boolean get() = false

    /** 设备把建议冒充运动许可时界面必须提示，而不是静默继续显示“路线仅建议”。 */
    val authorityViolated: Boolean get() = reportedNavigationAuthority == true
}

/**
 * 界面摘要里的 authority 一句（纯函数，JVM 单测直接复核）。
 *
 * 设备真的把 `navigationAuthority` 写成 true 时必须显示出来：静默照抄 false 等于让违规无从察觉。
 * 无论设备怎么写，[NavSnapshot.navigationAuthority] 都仍是 false——这句话只描述设备报告。
 */
fun NavSnapshot.authorityText(): String =
    if (authorityViolated) "设备自报 navigationAuthority=true（违反契约，已忽略）"
    else "navigationAuthority=false（路线仅建议）"

/** 一次导航请求的结果。失败一定带具体展示码，绝不静默吞掉（§16.8）。 */
sealed interface NavOutcome<out T> {
    data class Ok<T>(val value: T) : NavOutcome<T>

    /** [code] 是设备 `result` 令牌，否则 `HTTP_<状态码>` / `TRANSPORT_FAILED` / `BAD_RESPONSE`。 */
    data class Failed(val code: String, val detail: String) : NavOutcome<Nothing>
}

/**
 * `POST /api/lidar/start` 的结果。只表示 FM1828 会话启动请求是否被固件接受；
 * 不产生运动，也不把“排队启动”改写成“已经开始出图”。
 */
sealed interface LidarStartResult {
    /** 固件自己回报的 `result` 令牌，如 `LIDAR_START_QUEUED_HTTP` / `LIDAR_ALREADY_STARTED`。 */
    data class Started(val code: String) : LidarStartResult

    /** [code] 是 HTTP/解析失败码或固件拒绝令牌，[detail] 原样保留设备说明。 */
    data class Failed(val code: String, val detail: String) : LidarStartResult
}

object NavFailureCodes {
    const val TRANSPORT = "TRANSPORT_FAILED"
    const val BAD_RESPONSE = "BAD_RESPONSE"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val HTTP_PREFIX = "HTTP_"
    const val INVALID_MAP = "INVALID_MAP_FILE"
    const val UNSUPPORTED_MAP = "UNSUPPORTED_MAP_VERSION"
    /** 设备不服务此路径（404）。 */
    const val NOT_SERVED = "HTTP_404"
    /** 尚未连接 ESP，没有可用的基址。 */
    const val NOT_CONFIGURED = "NOT_CONFIGURED"
    /** 明文地址不在本机/局域网可信边界内；请求（含请求体）一律不发送。 */
    const val INSECURE_ENDPOINT = "INSECURE_ENDPOINT"
    /** 客户端参数非法，请求没有发出。 */
    const val INVALID_REQUEST = "INVALID_REQUEST"
    /** 读取控制令牌时提供器抛出异常，请求没有发出（不能误报成设备 401）。 */
    const val TOKEN_UNAVAILABLE = "TOKEN_UNAVAILABLE"
    /** LIDAR-MAP/1 结构/字符集非法，整帧拒绝。 */
    const val INVALID_LIDAR_MAP = "INVALID_LIDAR_MAP"

    fun http(code: Int): String = "$HTTP_PREFIX$code"
}

/** §16.6 / §16.7 允许的动作字面量。 */
object NavActions {
    const val EXPLORE_START = "start"
    const val EXPLORE_STOP = "stop"
    const val HOME_REMEMBER = "remember"
    const val HOME_PLAN = "plan"
}

/** 三个 POST 的请求体（顶层字段按 §16.5–§16.7）。 */
object NavRequestBodies {
    fun plan(x: Double, y: Double): String = JsonObject().apply {
        addProperty("x", x)
        addProperty("y", y)
    }.toString()

    fun explore(action: String): String = JsonObject().apply {
        addProperty("action", action)
    }.toString()

    fun home(action: String): String = JsonObject().apply {
        addProperty("action", action)
    }.toString()
}

/** 信封解析器。纯函数；任何结构问题都以 [NavOutcome.Failed] 返回而不是抛异常。 */
object NavJson {

    fun parseEnvelope(text: String): NavOutcome<NavSnapshot> {
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (e: RuntimeException) {
            return NavOutcome.Failed(NavFailureCodes.BAD_RESPONSE, "响应不是 JSON：${e.message}")
        }
        if (root.boolean("ok") != true) {
            val code = root.string("result") ?: root.string("reason") ?: NavFailureCodes.BAD_RESPONSE
            val detail = root.string("detail") ?: root.string("message") ?: "设备拒绝了请求（$code）"
            return NavOutcome.Failed(code, detail)
        }
        val nav = root.obj("nav")
            ?: return NavOutcome.Failed(NavFailureCodes.BAD_RESPONSE, "响应缺少 nav 对象")
        return NavOutcome.Ok(parseSnapshot(nav))
    }

    fun parseSnapshot(nav: JsonObject): NavSnapshot {
        val pose = nav.obj("pose")?.let { o ->
            val x = o.number("x") ?: return@let null
            val y = o.number("y") ?: return@let null
            val yaw = o.number("yaw") ?: return@let null
            WorldPose(x, y, yaw).takeIf { it.finite }
        }
        val geometry = nav.obj("map")?.let { o ->
            val width = o.int("width") ?: return@let null
            val height = o.int("height") ?: return@let null
            val resolution = o.number("resolution") ?: return@let null
            val origin = o.obj("origin")
            NavMapGeometry(
                width = width,
                height = height,
                resolutionM = resolution,
                originXM = origin?.number("x")?.takeIf { it.isFinite() },
                originYM = origin?.number("y")?.takeIf { it.isFinite() },
                observedFraction = o.number("observedFraction")?.takeIf { it.isFinite() } ?: 0.0,
                revision = o.long("revision") ?: 0L,
                boot = o.long("boot"),
                originId = o.long("originId"),
            )
        }
        val path = (nav.get("path") as? JsonArray)?.mapNotNull { e ->
            val item = e as? JsonObject ?: return@mapNotNull null
            val x = item.number("x") ?: return@mapNotNull null
            val y = item.number("y") ?: return@mapNotNull null
            if (x.isFinite() && y.isFinite()) Waypoint(x, y) else null
        }
        val goal = nav.obj("goal")?.let { o ->
            val x = o.number("x") ?: return@let null
            val y = o.number("y") ?: return@let null
            if (x.isFinite() && y.isFinite()) WorldPoint(x, y) else null
        }
        val frontier = nav.obj("frontier")?.let { o ->
            val x = o.number("x") ?: return@let null
            val y = o.number("y") ?: return@let null
            if (!x.isFinite() || !y.isFinite()) return@let null
            NavFrontier(
                x = x,
                y = y,
                cellCount = o.int("cellCount") ?: 0,
                score = o.number("score") ?: 0.0,
                // 没写就是未知：缺 reachable 的“可达”会让规划器把一个没验证过的前沿当目标。
                reachable = o.boolean("reachable"),
            )
        }
        val blockage = nav.obj("blockage")?.let { o ->
            NavBlockage(
                status = o.string("status") ?: "UNKNOWN",
                // 缺 blocked 是未知，不是“不阻塞”。
                blocked = o.boolean("blocked"),
                nearestRangeM = o.number("nearestRangeM"),
                halfWindowRad = o.number("halfWindowRad"),
            )
        }
        val failure = nav.obj("lastPlanFailure")?.let { o ->
            NavPlanFailure(
                code = o.string("code") ?: "UNKNOWN",
                detail = o.string("detail") ?: "",
                atMs = o.long("atMs") ?: 0L,
            )
        }
        return NavSnapshot(
            status = NavStatus.parse(nav.string("status")),
            pose = pose,
            poseAtMs = nav.long("poseAtMs"),
            map = geometry,
            path = path,
            goal = goal,
            frontier = frontier,
            frontierReason = nav.string("frontierReason"),
            blockage = blockage,
            recovery = nav.string("recovery") ?: "UNKNOWN",
            lastPlanFailure = failure,
            // 契约 §16.4 固定 false；设备真写了 true 时记下来供界面报警，但本客户端仍不授予权限。
            reportedNavigationAuthority = nav.boolean("navigationAuthority"),
        )
    }

    // ------------------------------------------------------------------ Gson helpers

    private fun JsonObject.string(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    private fun JsonObject.number(name: String): Double? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asDouble

    private fun JsonObject.int(name: String): Int? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asInt

    private fun JsonObject.long(name: String): Long? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong

    private fun JsonObject.boolean(name: String): Boolean? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean

    private fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject
}
