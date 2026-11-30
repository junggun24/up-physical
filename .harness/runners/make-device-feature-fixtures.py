#!/usr/bin/env python3
"""Generate small original synthetic videos and their declared (not inferred) data.

Uses only Python's standard library and the existing FFmpeg executable. Never
reads user media. The spec does not contain its own checksum.
"""
from pathlib import Path
import hashlib,json,math,subprocess

ROOT=Path(__file__).resolve().parents[2]
OUT=ROOT/'app/app/src/androidTest/assets/device-feature-v1'
W,H,FPS,COUNT=640,360,30,90
MODEL_ID='synthetic-device-feature-v1'
PREFIX='8f5e1d30-4618-4d31-9b75-20261118'
EDGES=[(11,12),(11,13),(13,15),(12,14),(14,16),(11,23),(12,24),(23,24),(23,25),(25,27),(27,29),(29,31),(24,26),(26,28),(28,30),(30,32),(15,17),(15,19),(15,21),(16,18),(16,20),(16,22)]
GLYPHS={
'A':['01110','10001','10001','11111','10001','10001','10001'],'B':['11110','10001','10001','11110','10001','10001','11110'],
'C':['01111','10000','10000','10000','10000','10000','01111'],'D':['11110','10001','10001','10001','10001','10001','11110'],
'E':['11111','10000','10000','11110','10000','10000','11111'],'F':['11111','10000','10000','11110','10000','10000','10000'],
'G':['01111','10000','10000','10111','10001','10001','01111'],'H':['10001','10001','10001','11111','10001','10001','10001'],
'I':['11111','00100','00100','00100','00100','00100','11111'],'J':['00111','00010','00010','00010','10010','10010','01100'],
'K':['10001','10010','10100','11000','10100','10010','10001'],'L':['10000','10000','10000','10000','10000','10000','11111'],
'M':['10001','11011','10101','10101','10001','10001','10001'],'N':['10001','11001','11001','10101','10011','10011','10001'],
'O':['01110','10001','10001','10001','10001','10001','01110'],'P':['11110','10001','10001','11110','10000','10000','10000'],
'Q':['01110','10001','10001','10001','10101','10010','01101'],'R':['11110','10001','10001','11110','10100','10010','10001'],
'S':['01111','10000','10000','01110','00001','00001','11110'],'T':['11111','00100','00100','00100','00100','00100','00100'],
'U':['10001','10001','10001','10001','10001','10001','01110'],'V':['10001','10001','10001','10001','10001','01010','00100'],
'W':['10001','10001','10001','10101','10101','10101','01010'],'X':['10001','10001','01010','00100','01010','10001','10001'],
'Y':['10001','10001','01010','00100','00100','00100','00100'],'Z':['11111','00001','00010','00100','01000','10000','11111'],
'1':['00100','01100','00100','00100','00100','00100','01110'],'2':['01110','10001','00001','00010','00100','01000','11111'],
'3':['11110','00001','00001','01110','00001','00001','11110'],'-':['00000','00000','00000','11111','00000','00000','00000'],
}
def dot(im,x,y,color,r=3):
 for yy in range(max(0,int(y)-r),min(H,int(y)+r+1)):
  for xx in range(max(0,int(x)-r),min(W,int(x)+r+1)):
   if (xx-x)**2+(yy-y)**2<=r*r:im[(yy*W+xx)*3:(yy*W+xx)*3+3]=bytes(color)
def line(im,a,b,color=(240,240,240),r=1):
 steps=max(1,int(max(abs(b[0]-a[0]),abs(b[1]-a[1]))))
 for i in range(steps+1):dot(im,a[0]+(b[0]-a[0])*i/steps,a[1]+(b[1]-a[1])*i/steps,color,r)
def text(im,value,x=12,y=12,scale=2):
 for char in value:
  for row,bits in enumerate(GLYPHS.get(char, ['00000']*7)):
   for column,bit in enumerate(bits):
    if bit=='1':
     for sy in range(scale):
      for sx in range(scale):
       xx=x+column*scale+sx;yy=y+row*scale+sy
       if 0<=xx<W and 0<=yy<H:im[(yy*W+xx)*3:(yy*W+xx)*3+3]=b'\xff\xff\xff'
  x+=6*scale
def point(x,y,z=0):return [round(x,6),round(y,6),round(z,6),1.0]
def wave(i):
 p=[point(0,-.75,-.06),point(-.035,-.78,-.05),point(-.045,-.78,-.05),point(-.055,-.78,-.05),point(.035,-.78,-.05),point(.045,-.78,-.05),point(.055,-.78,-.05),point(-.085,-.75,0),point(.085,-.75,0),point(-.03,-.70,-.05),point(.03,-.70,-.05)]
 angle=-math.pi/2+.6*math.sin(2*math.pi*i/COUNT)
 wrist=point(-.38+.26*math.cos(angle),-.70+.26*math.sin(angle),0)
 p += [point(-.20,-.48),point(.20,-.48),point(-.38,-.70),point(.27,-.22),wrist,point(.25,.04)]
 for dx,dy in [(-.025,-.04),(.025,.025),(-.005,-.05),(.005,.04),(.025,-.015),(-.025,.015)]:
  base=wrist if len(p)%2==1 else p[16];p.append(point(base[0]+dx,base[1]+dy))
 p += [point(-.11,0),point(.11,0),point(-.11,.39),point(.11,.39),point(-.11,.78),point(.11,.78),point(-.12,.81,.06),point(.12,.81,.06),point(-.15,.81,-.15),point(.15,.81,-.15)]
 assert len(p)==33
 image=[point((320+v[0]*145)/W,(185+v[1]*145)/H,0) for v in p]
 return p,image
def court_players(ms,doubles):
 step=ms/500
 rows=[('A1',.35+.012*step,.74-.012*step),('B1',.46+.009*step,.27+.008*step)]
 if doubles:rows += [('A2',.61-.009*step,.67-.008*step),('B2',.59-.008*step,.34+.009*step)]
 return [(name,round(x,6),round(y,6)) for name,x,y in rows]
def encode(path,kind):
 cmd=['ffmpeg','-v','error','-y','-f','rawvideo','-pixel_format','rgb24','-video_size',f'{W}x{H}','-framerate',str(FPS),'-i','pipe:0','-an','-c:v','libx264','-profile:v','baseline','-pix_fmt','yuv420p','-bf','0','-g','30','-crf','20','-movflags','+faststart',str(path)]
 process=subprocess.Popen(cmd,stdin=subprocess.PIPE)
 declared=[]
 for i in range(COUNT):
  im=bytearray(bytes((28,39,43))*(W*H));text(im,'TEST - SYNTHETIC - NOT A MODEL PREDICTION')
  if kind=='wave':
   points,image=wave(i);xy=[(v[0]*W,v[1]*H) for v in image]
   for a,b in EDGES:line(im,xy[a],xy[b],(80,190,240),2)
   for x,y in xy:dot(im,x,y,(245,180,90),3)
   declared.append({'ordinal':i,'world':points,'image':image})
   text(im,'KNOWN GENERATED JOINTS',12,332,2)
  else:
   corners=[(.15,.85),(.85,.85),(.70,.15),(.30,.15)]
   for a,b in zip(corners,corners[1:]+corners[:1]):line(im,(a[0]*W,a[1]*H),(b[0]*W,b[1]*H),r=2)
   line(im,(.225*W,.5*H),(.775*W,.5*H),(180,190,180),1)
   for name,x,y in court_players(i*1000/FPS,kind=='doubles'):
    color=(90,180,255) if name.startswith('A') else (255,170,80)
    dot(im,x*W,y*H,color,8);text(im,name,int(x*W)+10,int(y*H)-7,1)
   ms=i*1000/FPS
   anchors=[(0,.35,.74),(500,.362,.728),(1000,.52,.53),(1500,.487,.294),(3000,.422,.668)]
   for a,b in zip(anchors,anchors[1:]):
    if a[0]<=ms<=b[0]:
     t=(ms-a[0])/(b[0]-a[0]);dot(im,(a[1]+(b[1]-a[1])*t)*W,(a[2]+(b[2]-a[2])*t)*H,(250,235,40),4);break
   text(im,'GENERATED '+kind.upper()+' COURT',12,332,2)
  process.stdin.write(im)
 process.stdin.close();assert process.wait()==0
 probe=json.loads(subprocess.check_output(['ffprobe','-v','error','-select_streams','v:0','-show_entries','stream=width,height,duration,nb_frames,time_base','-show_entries','frame=best_effort_timestamp_time','-of','json',str(path)],text=True))
 assert len(probe['frames'])==COUNT and int(probe['streams'][0]['nb_frames'])==COUNT
 times=[round(float(f['best_effort_timestamp_time'])*1_000_000) for f in probe['frames']]
 return declared,times
def main():
 OUT.mkdir(parents=True,exist_ok=True)
 fixtures=[]
 for index,kind in enumerate(['wave','singles','doubles'],1):
  name=kind+'.mp4';path=OUT/name;frames,times=encode(path,kind)
  labels={'wave':'[테스트] 합성 팔 흔들기 - 분석 실측 아님','singles':'[테스트] 합성 코트 단식','doubles':'[테스트] 합성 코트 복식'}
  fixture={'captureId':PREFIX+f'01{index:02d}','sessionId':PREFIX+'0001','deviceId':PREFIX+'0099','movement':labels[kind],'kind':kind,'videoAsset':'device-feature-v1/'+name,'videoSha256':hashlib.sha256(path.read_bytes()).hexdigest(),'videoBytes':path.stat().st_size,'durationMs':3000,'width':W,'height':H,'fps':FPS,'expectedPtsUs':times,'frames':frames}
  if kind!='wave':
   fixture['courtCorners']=[{'x':x,'y':y} for x,y in [(.15,.85),(.85,.85),(.70,.15),(.30,.15)]]
   fixture['players']=[{'positionMs':ms,'playerId':name,'point':{'x':x,'y':y}} for ms in [500,1000,1500] for name,x,y in court_players(ms,kind=='doubles')]
   fixture['events']=[{'positionMs':500,'kind':'SHOT','point':{'x':.362,'y':.728}},{'positionMs':1000,'kind':'BALL','point':{'x':.52,'y':.53}},{'positionMs':1000,'kind':'BOUNCE','point':{'x':.52,'y':.53}},{'positionMs':1500,'kind':'SHOT','point':{'x':.487,'y':.294}}]
  fixtures.append(fixture)
 spec={'schemaVersion':1,'modelId':MODEL_ID,'generatorSha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),'provenance':'declared synthetic geometry; not a learned prediction or real-person measurement','fixtures':fixtures}
 target=OUT/'spec.json';target.write_text(json.dumps(spec,ensure_ascii=False,separators=(',',':'))+'\n')
 debug_spec=ROOT/'app/app/src/debug/assets/device-feature-v1/spec.json'
 debug_spec.parent.mkdir(parents=True,exist_ok=True);debug_spec.write_bytes(target.read_bytes())
 print(json.dumps({'specSha256':hashlib.sha256(target.read_bytes()).hexdigest(),'fixtures':[{k:f[k] for k in ['captureId','kind','videoBytes','videoSha256']} for f in fixtures]},ensure_ascii=False))
if __name__=='__main__':main()
