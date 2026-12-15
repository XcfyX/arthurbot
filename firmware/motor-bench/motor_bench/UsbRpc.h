#pragma once
// CH343P USB RPC. A single LF-terminated reply is correlated by request id. This
// channel does not own a second motor controller: finite tasks use executeWifiFenced,
// STOP uses Controller::externalStop and every read uses the existing serializer.
static void handleUsbRpc(char* line) {
  char* request=line+3;char* separator=strchr(request,' ');
  if(!separator)return;
  *separator=0;uint32_t id=0;
  if(!*request)return;
  for(const char* p=request;*p;++p) {
    if(*p<'0'||*p>'9'||id>(INT32_MAX-uint32_t(*p-'0'))/10)return;
    id=id*10+uint32_t(*p-'0');
  }
  if(!id)return;
  char* verb=separator+1;const char* kind="ERR";
  // 3072 B: one document shape for USB and HTTP, including the P0 fusion fields
  // (sweepStartAt, sectorDtMs[90], pose) added 2026-11-28. Loop task stack is 16 KiB.
  char json[3072]{};
  if(!strcmp(verb,"STATUS")) {
    kind="STATUS";statusJson(json,sizeof json);
  } else if(!strcmp(verb,"GOAL")) {
    kind="GOAL";goalStateJson(json,sizeof json);
  } else if(!strcmp(verb,"LIDAR")) {
    // Read-only, at most 90 decimated points. No new streaming response,
    // motor mutex, driver claim, queue or control-side serial protocol.
    kind="LIDAR";
    if (!fm1828Json(json,sizeof json,encoderBoot))
      snprintf(json,sizeof json,"{\"ok\":false,\"result\":\"LIDAR_PREVIEW_OVERFLOW\"}");
  } else if(!strcmp(verb,"LIDARSTART")) {
    // Explicit operator-only sensor start, NOT a motion, STOP or ARM path.
    // Each request receives one correlated U1 response; the motor controller
    // is never touched and a rejected build/runtime request is visible.
    kind="LIDARSTART";
    const char* result="LIDAR_UNAVAILABLE";
    const bool ok=fm1828RequestStart(result);
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\"}",
      ok?"true":"false",(unsigned long)encoderBoot,result);
  } else if(!strcmp(verb,"LIDARSTOP")) {
    // Retired by hardware redline: FM1828 has always-on 5V power and
    // stoplds$ latches it until physical power-cycle. Refuse without touching UART1.
    kind="LIDARSTOP";
    const char* result="LIDAR_STOP_RETIRED_5V_ALWAYS_ON";
    const bool ok=fm1828RequestStop(result);
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\"}",
      ok?"true":"false",(unsigned long)encoderBoot,result);
  } else if(!strcmp(verb,"LREACTINFO")) {
    kind="LREACTINFO";
    if(!fm1828ReactiveJson(json,sizeof json,encoderBoot))
      snprintf(json,sizeof json,
        "{\"ok\":false,\"reason\":\"L2_STATUS_OVERFLOW\"}");
  } else if(!strcmp(verb,"LREACTON") || !strcmp(verb,"LREACTOFF")) {
    kind=!strcmp(verb,"LREACTON")?"LREACTON":"LREACTOFF";
    const bool enable=!strcmp(verb,"LREACTON");
    const char* reason="L2_NOT_APPROVED";
    const bool ok=fm1828ReactiveOperatorSet(enable,reason);
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\"}",
      ok?"true":"false",(unsigned long)encoderBoot,reason);
  } else if(!strcmp(verb,"LGUARD")) {
    kind="LGUARD";
    if(!fm1828GuardStatus(json,sizeof json,encoderBoot,millis()))
      snprintf(json,sizeof json,
        "{\"ok\":false,\"reason\":\"GUARD_STATUS_OVERFLOW\"}");
  } else if(!strcmp(verb,"LGUARDON") || !strcmp(verb,"LGUARDOFF")) {
    // Explicit USB operator gate, no new controller session or auto-ARM.
    // A physical STOP still wins, and guard OFF is refused during motion.
    kind=!strcmp(verb,"LGUARDON")?"LGUARDON":"LGUARDOFF";
    const bool enable=!strcmp(verb,"LGUARDON");
    const char* reason="GUARD_UNAVAILABLE";
    const bool ok=fm1828GuardOperatorSet(enable,reason);
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\"}",
      ok?"true":"false",(unsigned long)encoderBoot,reason);
  } else if(!strcmp(verb,"LEDTEST") || !strncmp(verb,"LEDTEST ",8)) {
    // Retired by owner direction 2026-11-25: no boot LED self-test and no operator pin test.
    // The board LED status duty is the only WS2812 write in this firmware; no HTTP LED route exists.
    kind="LEDTEST";
    snprintf(json,sizeof json,
      "{\"ok\":false,\"boot\":%lu,\"result\":\"LEDTEST_RETIRED\",\"pin\":48}",
      (unsigned long)encoderBoot);
  } else if(!strcmp(verb,"LMAPINFO")) {    kind="LMAPINFO";
    if(!fm1828MapJsonInfo(json,sizeof json,encoderBoot,millis()))
      snprintf(json,sizeof json,"{\"ok\":false,\"reason\":\"MAP_INFO_OVERFLOW\"}");
  } else if(!strcmp(verb,"LMAPBEGIN")) {
    kind="LMAPBEGIN";
    if(!fm1828MapBegin(json,sizeof json,encoderBoot,millis()))
      snprintf(json,sizeof json,"{\"ok\":false,\"reason\":\"MAP_BEGIN_OVERFLOW\"}");
  } else if(!strncmp(verb,"LMAPPAGE ",9)) {
    kind="LMAPPAGE";
    unsigned long token=0;unsigned page=0;char extra=0;
    const int count=sscanf(verb,"LMAPPAGE %lu %u %c",&token,&page,&extra);
    if(count!=2 || token==0 || token>UINT32_MAX || page>=fm1828map::kPages)
      snprintf(json,sizeof json,"{\"ok\":false,\"reason\":\"BAD_MAP_PAGE_QUERY\"}");
    else if(!fm1828MapPage(json,sizeof json,encoderBoot,
                          uint32_t(token),page,millis()))
      snprintf(json,sizeof json,"{\"ok\":false,\"reason\":\"MAP_PAGE_OVERFLOW\"}");
  } else if(!strncmp(verb,"LMAPCFG ",8)) {
    kind="LMAPCFG";
    long fwd=0,left=0,yaw=0,sign=0;char extra=0;
    const int count=sscanf(verb,"LMAPCFG %ld %ld %ld %ld %c",
                           &fwd,&left,&yaw,&sign,&extra);
    const char* reason="BAD_MAP_CONFIG";
    // One write path for both transports: the HTTP route calls the same function with the same
    // range rules. A start is no longer required first (a Wi-Fi-only setup could not satisfy it).
    const bool ok=count==4 && fm1828LocalMapSetMount(fwd,left,yaw,sign,reason);
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"originId\":%lu,\"reason\":\"%s\"}",
      ok?"true":"false",(unsigned long)encoderBoot,
      (unsigned long)fm1828ReadOdomOrigin(),reason);
  } else if(!strcmp(verb,"LMAPOFF")) {
    kind="LMAPOFF";
    if(MIBOT_FM1828_ENABLED != 0) fm1828LocalMapForgetMount();
    snprintf(json,sizeof json,
      "{\"ok\":%s,\"boot\":%lu,\"reason\":\"%s\"}",
      MIBOT_FM1828_ENABLED != 0?"true":"false",
      (unsigned long)encoderBoot,
      MIBOT_FM1828_ENABLED != 0?"MAP_DISABLED":"BUILD_DISABLED");
  } else if(!strcmp(verb,"ODOM")) {
    kind="ODOM";mibotodom::State snapshot{};
    xSemaphoreTake(mutex,portMAX_DELAY);snapshot=odometry.state();xSemaphoreGive(mutex);
    if(!mibotodom::formatJson(json,sizeof json,snapshot,encoderBoot,millis(),false))
      snprintf(json,sizeof json,"{\"ok\":false,\"result\":\"ODOM_OVERFLOW\"}");
  } else if(!strncmp(verb,"TRAJ ",5)) {
    kind="TRAJ";
    unsigned long after=0,limit=0;char extra=0;
    if(sscanf(verb,"TRAJ %lu %lu %c",&after,&limit,&extra)!=2 ||
       after>UINT32_MAX || limit<1 || limit>12)
      snprintf(json,sizeof json,"{\"ok\":false,\"result\":\"BAD_TRAJECTORY_QUERY\"}");
    else {
      mibottrail::Page page{};
      xSemaphoreTake(mutex,portMAX_DELAY);
      page=trajectoryHistory.page(uint32_t(after),uint8_t(limit));
      xSemaphoreGive(mutex);
      int used=snprintf(json,sizeof json,
        "{\"ok\":true,\"boot\":%lu,\"originId\":%lu,\"nextAfter\":%lu,"
        "\"hasMore\":%s,\"truncated\":%s,\"points\":[",
        (unsigned long)encoderBoot,(unsigned long)page.originId,
        (unsigned long)page.nextAfter,page.hasMore?"true":"false",
        page.truncated?"true":"false");
      bool fit=used>=0 && size_t(used)<sizeof json;
      for(uint8_t i=0;i<page.count && fit;++i) {
        const auto& p=page.points[i];
        const int n=snprintf(json+used,sizeof json-size_t(used),
          "%s{\"seq\":%lu,\"atMs\":%lu,\"xMm\":%.2f,\"yMm\":%.2f,"
          "\"headingDeg\":%.3f,\"auto\":%s,\"breakBefore\":%s}",
          i?",":"",(unsigned long)p.seq,(unsigned long)p.atMs,
          double(p.xMm),double(p.yMm),double(p.headingDeg),
          p.automatic?"true":"false",p.breakBefore?"true":"false");
        fit=n>=0 && size_t(n)<sizeof json-size_t(used);
        if(fit)used+=n;
      }
      if(fit) fit=snprintf(json+used,sizeof json-size_t(used),"]}")==2;
      if(!fit)snprintf(json,sizeof json,
        "{\"ok\":false,\"boot\":%lu,\"result\":\"TRAJECTORY_OVERFLOW\"}",
        (unsigned long)encoderBoot);
    }
  } else if(!strcmp(verb,"ODOMRESET")) {
    kind="ODOMRESET";
    xSemaphoreTake(mutex,portMAX_DELAY);
    const bool busy=controller.goalActive() || controller.armed();
    if(!busy) {odometry.reset();trajectoryHistory.reset(odometry.state().originId);}
    const uint32_t origin=odometry.state().originId;
    xSemaphoreGive(mutex);
    snprintf(json,sizeof json,"{\"ok\":%s,\"boot\":%lu,\"originId\":%lu,\"result\":\"%s\"}",
      busy?"false":"true",(unsigned long)encoderBoot,(unsigned long)origin,
      busy?"MOTION_ACTIVE":"ODOMETRY_RESET");
  } else if(!strcmp(verb,"IMU")) {
    kind="IMU";imuJson(json,sizeof json);
  } else if(!strcmp(verb,"POWER")) {
    kind="POWER";motorbus::Snapshot snapshot{};
    if(sensorMutex)xSemaphoreTake(sensorMutex,portMAX_DELAY);
    snapshot=sensors.snapshot();
    if(sensorMutex)xSemaphoreGive(sensorMutex);
    if(!motorfields::powerStatusFields(json,sizeof json,encoderBoot,millis(),snapshot))
      snprintf(json,sizeof json,"{\"ok\":false,\"result\":\"POWER_OVERFLOW\"}");
  } else if(!strncmp(verb,"RESULT ",7)) {
    kind="RESULT";const char* digits=verb+7;
    int32_t goalId=0;bool valid=*digits!=0;
    for(const char* p=digits;*p;++p){
      if(*p<'0'||*p>'9'||goalId>(INT32_MAX-(*p-'0'))/10){valid=false;break;}
      goalId=goalId*10+(*p-'0');
    }
    valid=valid&&goalId>0;
    struct {bool ok;uint32_t execution;uint8_t segments,completed,recorded,failed;char reason[20];} state{};
    bool found=false;
    if(valid){
      xSemaphoreTake(mutex,portMAX_DELAY);
      if(const auto* saved=controller.findGoal(goalId)){
        state.ok=saved->ok;state.segments=saved->segments;state.completed=saved->completed;
        state.execution=saved->execution;
        state.recorded=saved->recorded;state.failed=saved->failedSegment;
        memcpy(state.reason,saved->reason,sizeof state.reason);found=true;
      }
      xSemaphoreGive(mutex);
    }
    if(found)snprintf(json,sizeof json,
      "{\"ok\":true,\"boot\":%lu,\"found\":true,\"id\":%ld,\"execution\":%lu,\"state\":\"%s\","
      "\"success\":%s,\"segments\":%u,\"completed\":%u,\"recorded\":%u,"
      "\"failedSegment\":%u,\"reason\":\"%s\"}",
      (unsigned long)encoderBoot,long(goalId),(unsigned long)state.execution,!strcmp(state.reason,"RUNNING")?"RUNNING":"FINISHED",
      state.ok?"true":"false",unsigned(state.segments),unsigned(state.completed),
      unsigned(state.recorded),unsigned(state.failed),state.reason);
    else snprintf(json,sizeof json,"{\"ok\":%s,\"boot\":%lu,\"found\":false,\"id\":%ld}",
      valid?"true":"false",(unsigned long)encoderBoot,long(goalId));
  } else if(!strncmp(verb,"SUBMIT ",7)) {
    kind="SUBMIT";
    unsigned long boot=0,stop=0;int index=0;
    const int parsed=sscanf(verb,"SUBMIT %lu %lu %n",&boot,&stop,&index);
    const char* cmd=verb+index;
    const bool finite=!strncmp(cmd,"MOVE ",5)||!strncmp(cmd,"ROT ",4)||
      !strncmp(cmd,"ARC ",4)||!strncmp(cmd,"TASK ",5);
    bool valid=parsed==2&&index>0&&finite&&strlen(cmd)>4&&strlen(cmd)<=384&&
      boot>0&&boot<=UINT32_MAX&&stop<=UINT32_MAX;
    for(const char* p=cmd;valid&&*p;++p)if(*p<32||*p>126)valid=false;
    if(!valid)snprintf(json,sizeof json,"{\"ok\":false,\"boot\":%lu,\"result\":\"BAD_SUBMIT\"}",(unsigned long)encoderBoot);
    else {
      char frame[449];
      const int len=snprintf(frame,sizeof frame,"W1 1 1 1 %s",cmd);
      if(len<=0||size_t(len)>=sizeof frame)
        snprintf(json,sizeof json,"{\"ok\":false,\"boot\":%lu,\"result\":\"LENGTH\"}",(unsigned long)encoderBoot);
      else {
        xSemaphoreTake(mutex,portMAX_DELAY);
        motorbench::Reply answer=controller.executeWifiFenced(frame,millis(),3,
          uint32_t(stop),uint32_t(boot),encoderBoot);
        const uint32_t execution=controller.goalExecutionToken();
        xSemaphoreGive(mutex);
        snprintf(json,sizeof json,"{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\",\"execution\":%lu}",
          answer.ok?"true":"false",(unsigned long)encoderBoot,answer.reason,(unsigned long)execution);
      }
    }
  } else if(!strcmp(verb,"STOP")) {
    kind="STOP";
    xSemaphoreTake(mutex,portMAX_DELAY);controller.externalStop(motorbench::StopUsbCmd,"STOP");
    const uint32_t counter=controller.stopCounter();xSemaphoreGive(mutex);
    snprintf(json,sizeof json,"{\"ok\":true,\"boot\":%lu,\"stopCounter\":%lu,\"result\":\"STOP\"}",
      (unsigned long)encoderBoot,(unsigned long)counter);
    logEvent("USB_STOP");
  } else snprintf(json,sizeof json,"{\"ok\":false,\"result\":\"UNKNOWN_USB_COMMAND\"}");
  char response[2304];
  const int length=snprintf(response,sizeof response,"U1 %lu %s %s\n",
    (unsigned long)id,kind,json);
  if(length>0&&size_t(length)<sizeof response)serialReply(response);
  else logEvent("USB_RPC_OVERFLOW",1);
}
