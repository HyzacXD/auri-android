#!/usr/bin/env python3
"""Rewrites model_fp16.onnx so that it stores half-precision weights but computes in float32.

ONNX Runtime 1.20 on the CPU loses the weights of a half-precision SkipLayerNormalization ("Missing Input"), and
would convert most other operators to float32 anyway. Every float16 weight gets a Cast to float32, which the runtime
folds away while loading. The weight file model_fp16.onnx_data is used unchanged.

usage: python3 -I depth_fp16_to_fp32_graph.py model_fp16.onnx out.onnx
"""
import sys

FLOAT, FLOAT16 = 1, 10


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]
        i += 1
        r |= (c & 127) << s
        s += 7
        if c < 128:
            return r, i


def enc(v):
    out = bytearray()
    while v > 127:
        out.append(v & 127 | 128)
        v >>= 7
    out.append(v)
    return bytes(out)


def fields(b):
    """(field number, wire type, value) of every field; values of type 1 and 5 stay raw bytes."""
    i = 0
    while i < len(b):
        t, i = varint(b, i)
        w = t & 7
        if w == 0:
            v, i = varint(b, i)
        else:
            n = {1: 8, 5: 4}.get(w)
            if n is None:
                n, i = varint(b, i)
            v = b[i:i + n]
            i += n
        yield t >> 3, w, v


def field(number, wire, value):
    head = enc(number << 3 | wire)
    if wire == 0:
        return head + enc(value)
    return head + (enc(len(value)) if wire == 2 else b"") + value


def text(number, s):
    return field(number, 2, s.encode())


def cast_node(source, target):
    to = text(1, "to") + field(3, 0, FLOAT) + field(20, 0, 2)
    return text(1, source) + text(2, target) + text(3, target + "/cast") + text(4, "Cast") + field(5, 2, to)


def graph(b):
    parts = list(fields(b))
    casts, rest = [], []
    for n, w, v in parts:
        if n == 5:  # initializer
            t = list(fields(v))
            if any(k == 2 and x == FLOAT16 for k, _, x in t):
                name = next(x for k, _, x in t if k == 8).decode()
                v = b"".join(field(k, y, (name + "_fp16").encode() if k == 8 else x) for k, y, x in t)
                casts.append(field(1, 2, cast_node(name + "_fp16", name)))
        elif n == 13:  # value_info would still promise float16
            continue
        elif n == 1:
            node = list(fields(v))
            if any(k == 4 and x == b"Cast" for k, _, x in node):
                v = b"".join(
                    field(k, y, b"".join(field(a, c, FLOAT if a == 3 and d == FLOAT16 else d) for a, c, d in fields(x)) if k == 5 else x)
                    for k, y, x in node)
        rest.append(field(n, w, v))
    print(f"{len(casts)} half-precision weights converted while loading")
    return b"".join(casts + rest)


model = open(sys.argv[1], "rb").read()
with open(sys.argv[2], "wb") as f:
    f.write(b"".join(field(n, w, graph(v) if n == 7 else v) for n, w, v in fields(model)))
