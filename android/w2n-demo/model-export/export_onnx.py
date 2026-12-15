"""Export the c3 whisper->voice pipeline (MeanVC2 40ms preset) to ONNX for the W2N Demo phone app.

Pieces (all fp32, CPU):
  frontend.onnx  pcm[N] (int16 scale)      -> fbank[T,80]            (kaldi fbank, snip_edges, povey, preemph .97)
  asr.onnx       xs[1,11,80], offset, att_cache, cnn_cache -> bn[1,2,256], att', cnn'   (Fast-U2++ 80ms + c3 weights)
  dit.onnx       x[1,L,80], t[1], r[1], cond[1,L,256], spks[1,256], k/v cache[4,1,2,P,64], offset -> u, k', v'
  vocoder.onnx   mel[1,80,T] -> wav[1,(T-1)*160]                    (Vocos, ISTFT done with matmul + conv_transpose)
plus spk.bin (256 float32, user's free.wav embedding) and meta.json.

usage: .venv/Scripts/python export/export_onnx.py [--asr c3/step3003] [--out export/w2n_c3]
Then: export/verify_onnx.py compares the ONNX chain against the PyTorch chain on held-out sentences.
"""
import argparse, json, math, os, sys
import numpy as np, torch, torch.nn as nn, torch.nn.functional as F

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
sys.path[:0] = [ROOT, os.path.join(ROOT, "src/infer"), os.path.join(ROOT, "finetune")]
os.environ.setdefault("MV_PRESET", "40ms")
from common import P, SRC  # noqa: E402
from asrload import load_asr  # noqa: E402
from infer_e2e import DiT, load_spk_model, extract_spk_emb  # noqa: E402
from safetensors.torch import load_file  # noqa: E402
import torchaudio.compliance.kaldi as kaldi  # noqa: E402

ap = argparse.ArgumentParser()
ap.add_argument("--asr", default="c3/step3003"); ap.add_argument("--dit", default="pre")
ap.add_argument("--out", default=os.path.join(HERE, "w2n_c3"))
a = ap.parse_args(); os.makedirs(a.out, exist_ok=True)
OPS = 17
CACHE = 8  # DiT keeps the last 2 chunks (t_p max = 2, chunk 4) per layer: exact, rope is relative


# ---------------------------------------------------------------- frontend
class Fbank(nn.Module):
    def __init__(self):
        super().__init__()
        n = torch.arange(400, dtype=torch.float64)
        self.register_buffer("win", (0.5 - 0.5 * torch.cos(2 * math.pi * n / 399)).pow(0.85).float())
        k = torch.arange(257, dtype=torch.float64)[None, :]; t = torch.arange(512, dtype=torch.float64)[:, None]
        self.register_buffer("cos", torch.cos(2 * math.pi * k * t / 512)[:400].float())  # [400,257]
        self.register_buffer("sin", torch.sin(2 * math.pi * k * t / 512)[:400].float())
        mb, _ = kaldi.get_mel_banks(80, 512, 16000.0, 20.0, 0.0, 100.0, -500.0, 1.0)
        self.register_buffer("mel", F.pad(mb, (0, 1)).T.contiguous().float())  # [257,80]
        self.register_buffer("eye", torch.eye(400).unsqueeze(1))  # [400,1,400]
        self.eps = float(torch.finfo(torch.float32).eps)

    def forward(self, pcm):  # pcm [N]
        fr = F.conv1d(pcm.view(1, 1, -1), self.eye, stride=160)[0].T  # [T,400] framing (unfold is not exportable)
        fr = fr - fr.mean(1, keepdim=True)
        fr = torch.cat([fr[:, :1] * (1 - 0.97), fr[:, 1:] - 0.97 * fr[:, :-1]], 1)
        fr = fr * self.win
        re, im = fr @ self.cos, fr @ self.sin
        return torch.log(torch.clamp((re * re + im * im) @ self.mel, min=self.eps))


# ---------------------------------------------------------------- DiT one call
class DitStep(nn.Module):
    def __init__(self, dit):
        super().__init__(); self.d = dit

    def forward(self, x, t, r, cond, spks, kc, vc):
        P_ = kc.shape[3]
        kv = [(kc[i], vc[i]) for i in range(kc.shape[0])]
        u, new = self.d(x, t, r, cache=None, cond=cond, spks=spks, offset=P_, is_inference=True, kv_cache=kv)
        k2 = torch.stack([k for k, _ in new])[:, :, :, -CACHE:]
        v2 = torch.stack([v for _, v in new])[:, :, :, -CACHE:]
        return u, k2, v2


# ---------------------------------------------------------------- vocoder with exportable ISTFT
class CNBlock(nn.Module):
    def __init__(self, d=320, h=1536):
        super().__init__()
        self.dwconv = nn.Conv1d(d, d, 7, padding=3, groups=d); self.norm = nn.LayerNorm(d, eps=1e-6)
        self.pwconv1 = nn.Linear(d, h); self.act = nn.GELU(); self.pwconv2 = nn.Linear(h, d); self.gamma = nn.Parameter(torch.ones(d))

    def forward(self, x):
        y = self.norm(self.dwconv(x).transpose(1, 2))
        return x + (self.gamma * self.pwconv2(self.act(self.pwconv1(y)))).transpose(1, 2)


class Backbone(nn.Module):  # plain-module copy of the scripted VocosBackbone (scripted submodules can't be traced)
    def __init__(self, scripted, d=320, n=8):
        super().__init__()
        self.embed = nn.Conv1d(80, d, 7, padding=3); self.norm = nn.LayerNorm(d, eps=1e-6)
        self.convnext = nn.ModuleList([CNBlock(d) for _ in range(n)]); self.final_layer_norm = nn.LayerNorm(d, eps=1e-6)
        self.load_state_dict(scripted.state_dict(), strict=True)

    def forward(self, x, _=None):
        x = self.norm(self.embed(x).transpose(1, 2)).transpose(1, 2)
        for b in self.convnext: x = b(x)
        return self.final_layer_norm(x.transpose(1, 2))


class VocosOnnx(nn.Module):
    def __init__(self, vocos):
        super().__init__(); self.backbone = Backbone(vocos.backbone)
        w = vocos.head.out.weight; self.out = nn.Linear(w.shape[1], w.shape[0])
        self.out.load_state_dict(vocos.head.out.state_dict())
        ist = vocos.head.istft; N, H = ist.n_fft, ist.hop_length
        assert ist.padding == "center" and ist.win_length == N
        self.N, self.H = N, H
        k = torch.arange(N // 2 + 1, dtype=torch.float64)[:, None]; n = torch.arange(N, dtype=torch.float64)[None, :]
        w = torch.full((N // 2 + 1, 1), 2.0, dtype=torch.float64); w[0] = 1; w[-1] = 1
        self.register_buffer("icos", (w * torch.cos(2 * math.pi * k * n / N) / N).float())  # [K,N]
        self.register_buffer("isin", (-w * torch.sin(2 * math.pi * k * n / N) / N).float())
        self.register_buffer("win", ist.window.detach().float().clone())
        self.register_buffer("eye", torch.eye(N).unsqueeze(1))  # [N,1,N] overlap-add kernel

    def forward(self, mel):  # [1,80,T]
        x = self.backbone(mel, None)
        x = self.out(x).transpose(1, 2)
        mag, p = torch.chunk(x, 2, 1)
        mag = torch.clamp(torch.exp(mag), max=100.0)
        re, im = (mag * torch.cos(p)).transpose(1, 2), (mag * torch.sin(p)).transpose(1, 2)  # [1,T,K]
        fr = (re @ self.icos + im @ self.isin) * self.win  # [1,T,N]
        y = F.conv_transpose1d(fr.transpose(1, 2), self.eye, stride=self.H)  # [1,1,(T-1)H+N]
        env = F.conv_transpose1d((self.win * self.win).view(1, -1, 1).expand(1, self.N, fr.shape[1]), self.eye, stride=self.H)
        pad = self.N // 2
        y, env = y[:, 0, pad:-pad], env[:, 0, pad:-pad]
        return y / torch.clamp(env, min=1e-11)


def save(model, args, path, inames, onames, dyn):
    torch.onnx.export(model, args, path, input_names=inames, output_names=onames, dynamic_axes=dyn,
                      opset_version=OPS, do_constant_folding=True, dynamo=False)
    print("wrote", path, f"{os.path.getsize(path) / 1e6:.1f} MB")


if __name__ == "__main__":
    torch.manual_seed(0)
    with torch.no_grad():
        # frontend
        fb = Fbank().eval()
        pcm = torch.randn(16000) * 3000
        ref = kaldi.fbank(pcm.unsqueeze(0), frame_length=25, frame_shift=10, snip_edges=True, num_mel_bins=80,
                          energy_floor=0.0, dither=0.0, sample_frequency=16000)
        print("fbank torch-vs-kaldi max abs", (fb(pcm) - ref).abs().max().item())
        save(fb, (pcm,), os.path.join(a.out, "frontend.onnx"), ["pcm"], ["fbank"], {"pcm": {0: "n"}, "fbank": {0: "t"}})

        # ASR
        asr = load_asr(a.asr)
        xs = torch.randn(1, P["bn_window"], 80)
        args = (xs, torch.tensor(P["offset_init"], dtype=torch.int64), torch.tensor(P["req_cache"], dtype=torch.int64),
                torch.zeros(6, 4, P["req_cache"], 128), torch.zeros(6, 1, 256, 8))
        save(asr, args, os.path.join(a.out, "asr.onnx"), ["xs", "offset", "req_cache", "att_cache", "cnn_cache"],
             ["bn", "att_cache_out", "cnn_cache_out"], None)

        # DiT
        cfg = json.load(open(P["vc_config"]))["model"]
        path = P["vc_ckpt"] if a.dit == "pre" else os.path.join(ROOT, "ckpts", "finetune", a.dit + ".safetensors")
        sd = {k.replace("ema_model.", ""): v for k, v in load_file(path).items() if k not in ("initted", "step")}
        dit = DiT(**cfg); dit.load_state_dict(sd, strict=True); dit = dit.float().eval()
        for m in dit.modules():  # aten::rms_norm has no opset-17 symbolic: use the manual formula
            if hasattr(m, "native_rms_norm"): m.native_rms_norm = False
        heads, dh = cfg["heads"], 64
        L = P["chunk_size"] + P["block_size"]
        dargs = (torch.randn(1, L, 80), torch.tensor([1.0]), torch.tensor([0.6667]), torch.randn(1, L, 256), torch.randn(1, 256),
                 torch.randn(cfg["depth"], 1, heads, CACHE, dh), torch.randn(cfg["depth"], 1, heads, CACHE, dh))
        save(DitStep(dit).eval(), dargs, os.path.join(a.out, "dit.onnx"), ["x", "t", "r", "cond", "spks", "k_cache", "v_cache"],
             ["u", "k_cache_out", "v_cache_out"],
             {"x": {1: "l"}, "cond": {1: "l"}, "u": {1: "l"}, "k_cache": {3: "p"}, "v_cache": {3: "p"},
              "k_cache_out": {3: "p2"}, "v_cache_out": {3: "p2"}})

        # vocoder
        vocos = torch.jit.load(os.path.join(ROOT, "ckpts/vocos/vocos.pt"))
        vo = VocosOnnx(vocos).eval()
        mel = torch.rand(1, 80, 120)
        print("vocoder onnx-module vs jit max abs", (vo(mel) - vocos.decode(mel)).abs().max().item())
        save(vo, (mel,), os.path.join(a.out, "vocoder.onnx"), ["mel"], ["wav"], {"mel": {2: "t"}, "wav": {1: "n"}})

        # speaker embedding of the user's normal voice
        spk = extract_spk_emb(os.path.join(SRC["normal"], "free.wav"), load_spk_model("cpu"), "cpu").astype(np.float32).ravel()
        spk.tofile(os.path.join(a.out, "spk.bin"))
        meta = dict(model="MeanVC2 40ms", asr=a.asr, dit=a.dit, sr=16000, bn_window=P["bn_window"], bn_stride=P["bn_stride"],
                    offset_init=P["offset_init"], offset_step=P["offset_step"], req_cache=P["req_cache"],
                    chunk_size=P["chunk_size"], block_size=P["block_size"], steps=3, dit_cache=CACHE, dit_depth=cfg["depth"],
                    dit_heads=heads, dit_head_dim=dh, bn_upsample=4, spk="free.wav")
        json.dump(meta, open(os.path.join(a.out, "meta.json"), "w"), indent=1)
        print("meta", meta)
