from pathlib import Path
import re,math,sys
from reportlab.pdfgen import canvas
from reportlab.lib.colors import HexColor,white
from reportlab.lib.units import mm
root=Path(sys.argv[1])
c=canvas.Canvas(sys.argv[2],pagesize=(400*mm,400*mm))
def layer(name,color):
 s=(root/name).read_text();assert '%FSLAX45Y45*%' in s and '%MOMM*%' in s
 ap={int(n):(typ,[float(x) for x in v.split('X')]) for n,typ,v in re.findall(r'%ADD(\d+)([CR]),([\d.X]+)\*%',s)}
 x=y=0;sel=None;region=False;path=None;mode=1
 c.setStrokeColor(color);c.setFillColor(color);c.setLineCap(1);c.setLineJoin(1)
 for line in s.splitlines():
  if line=='G36*':region=True;path=c.beginPath();continue
  if line=='G37*':c.drawPath(path,fill=1,stroke=0,fillMode=0);region=False;continue
  a=re.fullmatch(r'(?:G54)?D(\d+)\*',line)
  if a:sel=int(a[1]);continue
  g=re.match(r'G0([123])',line)
  if g:mode=int(g[1])
  m=re.search(r'X(-?\d+)Y(-?\d+)(?:I(-?\d+)J(-?\d+))?D0([123])\*',line)
  if not m:continue
  nx,ny=int(m[1])/1e5,int(m[2])/1e5;op=int(m[5]);pts=[(nx,ny)]
  if mode in (2,3) and op==1 and m[3] is not None:
   cx,cy=x+int(m[3])/1e5,y+int(m[4])/1e5;r=math.hypot(x-cx,y-cy);a0=math.atan2(y-cy,x-cx);da=math.atan2(ny-cy,nx-cx)-a0
   if mode==3:
    while da<=0:da+=2*math.pi
   else:
    while da>=0:da-=2*math.pi
   count=max(2,math.ceil(abs(da)*r/.04));pts=[(cx+r*math.cos(a0+da*i/count),cy+r*math.sin(a0+da*i/count)) for i in range(1,count+1)]
  if region:
   if op==2:path.moveTo(nx,ny)
   else:
    for xx,yy in pts:path.lineTo(xx,yy)
  elif op==1:
   typ,v=ap[sel];assert typ=='C';c.setLineWidth(v[0]);p=c.beginPath();p.moveTo(x,y)
   for xx,yy in pts:p.lineTo(xx,yy)
   c.drawPath(p,stroke=1)
  elif op==3:
   typ,v=ap[sel]
   if typ=='C':c.circle(nx,ny,v[0]/2,fill=1,stroke=0)
   else:c.rect(nx-v[0]/2,ny-v[1]/2,v[0],v[1],fill=1,stroke=0)
  x,y=nx,ny

def drills():
 c.setFillColor(white)
 for name in ['Drill_PTH_Through.DRL','Drill_PTH_Through_Via.DRL','Drill_NPTH_Through.DRL']:
  s=(root/name).read_text();tools={int(n):float(d) for n,d in re.findall(r'T(\d+)C([\d.]+)',s)};sel=None
  for line in s.splitlines():
   m=re.fullmatch(r'T(\d+)',line)
   if m:sel=int(m[1])
   m=re.fullmatch(r'X(-?[\d.]+)Y(-?[\d.]+)',line)
   if m:c.circle(float(m[1]),float(m[2]),tools[sel]/2,fill=1,stroke=0)
   m=re.fullmatch(r'X(-?[\d.]+)Y(-?[\d.]+)G85X(-?[\d.]+)Y(-?[\d.]+)',line)
   if m:
    c.setStrokeColor(white);c.setLineCap(1);c.setLineWidth(tools[sel]);c.line(*map(float,m.groups()))
for copper,silk,title in [('Gerber_TopLayer.GTL','Gerber_TopSilkscreenLayer.GTO','TOP copper + silk (viewed from top)'),('Gerber_InnerLayer1.G1',None,'L2 copper + GND'),('Gerber_InnerLayer2.G2',None,'L3 signal + ground'),('Gerber_BottomLayer.GBL','Gerber_BottomSilkscreenLayer.GBO','BOTTOM copper + silk (viewed from top; unmirrored)')]:
 c.setFont('Helvetica',12);c.drawString(30*mm,385*mm,title);c.saveState();c.translate(30*mm,365*mm);c.scale(3.4*mm,3.4*mm);c.setFillColor(HexColor('#1b2926'));c.rect(0,-100,100,100,fill=1,stroke=0);layer(copper,HexColor('#b6ba6a'));layer(silk,white) if silk else None;drills();c.restoreState();c.showPage()
c.save();print('4 layer reviews rendered; source Gerber files unchanged')
