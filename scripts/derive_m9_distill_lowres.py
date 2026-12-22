#!/usr/bin/env python3
"""Derive the lowres-only m9_distill ONNX subgraph from m9_distill.onnx.

Why this exists (REUSE.md section 4):
The original `m9_distill.onnx` accepts `(lowres, full)` and runs a full-res
`Resize` node allocating `[1, 12, H, W]` FP32 (~585 MB at 12 MP). Android
instead runs the neural encoder/decoder on `lowres` only and applies the
3x4 affine grid and residual on the GPU in `leica_m9_apply_affine.comp`.

This script parses the ONNX protobuf wire format using only the Python standard
library, keeps the exact nodes and initializers needed to produce:
  - `/head_grid/Conv_output_0` (`FLOAT32 [batch, 12, grid_h, grid_w]`)
  - `/dec/dec.6/Conv_output_0` (`FLOAT32 [batch, 3, res_h, res_w]`)
from the single input `lowres`, and verifies that every weight tensor stays
byte-identical to the source ONNX and to `m9_distill_weights.bin`.
"""

from __future__ import annotations

import argparse
import hashlib
import pathlib
import sys
from typing import List, Sequence, Tuple

TARGET_INPUT = "lowres"
TARGET_OUTPUTS: Tuple[Tuple[str, Sequence[object]], ...] = (
    ("/head_grid/Conv_output_0", ("batch", 12, "grid_h", "grid_w")),
    ("/dec/dec.6/Conv_output_0", ("batch", 3, "res_h", "res_w")),
)
ONNX_TENSOR_FLOAT = 1


def read_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    val = 0
    shift = 0
    while True:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7


def encode_varint(value: int) -> bytes:
    if value < 0:
        value &= (1 << 64) - 1
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def encode_tag(field_number: int, wire_type: int) -> bytes:
    return encode_varint((field_number << 3) | wire_type)


def encode_len_delimited(field_number: int, payload: bytes) -> bytes:
    return encode_tag(field_number, 2) + encode_varint(len(payload)) + payload


def parse_fields(buf: bytes) -> List[Tuple[int, int, object, bytes]]:
    pos = 0
    fields: List[Tuple[int, int, object, bytes]] = []
    n = len(buf)
    while pos < n:
        start = pos
        tag, pos = read_varint(buf, pos)
        fn = tag >> 3
        wt = tag & 7
        if wt == 0:
            val, pos = read_varint(buf, pos)
        elif wt == 1:
            val = buf[pos : pos + 8]
            pos += 8
        elif wt == 2:
            ln, pos = read_varint(buf, pos)
            val = buf[pos : pos + ln]
            pos += ln
        elif wt == 5:
            val = buf[pos : pos + 4]
            pos += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wt} at offset {start}")
        fields.append((fn, wt, val, buf[start:pos]))
    return fields


def parse_node_io(node_bytes: bytes) -> Tuple[str, List[str], List[str]]:
    name = ""
    inputs: List[str] = []
    outputs: List[str] = []
    for fn, _, val, _ in parse_fields(node_bytes):
        if fn == 1:
            inputs.append(val.decode("utf-8"))
        elif fn == 2:
            outputs.append(val.decode("utf-8"))
        elif fn == 3:
            name = val.decode("utf-8")
    return name, inputs, outputs


def parse_value_info_name(vi_bytes: bytes) -> str:
    for fn, _, val, _ in parse_fields(vi_bytes):
        if fn == 1:
            return val.decode("utf-8")
    return ""


def parse_initializer_name_and_raw(init_bytes: bytes) -> Tuple[str, bytes]:
    name = ""
    raw_data = b""
    for fn, _, val, _ in parse_fields(init_bytes):
        if fn == 8:
            name = val.decode("utf-8")
        elif fn == 9:
            raw_data = val
    return name, raw_data


def build_value_info_proto(name: str, elem_type: int, dims: Sequence[object]) -> bytes:
    # TensorShapeProto: repeated Dimension dim = 1;
    # Dimension: oneof value { int64 dim_value = 1; string dim_param = 2; }
    shape_chunks = []
    for d in dims:
        if isinstance(d, int):
            dim_msg = encode_tag(1, 0) + encode_varint(d)
        else:
            dim_msg = encode_len_delimited(2, str(d).encode("utf-8"))
        shape_chunks.append(encode_len_delimited(1, dim_msg))
    shape_msg = b"".join(shape_chunks)

    # TypeProto.Tensor: int32 elem_type = 1; TensorShapeProto shape = 2;
    tensor_type_msg = (
        encode_tag(1, 0) + encode_varint(elem_type) + encode_len_delimited(2, shape_msg)
    )
    # TypeProto: Tensor tensor_type = 1;
    type_msg = encode_len_delimited(1, tensor_type_msg)
    # ValueInfoProto: string name = 1; TypeProto type = 2;
    return encode_len_delimited(1, name.encode("utf-8")) + encode_len_delimited(2, type_msg)


def derive_lowres_model(src_bytes: bytes) -> bytes:
    model_fields = parse_fields(src_bytes)
    graph_entries = [val for fn, _, val, _ in model_fields if fn == 7]
    if len(graph_entries) != 1:
        raise ValueError(f"Expected exactly 1 GraphProto field, found {len(graph_entries)}")
    graph_bytes: bytes = graph_entries[0]

    graph_fields = parse_fields(graph_bytes)

    nodes: List[Tuple[bytes, bytes, str, List[str], List[str]]] = []
    initializers: List[Tuple[bytes, bytes, str, bytes]] = []
    inputs: List[Tuple[bytes, str]] = []
    other_graph_fields: List[Tuple[int, bytes]] = []

    for fn, _, val, raw in graph_fields:
        if fn == 1:
            n_name, n_in, n_out = parse_node_io(val)
            nodes.append((val, raw, n_name, n_in, n_out))
        elif fn == 5:
            i_name, i_raw = parse_initializer_name_and_raw(val)
            initializers.append((val, raw, i_name, i_raw))
        elif fn == 11:
            inputs.append((raw, parse_value_info_name(val)))
        elif fn in (12, 13):
            # Drop original outputs and value_infos; we replace outputs with TARGET_OUTPUTS.
            continue
        else:
            other_graph_fields.append((fn, raw))

    # Map every produced tensor name to its producer node index.
    producer_of = {}
    for idx, (_, _, _, _, n_out) in enumerate(nodes):
        for out_name in n_out:
            if out_name:
                producer_of[out_name] = idx

    # Backwards reachability from TARGET_OUTPUTS.
    needed_nodes = set()
    needed_tensors = set()
    stack = [name for name, _ in TARGET_OUTPUTS]
    while stack:
        tensor_name = stack.pop()
        if not tensor_name or tensor_name in needed_tensors:
            continue
        needed_tensors.add(tensor_name)
        if tensor_name in producer_of:
            node_idx = producer_of[tensor_name]
            if node_idx not in needed_nodes:
                needed_nodes.add(node_idx)
                for inp in nodes[node_idx][3]:
                    if inp:
                        stack.append(inp)

    if TARGET_INPUT not in needed_tensors:
        raise RuntimeError(f"Target input '{TARGET_INPUT}' is not reachable from outputs")
    if "full" in needed_tensors:
        raise RuntimeError("Derived subgraph unexpectedly depends on 'full' input")

    kept_nodes = [nodes[i] for i in sorted(needed_nodes)]
    kept_inits = [init for init in initializers if init[2] in needed_tensors]
    kept_inputs = [raw for raw, name in inputs if name == TARGET_INPUT]
    if len(kept_inputs) != 1:
        raise RuntimeError(f"Expected 1 '{TARGET_INPUT}' input, found {len(kept_inputs)}")

    # Verify all original initializers are preserved byte-for-byte.
    if len(kept_inits) != len(initializers):
        raise RuntimeError(
            f"Expected all {len(initializers)} initializers to be retained, kept {len(kept_inits)}"
        )

    out_fields = [
        encode_len_delimited(12, build_value_info_proto(name, ONNX_TENSOR_FLOAT, dims))
        for name, dims in TARGET_OUTPUTS
    ]

    # Rebuild GraphProto preserving exact original NodeProto, TensorProto, and Input ValueInfo bytes.
    new_graph_parts: List[bytes] = []
    for _, raw, _, _, _ in kept_nodes:
        new_graph_parts.append(raw)
    for fn, raw in other_graph_fields:
        if fn == 2:
            new_graph_parts.append(raw)
    for _, raw, _, _ in kept_inits:
        new_graph_parts.append(raw)
    for raw in kept_inputs:
        new_graph_parts.append(raw)
    new_graph_parts.extend(out_fields)
    for fn, raw in other_graph_fields:
        if fn != 2:
            new_graph_parts.append(raw)

    new_graph_bytes = b"".join(new_graph_parts)

    # Rebuild ModelProto preserving all non-graph metadata verbatim.
    new_model_parts: List[bytes] = []
    for fn, _, _, raw in model_fields:
        if fn == 7:
            new_model_parts.append(encode_len_delimited(7, new_graph_bytes))
        else:
            new_model_parts.append(raw)

    return b"".join(new_model_parts)


def extract_concatenated_weights(onnx_bytes: bytes) -> Tuple[List[str], bytes]:
    model_fields = parse_fields(onnx_bytes)
    graph_bytes = next(val for fn, _, val, _ in model_fields if fn == 7)
    names: List[str] = []
    chunks: List[bytes] = []
    for fn, _, val, _ in parse_fields(graph_bytes):
        if fn == 5:
            name, raw = parse_initializer_name_and_raw(val)
            names.append(name)
            chunks.append(raw)
    return names, b"".join(chunks)


def main(argv: Sequence[str]) -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    default_in = repo_root / "app/src/androidTest/assets/leica_engine/m9_distill.onnx"
    default_out = repo_root / "app/src/main/assets/leica_engine/m9_distill_lowres.onnx"
    default_weights = repo_root / "app/src/main/assets/leica_engine/m9_distill_weights.bin"

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=pathlib.Path, default=default_in)
    parser.add_argument("--output", type=pathlib.Path, default=default_out)
    parser.add_argument("--verify-weights", type=pathlib.Path, default=default_weights)
    args = parser.parse_args(argv)

    src_bytes = args.input.read_bytes()
    derived_bytes = derive_lowres_model(src_bytes)

    src_names, src_weights = extract_concatenated_weights(src_bytes)
    dst_names, dst_weights = extract_concatenated_weights(derived_bytes)
    if src_names != dst_names or src_weights != dst_weights:
        raise RuntimeError("Derived model weights differ from source ONNX!")

    if args.verify_weights and args.verify_weights.exists():
        expected_weights = args.verify_weights.read_bytes()
        if dst_weights != expected_weights:
            raise RuntimeError("Derived model weights differ from m9_distill_weights.bin!")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(derived_bytes)

    print(f"Input:   {args.input} ({len(src_bytes)} B)")
    print(f"Output:  {args.output} ({len(derived_bytes)} B)")
    print(
        f"Weights: {len(dst_names)} initializers, {len(dst_weights)} B, "
        f"SHA-256={hashlib.sha256(dst_weights).hexdigest()} (byte-identical verified)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
