package dev.mibot.runtime.esp

import dev.mibot.core.sensor.SensorBusInfo
import dev.mibot.core.sensor.SensorStatus
import dev.mibot.core.sensor.SensorWarning
import dev.mibot.core.sensor.ImuStatus
import dev.mibot.core.sensor.PowerStatus
import dev.mibot.core.sensor.SensorReading

/**
 * The sensor model and its parser live in `dev.mibot.core.sensor`.
 *
 * They moved there because the :app unit tests run against the android.jar stub, where org.json has no
 * implementation at all, so a JSON parser in this module could not be tested on the JVM. The frozen field
 * names now have exactly one implementation, and that implementation has tests.
 *
 * These aliases keep every existing reference in this package valid.
 */
typealias SensorStatus = dev.mibot.core.sensor.SensorStatus
typealias ImuStatus = dev.mibot.core.sensor.ImuStatus
typealias PowerStatus = dev.mibot.core.sensor.PowerStatus
typealias SensorBusInfo = dev.mibot.core.sensor.SensorBusInfo
typealias SensorWarning = dev.mibot.core.sensor.SensorWarning
typealias SensorReading<T> = dev.mibot.core.sensor.SensorReading<T>
