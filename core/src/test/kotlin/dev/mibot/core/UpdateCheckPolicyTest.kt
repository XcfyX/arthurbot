package dev.mibot.core
import dev.mibot.core.update.UpdateCheckPolicy as P
import kotlin.test.*
class UpdateCheckPolicyTest {
 @Test fun intervalUsesAndroidMinimum(){assertEquals(15L,P.PERIOD_MINUTES)}
 @Test fun startupAndNetworkCoalesce(){assertFalse(P.due(120000,100000,"STARTUP"));assertFalse(P.due(120000,100000,"NETWORK"));assertTrue(P.due(400000,100000,"STARTUP"))}
 @Test fun rebootClockAndInitialCheckRecover(){assertTrue(P.due(1,0,"BOOT"));assertTrue(P.due(1,1000,"STARTUP"))}
 @Test fun transientRetriesAreBounded(){assertTrue(P.retry("CHECK_FAILED_SocketTimeoutException",0));assertTrue(P.retry("CHECK_FAILED_HTTP_503",1));assertFalse(P.retry("CHECK_FAILED_ConnectException",2))}
 @Test fun neverRetryFreezeOrInstallUncertainty(){for(e in listOf("FROZEN_REVIEW_REQUIRED","CHECK_FAILED_HTTP_401","CHECK_FAILED_HTTP_403","ROOT_OPERATION_REJECTED","INSTALL_OUTCOME_UNKNOWN_NO_RETRY","CHECK_FAILED_MANIFEST_EXPIRED","CHECK_FAILED_LAST_GOOD_NOT_HEALTHY","CHECK_FAILED_PREFLIGHT_PAUSED")) assertFalse(P.retry(e,0))}
}
