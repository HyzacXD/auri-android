#!/usr/bin/env python3
"""Builds iro_night_denoise.onnx from the iOS weights: 12 convolutions (3x3, 96 channels) with ReLU between them.

The weights stay half precision in the file; a Cast to float32, folded away while loading, feeds each convolution.
Needs no packages, so the ONNX file is written as plain protobuf.

usage: python3 -I night_denoise_to_onnx.py iro_night_denoise_f16.bin iro_night_denoise.onnx
"""
import sys

FLOAT, FLOAT16 = 1, 10
IN, WIDTH, OUT, LAYERS = 13, 96, 12, 12


def varint(v):
    out = bytearray()
    while v > 127:
        out.append(v & 127 | 128)
        v >>= 7
    return bytes(out + bytes([v]))


def num(n, v):
    return varint(n << 3) + varint(v)


def msg(n, b):
    b = b.encode() if isinstance(b, str) else b
    return varint(n << 3 | 2) + varint(len(b)) + b


def ints(name, values):
    return msg(1, name) + b"".join(num(8, v) for v in values) + num(20, 7)


def node(op, inputs, output, *attributes):
    return msg(1, b"".join(msg(1, i) for i in inputs) + msg(2, output) + msg(3, output) + msg(4, op)
               + b"".join(msg(5, a) for a in attributes))


def tensor(name, dims, raw):
    return msg(5, b"".join(num(1, d) for d in dims) + num(2, FLOAT16) + msg(8, name) + msg(9, raw))


def value(n, name, channels):
    dims = msg(1, num(1, 1)) + msg(1, num(1, channels)) + msg(1, msg(2, "h")) + msg(1, msg(2, "w"))
    return msg(n, msg(1, name) + msg(2, msg(1, num(1, FLOAT) + msg(2, dims))))


def main():
    blob = open(sys.argv[1], "rb").read()
    nodes, weights, at, x = b"", b"", 0, "input"
    to_float = msg(1, "to") + num(3, FLOAT) + num(20, 2)
    for layer in range(LAYERS):
        ci = IN if layer == 0 else WIDTH
        co = OUT if layer == LAYERS - 1 else WIDTH
        for kind, dims in (("w", [co, ci, 3, 3]), ("b", [co])):
            size = 2
            for d in dims:
                size *= d
            weights += tensor(f"{kind}{layer}_f16", dims, blob[at:at + size])
            nodes += node("Cast", [f"{kind}{layer}_f16"], f"{kind}{layer}", to_float)
            at += size
        last = layer == LAYERS - 1
        y = "output" if last else f"c{layer}"
        nodes += node("Conv", [x, f"w{layer}", f"b{layer}"], y, ints("kernel_shape", [3, 3]), ints("pads", [1, 1, 1, 1]))
        if not last:
            x = f"r{layer}"
            nodes += node("Relu", [y], x)
    if at != len(blob):
        sys.exit(f"{len(blob)} bytes of weights, expected {at}")
    graph = nodes + msg(2, "iro_night_denoise") + weights + value(11, "input", IN) + value(12, "output", OUT)
    model = num(1, 8) + msg(2, "auri") + msg(7, graph) + msg(8, num(2, 13))
    open(sys.argv[2], "wb").write(model)


main()
