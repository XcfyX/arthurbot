package dev.mibot.runtime.remote

/** A background camera start is valid only when the camera FGS was promoted while visible. */
internal object RemoteCameraStartPolicy {
    fun canPromote(cameraPermissionGranted: Boolean, activityVisible: Boolean): Boolean =
        cameraPermissionGranted && activityVisible

    fun canStart(cameraPermissionGranted: Boolean, activityVisible: Boolean, cameraServiceActive: Boolean): Boolean =
        cameraPermissionGranted && (activityVisible || cameraServiceActive)
}
