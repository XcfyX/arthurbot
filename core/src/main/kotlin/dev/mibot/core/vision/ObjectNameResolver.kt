package dev.mibot.core.vision

/**
 * Resolves a user's object name — usually Chinese — to the English class names the detector emits.
 *
 * ## Why this is needed
 *
 * The detector is COCO-trained and reports English labels: `chair`, `dining table`, `bottle`. A user
 * asks for 椅子. A plain substring comparison therefore *always* fails for Chinese input, and the
 * system answers "not found" — which is not merely unhelpful, it is **wrong**: it reports a search
 * that never had a chance of succeeding as though it had looked and come up empty.
 *
 * ## The three outcomes that must stay distinct
 *
 * 1. **Resolved** — we know which classes the user means; a search is meaningful.
 * 2. **Unsupported** — the class cannot be detected by this model at all (e.g. 手机, 钥匙). The honest
 *    answer is "I have no way to see that", *not* "I looked and it is not there". These are different
 *    statements and only one of them is true.
 * 3. **Unknown** — the name is not in our vocabulary and not recognisably English either. Also
 *    reported as a capability limit rather than as an absence.
 *
 * Collapsing 2 or 3 into "not found" is exactly the failure this file exists to prevent.
 */

/** What a user's object query resolved to. */
sealed interface ObjectQuery {
    /** The query maps to detector classes; a search is meaningful. */
    data class Resolved(val query: String, val classes: Set<String>, val matchedAlias: String) : ObjectQuery

    /**
     * The detector cannot report this class, so a search is impossible.
     *
     * [knownToModel] is true when the term names a real-world object the user might reasonably expect
     * us to see, which makes the limitation worth stating plainly rather than glossing over.
     */
    data class Unsupported(val query: String, val reason: String) : ObjectQuery

    /** The query was empty or not a usable object name. */
    data class Unusable(val query: String, val reason: String) : ObjectQuery
}

/**
 * Chinese (and common English) object names mapped to the COCO classes EfficientDet-lite0 can emit.
 *
 * Scope note: only classes the detector can actually produce appear here. A term that maps to nothing
 * is reported as [ObjectQuery.Unsupported], which is the point — inventing a mapping to a class the
 * model never emits would turn "cannot see it" into "it is not there".
 */
object ObjectNameResolver {

    /**
     * The 80 COCO classes EfficientDet-lite0 reports. Kept as a set so [isDetectorClass] can answer
     * "could the model ever say this" without guessing.
     */
    val DETECTOR_CLASSES: Set<String> = setOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
        "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog",
        "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella",
        "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite",
        "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
        "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich",
        "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
        "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote",
        "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book",
        "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
    )

    /**
     * Alias table: user term -> detector class.
     *
     * Keys are lowercase. Chinese terms are the primary use case; English synonyms are included
     * because a user may type either, and the detector's own labels (`dining table`) have no single
     * word form.
     */
    private val ALIASES: Map<String, String> = buildMap {
        // ---- people and animals ----
        put("人", "person"); put("人物", "person"); put("人类", "person"); put("一个人", "person")
        put("有人", "person"); put("谁", "person")
        put("鸟", "bird"); put("小鸟", "bird")
        put("猫", "cat"); put("小猫", "cat"); put("猫咪", "cat")
        put("狗", "dog"); put("小狗", "dog"); put("狗狗", "dog")
        put("马", "horse"); put("羊", "sheep"); put("牛", "cow"); put("大象", "elephant")
        put("熊", "bear"); put("斑马", "zebra"); put("长颈鹿", "giraffe")

        // ---- furniture: the case the brief calls out ----
        put("椅子", "chair"); put("凳子", "chair"); put("座椅", "chair"); put("餐椅", "chair")
        put("沙发", "couch"); put("长沙发", "couch")
        put("床", "bed"); put("桌子", "dining table"); put("餐桌", "dining table")
        put("饭桌", "dining table"); put("茶几", "dining table")
        put("马桶", "toilet"); put("厕所", "toilet"); put("盆栽", "potted plant")
        put("植物", "potted plant"); put("花盆", "potted plant")

        // ---- containers and personal items ----
        put("背包", "backpack"); put("书包", "backpack"); put("双肩包", "backpack")
        put("雨伞", "umbrella"); put("伞", "umbrella")
        put("手提包", "handbag"); put("包", "handbag"); put("钱包", "handbag")
        put("领带", "tie"); put("行李箱", "suitcase"); put("箱子", "suitcase")

        // ---- tableware ----
        put("瓶子", "bottle"); put("水瓶", "bottle"); put("杯", "cup"); put("杯子", "cup")
        put("酒杯", "wine glass"); put("红酒杯", "wine glass")
        put("叉子", "fork"); put("刀", "knife"); put("勺子", "spoon"); put("碗", "bowl")

        // ---- food ----
        put("香蕉", "banana"); put("苹果", "apple"); put("三明治", "sandwich"); put("橙子", "orange")
        put("橘子", "orange"); put("西兰花", "broccoli"); put("胡萝卜", "carrot")
        put("热狗", "hot dog"); put("披萨", "pizza"); put("甜甜圈", "donut"); put("蛋糕", "cake")

        // ---- vehicles and street ----
        put("自行车", "bicycle"); put("单车", "bicycle"); put("车", "car"); put("汽车", "car")
        put("摩托车", "motorcycle"); put("飞机", "airplane"); put("公交", "bus"); put("公交车", "bus")
        put("火车", "train"); put("卡车", "truck"); put("船", "boat")
        put("红绿灯", "traffic light"); put("消防栓", "fire hydrant"); put("停车牌", "stop sign")
        put("长椅", "bench"); put("停车计时器", "parking meter")

        // ---- electronics and household ----
        put("电视", "tv"); put("电视机", "tv"); put("笔记本电脑", "laptop"); put("电脑", "laptop")
        put("鼠标", "mouse"); put("遥控器", "remote"); put("键盘", "keyboard")
        put("手机", "cell phone"); put("微波炉", "microwave"); put("烤箱", "oven")
        put("烤面包机", "toaster"); put("水槽", "sink"); put("冰箱", "refrigerator")
        put("书", "book"); put("书本", "book"); put("钟", "clock"); put("时钟", "clock")
        put("花瓶", "vase"); put("剪刀", "scissors"); put("泰迪熊", "teddy bear")
        put("吹风机", "hair drier"); put("牙刷", "toothbrush")

        // ---- sports ----
        put("飞盘", "frisbee"); put("滑雪板", "skis"); put("单板滑雪", "snowboard")
        put("球", "sports ball"); put("风筝", "kite"); put("棒球棒", "baseball bat")
        put("棒球手套", "baseball glove"); put("滑板", "skateboard"); put("冲浪板", "surfboard")
        put("网球拍", "tennis racket")

        // ---- English synonyms, since the detector's own labels are multi-word ----
        put("table", "dining table"); put("dining table", "dining table"); put("desk", "dining table")
        put("sofa", "couch"); put("plant", "potted plant"); put("bag", "handbag")
        put("bottle", "bottle"); put("cup", "cup"); put("glass", "wine glass")
        put("phone", "cell phone"); put("mobile", "cell phone"); put("tv", "tv")
        put("monitor", "tv"); put("screen", "tv"); put("fridge", "refrigerator")
    }

    /**
     * Terms that name something real but that this detector cannot see, with the reason to tell the
     * user. Kept explicit so the refusal is informative rather than a shrug.
     */
    private val KNOWN_UNSUPPORTED: Map<String, String> = mapOf(
        "钥匙" to "钥匙不在当前检测模型的类别表内",
        "眼镜" to "眼镜不在当前检测模型的类别表内",
        "门" to "门不在当前检测模型的类别表内",
        "窗" to "窗户不在当前检测模型的类别表内",
        "窗户" to "窗户不在当前检测模型的类别表内",
        "墙" to "墙不在当前检测模型的类别表内",
        "台阶" to "台阶不在当前检测模型的类别表内",
        "楼梯" to "楼梯不在当前检测模型的类别表内",
        "电线" to "电线不在当前检测模型的类别表内",
        "充电器" to "充电器不在当前检测模型的类别表内",
        "耳机" to "耳机不在当前检测模型的类别表内",
        "手表" to "手表不在当前检测模型的类别表内",
        "药" to "药品不在当前检测模型的类别表内",
        "水" to "「水」没有对应的检测类别；瓶子或杯子可以被识别",
    )

    /** The canonical class name if [term] already is one the detector emits. */
    fun isDetectorClass(term: String): Boolean = term.trim().lowercase() in DETECTOR_CLASSES

    /**
     * Resolve a user's term.
     *
     * Order matters: an exact detector class is accepted first (so an English query passes straight
     * through), then the alias table, then the unsupported list, then a last-resort partial match
     * against detector classes so "cell" still finds "cell phone".
     */
    fun resolve(rawQuery: String): ObjectQuery {
        val query = rawQuery.trim().lowercase()
        if (query.isEmpty()) return ObjectQuery.Unusable(rawQuery, "没有给出要找的物体名称")

        if (query in DETECTOR_CLASSES) return ObjectQuery.Resolved(query, setOf(query), query)
        ALIASES[query]?.let { return ObjectQuery.Resolved(query, setOf(it), query) }
        KNOWN_UNSUPPORTED[query]?.let { return ObjectQuery.Unsupported(query, it) }

        // Partial match against the detector's own labels, so "chair" or "cell" work as typed.
        val partial = DETECTOR_CLASSES.filter { it.contains(query) || query.contains(it) }
        if (partial.isNotEmpty()) return ObjectQuery.Resolved(query, partial.toSet(), query)

        // An alias key contained in the query, e.g. "找一下椅子" arriving unsplit.
        val aliasHit = ALIASES.entries.filter { query.contains(it.key) }.map { it.value }.toSet()
        if (aliasHit.isNotEmpty()) return ObjectQuery.Resolved(query, aliasHit, query)

        return ObjectQuery.Unsupported(query,
            "「$rawQuery」不在当前检测模型的类别表内，我无法通过摄像头找到它")
    }
}
