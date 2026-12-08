package dev.mibot.core.state

data class NavLocation(val name: String, val xM: Double, val yM: Double, val simulated: Boolean = true) {
    init { require(name.isNotBlank() && name.length <= 80 && xM.isFinite() && yM.isFinite() && xM in -3.0..3.0 && yM in -3.0..3.0) }
}
data class NavTarget(val id: String, val label: String, val location: NavLocation? = null,
    val direction: Direction? = null, val lastSeenAtMs: Long = 0) {
    init { require(id.isNotBlank() && id.length <= 100 && label.isNotBlank() && label.length <= 80 && lastSeenAtMs >= 0) }
}
enum class NavigationStatus { IDLE, PLANNING, MOVING, ARRIVED, BLOCKED, CANCELLED, UNAVAILABLE, FAILED }
data class NavigationInfo(val target: NavTarget? = null, val status: NavigationStatus = NavigationStatus.IDLE,
    val lastKnownTargets: List<NavTarget> = emptyList(), val simulated: Boolean = true, val detail: String = "NO_LOCALIZATION",
    val goalSequence: Long = 0) {
    init { require(lastKnownTargets.size <= 16 && goalSequence >= 0) }
}
