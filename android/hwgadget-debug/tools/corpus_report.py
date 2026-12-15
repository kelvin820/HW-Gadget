"""
The recording tab's corpus on the PC: every scene's takes (files/corpus/<scene>/<id>.wav + .ref.txt, pulled with
adb exec-out run-as com.hwgadget.debug tar c files/corpus > corpus.tar) through the acoustics and the ASR models.

    python -I -X utf8 corpus_report.py CORPUS_DIR OUT_DIR [--models gemini-3.8-flash,doubao] [--repeat 2]
           [--scenes a,b] [--no-asr]

Writes OUT_DIR/acoustics.json and OUT_DIR/asr_<model>.json (every take, run, transcript and CER), and prints the
tables. Doubao runs with two-pass ASR at real-time pace; Gemini with the app's prompt and whisper hint.
Keys as in asr_compare.py (GEMINI_API_KEY, SEEDUPLEX_API_KEY); never printed.
"""
import argparse
import glob
import json
import os
import sys
from concurrent.futures import ThreadPoolExecutor

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import asr_compare as ac  # noqa: E402


def takes(scene_dir):
    out = []
    for w in sorted(glob.glob(os.path.join(scene_dir, "*.wav"))):
        tid = os.path.splitext(os.path.basename(w))[0]
        ref = os.path.join(scene_dir, tid + ".ref.txt")
        out.append((tid, w, open(ref, encoding="utf-8").read().strip() if os.path.exists(ref) else ""))
    return out


def band_db(spec, sr, lo, hi):
    f = np.fft.rfftfreq(ac.N, 1 / sr)
    return 10 * np.log10(spec[(f >= lo) & (f < hi)].mean() + 1e-20)


def acoustics(scene_dir):
    """Speech level, the floor (the bg clip: no speech), their gap, and where the speech's energy sits."""
    lv, specs, sr0 = [], [], 16000
    floor = None
    for tid, w, ref in takes(scene_dir):
        sr, x = ac.load(w)
        sr0 = sr
        if not ref:
            floor = float(np.median(ac.frame_db(x)))   # the scene's floor: silence or the noise alone
            continue
        lv.append(ac.speech_level(x))
        specs.append(ac.speech_spectrum(x))
    spec = np.mean(specs, 0)
    mid = band_db(spec, sr0, 1000, 2000)
    lvl = float(np.median(lv))
    return {
        "speech_db": lvl,
        "floor_db": floor,
        "speech_over_floor_db": None if floor is None else lvl - floor,
        "low_vs_mid_db": band_db(spec, sr0, 50, 150) - mid,
        "sibilant_vs_mid_db": band_db(spec, sr0, 4000, 5500) - mid,
        "top_vs_mid_db": band_db(spec, sr0, 7000, 8000) - mid,
        "spectrum_db": (10 * np.log10(spec + 1e-20)).tolist(),
        "rate": sr0,
    }


NO_HINT = False


def run_asr(scene_dirs, model, repeat, out):
    key = ac.doubao_key() if model == "doubao" else ac.api_key()
    if model == "doubao":
        ac.TWOPASS = True
    prompt = ac.PROMPT if NO_HINT else ac.PROMPT + "\n" + ac.HINT   # no whisper hint for voiced (converted) speech
    jobs = [(s, tid, w, ref, r) for s, d in scene_dirs.items() for tid, w, ref in takes(d) if ref
            for r in range(repeat)]

    def one(job):
        s, tid, w, ref, r = job
        sr, x = ac.load(w)
        try:
            hyp = ac.transcribe(x, sr, model, prompt, key)
            err = None
        except Exception as e:   # one take failing doesn't stop the rest
            hyp, err = "", str(e)[:200]
        _, e_l, n_l = ac.cer(ac.lenient(ref), ac.lenient(hyp))
        _, e_s, n_s = ac.cer(ref, hyp)
        print(f"{model} {s} {tid} run{r + 1}: {e_l}/{n_l}  {hyp}", flush=True)
        return {"scene": s, "id": tid, "run": r + 1, "ref": ref, "hyp": hyp, "error": err,
                "edits": e_l, "chars": n_l, "edits_strict": e_s, "chars_strict": n_s}

    with ThreadPoolExecutor(3 if model == "doubao" else 4) as pool:
        rows = list(pool.map(one, jobs))
    json.dump(rows, open(os.path.join(out, f"asr_{model}.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("corpus")
    ap.add_argument("out")
    ap.add_argument("--models", default="gemini-3.8-flash,doubao")
    ap.add_argument("--repeat", type=int, default=2)
    ap.add_argument("--scenes", default="")
    ap.add_argument("--no-asr", action="store_true")
    ap.add_argument("--no-hint", action="store_true", help="leave the whisper hint out of the ASR prompt")
    a = ap.parse_args()
    global NO_HINT
    NO_HINT = a.no_hint
    os.makedirs(a.out, exist_ok=True)
    scenes = {os.path.basename(d): d for d in sorted(glob.glob(os.path.join(a.corpus, "*"))) if os.path.isdir(d)}
    if a.scenes:
        scenes = {k: v for k, v in scenes.items() if k in a.scenes.split(",")}

    ac_all = {}
    for s, d in scenes.items():
        try:
            ac_all[s] = acoustics(d)
        except Exception as e:   # e.g. synthesized sets with no bg clip at another rate: CER still runs
            print("acoustics skipped for", s, type(e).__name__, e)
    json.dump(ac_all, open(os.path.join(a.out, "acoustics.json"), "w"), indent=1)
    print("scene                speech  floor  gap   <150Hz  4-5.5k  7-8k   (dB; bands vs 1-2 kHz)")
    for s, v in ac_all.items():
        fl = "  -  " if v["floor_db"] is None else f"{v['floor_db']:6.1f}"
        gap = "  -  " if v["speech_over_floor_db"] is None else f"{v['speech_over_floor_db']:5.1f}"
        print(f"{s:20s} {v['speech_db']:6.1f} {fl} {gap} {v['low_vs_mid_db']:7.1f} {v['sibilant_vs_mid_db']:7.1f}"
              f" {v['top_vs_mid_db']:6.1f}")
    if a.no_asr:
        return
    for m in [m for m in a.models.split(",") if m]:
        rows = run_asr(scenes, m, 1 if m == "doubao" else a.repeat, a.out)
        print(f"\n{m}: lenient CER (strict)")
        for s in scenes:
            r = [x for x in rows if x["scene"] == s]
            e, n = sum(x["edits"] for x in r), sum(x["chars"] for x in r)
            es, ns = sum(x["edits_strict"] for x in r), sum(x["chars_strict"] for x in r)
            fails = sum(1 for x in r if x["error"])
            print(f"  {s:20s} {100 * e / n:5.1f} %  ({100 * es / ns:5.1f} %)" + (f"  {fails} failed" if fails else ""))


if __name__ == "__main__":
    main()
