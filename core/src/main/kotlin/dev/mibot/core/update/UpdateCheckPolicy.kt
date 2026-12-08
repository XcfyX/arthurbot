package dev.mibot.core.update

object UpdateCheckPolicy {
 const val PERIOD_MINUTES=15L
 fun due(now:Long,last:Long,reason:String):Boolean {
  val cooldown=if(reason=="PERIODIC" || reason=="MANUAL")0L else if(reason=="NETWORK")60000L else 300000L
  return last==0L || now<last || now-last>=cooldown
 }
 fun retry(event:String,attempt:Int)=attempt<2 && event in setOf("CHECK_FAILED_SocketTimeoutException","CHECK_FAILED_ConnectException","CHECK_FAILED_UnknownHostException","CHECK_FAILED_HTTP_502","CHECK_FAILED_HTTP_503","CHECK_FAILED_HTTP_504","CHECK_FAILED_DOWNLOAD_HTTP_502","CHECK_FAILED_DOWNLOAD_HTTP_503","CHECK_FAILED_DOWNLOAD_HTTP_504")
}
