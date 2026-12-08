package dev.mibot.runtime

import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.esp.ble.EspBleClient
import dev.mibot.runtime.esp.StopCallerTag
import dev.mibot.runtime.update.UpdateHealthProvider
import android.os.SystemClock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Explicit real field diagnostic only: known service, no automatic pairing, provisioning or motion. */
class EspBleRealFieldTest {
    private lateinit var client:EspBleClient
    @Test fun discoverRealServiceAndRecordExactProtectedGattGate() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val arguments=InstrumentationRegistry.getArguments()
        val expectedBoot=requireNotNull(arguments.getString("expectedBoot")).toLong()
        val expectedFirmware=requireNotNull(arguments.getString("expectedFirmware"))
        val expectedVersion=requireNotNull(arguments.getString("expectedRuntimeVersion")).toLong()
        val observationMs=arguments.getString("observationMs")?.toLong() ?: 3500L
        require(observationMs in 3500..120000)
        require(expectedBoot>0 && expectedFirmware.startsWith("comm-1.1-"))
        val report=JSONObject().put("source","REAL_MI9_BLE").put("discovery","NOT_RUN")
            .put("authenticatedGatt","NOT_RUN").put("STOP","NOT_RUN").put("motion","NOT_RUN")
        fun waitFor(milliseconds:Long,condition:()->Boolean):Boolean {
            val end=SystemClock.elapsedRealtime()+milliseconds
            while(SystemClock.elapsedRealtime()<end){if(condition())return true;Thread.sleep(100)}
            return condition()
        }
        fun onMain(action:()->Unit)=InstrumentationRegistry.getInstrumentation().runOnMainSync(action)
        try {
            val actual=context.packageManager.getPackageInfo(context.packageName,0).longVersionCode
            report.put("actualRuntimeVersion",actual).put("expectedRuntimeVersion",expectedVersion)
            assertEquals("Installed runtime differs from expected release",expectedVersion,actual)
            // Host normally launches the real release UI; avoid a second lifecycle owned by the test.
            assertTrue("Real release UI not started",waitFor(12000){UpdateHealthProvider.model?.get()!=null})
            val model=requireNotNull(UpdateHealthProvider.model?.get())
            client=model.espBle
            onMain { model.esp.disconnect();client.disconnect();client.scan() }
            assertTrue("No real known-service advertisement",waitFor(12000){client.state.value.devices.isNotEmpty()})
            onMain { client.stopScan() }
            val devices=client.state.value.devices
            report.put("discovery","PASS").put("matchingDevices",devices.size)
            check(devices.size==1) {"AMBIGUOUS_DEVICE_IDENTITY"}
            val device=devices.single();report.put("alreadyBonded",device.bonded)
            onMain { client.select(device.address) }
            assertTrue(waitFor(3000){client.state.value.selected==device.address})
            if(!device.bonded){report.put("authenticatedGatt","BLOCKED_SYSTEM_PAIRING_REQUIRED");return}
            onMain { client.connectSelected() }
            assertTrue("Protected GATT not ready",waitFor(45000){client.state.value.connection=="CONNECTED" || client.state.value.error.isNotEmpty()})
            assertEquals("CONNECTED",client.state.value.connection)
            val state=client.state.value;val status=requireNotNull(state.telemetry)
            assertEquals(expectedBoot,status.boot)
            assertEquals(expectedFirmware,status.firmware)
            assertFalse(status.armed);assertTrue(status.pwm.all {it==0})
            report.put("authenticatedGatt","PASS").put("firmware",status.firmware).put("boot",status.boot).put("mtu",state.mtu)
            val observationEnd=SystemClock.elapsedRealtime()+observationMs
            var observations=0;var maxStatusAge=0L
            while(SystemClock.elapsedRealtime()<observationEnd) {
                val live=client.state.value;val frame=requireNotNull(live.telemetry)
                assertEquals("CONNECTED",live.connection)
                assertEquals(expectedBoot,frame.boot);assertEquals(expectedFirmware,frame.firmware)
                assertEquals(1,frame.source);assertFalse(frame.armed);assertTrue(frame.pwm.all {it==0})
                assertNotEquals("CONTROL_SESSION_LOST",live.error)
                maxStatusAge=maxOf(maxStatusAge,SystemClock.elapsedRealtime()-live.receivedAt)
                observations++;Thread.sleep(200)
            }
            report.put("observationMs",observationMs).put("observations",observations).put("maxStatusAgeMs",maxStatusAge)
            val alive=requireNotNull(client.state.value.telemetry)
            assertEquals("CONNECTED",client.state.value.connection)
            assertEquals(1,alive.source);assertFalse(alive.armed);assertTrue(alive.pwm.all {it==0})
            report.put("keepalive","PASS_OVER_OWNER_IDLE_EXPIRY")
            onMain { client.stop(StopCallerTag.USER_STOP_BTN) }
            assertTrue(waitFor(12000){client.state.value.stopResult !in listOf("NOT_SENT","SENDING","WAITING_FOR_ATT","SENT_UNCONFIRMED")})
            report.put("STOP",client.state.value.stopResult)
            assertEquals("ACK_ACCEPTED",client.state.value.stopResult)
            report.put("STOP","PASS_ACK_ACCEPTED")
        }finally {
            if(::client.isInitialized){report.put("lastError",client.state.value.error);onMain {client.disconnect();client.stopScan()}}
            File(context.filesDir,"ble-real-field.json").writeText(report.toString())
        }
    }
}
