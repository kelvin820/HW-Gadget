"""Run the exported ONNX chain exactly as the phone app does (this file is the reference for W2nEngine.kt)
and compare it with the PyTorch chain (eval2.py path) on held-out sentences, using the same noise.

usage: .venv/Scripts/python export/verify_onnx.py [--dir export/w2n_c3] [--threads 1]
writes export/w2n_c3/verify/<scene>_<sent>_{onnx,torch}.wav
"""
import argparse, json, os, sys, time
import numpy as np, onnxruntime as ort, soundfile as sf, torch

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
sys.path[:0] = [ROOT, os.path.join(ROOT, "src/infer"), os.path.join(ROOT, "finetune")]
os.environ.setdefault("MV_PRESET", "40ms")


def interp_linear_align(bn, n_out):
    """F.interpolate(mode='linear', align_corners=True) along time. bn [T,256] -> [n_out,256]"""
    T = bn.shape[0]
    if T == 1: return np.repeat(bn, n_out, 0)
    pos = np.arange(n_out, dtype=np.float64) * (T - 1) / (n_out - 1)
    i0 = np.floor(pos).astype(int); i1 = np.minimum(i0 + 1, T - 1); w = (pos - i0)[:, None]
    return (bn[i0] * (1 - w) + bn[i1] * w).astype(np.float32)


class Engine:
    def __init__(self, d, threads=1):
        o = ort.SessionOptions(); o.intra_op_num_threads = threads; o.inter_op_num_threads = 1
        s = lambda n: ort.InferenceSession(os.path.join(d, n), o, providers=["CPUExecutionProvider"])
        self.fe, self.asr, self.dit, self.voc = s("frontend.onnx"), s("asr.onnx"), s("dit.onnx"), s("vocoder.onnx")
        self.m = json.load(open(os.path.join(d, "meta.json")))
        self.spk = np.fromfile(os.path.join(d, "spk.bin"), dtype=np.float32).reshape(1, -1)

    def convert(self, y, noise=None, timing=None):
        m = self.m; t0 = time.perf_counter()
        fb = self.fe.run(None, {"pcm": (y * 32767.0).astype(np.float32)})[0]
        t1 = time.perf_counter()
        att = np.zeros((6, 4, m["req_cache"], 128), np.float32); cnn = np.zeros((6, 1, 256, 8), np.float32)
        off, i, bns = m["offset_init"], 0, []
        while i + m["bn_window"] <= fb.shape[0]:
            bn, att, cnn = self.asr.run(None, {"xs": fb[None, i:i + m["bn_window"]], "offset": np.array(off, np.int64),
                                                "req_cache": np.array(m["req_cache"], np.int64), "att_cache": att, "cnn_cache": cnn})
            bns.append(bn[0]); off += m["offset_step"]; i += m["bn_stride"]
        bn = np.concatenate(bns, 0)
        t2 = time.perf_counter()
        cond = interp_linear_align(bn, bn.shape[0] * m["bn_upsample"])
        n = cond.shape[0]; C, B, S = m["chunk_size"], m["block_size"], m["steps"]
        if noise is None: noise = np.random.default_rng(0).standard_normal((n, 80)).astype(np.float32)
        ts = np.linspace(1.0, 0.0, S + 1).astype(np.float32)
        kshape = (m["dit_depth"], 1, m["dit_heads"], 0, m["dit_head_dim"])
        kc, vc = np.zeros(kshape, np.float32), np.zeros(kshape, np.float32)
        out = []
        for start in range(0, n, C):
            mid = min(start + C, n); end = min(mid + B, n); cur = mid - start
            x = noise[None, start:end].copy(); cin = cond[None, start:end]
            for k in range(S):
                u, nk, nv = self.dit.run(None, {"x": x, "t": ts[k:k + 1], "r": ts[k + 1:k + 2], "cond": cin, "spks": self.spk,
                                                "k_cache": kc, "v_cache": vc})
                x = x - (ts[k] - ts[k + 1]) * u
            kc, vc = nk, nv
            out.append(x[0, :cur])
        mel = np.concatenate(out, 0).T[None]
        mel = (mel + 1) / 2
        t3 = time.perf_counter()
        wav = self.voc.run(None, {"mel": mel.astype(np.float32)})[0][0]
        t4 = time.perf_counter()
        if timing is not None: timing.update(fbank=t1 - t0, asr=t2 - t1, dit=t3 - t2, voc=t4 - t3, total=t4 - t0)
        return wav


if __name__ == "__main__":
    ap = argparse.ArgumentParser(); ap.add_argument("--dir", default=os.path.join(HERE, "w2n_c3")); ap.add_argument("--threads", type=int, default=1)
    ap.add_argument("--torch", type=int, default=1)
    a = ap.parse_args()
    from common import SRC, HOLD, P, load16, bn_arr
    eng = Engine(a.dir, a.threads); od = os.path.join(a.dir, "verify"); os.makedirs(od, exist_ok=True)
    if a.torch:
        from asrload import load_asr
        from infer_e2e import DiT, vc_inference
        from safetensors.torch import load_file
        asr = load_asr(eng.m["asr"]); cfg = json.load(open(P["vc_config"]))["model"]
        sd = {k.replace("ema_model.", ""): v for k, v in load_file(P["vc_ckpt"]).items() if k not in ("initted", "step")}
        dit = DiT(**cfg); dit.load_state_dict(sd); dit = dit.float().eval()
        vocos = torch.jit.load(os.path.join(ROOT, "ckpts/vocos/vocos.pt"))
    for sc in ["box_quiet", "box_cafe_high"]:
        for s in HOLD[:3]:
            y = load16(os.path.join(SRC[sc], s + ".wav")); tm = {}
            noise = None
            if a.torch:
                with torch.no_grad():
                    bn = bn_arr(y, asr); torch.manual_seed(0)
                    noise = torch.randn(1, bn.shape[0] * 4, 80)[0].numpy()  # same draw vc_inference makes
                    torch.manual_seed(0)
                    _, wt = vc_inference(dit, vocos, bn, eng.spk[0], P["chunk_size"], P["block_size"], 3, "cpu")
                wt = wt.squeeze().numpy()
            wo = eng.convert(y, noise=noise, timing=tm)
            msg = f"{sc:14s} {s} dur {len(y) / 16000:4.1f}s  onnx " + " ".join(f"{k} {v:.2f}" for k, v in tm.items())
            sf.write(os.path.join(od, f"{sc}_{s}_onnx.wav"), wo * 0.9 / max(np.abs(wo).max(), 1e-6), 16000, subtype="PCM_16")
            if a.torch:
                n = min(len(wo), len(wt)); err = np.abs(wo[:n] - wt[:n]).max() / max(np.abs(wt).max(), 1e-6)
                msg += f"  | len {len(wo)}/{len(wt)}  max rel err {err:.4f}"
                sf.write(os.path.join(od, f"{sc}_{s}_torch.wav"), wt * 0.9 / max(np.abs(wt).max(), 1e-6), 16000, subtype="PCM_16")
            print(msg, flush=True)
