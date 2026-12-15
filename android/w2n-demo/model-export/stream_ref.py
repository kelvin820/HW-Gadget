"""Streaming reference for W2N Demo's live mode (the spec for W2nStream.kt).

Audio is fed in blocks as it is spoken; each step runs whatever the models can already compute:
  fbank (new frames) -> ASR windows -> BN x4 upsample (causal: pos = j/4, needs the next BN) ->
  DiT chunks (4 + 4 look-ahead) -> Vocos on [v-LEFT, v+HOP+RIGHT) emitting frames [v, v+HOP).
finish() flushes the tail like the offline chain.

Compares against the offline chain (verify_onnx.Engine.convert, same noise) to choose RIGHT, and prints the
algorithmic latency. usage: .venv/Scripts/python export/stream_ref.py
"""
import os, sys, time
import numpy as np, soundfile as sf

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
sys.path[:0] = [HERE, ROOT, os.path.join(ROOT, "finetune"), os.path.join(ROOT, "src/infer")]
os.environ.setdefault("MV_PRESET", "40ms")
from verify_onnx import Engine  # noqa: E402


class Stream:
    def __init__(self, eng, noise, left=32, right=6, hop=8):
        self.e, self.m, self.noise = eng, eng.m, noise
        self.left, self.right, self.hop = left, right, hop
        self.pcm = np.zeros(0, np.float32); self.fb = np.zeros((0, 80), np.float32)
        m = self.m
        self.att = np.zeros((6, 4, m["req_cache"], 128), np.float32); self.cnn = np.zeros((6, 1, 256, 8), np.float32)
        self.off, self.i = m["offset_init"], 0
        self.bn = []
        self.start = 0
        k = (m["dit_depth"], 1, m["dit_heads"], 0, m["dit_head_dim"])
        self.kc, self.vc = np.zeros(k, np.float32), np.zeros(k, np.float32)
        self.mel = []   # frames [80]
        self.v = 0      # next mel frame to vocode
        self.out = []
        self.ts = np.linspace(1.0, 0.0, m["steps"] + 1).astype(np.float32)

    def cond(self, j, final):
        nb = len(self.bn); pos = j / 4.0
        i0 = int(np.floor(pos)); i1 = min(i0 + 1, nb - 1); w = pos - i0
        if i0 >= nb: i0 = i1 = nb - 1; w = 0.0
        return self.bn[i0] * (1 - w) + self.bn[i1] * w

    def feed(self, y, final=False):
        m = self.m
        self.pcm = np.concatenate([self.pcm, y.astype(np.float32)])
        N = len(self.pcm); T = 0 if N < 400 else 1 + (N - 400) // 160
        t0 = len(self.fb)
        if T > t0:
            seg = self.pcm[160 * t0: 160 * (T - 1) + 400] * 32767.0
            self.fb = np.concatenate([self.fb, self.e.fe.run(None, {"pcm": seg.astype(np.float32)})[0]])
        while self.i + m["bn_window"] <= len(self.fb):
            o, self.att, self.cnn = self.e.asr.run(None, {"xs": self.fb[None, self.i:self.i + m["bn_window"]],
                "offset": np.array(self.off, np.int64), "req_cache": np.array(m["req_cache"], np.int64),
                "att_cache": self.att, "cnn_cache": self.cnn})
            self.bn.extend(list(o[0])); self.off += m["offset_step"]; self.i += m["bn_stride"]
        nb = len(self.bn)
        if nb == 0: return
        C, B, S = m["chunk_size"], m["block_size"], m["steps"]
        n_final = nb * 4
        avail = n_final if final else 4 * (nb - 1) + 1   # cond frames computable now
        while True:
            if final:
                if self.start >= n_final: break
                mid = min(self.start + C, n_final); end = min(mid + B, n_final)
            else:
                mid = self.start + C; end = mid + B
                if end > avail: break
            cin = np.stack([self.cond(j, final) for j in range(self.start, end)])[None].astype(np.float32)
            x = self.noise[None, self.start:end].copy()
            for k in range(S):
                u, nk, nv = self.e.dit.run(None, {"x": x, "t": self.ts[k:k + 1], "r": self.ts[k + 1:k + 2], "cond": cin,
                                                  "spks": self.e.spk, "k_cache": self.kc, "v_cache": self.vc})
                x = x - (self.ts[k] - self.ts[k + 1]) * u
            self.kc, self.vc = nk, nv
            self.mel.extend(list(x[0, :mid - self.start])); self.start = mid
        self.vocode(final)

    def vocode(self, final):
        M = len(self.mel)
        while True:
            if final:
                if self.v >= M: break
                e = M
            else:
                e = self.v + self.hop
                if e + self.right > M: break
            w0 = max(0, self.v - self.left); w1 = min(M, e + self.right)
            mel = (np.stack(self.mel[w0:w1]).T[None] + 1) / 2
            wav = self.e.voc.run(None, {"mel": mel.astype(np.float32)})[0][0]
            a = (self.v - w0) * 160; b = (e - w0) * 160 if not final else len(wav)
            self.out.append(wav[a:b]); self.v = e

    def result(self): return np.concatenate(self.out) if self.out else np.zeros(0, np.float32)


if __name__ == "__main__":
    from common import SRC, HOLD, load16
    eng = Engine(os.path.join(HERE, "w2n_c3"), 4)
    od = os.path.join(HERE, "w2n_c3", "stream"); os.makedirs(od, exist_ok=True)
    for right in [0, 2, 4, 6, 10]:
        errs = []
        for sc in ["box_quiet", "box_cafe_high"]:
            for s in HOLD[:3]:
                y = load16(os.path.join(SRC[sc], s + ".wav"))
                noise = np.random.default_rng(1).standard_normal((len(y) // 40 + 200, 80)).astype(np.float32)
                off = eng.convert(y, noise=noise)
                st = Stream(eng, noise, right=right)
                for k in range(0, len(y), 320): st.feed(y[k:k + 320])
                st.feed(np.zeros(0, np.float32), final=True)
                on = st.result()
                n = min(len(on), len(off))
                # spectral distance (log-mel-ish via STFT) between streaming and offline
                import librosa
                A = np.log(np.abs(librosa.stft(off[:n], n_fft=512, hop_length=160)) + 1e-4)
                Bm = np.log(np.abs(librosa.stft(on[:n], n_fft=512, hop_length=160)) + 1e-4)
                snr = 10 * np.log10(np.sum(off[:n] ** 2) / (np.sum((off[:n] - on[:n]) ** 2) + 1e-12))
                errs.append((np.mean(np.abs(A - Bm)), snr, len(on) - len(off)))
                if right == 6: sf.write(os.path.join(od, f"{sc}_{s}_stream.wav"), on / max(1e-6, np.abs(on).max()) * 0.9, 16000)
                if right == 6: sf.write(os.path.join(od, f"{sc}_{s}_offline.wav"), off / max(1e-6, np.abs(off).max()) * 0.9, 16000)
        e = np.array(errs)
        print(f"right {right:2d}: log-spec L1 {e[:, 0].mean():.3f}  wave SNR {e[:, 1].mean():5.1f} dB  len diff {e[:, 2].tolist()}", flush=True)
