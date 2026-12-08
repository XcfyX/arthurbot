#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#include <assert.h>
static int l,r;static bool output(int a,int b,int){l=a;r=b;return true;}
static motorbench::Reply run(motorbench::Controller& c,const char* s,unsigned now=0,bool wifi=true){char b[129];strcpy(b,s);return c.execute(b,now,wifi);}
int main(){
 static_assert(pinConfigurationValid());
 motorbench::Controller c(output,true);
 assert(run(c,"W1 1 1 1 HELLO").ok && !c.armed());
 assert(!run(c,"W1 1 1 2 DRIVE 30 30 250").ok);
 assert(run(c,"W1 1 1 3 ARM").ok);
 assert(run(c,"W1 1 1 4 DRIVE 255 -255 250").ok && l==80 && r==-80);
 assert(!run(c,"M1 2 1 1 DRIVE 30 30 250",0,false).ok && l==80);
 assert(!run(c,"W1 1 1 4 DRIVE 30 30 250").ok);
 c.tick(250);assert(l==0 && !c.armed());
 assert(!run(c,"W1 1 1 5 DRIVE 30 30 250",251).ok);
 assert(run(c,"W1 1 3 6 STOP",251).ok && !c.armed());
 assert(!run(c,"W1 1 1 7 DRIVE 30 30 250",252).ok);
 assert(run(c,"W1 1 3 8 ARM",252).ok);
 assert(run(c,"W1 1 3 9 WHEEL RR -30 200",252).ok && l==0 && r==-30);
 c.releaseWifi();assert(l==0 && r==0 && !c.armed());
 assert(!run(c,"W1 1 2 10 DRIVE 30 30 250",253).ok);
 motorbench::Controller disabled(output,false);
 assert(run(disabled,"W1 3 1 1 HELLO").ok);assert(!run(disabled,"W1 3 1 2 ARM").ok);
 c.fault();assert(run(c,"W1 5 1 1 HELLO").ok==false);assert(!c.armed());
 motorbench::Controller expiry(output,true);
 assert(run(expiry,"W1 8 1 1 HELLO").ok);assert(run(expiry,"W1 8 1 2 ARM").ok);
 char fresh[129]="W1 8 1 3 DRIVE 30 30 250 200";
 assert(expiry.executeWifi(fresh,0).ok);expiry.tick(200);assert(!expiry.armed() && l==0);
 char stale[129]="W1 8 2 4 DRIVE 30 30 250 200";
 assert(!expiry.executeWifi(stale,201).ok);
 char bad[129]="W1 8 2 5 DRIVE 30 30 250 42949672960";
 assert(!expiry.executeWifi(bad,201).ok);
 motorbench::Controller owner(output,true);
 assert(run(owner,"M1 99 1 1 HELLO",0,false).ok);
 assert(!run(owner,"W1 99 1 2 ARM").ok);
 assert(run(owner,"M1 99 1 2 DRIVE 10 10 250",0,false).ok);
 assert(!run(owner,"W1 99 1 3 DRIVE 80 80 250").ok && l==10);
 owner.tick(250);assert(l==0);
 motorbench::Controller flood(output,true);
 assert(run(flood,"W1 12 1 1 HELLO").ok);assert(run(flood,"W1 12 1 2 ARM").ok);
 assert(run(flood,"W1 12 1 3 DRIVE 30 30 250").ok);
 assert(run(flood,"W1 12 1 4 STATUS",249).ok);flood.tick(250);assert(!flood.armed() && flood.watchdogExpired());
 assert(!run(flood,"W1 12 1 5 ARM",251).ok); // Queued pre-expiry ARM cannot revive.
 assert(run(flood,"W1 12 2 6 ARM",251).ok);
 assert(!run(flood,"W1 12 2 7 DRIVE 30 30 250 EXTRA").ok && l==0);
 motorbench::Controller neutral(output,true);
 assert(run(neutral,"W1 77 1 1 HELLO",0).ok);assert(run(neutral,"W1 77 1 2 ARM",0).ok);
 assert(run(neutral,"W1 77 1 3 DRIVE 30 30 250",0).ok);
 assert(run(neutral,"W1 77 1 4 DRIVE 0 0 250",50).ok && l==0 && r==0 && neutral.armed());
 assert(run(neutral,"W1 77 1 5 HEARTBEAT",550).ok);neutral.tick(600);assert(neutral.armed());
 assert(run(neutral,"W1 77 1 6 DRIVE -30 30 250",601).ok && l==-30 && r==30);
 assert(run(neutral,"W1 77 2 7 STOP",602).ok && !neutral.armed() && l==0 && r==0);
 assert(!run(neutral,"W1 77 1 8 DRIVE 30 30 250",603).ok);

 // CH343P USB serial W1 shares grammar, but owns source 3 rather than Wi-Fi source 2.
 motorbench::Controller usb(output,true);
 char usbHello[]="W1 610 1 1 HELLO";
 assert(usb.executeWifi(usbHello,0,3).ok && usb.source()==3);
 char usbArm[]="W1 610 1 2 ARM";
 assert(usb.executeWifi(usbArm,1,3).ok && usb.armed());
 char usbDrive[]="W1 610 1 3 DRIVE 30 30 200 220";
 assert(usb.executeWifi(usbDrive,20,3).ok && usb.source()==3 && l==30 && r==30);
 char competing[]="W1 620 1 1 HELLO";
 assert(!usb.executeWifi(competing,25,2).ok && usb.source()==3);
 char usbStop[]="W1 610 1 4 STOP";
 assert(usb.executeWifi(usbStop,30,3).ok && l==0 && r==0);
 char external[]="W1 630 1 1 STOP";
 assert(usb.executeWifi(external,40,2).ok && l==0 && r==0);
 // A long U1 frame is allowed extra UART serialization time; M1 is not.
 motorbench::Parser usbParser;
 motorbench::Controller parserBody(output,true);
 const char* longLine="U1 123 SUBMIT 2 3 TASK 42 1 MOVE 250 80 100\n";
 motorbench::Parser::Event event=motorbench::Parser::Event::None;
 for(int i=0;longLine[i];++i)
   event=usbParser.feed((unsigned char)longLine[i],i<3?0:100,parserBody);
 assert(event==motorbench::Parser::Event::Line);
 motorbench::Parser oldParser;
 const char* oldLine="M1 9 1 1 STATUS\n";
 for(int i=0;oldLine[i];++i)
   event=oldParser.feed((unsigned char)oldLine[i],i<3?0:100,parserBody);
 assert(event==motorbench::Parser::Event::Malformed);
 puts("USB W1 owner, drive, cross-link STOP PASS");
 puts("wifi safety and neutral session continuity PASS");
}
