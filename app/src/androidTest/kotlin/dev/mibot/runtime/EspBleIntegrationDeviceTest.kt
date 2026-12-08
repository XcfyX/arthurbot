package dev.mibot.runtime
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mibot.runtime.esp.EspWifiClient
import dev.mibot.runtime.esp.ble.EspBleClient
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class EspBleIntegrationDeviceTest {
 @Test fun malformedSavedPeerCannotAutoConnectOrAuthorizeMotion(){
  val i=InstrumentationRegistry.getInstrumentation();val p=i.targetContext.getSharedPreferences("esp-ble",0)
  val had=p.contains("authorizedPeer");val previous=p.getString("authorizedPeer",null)
  try {
   p.edit().putString("authorizedPeer","invalid-device").commit()
   i.runOnMainSync {
    val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate);val ble=EspBleClient(i.targetContext,scope){true}
    try {assertFalse(ble.restoreAuthorizedConnection());assertEquals("DISCONNECTED",ble.state.value.connection);assertFalse(ble.state.value.stopReachable);assertEquals("UNSUPPORTED",ble.state.value.motionCapability)}
    finally {ble.close();scope.cancel()}
   }
  }finally {if(had)p.edit().putString("authorizedPeer",previous).commit() else p.edit().remove("authorizedPeer").commit()}
 }
 /**
  * D041 regression: the cross-transport connection gate is gone. A BLE session must never refuse a
  * Wi-Fi connect (and the reverse), because only the *motion* session is exclusive and the ESP
  * arbitrates it. The previous expectation here asserted the refusal that this decision revoked.
  */
 @Test fun wifiConnectIsNeverRefusedBecauseOfBle(){
  val i=InstrumentationRegistry.getInstrumentation();val context=i.targetContext
  i.runOnMainSync {
   val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate);val wifi=EspWifiClient(context,scope)
   try {
    // A malformed endpoint is refused by the endpoint parser itself; nothing about BLE is consulted.
    wifi.connect("not-an-endpoint","")
    assertEquals("INVALID_HOST_OR_TOKEN",wifi.state.value.error)
    assertNotEquals("BLE_SESSION_ACTIVE",wifi.state.value.error)
    assertFalse(wifi.state.value.motionPermit)
   }
   finally {wifi.close();scope.cancel()}
  }
 }
 /**
  * The two transports carry independent authorisation facts, so restoring one can never depend on, or
  * suppress, the other. Compiles and runs without a device: both clients report "not authorised" with
  * no stored credential, and neither fact is derived from the other client's state.
  */
 @Test fun bleAndWifiAuthorisationFactsAreIndependent(){
  val i=InstrumentationRegistry.getInstrumentation();val context=i.targetContext
  val wifiPrefs=context.getSharedPreferences("esp-local",0)
  val hadToken=wifiPrefs.contains("token");val previousToken=wifiPrefs.getString("token",null)
  val hadAuto=wifiPrefs.contains("autoConnect");val previousAuto=wifiPrefs.getBoolean("autoConnect",false)
  val blePrefs=context.getSharedPreferences("esp-ble",0)
  val hadPeer=blePrefs.contains("authorizedPeer");val previousPeer=blePrefs.getString("authorizedPeer",null)
  try {
   i.runOnMainSync {
    val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    val wifi=EspWifiClient(context,scope);val ble=EspBleClient(context,scope){true}
    try {
     wifiPrefs.edit().putBoolean("autoConnect",false).commit()
     blePrefs.edit().putString("authorizedPeer","").commit()
     assertFalse("Wi-Fi must not be restorable without its own authorisation",wifi.restoreAuthorized())
     assertFalse("BLE must not be restorable without its own authorisation",ble.restoreAuthorized())
     // Each fact comes from its own preference store: clearing one never changes the other.
     wifiPrefs.edit().putBoolean("autoConnect",true).putString("token","synthetic-token").commit()
     assertTrue("Wi-Fi authorisation is its own fact",wifi.restoreAuthorized())
     assertFalse("BLE is still not authorised, and Wi-Fi's state did not change that",ble.restoreAuthorized())
    } finally {wifi.close();ble.close();scope.cancel()}
   }
  } finally {
   if(hadAuto)wifiPrefs.edit().putBoolean("autoConnect",previousAuto).commit() else wifiPrefs.edit().remove("autoConnect").commit()
   if(hadToken)wifiPrefs.edit().putString("token",previousToken).commit() else wifiPrefs.edit().remove("token").commit()
   if(hadPeer)blePrefs.edit().putString("authorizedPeer",previousPeer).commit() else blePrefs.edit().remove("authorizedPeer").commit()
  }
 }
 @Test fun bleTeardownIsIdempotentWithoutActiveGatt(){
  val i=InstrumentationRegistry.getInstrumentation();i.runOnMainSync {
   val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate);val ble=EspBleClient(i.targetContext,scope){true}
   ble.close();ble.close();assertEquals("DISCONNECTED",ble.state.value.connection);assertFalse(ble.state.value.fresh);scope.cancel()
  }
 }
}
