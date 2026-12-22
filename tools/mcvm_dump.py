"""列出 G26 固件所用 mcvm 模型的各层。

用法: python tools/mcvm_dump.py 模型.bin [偏移]
输入可以是带 JSON 头的 Laffe 文件（自动找第一个 mcvm），也可以是裸模型。
格式说明见 docs/npu-research.md §4.3。
"""
import struct
import sys

# 有权重的层由数据大小核对过；其余名字是推断
NAMES = {0: "conv", 1: "maxpool", 2: "avgpool", 3: "softmax?", 4: "fc", 6: "relu?", 8: "dwconv",
         12: "sum?", 14: "max?", 24: "reshape?", 28: "prelu?", 130: "slice?", 134: "detection_output?"}


def parse(m):
    if m[:4] != b"mcvm":
        raise ValueError("不是 mcvm 模型")
    ver, hlen, n = struct.unpack_from("<IIH", m, 4)
    o, links = 14, []
    for _ in range(2):  # 每层的输入表、输出表
        table = []
        for _ in range(n):
            c, = struct.unpack_from("<H", m, o)
            table.append(struct.unpack_from(f"<{c}H", m, o + 2))
            o += 2 + 2 * c
        links.append(table)
    layers, p = [], 8 + hlen
    for i in range(n):
        size, idx, op = struct.unpack_from("<IHB", m, p)
        if size < 7 or p + size > len(m):
            raise ValueError(f"第 {i} 层大小异常")
        layers.append((idx, op, links[0][i], links[1][i], m[p + 7:p + size]))
        p += size
    return ver, layers, p


def describe(op, d):
    if op in (0, 8):
        c, g = struct.unpack_from("<HH", d, 1)
        kh, kw, sh, sw, ph, pw = d[5:11]
        need = 2 * kh * kw * c * (g if op == 0 else 1) + 2 * c * d[0]
        ok = 0 <= len(d) - 11 - need < 4
        return f"out={c} in={g if op == 0 else c} k={kh}x{kw} s={sh}x{sw} p={ph}x{pw} 偏置={d[0]} 权重大小{'相符' if ok else '不符'}"
    if op == 4:
        a, b = struct.unpack_from("<HH", d, 1)
        return f"{a}x{b} 权重大小{'相符' if 0 <= len(d) - 5 - 2 * (a * b + a * d[0]) < 4 else '不符'}"
    return d[:24].hex()


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    raw = open(sys.argv[1], "rb").read()
    start = int(sys.argv[2], 0) if len(sys.argv) > 2 else raw.index(b"mcvm")
    ver, layers, end = parse(raw[start:])
    print(f"版本 {ver:#x}，{len(layers)} 层，模型长 {end} B，文件剩余 {len(raw) - start - end} B")
    for idx, op, src, dst, d in layers:
        print(f"{idx:4} op={op:<3} {NAMES.get(op, '?'):18} in={list(src)} out={list(dst)} {describe(op, d)}")
