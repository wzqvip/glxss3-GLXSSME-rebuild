"""mcvm 模型：读、写、在电脑上按同样规则计算（格式见 docs/npu-research.md §4.3）。

run() 的结果和眼镜实测一致（fp16 精度内）。写模型时的限制：
步长 2 的深度卷积通道数必须是 8 的倍数，否则眼镜算出的结果是错的。
"""
import json
import struct

import numpy as np

from mcvm_dump import parse


def conv(x,w,b,s,p,g,D=1):   # x CHW, w OIHW
    x=np.pad(x,((0,0),(p[0],p[0]),(p[1],p[1])));kh,kw=w.shape[2:]
    v=np.lib.stride_tricks.sliding_window_view(x,((kh-1)*D+1,(kw-1)*D+1),(1,2))[:,::s[0],::s[1],::D,::D]
    y=np.einsum('chwij,cij->chw',v,w[:,0],optimize=True) if g else np.einsum('chwij,ocij->ohw',v,w,optimize=True)
    return y+b[:,None,None]
def weights(op,d,lay):
    bi=d[0];o,i=struct.unpack_from('<HH',d,1);kh,kw,sh,sw,ph,pw=d[5:11]
    n=kh*kw*o*(i if op==0 else 1);a=np.frombuffer(d,'<f2',n+(o if bi else 0),11).astype('f4')
    w=a[:n];b=a[n:] if bi else np.zeros(o,'f4');dims=dict(o=o,i=i if op==0 else 1,h=kh,w=kw)
    w=w.reshape([dims[c] for c in lay]).transpose([lay.index(c) for c in 'oihw'])
    dil,=struct.unpack_from('<H',d,11+2*len(a))
    return w,b,(sh,sw),(ph,pw),dil
def run(m,x,lc='hwio',ld='hwoi',keep=()):
    _,L,_=parse(m);T={0:x};K={};pri=[]
    for idx,op,src,dst,d in L:
        I=[T[s] for s in src]
        if op in(0,8):w,b,s,p,D=weights(op,d,lc if op==0 else ld);y=conv(I[0],w,b,s,p,op==8,D)
        elif op==6:y=np.maximum(I[0],0)
        elif op==12:y=sum(I)
        elif op==14:y=np.maximum(I[0],I[1])
        elif op==129:y=np.concatenate(I,0) if I[0].ndim==3 else np.concatenate(I)
        elif op==130:
            for k,t in enumerate(dst):T[t]=I[0][k:k+1]
            continue
        elif op==127:y=I[0].transpose(1,2,0)
        elif op==24:y=I[0].reshape(-1,2) if d[0]==2 else I[0].reshape(-1)
        elif op==3:e=np.exp(I[0]-I[0].max(-1,keepdims=True));y=e/e.sum(-1,keepdims=True)
        elif op==133:
            sz=float(np.frombuffer(d,'<f2',1,13)[0]);h,w=I[0].shape[1:];H,W=I[1].shape[1:]
            cy,cx=np.mgrid[:h,:w];y=np.stack([(cx+.5)/w,(cy+.5)/h,np.full((h,w),sz/W),np.full((h,w),sz/H)],-1).reshape(-1)
        elif op in(128,131):y=I[0]
        elif op==134:
            loc,conf,pr=I[0].reshape(-1,4),I[1].reshape(-1,2)[:,1],I[2].reshape(-1,4)
            c=pr[:,:2]+loc[:,:2]*.1*pr[:,2:];wh=pr[:,2:]*np.exp(np.clip(loc[:,2:]*.2,-9,9))
            y=np.c_[conf,c-wh/2,c+wh/2];y=y[np.argsort(-y[:,0])]
        else:raise Exception(op)
        for t in dst:T[t]=y
        if idx in keep:K[idx]=y
    return y,K


def f16(a):return np.asarray(a,'<f2').tobytes()
def L_conv(w,b,s,p,g=False,dil=1):      # w OIHW
    o,i,kh,kw=w.shape
    ww=w.transpose(2,3,1,0)              # HWIO；深度卷积 i=1 即 HWO
    return (8 if g else 0),struct.pack('<BHH6B',1,o,1 if g else i,kh,kw,s,s,p,p)+f16(ww)+f16(b)+struct.pack('<H',dil)


def pack(layers):
    """每层是 (类型, 参数)，默认接上一层；要分支时写 (类型, 参数, 输入张量号, 输出张量号)。输入图是 0，第 k 层默认输出 k。

    一个张量被 n 层使用时，中间要放一层 128（参数是 n，输出重复 n 次），和原厂模型一致。
    """
    n=len(layers);ls=[(l+((k,),(k+1,)))[:4] if len(l)==2 else l for k,l in enumerate(layers)]
    tab=lambda c:b''.join(struct.pack(f'<{len(l[c])+1}H',len(l[c]),*l[c]) for l in ls)
    links=struct.pack('<H',n)+tab(2)+tab(3)
    links+=b'\0'*(-(4+len(links))%4);body=b''
    for k,l in enumerate(ls):
        op,d=l[:2];d+=b'\0'*(-(7+len(d))%4);body+=struct.pack('<IHB',7+len(d),k+1,op)+d
    return b'mcvm'+struct.pack('<II',0x50004,len(links)+4)+links+body
RELU=(6,bytes.fromhex('0001000000'))
def laffe(m,w,h,shaves=2):
    j=json.dumps({"serviceType":1,"netConfigData":{"frame_src":1,"preprocess":2,"shave_count":shaves,"cache_memory_size":5,"scratch_memory_size":60,"keepCameraFrame":False,"threshold":.5},"preprocessPara":{"inputFormatData":{"width":1280,"height":720,"format":1},"outputFormatData":{"width":w,"height":h,"format":4},"rgbMean":{"alpaR":127.5,"alpaG":127.5,"alpaB":127.5},"stdValue":127.5}}).encode()
    return struct.pack('<H',len(j))+j+m
