"""v119 digit geometry, traced from the HyperOS 4 reference (2050).  Units: H = 1000, top of the round digits at y = 0."""
import skia, math, numpy as np
from scipy.interpolate import PchipInterpolator
U=skia.PathOp
K=0.7502          # units per photo pixel (photo digit height 1333 px  ->  1000 units)
H=1000.; PITCH=188.
T=54.             # thick stroke
HAIR=7.           # hairline (arm of the 2, stem of the 5)
SLAB=56.; FLAG=50.
def poly(pts):
    p=skia.Path(); p.moveTo(*pts[0])
    for q in pts[1:]: p.lineTo(*q)
    p.close(); return p
def op(a,b,o): return skia.Op(a,b,o)
def uni(*ps):
    r=ps[0]
    for p in ps[1:]: r=op(r,p,U.kUnion_PathOp)
    return r
def sub(a,b): return op(a,b,U.kDifference_PathOp)
def isect(a,b): return op(a,b,U.kIntersect_PathOp)
def rect(l,t,r,b): return skia.Path.Rect(skia.Rect(l,t,r,b))
def rrect(l,t,r,b,rad): return skia.Path.RRect(skia.RRect.MakeRectXY(skia.Rect(l,t,r,b),rad,rad))
def cap(l,t,r,b): rr=min(r-l,b-t)/2; return rrect(l,t,r,b,rr)
def smooth(pts,n=14):
    """pchip through the points (parametrised by chord length), dense polyline"""
    P=np.array(pts,float); d=np.r_[0,np.cumsum(np.hypot(*np.diff(P,axis=0).T))]
    fx=PchipInterpolator(d,P[:,0]); fy=PchipInterpolator(d,P[:,1])
    t=np.linspace(0,d[-1],max(8,int(d[-1]/ (K*3))))
    return list(zip(fx(t),fy(t)))
def flipv(pts): return [(x,H-y) for x,y in pts]
def shift(pts,dx=0,dy=0): return [(x+dx,y+dy) for x,y in pts]

# ---------------------------------------------------------------- the 0 : tabulated caps (photo px; depth below the top, half width)
_OD=[0,3,9,15,21,27,33,39,45,51,57,63,69,75,81,87,93,99,105,112,130,160]
_OH=[0,31,47,59,68,75,80,85.5,90.5,94,97.5,100.5,103,105,107,108.5,110,111,112,113,114.2,114.5]
_ID=[5.5,9,15,21,27,33,39,45,51,57,63,80,110]
_IH=[0,15,25.5,31,34.5,36.5,38.5,39.5,41,42,42.5,42.7,42.7]
OHW=_OH[-1]*K; IHW=_IH[-1]*K       # 85.9, 32.0
fo=PchipInterpolator([d*K for d in _OD],[h*K for h in _OH]); fi=PchipInterpolator([d*K for d in _ID],[h*K for h in _IH])
def _cap_pts(prof,dmax,hwscale,cx,N=40):
    ds=np.linspace(prof.x[0],dmax,N); return [(cx-float(prof(d))*hwscale,d) for d in ds],[(cx+float(prof(d))*hwscale,d) for d in ds]
def ring(cx,top,bot,ho,hi,cxi=None,tt=5.,tb=5.,sq=1.):
    """0-style ring: outer half width ho, counter half width hi centred on cxi; outer caps follow the measured 0 profile"""
    cxi=cx if cxi is None else cxi
    so=ho/OHW; si=hi/IHW
    # outer
    dm=_OD[-2]*K
    L,R=_cap_pts(fo,dm,so,cx); L=[(x,top+d) for x,d in L]; R=[(x,top+d) for x,d in R]
    Lb=[(x,bot-(y-top)) for x,y in L]; Rb=[(x,bot-(y-top)) for x,y in R]
    outer=L+Lb[::-1]+Rb+R[::-1]
    # inner
    dm=_ID[-2]*K
    ds=np.linspace(fi.x[0],dm,40)
    Li=[(cxi-float(fi(d))*si,top+tt-fi.x[0]+d) for d in ds]; Ri=[(cxi+float(fi(d))*si,top+tt-fi.x[0]+d) for d in ds]
    Lib=[(x,(top+tt)+(bot-tb)-y) for x,y in Li]; Rib=[(x,(top+tt)+(bot-tb)-y) for x,y in Ri]
    # Li runs top->down to dm; Lib is the mirror (bottom->up)
    inner=Li+Lib[::-1]+Rib+Ri[::-1]
    return sub(poly(outer),poly(inner))
def d0(): return ring(OHW,0,H,OHW,IHW,tt=4.5,tb=4.5)

# ---------------------------------------------------------------- the 2 : traced from the photo (px in the straightened frame, origin 541.7 / 462)
OX2,OY2=541.7,462.
def U2(pts): return [((x-OX2)*K,(y-OY2)*K) for x,y in pts]
_OUT2=[(553,740),(553,640),(553,590),(554,560),(556,549),(568,519),(580,500),(592,488),(604,480),(616,473),(628,469),(640,465),(652,463),(664,462),(676,463),(690,465),(704,470),(719,480),(729,488),(736,495),(742,503),(748,514),(752,527),(754,540),(755,560),
 (755,700),(755,800),(753,850),(751,900),(747,950),(740,1000),(730,1050),(716,1100),(698,1150),(680,1200),(662,1250),(643,1300),(626,1350),(610,1400),(597,1450),(586,1500),(578,1550),(571,1600),(566,1650),(563,1712)]
_INN2=[(550,1712),(551,1650),(553,1600),(557,1550),(562,1500),(568,1450),(574,1400),(585,1350),(596,1300),(608,1250),(623,1200),(637,1150),(649,1100),(661,1050),(669,1000),(675,950),(679,900),(680,850),(681,800),(682,750),(683,700),(683,600),(683,540),(679,520),(672,500),(664,490),(652,484),(640,482),(628,482),(616,486),(604,492),(592,501),(580,517),(568,545),(564,565),(562,600),(562,740)]
def main2(extend=None):
    o=smooth(U2(_OUT2)); i=smooth(U2(_INN2))
    return poly(o+i)
def d2():
    m=main2()
    capsule=cap(*[(553-OX2)*K,(706-OY2)*K,(620-OX2)*K,(917-OY2)*K])
    slab=rrect((546-OX2)*K,(1704-OY2)*K,(743-OX2)*K,(1780-OY2)*K,3.)
    return uni(m,capsule,slab)
def arch2():
    """the 2's top arch (outer/inner polylines down to the end of the arm) + the thick stroke extended straight to y"""
    o=smooth(U2(_OUT2[:25])); i=smooth(U2(_INN2[22:]))
    return o,i


# ---------------------------------------------------------------- shared pieces derived from the 2
def px(v): return OY2+v/K            # unit height -> photo y (2's frame)
def arch_poly(yend_v,dx=0.):
    """the 2's top arch (hairline arm on the left, thick stroke on the right), thick stroke straight down to yend_v; no terminal"""
    ye=px(yend_v)
    o=_OUT2[:25]+[(755,ye)]
    i=[(683,ye)]+[(683,600),(683,540),(679,520),(672,500),(664,490),(652,484),(640,482),(628,482),(616,486),(604,492),(592,501),(580,517),(568,545),(564,565),(562,600),(562,740)]
    return shift(smooth(U2(o))+smooth(U2(i)),dx,0)
def arch_capsule(dx=0.):
    return cap((553-OX2)*K+dx,(706-OY2)*K,(620-OX2)*K+dx,(917-OY2)*K)
def arch(yend_v,dx=0.): return uni(poly(arch_poly(yend_v,dx)),arch_capsule(dx))
def flip_path(p,yc=500.):
    m=skia.Matrix(); m.setScale(1,-1,0,yc); q=skia.Path(p); q.transform(m); return q
def rot180(p,xc,yc=500.):
    m=skia.Matrix(); m.setRotate(180,xc,yc); q=skia.Path(p); q.transform(m); return q

def d3():
    up=arch(540.)
    lo=flip_path(up)                                   # the lower arch is the upper one turned over: same stroke contrast, terminal bottom-left
    body=uni(up,lo)
    notch=skia.Path.Oval(skia.Rect(160.-4,500.-34,160.+26,500.+34))
    stub=rrect(44.,493.,114.,506.,6.5)                 # the waist: a hairline tongue
    return uni(body,stub)
def d1():
    xs=104.
    stem=rect(xs,4.,xs+T,H-10.)
    flag=poly([(xs+1,4.),(xs+1,70.),(xs-52,158.),(xs-56,146.)])
    return uni(stem,flag)
def d4():
    xs=104.
    stem=rect(xs,4.,xs+T,H-10.)
    diag=poly([(84.,4.),(xs+2,4.),(18.,692.),(0.,692.)])
    bar=rect(0.,688.,180.,688.+FLAG)
    return uni(stem,diag,bar)
def d7():
    dx=5.
    ye=px(990.)
    ytop=px(40.)
    o=[(755,ytop),(755,700),(755,800)]+_OUT2[27:-1]+[(563,1712),(562,ye)]
    i=[(549,ye),(550,1712)]+_INN2[1:23]+[(683,ytop)]
    dg=poly(shift(smooth(U2(o))+smooth(U2(i)),dx,0))
    flag=rect(4.,4.,170.,4.+FLAG)
    return uni(dg,flag)
def d8():
    top=ring(86.,0.,500.,80.,26.,tt=5.,tb=6.)
    bot=ring(86.,488.,H,OHW,IHW,tt=7.,tb=4.5)
    return uni(top,bot)
def d9():
    bowl=ring(OHW,0.,640.,OHW,IHW,tt=4.5,tb=5.)
    dx=OHW*2-160.
    tail=flip_path(arch(540.,dx))
    return uni(bowl,tail)
def d6():
    return rot180(d9(),OHW)

# ---------------------------------------------------------------- the 5
def _quarter(prof,dmax,xa,xe,y0,dsc=1.,sgn=1,N=36):
    """points from the apex (xa,y0) round to the straight side at xe, following the measured cap profile; sgn=+1 goes down, -1 up"""
    ds=np.linspace(prof.x[0],dmax,N); hw=float(prof(dmax))
    return [(xa+(xe-xa)*float(prof(d))/hw, y0+sgn*(d-prof.x[0])*dsc) for d in ds]
def d5():
    ox=21.3                              # stem left (cell origin: 1044.3 px)
    flag=rect(ox,4.,ox+141.,4.+FLAG)
    top=384.; tt=9.; br=166.; bl=4.; ar=bl+HAIR           # bowl: arch from the stem over to a thick right side, hairline arm up to the terminal
    ri=br-T; cxo=(bl+br)/2; cxi=(ar+ri)/2; ho=(br-bl)/2; hi=(ri-ar)/2
    dmo=_OD[-2]*K; dmi=_ID[-2]*K
    ob=_quarter(fo,dmo,cxo,br,H,1.,-1); obl=[(2*cxo-x,y) for x,y in ob]           # outer bottom cap, right / left half (apex first)
    ib=_quarter(fi,dmi,cxi,ri,H-5.,1.,-1); ibl=[(2*cxi-x,y) for x,y in ib]
    ot=_quarter(fo,dmo,cxo,br,top,1.,1); otl=[(2*cxo-x,y) for x,y in ot]          # outer top cap
    it=_quarter(fi,dmi,cxi,ri,top+tt,1.,1); itl=[(2*cxi-x,y) for x,y in it]
    # the top-left of the arch is cut at the stem
    def cutl(chain,xc):
        out=[]
        for k,(x,y) in enumerate(chain):
            if x>=xc: out.append((x,y))
            else:
                if out:
                    px_,py_=out[-1]; t=(px_-xc)/(px_-x); out.append((xc,py_+t*(y-py_)))
                break
        return out
    otl=cutl(otl,ox+1); itl=cutl(itl,ox+HAIR)
    ys=740.
    outer=otl[::-1]+ot[1:]+ob[::-1]+obl[1:]+[(bl,ys)]
    inner=[(ar,ys)]+ibl[::-1]+ib[1:]+it[::-1]+itl[1:]
    bowl=poly(outer+inner)
    stem=rect(ox,4.,ox+HAIR,top+30.)
    capsule=cap(bl,659.,bl+51.,817.)
    return uni(flag,stem,bowl,capsule)
DIG=[d0,d1,d2,d3,d4,d5,d6,d7,d8,d9]
def digit(n): return DIG[n]()
