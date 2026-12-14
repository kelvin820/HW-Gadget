"""
Runs corpus takes through the box's own capture processing (1.43C debug image, CONFIG_MUSE_BLE_DEBUG_AFE) over the
USB serial console, so every noise suppressor variant is made from the same recording.

    python -I afe_replay.py --port COM5 CORPUS_DIR OUT_DIR [--scenes a,b] [--variants webrtc,nsnet100,...]

CORPUS_DIR holds scene folders (<scene>/<id>.wav, 16 kHz mono s16, + .ref.txt), as corpus_report.py reads them.
OUT_DIR gets <scene>__<variant>/ with the processed takes and their .ref.txt, the same layout, so
    corpus_report.py OUT_DIR REPORT_DIR
scores all variants at once. "raw" is the take itself (copied).

Variants: raw, off (the box's passthrough: a check), webrtc, nsnet<mix> (e.g. nsnet100, nsnet60, nsnet30),
webrtc<mix>. The box protocol is in esp32/components/muse/muse_afe.h (Serial replay). The port opens with DTR and
RTS low: no reset.
"""
import argparse
import array
import base64
import glob
import os
import re
import shutil
import sys
import time
import wave

import serial

CHUNK = 320
DEFAULT_VARIANTS = "raw,webrtc,nsnet100,nsnet60,nsnet30"


def parse_variant(v):
    if v in ("raw", "off"):
        return v, 100
    m = re.fullmatch(r"(webrtc|nsnet)(\d+)?", v)
    if not m:
        raise SystemExit(f"unknown variant {v}")
    return m.group(1), int(m.group(2) or 100)


class Box:
    def __init__(self, port):
        self.s = serial.Serial()
        self.s.port = port
        self.s.baudrate = 115200
        self.s.timeout = 0.2
        self.s.dtr = False
        self.s.rts = False
        self.s.open()
        time.sleep(0.2)
        self.s.reset_input_buffer()

    def ask(self, line, want, timeout=15.0):
        """Sends '>line' and returns the first '@afe.rp ...' answer (other console output is skipped)."""
        self.s.write(b">" + line.encode() + b"\n")
        self.s.flush()
        end = time.time() + timeout
        buf = b""
        while time.time() < end:
            buf += self.s.readline()
            if not buf.endswith(b"\n"):
                continue
            text = buf.decode("utf-8", "replace").strip()
            buf = b""
            if text.startswith("@afe.rp err"):
                raise RuntimeError(text)
            if text.startswith("@afe.rp " + want):
                return text[len("@afe.rp " + want):].strip()
        raise TimeoutError(f"no '@afe.rp {want}' answer to {line[:40]}")

    def process(self, samples, engine, mix):
        ready = self.ask(f"afe.rp begin {engine} {mix}", "ready")
        lag = int(re.search(r"lag=(\d+)", ready).group(1))
        x = array.array("h", samples) + array.array("h", [0] * lag)
        out = array.array("h")
        try:
            for i in range(0, len(x), CHUNK):
                part = x[i:i + CHUNK]
                o = self.ask("afe.rp d " + base64.b64encode(part.tobytes()).decode(), "o")
                y = array.array("h")
                y.frombytes(base64.b64decode(o))
                if len(y) != len(part):
                    raise RuntimeError(f"box returned {len(y)} samples for {len(part)}")
                out.extend(y)
        finally:
            done = self.ask("afe.rp end", "done")
        under = int(re.search(r"under=(\d+)", done).group(1))
        return out[lag:lag + len(samples)], lag, under, ready


def read_wav(path):
    with wave.open(path) as w:
        if w.getframerate() != 16000 or w.getnchannels() != 1 or w.getsampwidth() != 2:
            raise SystemExit(f"{path}: need 16 kHz mono 16-bit")
        a = array.array("h")
        a.frombytes(w.readframes(w.getnframes()))
        return a


def write_wav(path, a):
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(a.tobytes())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("corpus")
    ap.add_argument("out")
    ap.add_argument("--port", default="COM5")
    ap.add_argument("--scenes", default="")
    ap.add_argument("--variants", default=DEFAULT_VARIANTS)
    ap.add_argument("--ids", default="", help="only these take ids (e.g. s01,s07,bg)")
    a = ap.parse_args()
    scenes = [s for s in a.scenes.split(",") if s] or sorted(
        d for d in os.listdir(a.corpus) if os.path.isdir(os.path.join(a.corpus, d)) and "__" not in d)
    variants = [v for v in a.variants.split(",") if v]
    ids = set(i for i in a.ids.split(",") if i)
    box = None
    for scene in scenes:
        wavs = sorted(glob.glob(os.path.join(a.corpus, scene, "*.wav")))
        if ids:
            wavs = [w for w in wavs if os.path.splitext(os.path.basename(w))[0] in ids]
        for v in variants:
            engine, mix = parse_variant(v)
            od = os.path.join(a.out, f"{scene}__{v}")
            os.makedirs(od, exist_ok=True)
            t0, secs = time.time(), 0.0
            for w in wavs:
                tid = os.path.splitext(os.path.basename(w))[0]
                ref = os.path.join(a.corpus, scene, tid + ".ref.txt")
                if os.path.exists(ref):
                    shutil.copy(ref, os.path.join(od, tid + ".ref.txt"))
                dst = os.path.join(od, tid + ".wav")
                if engine == "raw":
                    shutil.copy(w, dst)
                    continue
                if os.path.exists(dst):
                    continue   # resumable
                x = read_wav(w)
                if box is None:
                    box = Box(a.port)
                for attempt in range(3):   # a line now and then goes missing on the USB console: redo the take
                    try:
                        y, lag, under, ready = box.process(x, engine, mix)
                        break
                    except (TimeoutError, RuntimeError) as e:
                        print(f"  {scene} {v} {tid}: {e}; again", file=sys.stderr)
                        box.s.reset_input_buffer()
                        time.sleep(1)
                else:
                    raise SystemExit(f"{scene} {v} {tid}: failed three times")
                write_wav(dst, y)
                secs += len(x) / 16000
                if under:
                    print(f"  {scene} {v} {tid}: under={under} (output gaps!)", file=sys.stderr)
            if engine != "raw":
                print(f"{scene}__{v}: {len(wavs)} takes, {secs:.0f} s audio in {time.time() - t0:.0f} s", flush=True)


if __name__ == "__main__":
    main()
