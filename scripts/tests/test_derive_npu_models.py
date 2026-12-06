"""The AI-processor rewrite must change no arithmetic."""
import importlib.util
import pathlib
import unittest

try:
    import numpy as np
    import onnx
    from onnx import helper, numpy_helper, TensorProto
except ImportError:  # pragma: no cover - the derivation is optional without onnx
    onnx = None

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "derive_npu_models.py"


def load():
    spec = importlib.util.spec_from_file_location("derive_npu_models", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def conv_transpose_2x2(x, w):
    """Reference ConvTranspose, kernel 2, stride 2, no padding: x [Cin, H, W], w [Cin, Cout, 2, 2]."""
    cin, h, wd = x.shape
    out = np.zeros((w.shape[1], 2 * h, 2 * wd), np.float64)
    for a in range(2):
        for b in range(2):
            out[:, a::2, b::2] = np.einsum("chw,co->ohw", x, w[:, :, a, b])
    return out


def depth_to_space_dcr(x, block):
    c, h, w = x.shape
    out_c = c // (block * block)
    y = x.reshape(block, block, out_c, h, w).transpose(2, 3, 0, 4, 1)
    return y.reshape(out_c, h * block, w * block)


@unittest.skipIf(onnx is None, "onnx is not installed")
class RewriteTest(unittest.TestCase):
    def model(self, node, weights=None):
        inputs = [helper.make_tensor_value_info("x", TensorProto.FLOAT, [1, 3, None, 4])]
        initializers = [numpy_helper.from_array(weights, "w")] if weights is not None else []
        graph = helper.make_graph([node], "g", inputs, [helper.make_tensor_value_info("y", TensorProto.FLOAT, None)], initializers)
        return helper.make_model(graph, opset_imports=[helper.make_opsetid("", 14)])

    def test_unsupported_operators_are_replaced(self):
        derive = load()
        for op in ("HardSwish", "HardSigmoid"):
            model = self.model(helper.make_node(op, ["x"], ["y"]))
            self.assertEqual(1, derive.rewrite(model))
            self.assertNotIn(op, {n.op_type for n in model.graph.node})
            self.assertIn("Clip", {n.op_type for n in model.graph.node})
            # The unnamed height dimension is named so the app can fix it.
            self.assertEqual("line_height", model.graph.input[0].type.tensor_type.shape.dim[2].dim_param)

    def test_conv_transpose_becomes_an_exact_pointwise_conv_and_depth_to_space(self):
        derive = load()
        rng = np.random.default_rng(7)
        w = rng.standard_normal((3, 5, 2, 2)).astype(np.float32)
        model = self.model(helper.make_node("ConvTranspose", ["x", "w"], ["y"], kernel_shape=[2, 2], strides=[2, 2]), w)
        self.assertEqual(1, derive.rewrite(model))
        ops = [n.op_type for n in model.graph.node]
        self.assertEqual(["Conv", "DepthToSpace"], ops)
        pointwise = next(numpy_helper.to_array(t) for t in model.graph.initializer if t.name.endswith("_w"))
        x = rng.standard_normal((3, 6, 4))
        rewritten = depth_to_space_dcr(np.einsum("oc,chw->ohw", pointwise[:, :, 0, 0], x), 2)
        np.testing.assert_allclose(rewritten, conv_transpose_2x2(x, w), atol=1e-5)

    def test_a_conv_transpose_without_an_exact_rewrite_stops_the_build(self):
        derive = load()
        w = np.zeros((3, 5, 3, 3), np.float32)
        model = self.model(helper.make_node("ConvTranspose", ["x", "w"], ["y"], kernel_shape=[3, 3], strides=[2, 2]), w)
        with self.assertRaises(SystemExit):
            derive.rewrite(model)


if __name__ == "__main__":
    unittest.main()
