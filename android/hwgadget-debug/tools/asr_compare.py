"""
Whisper ASR on the PC: two recording sets of the same sentences (e.g. a reference headset and the box), scored by
CER, plus processed versions of the second set that move it step by step toward the first, so you can see what
part of the gap is level, what is spectrum and what is noise.

    python -I -X utf8 asr_compare.py REF_DIR TEST_DIR OUT_DIR [--model M] [--no-hint] [--variants a,b,...]

Each dir holds the app's recordings: NAME.wav (16-bit mono) and, for the sentences, NAME.ref.txt (the reference
answer). Files without a .ref.txt are the silent / noise clips: used for the noise profile, not scored.

The request is the app's own (Gemini.kt): the default ASR prompt plus the whisper hint, temperature 0.
The key comes from the GEMINI_API_KEY environment variable, or (Windows) the user's saved one (setx). It is never
printed or written anywhere. --model doubao uses Doubao's realtime model (Seeduplex) as the ASR instead, with
SEEDUPLEX_API_KEY the same way (it takes no prompt: --hotwords gives it words to expect).

Variants of TEST (each also saved as WAV in OUT_DIR/audio, to listen to):
  raw     as recorded
  trim    last 0.25 s cut (the box records its own button-release click)
  level   trim + gain so its speech sits at REF's level (95th-percentile 20 ms frame energy)
  eq      level + REF's long-term speech spectrum shape from 150 Hz up (smoothed, at most +-15 dB), 100 Hz high-pass
  clean   eq + noise reduction (spectral subtraction on TEST's own quiet frames) and a gate to silence between
          words, like REF's
and of REF:
  raw     as recorded
  hpf     100 Hz high-pass (REF has a lot of breath rumble below 150 Hz)
"""
import argparse
import base64
import glob
import io
import json
import os
import sys
import time
import urllib.error
import urllib.request
import wave

import numpy as np

BASE = "https://generativelanguage.googleapis.com/v1beta"
PROMPT = ("Transcribe this audio exactly as spoken, in the language spoken (Chinese in simplified characters). It may "
          "be whispered. Output only the transcript, no notes. If nothing is said, output nothing.")
HINT = ("The speaker is whispering, so there is no pitch and Mandarin tones can't be heard. Work out each word from "
        "the consonants, the vowels and the context: pick the words that make the most sense together, don't leave "
        "out quiet words, and write numbers in Chinese characters.")
SPEED = 1.0     # --speed: how many times real time the take is sent (Doubao)
TWOPASS = False  # --twopass: Doubao's second-pass ASR over each finished utterance
GAIN_DB = 0.0   # --gain: dB added before sending (Doubao)
LEAD_S = 0.5    # --lead: seconds of silence sent before the take (Doubao)
HOTWORDS = []   # --hotwords: Doubao's ASR context (Gemini takes the prompt instead)
N, HOP = 512, 256


def api_key():
    k = os.environ.get("GEMINI_API_KEY")
    if not k and sys.platform == "win32":
        import winreg
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment") as h:
                k = winreg.QueryValueEx(h, "GEMINI_API_KEY")[0]
        except OSError:
            pass
    if not k:
        sys.exit("No GEMINI_API_KEY: set it yourself first (setx GEMINI_API_KEY ...), then run again.")
    return k


def load(p):
    with wave.open(p) as w:
        return w.getframerate(), np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float64) / 32768


def wav_bytes(x, sr):
    b = io.BytesIO()
    with wave.open(b, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes((np.clip(x, -1, 1) * 32767).astype(np.int16).tobytes())
    return b.getvalue()


DIG = "零一二三四五六七八九"
# Traditional forms the model sometimes answers in (seen in these runs), to simplified.
T2S = str.maketrans("點會議樓請準時參還現號門開關麼來說話們個這爲為與鐘後見動車邊體聽讀寫電場頭兩",
                    "点会议楼请准时参还现号门开关么来说话们个这为为与钟后见动车边体听读写电场头两")


def zh_number(n):
    """0..9999 in Chinese numerals, the way the reference answers write them (四十四, 十四, 二)."""
    if n < 10:
        return DIG[n]
    out, units = "", [(1000, "千"), (100, "百"), (10, "十")]
    zero = False
    for u, name in units:
        d = n // u % 10
        if d:
            if zero:
                out += "零"
            out += ("" if (u == 10 and n < 20) else DIG[d]) + name
            zero = False
        elif out:
            zero = True
    if n % 10:
        out += ("零" if zero else "") + DIG[n % 10]
    return out


def lenient(s):
    """Same meaning, different spelling: 7:45 -> 七点四十五, Arabic numbers -> Chinese, traditional -> simplified."""
    import re
    s = s.translate(T2S)
    s = re.sub(r"(\d+):(\d+)", lambda m: zh_number(int(m.group(1))) + "点" + zh_number(int(m.group(2))), s)
    return re.sub(r"\d+", lambda m: zh_number(int(m.group())), s)


def normalize(s):
    return "".join(c for c in s.lower() if c.isalnum())


def cer(ref, hyp):
    r, h = normalize(ref), normalize(hyp)
    if not r:
        return (0.0 if not h else 1.0), len(h), 0
    prev = list(range(len(h) + 1))
    for i in range(1, len(r) + 1):
        cur = [i] + [0] * len(h)
        for j in range(1, len(h) + 1):
            cur[j] = min(prev[j - 1] + (r[i - 1] != h[j - 1]), prev[j] + 1, cur[j - 1] + 1)
        prev = cur
    return prev[-1] / len(r), prev[-1], len(r)


DUPLEX = "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue"


def doubao_key():
    k = os.environ.get("SEEDUPLEX_API_KEY")
    if not k and sys.platform == "win32":
        import winreg
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment") as h:
                k = winreg.QueryValueEx(h, "SEEDUPLEX_API_KEY")[0]
        except OSError:
            pass
    if not k:
        sys.exit("No SEEDUPLEX_API_KEY: set it yourself first (setx SEEDUPLEX_API_KEY ...), then run again.")
    return k.strip()


def transcribe_doubao(x, sr, key, hotwords=()):
    """Doubao's realtime model (Seeduplex, 1.2.6.1) as an ASR: the take at real-time pace plus 1.5 s of silence,
    the user transcripts it returns (one per utterance it hears), then the session is closed (its spoken reply is
    not waited for). It takes no prompt; hotwords go to its ASR context."""
    import asyncio
    import websockets
    if sr != 16000:
        t = np.arange(int(len(x) * 16000 / sr)) * sr / 16000
        x = np.interp(t, np.arange(len(x)), x)
    x = x * 10 ** (GAIN_DB / 20)
    lead = np.zeros(int(16000 * LEAD_S))   # silence before: its voice detection clips a take's first word otherwise
    pcm = (np.clip(np.concatenate([lead, x, np.zeros(24000)]), -1, 1) * 32767).astype("<i2").tobytes()   # x: +-1 floats
    extra = {"enable_asr_twopass": True} if TWOPASS else {}
    if hotwords:
        extra["context"] = {"hotwords": [{"word": w} for w in hotwords]}
    asr = {"extra": extra} if extra else {}

    async def run():
        texts, open_items = [], set()
        async with websockets.connect(DUPLEX, additional_headers={"X-Api-Key": key}, max_size=None) as ws:
            await ws.send(json.dumps({"type": "session.create", "session": {
                "model": "1.2.6.1", "instructions": "",
                "audio": {"input": {"format": {"type": "pcm", "rate": 16000}},
                          "output": {"format": {"type": "pcm_s16le", "rate": 24000},
                                     "voice": "zh_female_vv_jupiter_bigtts"}}},
                "extension": {"asr": asr, "tts": {}, "dialog": {}}}))
            sent = asyncio.Event()

            async def send():
                for i in range(0, len(pcm), 640):
                    await ws.send(json.dumps({"type": "input_audio_buffer.append",
                                              "audio": base64.b64encode(pcm[i:i + 640]).decode()}))
                    await asyncio.sleep(0.02 / SPEED)
                sent.set()

            task = None
            try:
                while True:
                    try:
                        m = await asyncio.wait_for(ws.recv(), 1.0)
                    except asyncio.TimeoutError:
                        if sent.is_set() and not open_items:
                            break
                        continue
                    if isinstance(m, bytes):
                        continue
                    e = json.loads(m)
                    t = e.get("type", "")
                    if t == "session.created" and task is None:
                        task = asyncio.create_task(send())
                    elif t == "conversation.item.input_audio_transcription.started":
                        open_items.add(e.get("item_id"))
                    elif t == "conversation.item.input_audio_transcription.completed":
                        open_items.discard(e.get("item_id"))
                        texts.append(e.get("text", ""))
                        if sent.is_set() and not open_items:
                            break
                    elif t == "conversation.item.input_audio_transcription.failed":
                        open_items.discard(e.get("item_id"))
                    elif t == "error":
                        raise RuntimeError(json.dumps(e, ensure_ascii=False)[:200])
            finally:
                if task:
                    task.cancel()
                try:
                    await ws.send(json.dumps({"type": "session.close"}))
                except Exception:
                    pass
        return "".join(texts).strip()

    for attempt in range(3):
        try:
            return asyncio.run(run())
        except websockets.exceptions.InvalidStatus as e:
            code = e.response.status_code
            if code in (401, 403):
                sys.exit(f"The key was refused (HTTP {code}): check SEEDUPLEX_API_KEY. Nothing more was sent.")
            if attempt == 2:
                raise RuntimeError(f"HTTP {code}") from None
        except (OSError, RuntimeError, websockets.exceptions.ConnectionClosed) as e:   # RuntimeError: an error event
            if attempt == 2:
                raise RuntimeError(f"{type(e).__name__}: {e}") from None
        time.sleep(3)


def transcribe(x, sr, model, prompt, key):
    if model == "doubao":
        return transcribe_doubao(x, sr, key, HOTWORDS)
    body = {"contents": [{"role": "user", "parts": [
        {"text": prompt},
        {"inline_data": {"mime_type": "audio/wav", "data": base64.b64encode(wav_bytes(x, sr)).decode()}}]}],
        "generationConfig": {"temperature": 0}}
    req = urllib.request.Request(f"{BASE}/models/{model}:generateContent", json.dumps(body).encode(),
                                 {"Content-Type": "application/json", "x-goog-api-key": key})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                j = json.load(r)
            parts = j.get("candidates", [{}])[0].get("content", {}).get("parts", [])
            return "".join(p.get("text", "") for p in parts if not p.get("thought")).strip()
        except urllib.error.HTTPError as e:
            if e.code in (429, 500, 503) and attempt < 3:
                time.sleep(5 * (attempt + 1))
                continue
            msg = e.read()[:300].decode("utf-8", "replace")
            if e.code in (400, 401, 403) and ("API key" in msg or "PERMISSION" in msg):
                sys.exit(f"The key was refused (HTTP {e.code}): check GEMINI_API_KEY. Nothing more was sent.")
            raise RuntimeError(f"HTTP {e.code}: {msg[:200]}") from None


# --- analysis and processing (numpy only: STFT, sqrt-Hann, 50 % overlap) ---

WIN = np.sqrt(np.hanning(N + 1)[:N])


def stft(x):
    x = np.concatenate([np.zeros(N), x, np.zeros(N)])
    n = (len(x) - N) // HOP + 1
    return np.fft.rfft(np.stack([x[i * HOP:i * HOP + N] * WIN for i in range(n)]), axis=1)


def istft(S, length):
    fr = np.fft.irfft(S, N, axis=1) * WIN
    y = np.zeros((len(S) - 1) * HOP + N)
    for i, f in enumerate(fr):
        y[i * HOP:i * HOP + N] += f
    return y[N:N + length]


def frame_db(x, n=320):
    k = len(x) // n
    return 10 * np.log10((x[:k * n].reshape(k, n) ** 2).mean(1) + 1e-20)


def speech_level(x):
    return np.percentile(frame_db(x), 95)


def speech_spectrum(x):
    """Mean power spectrum of the loudest 30 % of frames (speech)."""
    P = np.abs(stft(x)) ** 2
    e = P.sum(1)
    return P[e >= np.percentile(e, 70)].mean(0)


def hpf_gain(sr, hz=100.0):
    f = np.fft.rfftfreq(N, 1 / sr)
    return 1 / np.sqrt(1 + (hz / np.maximum(f, 1)) ** 4)   # 2nd-order Butterworth magnitude


def smooth(v, k=9):
    return np.convolve(np.pad(v, k // 2, mode="edge"), np.ones(k) / k, "valid")


def eq_curve(ref_spec, test_spec, sr):
    f = np.fft.rfftfreq(N, 1 / sr)
    d = smooth(10 * np.log10(ref_spec + 1e-20)) - smooth(10 * np.log10(test_spec + 1e-20))
    band = (f >= 1000) & (f < 2000)
    d -= d[band].mean()                                   # shape only: level is done separately
    d[f < 150] = d[np.argmax(f >= 150)]                   # don't copy REF's rumble
    d = np.clip(d, -15, 15)
    return 10 ** (d / 20) * hpf_gain(sr)


def denoise_gate(x, noise_psd, over=2.0, floor_db=-25, gate_db=8):
    """
    Spectral subtraction against noise_psd (a median power spectrum), then frames whose input energy is within
    gate_db of the noise's go silent.
    """
    noise_psd = noise_psd / 0.69   # a median of |X|^2 is ~0.69 of its mean
    S = stft(x)
    P = np.abs(S) ** 2
    g = np.maximum(1 - over * noise_psd / (P + 1e-20), 10 ** (floor_db / 10))
    g = np.sqrt(g)
    g = np.apply_along_axis(lambda c: np.convolve(c, [0.25, 0.5, 0.25], "same"), 0, g)   # less musical noise
    e = 10 * np.log10(P.sum(1) + 1e-20)
    open_ = e > 10 * np.log10(noise_psd.sum()) + gate_db
    S = S * g
    # hold the gate open 60 ms after speech, open it 20 ms early
    k = np.convolve(open_.astype(float), np.ones(5), "same") > 0
    S[~k] = 0
    return istft(S, len(x))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("ref_dir")
    ap.add_argument("test_dir")
    ap.add_argument("out_dir")
    ap.add_argument("--model", default="gemini-3.5-flash-lite",
                    help="a Gemini model, or 'doubao' (Seeduplex realtime ASR, key from SEEDUPLEX_API_KEY)")
    ap.add_argument("--speed", type=float, default=1.0, help="Doubao: send the take this many times real time")
    ap.add_argument("--twopass", action="store_true", help="Doubao: enable_asr_twopass")
    ap.add_argument("--gain", type=float, default=0.0, help="Doubao: dB of gain before sending (clipped)")
    ap.add_argument("--lead", type=float, default=0.5, help="Doubao: seconds of silence before each take")
    ap.add_argument("--hotwords", default="", help="comma-separated words for Doubao's ASR context")
    ap.add_argument("--no-hint", action="store_true")
    ap.add_argument("--no-asr", action="store_true", help="only process and save the audio")
    ap.add_argument("--repeat", type=int, default=1, help="ASR runs per take (the model varies run to run)")
    ap.add_argument("--only", default="", help="comma-separated variants to run, e.g. 'REF raw,TEST trim'")
    ap.add_argument("--tag", default="", help="suffix for results file name")
    a = ap.parse_args()

    def sets(d):
        scored, other = [], []
        for p in sorted(glob.glob(os.path.join(d, "*.wav"))):
            r = p[:-4] + ".ref.txt"
            (scored if os.path.exists(r) else other).append(
                (p, open(r, encoding="utf-8").read().strip() if os.path.exists(r) else None))
        return scored, other

    ref_s, _ = sets(a.ref_dir)
    test_s, test_o = sets(a.test_dir)
    by_ref = {normalize(t): (p, t) for p, t in ref_s}
    pairs = [(by_ref[normalize(t)], (p, t)) for p, t in test_s if normalize(t) in by_ref]
    if not pairs:
        sys.exit("no sentence is in both sets")
    sr = load(pairs[0][0][0])[0]

    # REF's level and spectrum over all its sentences; TEST's spectrum and noise (from its silent clip if any)
    ref_x = [load(r[0])[1] for r, _ in pairs]
    trim = int(0.25 * sr)
    test_x = [load(t[0])[1][:-trim] for _, t in pairs]
    ref_level = np.median([speech_level(x) for x in ref_x])
    ref_spec = np.mean([speech_spectrum(x) for x in ref_x], 0)
    test_spec = np.mean([speech_spectrum(x) for x in test_x], 0)
    eq = eq_curve(ref_spec, test_spec, sr)
    quiet = [load(p)[1][:-trim] for p, _ in test_o if speech_level(load(p)[1][:-trim]) < -55]
    if quiet:
        noise_psd = np.mean([np.median(np.abs(stft(q)) ** 2, 0) for q in quiet], 0)
    else:   # the quietest 20 % of the sentences' own frames
        P = np.concatenate([np.abs(stft(x)) ** 2 for x in test_x])
        e = P.sum(1)
        noise_psd = np.median(P[e <= np.percentile(e, 20)], 0)

    def gain_to_ref(x):
        return x * 10 ** ((ref_level - speech_level(x)) / 20)

    def with_eq(x):
        return istft(stft(x) * eq, len(x))

    variants = {
        "REF raw": lambda x, ref: ref,
        "REF hpf": lambda x, ref: istft(stft(ref) * hpf_gain(sr), len(ref)),
        "TEST raw": lambda x, ref: x,
        "TEST trim": lambda x, ref: x[:-trim],
        "TEST level": lambda x, ref: gain_to_ref(x[:-trim]),
        "TEST eq": lambda x, ref: gain_to_ref(with_eq(x[:-trim])),
        "TEST clean": lambda x, ref: gain_to_ref(denoise_gate(with_eq(x[:-trim]), noise_psd * np.abs(eq) ** 2)),
    }
    if a.only:
        keep = [v.strip() for v in a.only.split(",")]
        variants = {k: v for k, v in variants.items() if k in keep}
    os.makedirs(os.path.join(a.out_dir, "audio"), exist_ok=True)
    f = np.fft.rfftfreq(N, 1 / sr)
    eq_db = 20 * np.log10(np.abs(eq) + 1e-12)
    eq_txt = "  ".join(f"{int(lo)}-{int(hi)}:{eq_db[(f >= lo) & (f < hi)].mean():+.1f}"
                       for lo, hi in [(50, 150), (150, 300), (300, 600), (600, 1000), (1000, 2000), (2000, 3000),
                                      (3000, 4000), (4000, 5500), (5500, 7000), (7000, 8000)])
    print(f"REF speech level {ref_level:.1f} dBFS; EQ applied to TEST (dB): {eq_txt}")
    global LEAD_S, GAIN_DB, TWOPASS, SPEED
    LEAD_S, GAIN_DB, TWOPASS, SPEED = a.lead, a.gain, a.twopass, a.speed
    HOTWORDS[:] = [w.strip() for w in a.hotwords.split(",") if w.strip()]
    key = None if a.no_asr else doubao_key() if a.model == "doubao" else api_key()
    prompt = PROMPT if a.no_hint else PROMPT + "\n" + HINT
    rows, results = [], {v: [] for v in variants}
    for (rp, text), (tp, _) in pairs:
        ref = load(rp)[1]
        x = load(tp)[1]
        for v, fn in variants.items():
            y = fn(x, ref)
            name = os.path.basename(rp if v.startswith("REF") else tp)[:-4]
            with open(os.path.join(a.out_dir, "audio", f"{v.replace(' ', '_')}__{name}.wav"), "wb") as fh:
                fh.write(wav_bytes(y, sr))
            if a.no_asr:
                continue
            for run in range(a.repeat):
                try:
                    hyp = transcribe(y, sr, a.model, prompt, key)
                except Exception as e:
                    hyp = f"<error {e}>"
                c, ed, n = cer(text, hyp)
                lc, led, _ = cer(text, lenient(hyp))
                results[v].append((run, ed, led, n))
                rows.append({"variant": v, "file": name, "run": run + 1, "ref": text, "hyp": hyp,
                             "cer": round(c, 4), "cer_lenient": round(lc, 4),
                             "level_dbfs": round(float(speech_level(y)), 1)})
                print(f"{v:11s} {lc * 100:5.1f}% ({c * 100:5.1f}%)  {hyp}", flush=True)
    if a.no_asr:
        return
    with open(os.path.join(a.out_dir, f"results{a.tag}.json"), "w", encoding="utf-8") as fh:
        json.dump({"model": a.model, "hint": not a.no_hint, "repeat": a.repeat, "ref_dir": a.ref_dir,
                   "test_dir": a.test_dir, "eq_db": eq_txt, "rows": rows}, fh, ensure_ascii=False, indent=1)
    print(f"\nmodel {a.model}, hint {'off' if a.no_hint else 'on'}, {len(pairs)} sentences x {a.repeat} runs")
    print("  variant      lenient CER (numbers, traditional folded) | strict CER | each run (lenient)")
    for v, r in results.items():
        n = sum(x[3] for x in r)
        led, ed = sum(x[2] for x in r), sum(x[1] for x in r)
        per = []
        for run in range(a.repeat):
            rr = [x for x in r if x[0] == run]
            per.append(sum(x[2] for x in rr) / max(sum(x[3] for x in rr), 1))
        print(f"  {v:11s}  {led / max(n, 1) * 100:5.1f}%  | {ed / max(n, 1) * 100:5.1f}% | "
              + " ".join(f"{p * 100:.0f}%" for p in per))


if __name__ == "__main__":
    main()
