import sys,re,base64,struct; import os; HERE=os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0,HERE)
import skia, numpy as np, digits
src=open(os.path.join(HERE,'..','..','src','com','adrien','aodwallpaper2','ClockDigits.java')).read()
D=re.findall(r'^\s+"([A-Za-z0-9+/=]+)"',src,re.M)
def decode(b):
    raw=base64.b64decode(b); n=len(raw)//2; s=struct.unpack('>%dh'%n,raw); i=0; p=skia.Path(); p.setFillType(skia.PathFillType.kEvenOdd)
    while i<n:
        c=s[i]; i+=1
        for j in range(c):
            x,y=s[i]/16.,s[i+1]/16.; i+=2
            (p.moveTo if j==0 else p.lineTo)(x,y)
        p.close()
    return p
def ras(p,sc):
    S=skia.Surface(int(260*sc),int(1020*sc)); c=S.getCanvas(); c.clear(0); q=skia.Path(p); m=skia.Matrix(); m.setScale(sc,sc); m.postTranslate(20*sc,5*sc); q.transform(m); q.setFillType(skia.PathFillType.kEvenOdd)
    c.drawPath(q,skia.Paint(AntiAlias=True,Color=skia.ColorWHITE)); return S.makeImageSnapshot().toarray()[...,0].astype(float)
res=[]
for n in range(10):
    a=ras(digits.digit(n),3.0); b=ras(decode(D[n]),3.0)
    res.append(round(float(np.minimum(a,b).sum()/np.maximum(a,b).sum()),5))
print(res)
