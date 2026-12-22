"""把 Google PoseNet（MobileNetV1 1.0、步长 16，Apache-2.0）的 TF.js 权重转成 G26 固件能跑的 mcvm。

用法: python tools/posenet_convert.py 权重目录 输出.bin [测试图片 ...]
权重目录里要有 model-stride16.json 和 group1-shard1of4.bin … group1-shard4of4.bin。
给了图片就在电脑上按眼镜的规则跑一遍，打印识别到的人；图片旁不会写文件。

眼镜输出一个长向量，每个格子（22×12，间隔 16 像素）依次是：
17 个热力图、34 个偏移（先 y 后 x）、32 个正向位移、32 个反向位移，四块各自按 HWC 拉直后首尾相接。
找关节点、连成人由手机做（decode() 与 App 的 PoseDecoder 相同）。
"""
import json
import os
import sys

import numpy as np

from mcvm_lib import L_conv, RELU, laffe, pack, run

# 宽度必须是偶数：奇数时固件缩放摄像头画面会把颜色错位。第 k 格对应第 16k 个像素
W, H, STRIDE = 352, 192, 16
GW, GH = W // STRIDE, H // STRIDE
PARTS = "鼻 左眼 右眼 左耳 右耳 左肩 右肩 左肘 右肘 左腕 右腕 左髋 右髋 左膝 右膝 左踝 右踝".split()
# 从鼻子出发的树，顺序和模型的位移通道一致
EDGES = [(0, 1), (1, 3), (0, 2), (2, 4), (0, 5), (5, 7), (7, 9), (5, 11), (11, 13), (13, 15),
         (0, 6), (6, 8), (8, 10), (6, 12), (12, 14), (14, 16)]


def tfjs(folder):
    j = json.load(open(os.path.join(folder, "model-stride16.json")))
    r = {}
    for g in j["weightsManifest"]:
        d = b"".join(open(os.path.join(folder, os.path.basename(p)), "rb").read() for p in g["paths"])
        o = 0
        for w in g["weights"]:
            assert w["dtype"] == "float32" and "quantization" not in w
            n = int(np.prod(w["shape"]))
            r[w["name"].removeprefix("MobilenetV1/")] = np.frombuffer(d, "<f4", n, o).reshape(w["shape"])
            o += n * 4
        assert o == len(d)
    return r


def convert(folder):
    P = tfjs(folder)
    layers = []

    def add(op, d, src):
        layers.append((op, d, tuple(src), (len(layers) + 1,)))
        return len(layers)

    def relu6(x, n):
        """固件只有 ReLU。x 是 6−y：先 ReLU，再用深度卷积算 6−x，再 ReLU，等于把 y 截到 0–6。

        1×1 的深度卷积会让固件卡死，所以用只有中心非零的 3×3。
        """
        k = np.zeros((n, 1, 3, 3)); k[:, :, 1, 1] = -1
        x = add(*RELU, [x])
        return add(*RELU, [add(*L_conv(k, np.full(n, 6.), 1, 1, True), [x])])

    def block(x, w, b, s=1, dw=False, dil=1):
        w = w.transpose(2, 3, 0, 1) if dw else w.transpose(3, 2, 0, 1)
        if dil == 2:  # 固件的深度卷积不认空洞参数，换成等价的 5×5
            z = np.zeros((len(w), 1, 5, 5)); z[:, :, ::2, ::2] = w; w = z
        return relu6(add(*L_conv(-w, 6 - b, s, w.shape[2] // 2, dw), [x]), len(w))

    # 眼镜送进来的是 BGR，模型要 RGB
    x = block(0, P["Conv2d_0/weights"][:, :, ::-1], P["Conv2d_0/Conv2D_bias"], 2)
    for i in range(1, 14):
        n = f"Conv2d_{i}_"
        x = block(x, P[n + "depthwise/depthwise_weights"], P[n + "depthwise/depthwise_bias"],
                  2 if i in (2, 4, 6) else 1, True, 2 if i == 13 else 1)
        x = block(x, P[n + "pointwise/weights"], P[n + "pointwise/Conv2D_bias"])
    layers.append((128, bytes([4]), (x,), (len(layers) + 1,) * 4))
    x = len(layers)
    out = []
    for n in ("heatmap_2", "offset_2", "displacement_fwd_2", "displacement_bwd_2"):
        y = add(*L_conv(P[n + "/weights"].transpose(3, 2, 0, 1), P[n + "/Conv2D_bias"], 1, 0), [x])
        out.append(add(24, bytes.fromhex("01ffff0000"), [add(127, b"\0", [y])]))
    add(129, b"\0", out)
    return pack(layers)


def decode(v, least=.5, people=5, near=20.):
    """→ [(平均分, 17×3 数组：x、y（0–1）和置信度)]。算法同 tfjs-models 的 decodeMultiplePoses"""
    n = GW * GH
    heat, off, fwd, bwd = (a.reshape(GH, GW, -1) for a in np.split(v, np.cumsum([17 * n, 34 * n, 32 * n])))
    heat = 1 / (1 + np.exp(-heat))

    def cell(p):  # 四舍五入到最近的格子
        return (min(max(int(np.floor(p[0] / STRIDE + .5)), 0), GH - 1), min(max(int(np.floor(p[1] / STRIDE + .5)), 0), GW - 1))

    def refine(c, k):
        return np.array(c) * STRIDE + off[c][[k, k + 17]]

    def step(p, e, k, disp):
        c = cell(p)
        c = cell(p + disp[c][[e, e + 16]])
        p = refine(c, k)
        c = cell(p)
        p = refine(c, k)
        return p, heat[cell(p)][k]

    seeds = []
    for y, x, k in np.argwhere(heat >= least):
        if heat[y, x, k] >= heat[max(y - 1, 0):y + 2, max(x - 1, 0):x + 2, k].max(): seeds.append((-heat[y, x, k], y, x, k))
    found = []
    for s, y, x, k in sorted(seeds):
        if len(found) >= people: break
        p = refine((y, x), k)
        if any(((q[0][k] - p) ** 2).sum() <= near ** 2 for q in found): continue
        pos, sc = [None] * 17, np.zeros(17)
        pos[k], sc[k] = p, -s
        for e in range(15, -1, -1):
            a, b = EDGES[e]
            if pos[b] is not None and pos[a] is None: pos[a], sc[a] = step(pos[b], e, a, bwd)
        for e, (a, b) in enumerate(EDGES):
            if pos[a] is not None and pos[b] is None: pos[b], sc[b] = step(pos[a], e, b, fwd)
        # 已被别人占住的关节不计分，避免同一个人出现两次
        own = [i for i in range(17) if all(((q[0][i] - pos[i]) ** 2).sum() > near ** 2 for q in found)]
        found.append((np.array(pos), sc, sc[own].sum() / 17))
    return [(float(t), np.c_[p[:, 1] / W, p[:, 0] / H, s]) for p, s, t in found]


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    m = convert(sys.argv[1])
    open(sys.argv[2], "wb").write(laffe(m, W, H, shaves=8))
    print("模型", len(m), "B，输出", GW, "×", GH)
    if sys.argv[3:]: import cv2
    for f in sys.argv[3:]:
        x = cv2.resize(cv2.imread(f), (W, H), interpolation=cv2.INTER_AREA).astype("f4")
        v, _ = run(m, ((x - 127.5) / 127.5).transpose(2, 0, 1))
        print(f, "最大绝对值", np.abs(v).max())
        for t, k in decode(v):
            print("  人", round(t, 3), " ".join(f"{PARTS[i]}({a:.2f},{b:.2f}){s:.2f}" for i, (a, b, s) in enumerate(k)))
