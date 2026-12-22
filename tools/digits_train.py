"""训练高级页用的数字识别小网络，写成 G26 固件能跑的 mcvm 文件。

用法: python tools/digits_train.py app/app/src/main/assets/digits.mcvm.bin [训练秒数]
依赖 numpy、opencv-python、Pillow；训练图用 Windows 自带字体合成，留 4 种字体只做测试。
"""
import os
import sys
import time

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

from mcvm_lib import L_conv, RELU, laffe, pack, run

rng=np.random.default_rng(0)
fonts=[]
for n in('arial','arialbd','calibri','calibrib','times','timesbd','consola','consolab','verdana','verdanab','tahoma','georgia','cour','courbd','segoeui','segoeuib','trebuc','comic'):
    p=f'C:/Windows/Fonts/{n}.ttf'
    if os.path.exists(p):fonts.append(p)
S=48
def sample(d,fs):
    bg=float(rng.integers(120,250));fg=float(rng.integers(5,100));B=120
    im=Image.new('L',(B,B),0);dr=ImageDraw.Draw(im);f=ImageFont.truetype(fs[rng.integers(len(fs))],90)
    x0,y0,x1,y1=dr.textbbox((0,0),str(d),font=f);dr.text((60-(x0+x1)/2,60-(y0+y1)/2),str(d),font=f,fill=255)
    h=rng.uniform(22,40);sc_=h/(y1-y0);a=np.deg2rad(rng.uniform(-14,14));c=np.array([[-60,-60],[60,-60],[60,60],[-60,60]],'f4')
    R=np.array([[np.cos(a),-np.sin(a)],[np.sin(a),np.cos(a)]])*sc_;sh=np.array([[1,rng.uniform(-.12,.12)],[0,1]])
    q=(c@R.T@sh.T+S/2+rng.uniform(-5,5,2)+rng.uniform(-1.5,1.5,(4,2))).astype('f4')
    m=cv2.warpPerspective(np.asarray(im,'f4')/255,cv2.getPerspectiveTransform(c+60,q),(S,S),flags=cv2.INTER_AREA)
    p=np.full((S,S),bg,'f4')
    # 屏幕 / 纸的边缘：一两侧变暗
    if rng.random()<.6:
        for _ in range(rng.integers(1,4)):
            e=rng.uniform(1,9);sl=rng.uniform(-.2,.2);yy,xx=np.mgrid[:S,:S];k=rng.integers(4);t=(xx,S-1-xx,yy,S-1-yy)[k]+sl*((yy if k<2 else xx)-S/2);p=np.where((t<e)&(m<.05),float(rng.integers(0,120)),p)
    p=p*(1-m)+fg*m;yy,xx=np.mgrid[:S,:S];p*=1+rng.uniform(-.25,.25)*(xx/S-.5)+rng.uniform(-.25,.25)*(yy/S-.5)
    p=cv2.GaussianBlur(p.astype('f4'),(0,0),rng.uniform(.3,1.1))+rng.normal(0,4,(S,S))
    return (255-p if rng.random()<.3 else p).clip(0,255)
def data(n,fs):
    y=rng.integers(0,10,n);X=np.stack([sample(d,fs) for d in y]);return (np.repeat(X[:,None],3,1).astype('f4')-127.5)/127.5,y
tr,te=fonts[:-4],fonts[-4:]
X,y=data(14000,tr);Xt,yt=data(1000,te)
X=X.transpose(0,2,3,1).astype('f4');Xt=Xt.transpose(0,2,3,1).astype('f4')   # NHWC
A=[(3,16,2,1),(16,32,2,1),(32,64,2,1),(64,96,2,1),(96,10,1,0)];r=np.random.default_rng(1)
W=[(r.normal(0,np.sqrt(2/(9*i)),(9*i,o))).astype('f4') for i,o,_,_ in A];W[-1]*=.1;B=[np.zeros(o,'f4') for _,o,_,_ in A]
def fw(x):
    c=[]
    for l,(i,o,s,p) in enumerate(A):
        xp=np.pad(x,((0,0),(p,p),(p,p),(0,0))) if p else x;n,H,Q,_=xp.shape;h=(H-3)//s+1
        v=np.lib.stride_tricks.sliding_window_view(xp,(3,3),(1,2))[:,::s,::s].transpose(0,1,2,4,5,3).reshape(-1,9*i)
        z=v@W[l]+B[l];c.append((v,z,xp.shape,h));x=z.reshape(n,h,h,o)
        if l<4:x=np.maximum(x,0)
    return x.reshape(len(x),10),c
def bw(g,c):
    G=[]
    for l in range(4,-1,-1):
        i,o,s,p=A[l];v,z,sh,h=c[l];g=g.reshape(-1,o)
        if l<4:g=g*(z>0)
        G.append((v.T@g,g.sum(0)))
        if l:
            d=(g@W[l].T).reshape(sh[0],h,h,3,3,i);gx=np.zeros(sh,'f4')
            for a in range(3):
                for b in range(3):gx[:,a:a+h*s:s,b:b+h*s:s][:,:h,:h]+=d[:,:,:,a,b]
            g=gx[:,p:sh[1]-p,p:sh[2]-p] if p else gx
    return G[::-1]
P=W+B;M=[np.zeros_like(p) for p in P];V=[np.zeros_like(p) for p in P];t=0;T0=time.time();N=len(X);bs=100
total=float(sys.argv[2]) if len(sys.argv)>2 else 75.0
while True:
    e=(time.time()-T0)/total
    if e>=1:break
    lr=2e-3*(1-e)+2e-5;k=r.integers(0,N,bs);xb=X[k]
    # 平移增强
    dy,dx=r.integers(-2,3,2);xb=np.roll(xb,(dy,dx),(1,2));o,c=fw(xb);q=np.exp(o-o.max(1,keepdims=True));q/=q.sum(1,keepdims=True)
    q[np.arange(bs),y[k]]-=1;G=bw((q/bs).astype('f4'),c);g=[a for a,_ in G]+[b for _,b in G];t+=1
    for j,(p,gg) in enumerate(zip(P,g)):
        if j<5:gg=gg+1e-4*p
        M[j]=.9*M[j]+.1*gg;V[j]=.999*V[j]+.001*gg*gg;p-=lr*(M[j]/(1-.9**t))/(np.sqrt(V[j]/(1-.999**t))+1e-8)
o,_=fw(Xt);s=np.sort(o,1);ok=s[:,-1]-s[:,-2]>3;print('步数',t,'没见过的字体准确率',(o.argmax(1)==yt).mean(),'敢报比例',ok.mean(),'敢报时正确率',(o.argmax(1)==yt)[ok].mean())
ly=[]
for l,(i,oo,s_,p) in enumerate(A):
    ly.append(L_conv(W[l].reshape(3,3,i,oo).transpose(3,2,0,1),B[l],s_,p))
    if l<4:ly.append(RELU)
m=pack(ly);open(sys.argv[1],'wb').write(laffe(m,S,S));print('文件',len(m))
R=np.stack([run(m,x.transpose(2,0,1))[0].ravel() for x in Xt[:6]]);print('写出的模型与训练代码最大误差',np.abs(R-o[:6]).max())
