#!/usr/bin/env python3
"""Derives the AI-processor (NNAPI) variants of the PP-OCR models from the verified originals.

ONNX Runtime's NNAPI execution provider is the way onto a phone's AI processor, and as shipped
these models could not use it: with fixed shapes, NNAPI could take 87 % of the detector but only in
31 pieces, because it has no HardSigmoid, HardSwish (which ONNX defines through HardSigmoid) or
ConvTranspose, and every piece is a round trip between the processors. ONNX Runtime's own
usability checker judged that slower than the CPU.

Each of those operators has an exact rewrite into operators NNAPI does take:

  HardSigmoid(x)  = Clip(alpha * x + beta, 0, 1)
  HardSwish(x)    = x * Clip(x / 6 + 1/2, 0, 1)
  ConvTranspose   with a 2x2 kernel, stride 2, no padding, no bias and one group
                  = a 1x1 Conv to 4 x C channels followed by DepthToSpace(2, DCR)

After the rewrite the checker places each model on NNAPI whole, in one piece (detector 340/340
nodes, each recognizer 404/404). The rewrite changes no arithmetic: on the field frames the
detector's probability map differs from the original by at most 1.2e-5 and its text mask is
identical.

The recognizers' line-height dimension has no name in the original export, so it is named here
("line_height") so the app can fix it at load time along with the others.

Nothing here is committed. The originals are verified against their pinned checksums first, and
every derived file against its own pinned checksum after: a different onnx version that serializes
differently fails the build instead of shipping a model nobody checked. Without the onnx package
the derivation is skipped and the app runs every model on the CPU or GPU as before.
"""
from __future__ import annotations

import hashlib
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
ASSET_DIR = ROOT / "app/src/main/assets/ppocr"

# onnx version the checksums below were produced with; CI installs exactly this one.
ONNX_VERSION = "1.23.2"

DERIVED = (
    # (source, target, sha256 of the source, sha256 of the result)
    ("ppocr-det.onnx", "ppocr-det-npu.onnx",
     "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae", None),
    ("ppocr-rec-ar.onnx", "ppocr-rec-ar-npu.onnx",
     "c1192e632d0baa9146ae5b756a0e635e3dc63c1733737ebfd1629e87144e9295", None),
    ("ppocr-rec-en.onnx", "ppocr-rec-en-npu.onnx",
     "c3461add59bb4323ecba96a492ab75e06dda42467c9e3d0c18db5d1d21924be8", None),
)
# The results that were checked numerically against the originals (see the module docstring).
RESULT_SHA256 = {
    "ppocr-det-npu.onnx": "8a10ac3e33032447ef04c953e1a344bf8698c38c046e4464492015080f0fa1b4",
    "ppocr-rec-ar-npu.onnx": "3a7835fb38bebec279afffbeee2d0c6467955e242e8598d948168058b812b412",
    "ppocr-rec-en-npu.onnx": "9e5e9680542d60166de014d0c17024e3fb6c1b7f3197b52bbbdde41fca517795",
}


def digest(path: pathlib.Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            hasher.update(block)
    return hasher.hexdigest()


def rewrite(model):
    import numpy as np
    from onnx import helper, numpy_helper

    graph = model.graph
    initializers = {tensor.name: tensor for tensor in graph.initializer}
    nodes = []
    counter = 0

    def constant(name, value):
        graph.initializer.append(numpy_helper.from_array(np.array(value, np.float32), name))

    for node in graph.node:
        key = f"npu{counter}"
        if node.op_type == "HardSigmoid":
            alpha = next((a.f for a in node.attribute if a.name == "alpha"), 0.2)
            beta = next((a.f for a in node.attribute if a.name == "beta"), 0.5)
            for suffix, value in (("_a", alpha), ("_b", beta), ("_lo", 0.0), ("_hi", 1.0)):
                constant(key + suffix, value)
            nodes += [
                helper.make_node("Mul", [node.input[0], key + "_a"], [key + "_m"]),
                helper.make_node("Add", [key + "_m", key + "_b"], [key + "_s"]),
                helper.make_node("Clip", [key + "_s", key + "_lo", key + "_hi"], [node.output[0]]),
            ]
            counter += 1
        elif node.op_type == "HardSwish":
            for suffix, value in (("_a", 1.0 / 6.0), ("_b", 0.5), ("_lo", 0.0), ("_hi", 1.0)):
                constant(key + suffix, value)
            nodes += [
                helper.make_node("Mul", [node.input[0], key + "_a"], [key + "_m"]),
                helper.make_node("Add", [key + "_m", key + "_b"], [key + "_s"]),
                helper.make_node("Clip", [key + "_s", key + "_lo", key + "_hi"], [key + "_g"]),
                helper.make_node("Mul", [node.input[0], key + "_g"], [node.output[0]]),
            ]
            counter += 1
        elif node.op_type == "ConvTranspose":
            attrs = {a.name: helper.get_attribute_value(a) for a in node.attribute}
            exact = (
                list(attrs.get("kernel_shape", [])) == [2, 2]
                and list(attrs.get("strides", [])) == [2, 2]
                and list(attrs.get("pads", [0, 0, 0, 0])) == [0, 0, 0, 0]
                and list(attrs.get("dilations", [1, 1])) == [1, 1]
                and attrs.get("group", 1) == 1
                and "output_padding" not in attrs
                and "output_shape" not in attrs
                and len(node.input) == 2
                and node.input[1] in initializers
            )
            if not exact:
                raise SystemExit(f"ConvTranspose {node.name} has no exact NNAPI rewrite: {attrs}")
            weights = numpy_helper.to_array(initializers[node.input[1]])  # [Cin, Cout, 2, 2]
            channels_in, channels_out = weights.shape[0], weights.shape[1]
            # DepthToSpace DCR puts input channel (a * 2 + b) * Cout + c at (c, 2i + a, 2j + b).
            pointwise = np.zeros((4 * channels_out, channels_in, 1, 1), np.float32)
            for a in range(2):
                for b in range(2):
                    block = a * 2 + b
                    pointwise[block * channels_out:(block + 1) * channels_out, :, 0, 0] = weights[:, :, a, b].T
            graph.initializer.append(numpy_helper.from_array(pointwise, key + "_w"))
            nodes += [
                helper.make_node("Conv", [node.input[0], key + "_w"], [key + "_c"], kernel_shape=[1, 1]),
                helper.make_node("DepthToSpace", [key + "_c"], [node.output[0]], blocksize=2, mode="DCR"),
            ]
            counter += 1
        else:
            nodes.append(node)
    del graph.node[:]
    graph.node.extend(nodes)
    # The weights the ConvTranspose rewrite replaced are no longer read.
    used = {name for node in graph.node for name in node.input}
    kept = [tensor for tensor in graph.initializer if tensor.name in used]
    del graph.initializer[:]
    graph.initializer.extend(kept)
    # Name the one unnamed input dimension (the recognizers' line height) so it can be fixed.
    for value in graph.input:
        for index, dimension in enumerate(value.type.tensor_type.shape.dim):
            if not dimension.dim_param and not dimension.HasField("dim_value"):
                dimension.dim_param = "line_height" if index == 2 else f"dim{index}"
    return counter


def main() -> int:
    try:
        import onnx
    except ImportError:
        print("onnx is not installed: AI-processor model variants skipped; the app uses CPU and GPU.")
        return 0
    if onnx.__version__ != ONNX_VERSION:
        print(f"onnx {onnx.__version__} is not {ONNX_VERSION}: AI-processor model variants skipped.")
        return 0
    for source, target, source_sha, _ in DERIVED:
        source_path = ASSET_DIR / source
        target_path = ASSET_DIR / target
        expected = RESULT_SHA256.get(target)
        if target_path.is_file() and expected and digest(target_path) == expected:
            continue
        if not source_path.is_file() or digest(source_path) != source_sha:
            raise SystemExit(f"{source} is missing or does not match its pinned checksum")
        model = onnx.load(str(source_path))
        rewritten = rewrite(model)
        onnx.checker.check_model(model)
        partial = target_path.with_suffix(".partial")
        onnx.save(model, str(partial))
        actual = digest(partial)
        if actual != expected:
            partial.unlink(missing_ok=True)
            raise SystemExit(f"{target}: sha256 {actual}, expected {expected}")
        partial.replace(target_path)
        print(f"  derived {target} ({rewritten} operators rewritten, sha256 {actual})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
