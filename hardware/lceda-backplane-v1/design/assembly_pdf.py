"""Chinese assembly map from the same placement data as the native PCB."""
from pathlib import Path
import json
from reportlab.pdfgen.canvas import Canvas
from reportlab.lib.units import mm
from reportlab.lib.pagesizes import A3, landscape
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont

R=Path(__file__).resolve().parents[1]
S=json.loads((R/'design/backplane.json').read_text(encoding='utf8'))
P=json.loads((R/'design/placement-pads.json').read_text())['pads']
parts={c['ref']:c for c in S['parts']}
legend={
'U1':('ESP32-S3 主控','元件朝上；USB朝板下；天线朝上'),
'U3':('左侧 AT8236 驱动','两排7针；1方焊盘；底部电容避让'),
'U4':('右侧 AT8236 驱动','两排7针；1方焊盘；底部电容避让'),
'U5':('GY-521 姿态模块','1=3V3 2=GND 3=SCL 4=SDA 8=INT'),
'U6':('鹿小班 DC-DC 电源板','4根M3×15；DC朝右；输入端子朝左'),
'J7':('INA226 R002 模块排母','从上到下：3V3/GND/SDA/SCL/ALERT'),
'RN1':('8×10k 共端排阻','1=公共GND；原接法不变'),
'J1':('LF 左前轮六芯原线','1红M2 2黑3V3 3黄B 4绿A 5蓝G 6白M1'),
'J2':('LR 左后轮六芯原线','1红M2 2黑3V3 3黄B 4绿A 5蓝G 6白M1'),
'J18':('RF 右前轮六芯原线','1红M2 2黑3V3 3黄B 4绿A 5蓝G 6白M1'),
'J19':('RR 右后轮六芯原线','1红M2 2黑3V3 3黄B 4绿A 5蓝G 6白M1'),
'J28':('3S 电池 DC 输入','1中心正极BAT_RAW；2外壳GND；3不接'),
'J29':('INA 采样 / 4A可选旁路','1=去IN+；2=从IN-返回；两针都是正极'),
'J30':('DC-DC 输入短线','1=VBAT；2=GND；接原3.81mm输入端子'),
'J9':('DC-DC 七线回供','1/2=5V；3/4/5=GND；6/7=3V3'),
'J16':('左驱动 2A 保险短环','2=VBAT → 外置2A保险 → 1=VM_LEFT'),
'J17':('右驱动 2A 保险短环','2=VBAT → 外置2A保险 → 1=VM_RIGHT'),
'J25':('水平舵机 SERVO1','从上到下：1 GND / 2 5V / 3 GPIO14'),
'J26':('俯仰舵机 SERVO2','从上到下：1 GND / 2 5V / 3 GPIO21'),
'J11':('I²C 扩展','从左到右：3V3 / GND / SDA8 / SCL9'),
'J15':('UART 扩展','从左到右：3V3 / GND / TX12 / RX13'),
'J24':('GPIO 扩展 / 舵机信号监测','从左到右：3V3 / GND / GPIO14 / GPIO21'),
'J20':('ESP 左侧22针镜像扩展','逐行对应U1.L1-L22；占用/特殊见第3页'),
'J21':('ESP 右侧22针镜像扩展','逐行对应U1.R1-R22；占用/特殊见第3页'),
'J22':('电源扩展 A','从上到下：3V3 / GND / 外部5V'),
'J23':('电源扩展 B','从左到右：3V3 / GND / 外部5V'),
'JP1':('ESP 5V / USB 隔离','接USB前拔下；电池运行时装上'),
'JP2':('3V3 单电源选择','仅一跳帽：1-2外部 / 2-3 ESP；断电切换'),
'H1':('底盘左前 M3孔','中心(7,5)，孔径3.5mm'),
'H2':('底盘右前 M3孔','中心(93,5)，孔径3.5mm'),
'H3':('底盘左后 M3孔','中心(7,63)，孔径3.5mm'),
'H4':('底盘右后 M3孔','中心(93,63)，孔径3.5mm'),
}
assert set(legend)==set(parts),set(parts)-set(legend)
pdfmetrics.registerFont(TTFont('CN',r'C:\Windows\Fonts\simsun.ttc',subfontIndex=0))
pdf=Canvas(str(R/'output/pdf/AETHER01_Chinese_Assembly.pdf'),pagesize=landscape(A3))
pdf.setTitle('AETHER-01 中文电子装配与线束图 - 实测孔距修订')
ox,oy,scale=42*mm,55*mm,1.9*mm
def pt(x,y):return ox+x*scale,oy+(100-y)*scale
def text(x,y,t,size=8,color='#172d42'):
 pdf.setFillColor(color);pdf.setFont('CN',size);pdf.drawString(x*mm,y*mm,t)
def label(x,y,t,size=8):
 pdf.setFillColor('#172d42');pdf.setFont('CN',size);pdf.drawCentredString(*pt(x,y),t)
def rect(bounds,fill='#f1f6f9',stroke='#91a3b1'):
 x1,y1,x2,y2=bounds;pdf.setStrokeColor(stroke);pdf.setFillColor(fill);pdf.setLineWidth(.6);pdf.rect(*pt(x1,y2),(x2-x1)*scale,(y2-y1)*scale,fill=1,stroke=1)
def path(points,color,width=1.5):
 pdf.setStrokeColor(color);pdf.setLineWidth(width);p=pdf.beginPath();p.moveTo(*pt(*points[0]))
 for q in points[1:]:p.lineTo(*pt(*q))
 pdf.drawPath(p)
def heading(title,page):
 text(16,279,title,19);text(16,270,'俯视元件面｜车头朝上｜100×100mm 四层｜电子装配图可放大查看，孔位核对使用单独1:1纸样',10)
 text(16,14,'AETHER-01 V1 · 2026-10-20 · 文件核对通过后仍须首件实物装配与温升验证',9)
 text(383,14,f'{page} / 3',9)
def base(showpads=True):
 rect((0,0,100,100),'#e9f1f0','#244e4c')
 for b,t,xy in [((16.51,43.34,44.45,100.5),'U1 ESP32-S3',(30,73)),((12,6,39,26),'J7 INA226 R002',(25,9)),((40,8,99.5,33.8),'U6 鹿小班 DC-DC',(70,27)),((55.75,38.69,71.35,59.09),'U5 GY-521',(64,52)),((50.6,65.37,73.6,83.87),'U3 左驱动',(62,76)),((74.6,65.37,97.6,83.87),'U4 右驱动',(86,76))]:rect(b);label(*xy,t,9)
 rect((21.59,37.1,39.37,43.34),'#fff0d9');label(30.5,40.8,'天线：勿压金属/线束',6.5)
 rect((0,28.5,14.4,37.5),'#d7dbe2');rect((.59,10.94,7.61,19.02),'#c6e4ed');rect((76.55,35.65,96.45,41.4),'#d9e7ec')
 pdf.setDash(3,2);pdf.setStrokeColor('#71818b');pdf.setLineWidth(.5);pdf.rect(*pt(-5,19.5),16*scale,9*scale,stroke=1,fill=0);pdf.setDash()
 label(30.5,105,'USB Type-C ↓ 板外留25mm插头空间',8)
 label(22,29,'J25   J26',7);label(5.5,21.5,'J29',8);label(5.7,34,'J28',8)
 label(14,14,'采样端子',7);label(14,17,'← 朝左',7)
 label(88,22,'原DC口朝右 →',7);label(45,22,'输入←',7)
 for c in S['parts']:
  ref=c['ref'];x,y=c['position_mm']
  if ref in ['U1','U3','U4','U5','U6','J7','J28','J29','J25','J26'] or ref.startswith('H'):continue
  dx,dy={'J9':(0,6),'J1':(4,4),'J18':(4,4),'J2':(4,-3),'J19':(4,-3),'J11':(5,4),'J15':(5,4),'RN1':(11,2),'J20':(-3,-2),'J21':(2,-2),'J16':(0,8),'J17':(0,-4),'J30':(0,5),'JP2':(3,0)}.get(ref,(0,-2))
  label(x+dx,y+dy,ref,7.5)
 if showpads:
  for p in P:
   if p['ref']=='U6' or p['ref'].startswith('H'):continue
   pdf.setStrokeColor('#597d8c');pdf.setFillColor('#ffffff');pdf.circle(*pt(p['x'],p['y']),(.42 if p['pin']!='1' else .6)*scale,stroke=1,fill=1)
   if p['pin'] in ('1','L1','R1'):
    pdf.setFillColor('#172d42');pdf.setFont('CN',5);pdf.drawString(*pt(p['x']-.8,p['y']-1),'1')
 for i,(x,y) in enumerate([(7,5),(93,5),(7,63),(93,63)]+S['power_module']['hole_centres_mm']):
  pdf.setFillColor('#ffffff');pdf.setStrokeColor('#c4671f');pdf.circle(*pt(x,y),1.75*scale,stroke=1,fill=1)
  label(x,y-2.3,'H'+str(i+1) if i<4 else 'U6.'+str(i-3),6)
heading('AETHER-01 中文装配图：模块方向与全部接口',1);base()
text(248,253,'编号 / 中文用途 / 关键针脚（按本页俯视焊盘）',11)
order=['U1','U3','U4','U5','U6','J7','RN1','J1','J18','J2','J19','J28','J29','J30','J9','J16','J17','J25','J26','J11','J15','J24','J20','J21','J22','J23','JP1','JP2','H1','H2','H3','H4']
for i,ref in enumerate(order):
 y=245-i*6.8;text(248,y,ref+' '+legend[ref][0],8.5);text(248,y-3.2,legend[ref][1],7.5)
text(21,38,'U6孔中心：(43,10.65) / (96.5,10.65) / (43,31.15) / (96.5,31.15) mm',9)
text(21,31,'中心距53.5×20.5，Ø3.5；螺钉/铜柱最大外径6mm。孔外禁铜包络6.5mm。',9)
text(21,24,'INA元件面朝下，J7排母≥11mm；采样线预接好并绝缘支撑，维修时拔出模块再拧端子。',9)
pdf.showPage()
heading('AETHER-01 线束实装走向：左侧采样、上沿输入、右侧回供',2);base(False)
red='#cf3f42';orange='#d77b22';black='#293e4d';purple='#8255b9';blue='#1874aa';green='#35834d'
# Harness paths are installation corridors, not PCB traces or unverified module pad coordinates.
path([(-19,33),(-2,33),(0,33)],red,3);label(-12,29,'电池→4A保险',7)
path([(5.5,13),(-10,13),(-12,11),(12,11)],red,2);label(15,11,'IN+',6)
path([(5.5,16.96),(-7,20),(-10,24),(-6,24),(12,24)],orange,2);label(15,24,'IN-',6)
label(-6,25,'20AWG / 外伸15mm',7)
# DCDC input rises beside its left edge and turns along the forward board edge.
pdf.setDash(4,3);path([(4.8,41.5),(-3,41.5),(-3,-10),(41,-10)],blue,2.4);pdf.setDash();path([(41,-10),(41,6),(41,20)],blue,2.4)
label(26,-7,'J30 两芯输入：虚线在背面走，前沿升起',8)

text(248,252,'线色图例与接线端点',12)
notes=[(red,'① 电池输入','3S正极→外置4A保险→J28中心；负极→J28外壳。'),
 (red,'② INA 上游','J29.1 BAT_RAW → INA端子 IN+；20AWG。'),
 (orange,'③ INA 下游','INA端子 IN- → J29.2 VBAT；20AWG。'),
 (blue,'④ DC-DC 输入两芯','J30.1→原3.81mm输入+；J30.2→输入-。'),
 (purple,'⑤ DC-DC 七线回供','绿色5V排针×2→J9.1/2；黑GND×3→J9.3/4/5；'),
 (purple,'','黄色3V3×2→J9.6/7；每针独立22AWG，不分叉。'),
 (green,'⑥ 左右驱动保险环','J16.2→外置2A保险→J16.1；J17同样2→1。')]
for i,(col,title,desc) in enumerate(notes):
 y=239-i*15;text(248,y,title,10,col);text(248,y-6,desc,8.5)
# Three colored ribbons represent 2/3/2 independent conductors, fully expanded in the pin diagram.
for i,(color,x0,x1,n) in enumerate([(red,76,101,2),(black,50,104,3),(orange,63,107,2)]):
 path([(x0,10),(x0,14+i*3),(x1,14+i*3),(x1,34+i*3),(94-i*5,38)],color,2.2)
label(83,12,'输出组：GND / 3V3 / 5V / VIN',6)
for x,t in [(76,'5V×2'),(56,'GND×3'),(64,'3V3×2')]:label(x,17,t,6.5)
for x,y,side in [(5.5,50,-1),(95,90,1)]:
 reach=8 if side>0 else 12
 path([(x,y+3.96),(x+side*reach,y+3.96),(x+side*(reach+2),y),(x+side*reach,y-4),(x,y)],green,2)
 label(x+side*(8 if side>0 else 13),y-6,'2A保险',7)
text(248,124,'J9 俯视针序：右端方焊盘为1，向左递增',10)
for i in range(7):
 x=252+i*20;col=red if i<2 else black if i<5 else orange
 text(x,114,str(i+1),10,col);text(x,107,'5V' if i<2 else 'GND' if i<5 else '3V3',9,col)
text(248,95,'上图七线用三组带表示；每组2/3/2根各自独立连接。',9)
text(248,86,'模块针组/端子为接线示意，按原板丝印接线，非精确焊孔坐标。',8.5)
for i,t in enumerate(['安装顺序与三维净空：',
'• U6用15mm铜柱；底部DC座留空，先接线后锁螺钉。',
'• 输入线从左缘下翻至背面，前沿升起后贴U6固定。',
'• 背面线中心约Z=-5mm；前沿升起后线底≥25mm。',
'• J9贴U6上方/右外侧；背面线不进入天线禁布区。',
'• INA线留70–100mm；服务圈沿高度展开，勿绷紧。',
'• 软线外径≤2.5mm，弯曲半径≥10mm；左侧留15mm、',
'   上方留30mm线束空间，避开H1铜柱和J28插头通道。',
'• INA维修先拔J30、移开末端软线，再拔模块拧端子。']):text(248,75-i*5.6,t,8.5)
text(16,38,'INA选装互斥：不装INA时，J29.1与J29.2用4A连续额定JST VH / 20AWG短接线束连接。',10)
text(16,30,'装INA时必须拆掉旁路线束，整车电流经R002；J7五针仅逻辑信号。J16/J17、J29均不是正负电源口。',10,red)
pdf.showPage()
heading('AETHER-01 接口详表：44针扩展与装配顺序',3)
text(18,253,'J20 / ESP左排（上→下）',12);text(150,253,'J21 / ESP右排（上→下）',12)
u=parts['U1'];names=u['pin_names'];nets=u['nets']
def role(n,name):
 if name in ['3V3','5VIN','GND']:return '电源'
 if name in ['GPIO35','GPIO36','GPIO37']:return '存储器保留，勿默认空闲'
 if name in ['GPIO0','GPIO3','GPIO45','GPIO46','GPIO19','GPIO20','EN','TX0','RX0']:return '启动/USB/下载特殊'
 if n.startswith('I2C') or n in ['INA_ALERT_N','MPU_INT']:return '传感器占用'
 if n.startswith('SERVO'):return '舵机预留'
 if n.startswith('UART'):return 'UART共享'
 if any(n.startswith(w+'_') for w in ['LF','LR','RF','RR']):return '电机/编码器占用'
 if name=='GPIO48':return '板载LED占用'
 return '核对原模块功能后复用'
for side,x in [('L',18),('R',150)]:
 text(x,243,'序号   标识          网络 / 用途',9)
 for i in range(22):
  p=side+str(i+1);n=nets[p];t=names[p];y=234-i*8.3
  text(x,y,f'{i+1:02}   {t}',10);text(x+39,y,n,8.8);text(x+39,y-3.5,role(n,t),7.5)
text(286,253,'关键装配步骤',12)
steps=['1. 按单独1:1纸样核对实测53.5×20.5孔组。',
'2. 焊RN1、插件和排母，再插拔模块检查。',
'3. 电机座先插原线，逐色核对再定方向焊接。',
'4. INA先接端子、绝缘支撑，再元件面朝下插J7。',
'5. 电源板先接输入/七线输出，再用铜柱固定。',
'6. 保险环、INA采样或旁路线束只按对应端口安装。',
'7. 断电核对极性、组内导通、组间无短路。',
'8. 限流上电测5V/3V3，再插ESP和其他模块。',
'9. USB前拔JP1；JP2仅一个跳帽，不带电切换。',
'10. 四轮离地检查方向/编码器/STOP及实际温升。']
for i,t in enumerate(steps):text(286,239-i*12,t,9)
text(286,99,'方向与电气边界',12)
for i,t in enumerate(['车体+X向前，+Y向左，+Z向上。',
'GY：原始Y向前，X向右，Z向上。',
'整车连续设计4A，单ZH电机触点≤1A。',
'外部3V3传感器/扩展支线合计≤0.5A。',
'INA可选旁路时不再测整车电流。',
'J30/J9、原保险及全部GPIO映射保持不变。',
'输出排针组内同网在断电时逐针核对。',
'未进行实物装配、温升、振动测试。']):text(286,87-i*7,t,9)
pdf.showPage();pdf.save()
assert len(legend)==32 and S['power_module']['hole_pitch_mm']==[53.5,20.5]
print(R/'output/pdf/AETHER01_Chinese_Assembly.pdf')
