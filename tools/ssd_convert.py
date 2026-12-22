"""把 chuanqi305/MobileNet-SSD（MIT 许可，VOC 20 类）的 Caffe 权重转成 G26 固件能跑的 mcvm。

用法: python tools/ssd_convert.py mobilenet_iter_73000.caffemodel 输出.bin [测试图片 ...]
给了图片就在电脑上按眼镜的规则跑一遍，打印识别结果。

眼镜只算到各分支的卷积输出，拼成一个长向量：先 1917×4 的框，再 1917×21 的类别得分。
softmax、框解码和去重由手机做（decode() 与 App 的 SsdDecoder 相同）。
"""
import struct
import sys

import numpy as np

from mcvm_lib import L_conv, RELU, laffe, pack, run

NAMES = "背景 飞机 自行车 鸟 船 瓶子 公交车 汽车 猫 椅子 牛 餐桌 狗 马 摩托车 人 盆栽 羊 沙发 火车 显示器".split()
SIZE = 300
# 各分支：特征图边长、最小框、最大框（0 = 没有）、宽高比
HEADS = [(19, 60, 0, (2,)), (10, 105, 150, (2, 3)), (5, 150, 195, (2, 3)),
         (3, 195, 240, (2, 3)), (2, 240, 285, (2, 3)), (1, 285, 300, (2, 3))]


def varint(b, p):
    r = s = 0
    while True:
        c = b[p]; p += 1
        r |= (c & 127) << s; s += 7
        if c < 128: return r, p


def fields(b):
    p = 0
    while p < len(b):
        k, p = varint(b, p)
        w = k & 7
        if w == 0: v, p = varint(b, p)
        elif w == 2: n, p = varint(b, p); v = b[p:p + n]; p += n
        else: n = {1: 8, 5: 4}[w]; v = b[p:p + n]; p += n
        yield k >> 3, v


def caffemodel(path):
    """层名 → 权重数组列表"""
    r = {}
    for f, v in fields(memoryview(open(path, "rb").read())):
        if f != 100: continue
        name, blobs = "", []
        for g, x in fields(v):
            if g == 1: name = bytes(x).decode()
            if g == 7:
                d = list(fields(x))
                a = np.frombuffer(b"".join(bytes(y) for h, y in d if h == 5), "<f4")
                dims = bytes(next(y for h, y in d if h == 7))
                shape = [t for h, y in fields(dims) if h == 1 for t in ([y] if isinstance(y, int) else ints(y))]
                blobs.append(a.reshape(shape))
        if blobs: r[name] = blobs
    return r


def ints(b):
    p, r = 0, []
    while p < len(b): v, p = varint(b, p); r.append(v)
    return r


def convert(path):
    W = caffemodel(path)
    layers = []

    def add(op, d, src):
        layers.append((op, d, tuple(src), (len(layers) + 1,)))
        return len(layers)

    def block(name, x, s=1, p=0, dw=False):
        """卷积 + BN + 缩放合成一层，再接 ReLU"""
        w = W[name][0]
        mean, var, k = W[name + "/bn"]
        gain, shift = W[name + "/scale"]
        g = gain / np.sqrt(var / k[0] + 1e-5)
        op, d = L_conv(w * g[:, None, None, None], shift - g * mean / k[0], s, p, g=dw)
        return add(*RELU, [add(op, d, [x])])

    def fork(x, n):
        layers.append((128, bytes([n]), (x,), (len(layers) + 1,) * n))
        return len(layers)

    x = block("conv0", 0, 2, 1)
    taps = []
    for i in range(1, 14):
        x = block(f"conv{i}/dw", x, 2 if i in (2, 4, 6, 12) else 1, 1, dw=True)
        x = block(f"conv{i}", x)
        if i in (11, 13):
            x = fork(x, 3); taps.append((f"conv{i}", x))
    for i in range(14, 18):
        x = block(f"conv{i}_2", block(f"conv{i}_1", x), 2, 1)
        if i < 17: x = fork(x, 3)
        else: x = fork(x, 2)
        taps.append((f"conv{i}_2", x))
    parts = []
    for kind in ("loc", "conf"):
        for name, t in taps:
            w, b = W[f"{name}_mbox_{kind}"]
            if kind == "conf":
                # 同一个框的 21 个得分减去共同的平均值：softmax 不变，但数值小很多，fp16 更准
                w, b = (t.reshape(-1, 21, *t.shape[1:]) for t in (w, b))
                w, b = ((t - t.mean(1, keepdims=True)).reshape(-1, *t.shape[2:]) for t in (w, b))
            y = add(*L_conv(w, b, 1, 0), [t])
            y = add(127, b"\0", [y])                               # 改成 HWC
            parts.append(add(24, bytes.fromhex("01ffff0000"), [y]))  # 拉直
    add(129, b"\0", parts)
    return pack(layers)


def priors():
    r = []
    for n, lo, hi, ratios in HEADS:
        wh = [(lo, lo)] + ([((lo * hi) ** .5,) * 2] if hi else [])
        for a in ratios: wh += [(lo * a ** .5, lo / a ** .5), (lo / a ** .5, lo * a ** .5)]
        for y in range(n):
            for x in range(n):
                r += [((x + .5) / n, (y + .5) / n, w / SIZE, h / SIZE) for w, h in wh]
    return np.array(r)


def iou(a, b):
    w = min(a[2], b[2]) - max(a[0], b[0]); h = min(a[3], b[3]) - max(a[1], b[1])
    if w <= 0 or h <= 0: return 0
    return w * h / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - w * h)


def decode(v, least=.5):
    """→ [(类别, 置信度, 左, 上, 右, 下)]，坐标 0–1"""
    P = priors(); n = len(P)
    loc = v[:n * 4].reshape(n, 4); s = v[n * 4:].reshape(n, 21)
    s = np.exp(s - s.max(1, keepdims=True)); s /= s.sum(1, keepdims=True)
    c = P[:, :2] + loc[:, :2] * .1 * P[:, 2:]; wh = P[:, 2:] * np.exp(loc[:, 2:] * .2)
    box = np.clip(np.c_[c - wh / 2, c + wh / 2], 0, 1)
    out = []
    for i, k in sorted(np.argwhere(s[:, 1:] >= least).tolist(), key=lambda t: -s[t[0], t[1] + 1]):
        if all(o[0] != k + 1 or iou(o[2:], box[i]) < .45 for o in out):
            out.append((k + 1, float(s[i, k + 1]), *box[i].tolist()))
    return out


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    m = convert(sys.argv[1])
    open(sys.argv[2], "wb").write(laffe(m, SIZE, SIZE, shaves=8))
    print("模型", len(m), "B，先验框", len(priors()))
    if sys.argv[3:]: import cv2
    for f in sys.argv[3:]:
        im = cv2.imread(f)
        x = cv2.resize(im, (SIZE, SIZE)).astype("f4")
        v, _ = run(m, ((x - 127.5) / 127.5).transpose(2, 0, 1))
        print(f, "最大绝对值", np.abs(v).max())
        for k, p, *b in decode(v): print("  ", NAMES[k], round(p, 3), np.round(b, 3))
