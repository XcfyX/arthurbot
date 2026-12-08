"""Print-scale mounting template from the verified native design dimensions."""
from pathlib import Path
import json
from reportlab.pdfgen.canvas import Canvas
from reportlab.lib.units import mm
from reportlab.lib.pagesizes import A4
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont

ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/'output/pdf';OUT.mkdir(parents=True,exist_ok=True)
pdfmetrics.registerFont(TTFont('CN',r'C:\Windows\Fonts\simsun.ttc',subfontIndex=0))
pdf=Canvas(str(OUT/'MiBot9_Backplane_V1_mounting_1to1.pdf'),pagesize=A4)
pdf.setTitle('MiBot 9 Backplane V1 - 1:1 mounting template')
pdf.setFont('CN',15);pdf.drawString(20*mm,274*mm,'AETHER-01 / MiBot 9 四层版 安装纸样 1:1')
pdf.setFont('CN',10);pdf.drawString(20*mm,264*mm,'打印：实际大小 / 100%；关闭“适合页面”。先核对下方 50 mm 标尺。')
pdf.drawString(20*mm,257*mm,'俯视图，元件面朝上；尺寸单位 mm。虚线区域供模块和 USB 空间核对。')
ox,oy=55*mm,140*mm
def pt(x,y):return ox+x*mm,oy+(100-y)*mm
def line(x1,y1,x2,y2):pdf.line(*pt(x1,y1),*pt(x2,y2))
def box(x1,y1,x2,y2):pdf.rect(*pt(x1,y2),(x2-x1)*mm,(y2-y1)*mm)
def label(x,y,text,size=7):pdf.setFont('Helvetica',size);pdf.drawCentredString(*pt(x,y),text)
pdf.setStrokeColorRGB(0,0,0);pdf.setLineWidth(.2*mm);box(0,0,100,100)
for i,(x,y) in enumerate([(7,5),(93,5),(7,63),(93,63)]):
 pdf.circle(*pt(x,y),1.75*mm,stroke=1,fill=0)
 pdf.setLineWidth(.1*mm);line(x-3,y,x+3,y);line(x,y-3,x,y+3)
 label(x+(6 if y<10 else -4 if x<50 else -6),y-3,'H'+str(i+1),6)
pdf.setDash(2*mm,1*mm);pdf.setStrokeColorRGB(.3,.3,.3)
# Exact ESP geometry from the archived original Metric PDF.
box(16.51,43.34,44.45,100.50);box(21.59,37.10,39.37,43.34)
pdf.setDash()
for x in (17.78,43.18):
 for i in range(22):pdf.circle(*pt(x,45.25+i*2.54),.5*mm,stroke=1,fill=0)
label(30.48,71,'ESP32-S3');label(30.48,40,'ANTENNA',6)
for pad in json.loads((ROOT/'design/placement-pads.json').read_text())['pads']:
 if pad['ref']=='U1' or pad['ref'].startswith('H'):continue
 if pad['ref']=='U6':
  pad=dict(pad);pad['x'],pad['y']=[(43,10.65),(96.5,10.65),(43,31.15),(96.5,31.15)][int(pad['pin'])-1]
 if pad['ref']=='J28':
  w,h=(1,3.5) if pad['pin']=='1' else (1,3) if pad['pin']=='2' else (3,1)
  pdf.roundRect(*pt(pad['x']-w/2,pad['y']+h/2),w*mm,h*mm,.5*mm,stroke=1,fill=0);continue
 radius=1.75 if pad['ref']=='U6' else .35 if pad['ref'] in ['J1','J2','J18','J19'] else .85 if pad['ref'] in ['J16','J17','J29','J30'] else .4 if pad['ref']=='RN1' else .5
 pdf.circle(*pt(pad['x'],pad['y']),radius*mm,stroke=1,fill=0)
for x,y,t in [(54,7,'LF'),(57,92,'LR'),(80,7,'RF'),(82,92,'RR'),(86,43,'J9: 7-WIRE'),(83,50,'I2C'),(83,59,'UART'),(68,92,'GPIO/SERVO'),(12.7,42,'L EXT'),(48.26,42,'R EXT'),(19,36.9,'J25'),(27,36.9,'J26'),(5,48,'DC-DC IN')]:label(x,y,t,6)
for ref,x in [('U3',52),('U4',76)]:
 pdf.setDash(2*mm,1*mm);box(x-1.4,65.37,x+21.6,83.87);pdf.setDash()
 label(x+10.1,75,ref+' AT8236',7)
pdf.setDash(2*mm,1*mm)
box(16,100.5,45,125.5);label(30.5,113,'USB PLUG SPACE',7)
box(-5,10.5,11,19.5);box(12,6,39,26);label(26,15,'INA226 / DOWN',6);label(26,18,'< SHUNT / J7 >',5.5)
box(55.75,38.69,71.35,59.09);label(64,50,'GY-521 / UP',7)
box(40,8,99.5,33.8);label(70,18,'DC-DC 59.5 x 25.8',7);label(70,22,'4x M3 / 15 mm STANDOFF',6);label(92,26,'DC >',6)
# Servo mating housings (7.82 x 2.50), plus reserved 9 x 3.5 clearance envelopes.
for x in (19,27):
 box(x-1.25,27.13,x+1.25,34.95)
 box(x-1.75,26.54,x+1.75,35.54)
 label(x-2.6,28.5,'G',5);label(x-2.6,31.04,'5',5);label(x-2.6,33.58,'S',5)
box(0,28.5,14.4,37.5);label(7,26,'J28 DC IN',6);box(-25,28.5,0,37.5);label(-12.5,32,'PLUG',6);label(5.5,22,'J29 SHUNT',6)
pdf.setDash();pdf.setStrokeColorRGB(0,0,0);pdf.setLineWidth(.1*mm)
# Four mounting-hole dimensions, measured to hole centres.
line(7,-6,93,-6);line(7,-8,7,1.5);line(93,-8,93,1.5);label(50,-7,'86.00',8)
line(107,5,107,63);line(96.5,5,109,5);line(96.5,63,109,63)
pdf.setFont('Helvetica',8);pdf.drawString(*pt(109,35),'58.00')
label(50,-12,'PCB 100.00 x 100.00 / 8 x dia.3.50 NPTH',8)
label(70,26,'53.50 x 20.50 HOLE CENTRES',6)
pdf.setFont('CN',10)
notes=[
 '孔中心：H1 (7,5)、H2 (93,5)、H3 (7,63)、H4 (93,63)。原点为板左上角。',
 '背板建议 M3×10 mm 铜柱；先用纸样确认底盘孔组及轮子/线束净空。',
 'ESP 两排25.40；AT两排20.20；排针距2.54。USB朝板下边。',
 '电源板四孔：(43,10.65)/(96.5,10.65)/(43,31.15)/(96.5,31.15)。',
 '电源板15mm架高，DC朝右；INA元件面朝下、端子朝左，J7针1在上。',
 'J29：INA采样线束或4A VH短接线束二选一；两脚均为正极，不接地。',
 'J29针1(5.5,13)、针2(5.5,16.96)；左侧留15mm线束外伸及30mm高度。']
for i,n in enumerate(notes):pdf.drawString(20*mm,(102-i*6.5)*mm,n)
pdf.setLineWidth(.3*mm);pdf.line(20*mm,45*mm,70*mm,45*mm)
for x in (20,70):pdf.line(x*mm,43*mm,x*mm,47*mm)
pdf.setFont('Helvetica',9);pdf.drawCentredString(45*mm,38*mm,'50.00 mm calibration bar')
pdf.showPage();pdf.save()
assert abs(100*mm-283.46456692913387)<1e-8
print(OUT/'MiBot9_Backplane_V1_mounting_1to1.pdf')
