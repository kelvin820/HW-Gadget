"""Export the MeanVC2 speaker encoder (WavLM-large + ECAPA-TDNN small) to ONNX, for voice enrollment on the phone.

    spk.onnx   wav[1,N] float (-1..1, 16 kHz) -> emb[1,256]
    spk_enc.onnx    the same, MatMul weights int8 per channel (388 MB; this is the one the phone uses)

The DiT is conditioned only on this 256-d vector (no reference mel), so a user's own voiceprint is just this
encoder run on a few seconds of their normal voice. Checks: ONNX vs PyTorch on clips of other lengths than the
trace (the WavLM graph must stay length-dynamic), and fp32 vs int8 cosine.

Usage (from w2n/meanvc2): .venv/Scripts/python export/export_spk.py [--out export/w2n_c3] [--wavs a.wav b.wav ...]
"""
import argparse
import glob
import os
import sys
import time

import numpy as np
import soundfile as sf
import torch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "src", "infer"))
from infer_e2e import load_spk_model  # noqa: E402

REC = os.path.join(os.path.dirname(os.path.dirname(ROOT)), "recordings", "normal_2026-12-12")


def _expert_forward_one(self, wavs):
    """s3prl's WavLM expert forward for one unpadded clip. The original's layer_norm(wav, wav.shape) and length
    mask turn the clip length into a constant in the trace; this is the same math (layer norm without affine,
    eps 1e-5; an all-false mask is the same as none). Hidden states are still collected by the expert's hooks."""
    wav = wavs[0]
    if self.cfg.normalize:
        wav = (wav - wav.mean()) / torch.sqrt(wav.var(unbiased=False) + 1e-5)
    self.model.extract_features(wav.unsqueeze(0), padding_mask=None, mask=False)


class SpkOnnx(torch.nn.Module):
    """Batch of one, no padding: the s3prl wrapper's list-of-wavs call becomes a plain tensor call."""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, wav):
        return self.m(wav)


def load(path):
    w, sr = sf.read(path, dtype="int16")
    if w.ndim > 1:
        w = w.mean(axis=1).astype(np.int16)
    w = w / 32767.0
    if sr != 16000:
        import librosa
        w = librosa.resample(w, orig_sr=sr, target_sr=16000, res_type="soxr_hq")
    return w.astype(np.float32)


def cos(a, b):
    a, b = a.ravel(), b.ravel()
    return float(a @ b / np.linalg.norm(a) / np.linalg.norm(b))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(ROOT, "export", "w2n_c3"))
    ap.add_argument("--wavs", nargs="*")
    a = ap.parse_args()
    wavs = a.wavs or sorted(glob.glob(os.path.join(REC, "**", "*.wav"), recursive=True))[:6]
    print("clips:", *[os.path.relpath(w, REC) for w in wavs], sep="\n  ")

    spk_model = load_spk_model("cpu")
    ref_model = SpkOnnx(spk_model).eval()
    import copy
    import types
    m1 = copy.copy(spk_model)   # shares weights; only the expert's forward differs
    m1.feature_extract = copy.copy(spk_model.feature_extract)
    m1.feature_extract.forward = types.MethodType(_expert_forward_one, m1.feature_extract)
    model = SpkOnnx(m1).eval()
    out = os.path.join(a.out, "spk.onnx")
    x = torch.from_numpy(load(wavs[0])[: 16000 * 5]).unsqueeze(0)
    t0 = time.time()
    torch.onnx.export(model, (x,), out, input_names=["wav"], output_names=["emb"],
                      dynamic_axes={"wav": {1: "n"}}, opset_version=17, do_constant_folding=True)
    print(f"exported {out} ({os.path.getsize(out) / 1e6:.0f} MB) in {time.time() - t0:.0f} s")

    from onnxruntime.quantization import QuantType, quantize_dynamic
    q = os.path.join(a.out, "spk_enc.onnx")
    # Only MatMuls, per channel: plain int8 (convs too, per tensor) moved the embedding to cos 0.69-0.95; this
    # keeps cos >= 0.999 to fp32 at 388 MB (fp32: 1.3 GB).
    quantize_dynamic(out, q, weight_type=QuantType.QInt8, per_channel=True, op_types_to_quantize=["MatMul"])
    print(f"quantized {q} ({os.path.getsize(q) / 1e6:.0f} MB)")

    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    s32 = ort.InferenceSession(out, so, providers=["CPUExecutionProvider"])
    s8 = ort.InferenceSession(q, so, providers=["CPUExecutionProvider"])
    embs = {}
    for w in wavs:
        y = load(w)
        with torch.no_grad():
            ref = ref_model(torch.from_numpy(y).unsqueeze(0)).numpy()   # the untouched s3prl path
        t0 = time.time(); e32 = s32.run(None, {"wav": y[None]})[0]; t32 = time.time() - t0
        t0 = time.time(); e8 = s8.run(None, {"wav": y[None]})[0]; t8 = time.time() - t0
        embs[w] = (ref, e8)
        print(f"{os.path.basename(w):28s} {len(y) / 16000:5.1f} s  onnx-vs-torch cos {cos(ref, e32):.6f} "
              f"(max rel {np.abs(ref - e32).max() / np.abs(ref).max():.1e})  int8 cos {cos(ref, e8):.4f}  "
              f"fp32 {t32:.1f} s, int8 {t8:.1f} s")
    spk = np.fromfile(os.path.join(a.out, "spk.bin"), dtype=np.float32)
    print("cos to the shipped spk.bin (free.wav):")
    for w, (ref, e8) in embs.items():
        print(f"  {os.path.basename(w):28s} torch {cos(ref, spk):.3f}  int8 {cos(e8, spk):.3f}")


if __name__ == "__main__":
    main()
