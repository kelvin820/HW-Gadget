"""
Tables from corpus_report.py's asr_<model>.json files: CER per scene x variant (lenient), the takes that failed,
and per-sentence CER of the raw takes. Scene dirs are named <scene>__<variant>.

    python -I -X utf8 corpus_summary.py REPORT_DIR [--retry]

--retry: transcribes the takes whose request failed (an error, not an empty answer) again, once, and updates the
json in place, so a network hiccup isn't counted as the model getting every character wrong.
"""
import glob
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import asr_compare as ac  # noqa: E402


def load(report):
    out = {}
    for f in glob.glob(os.path.join(report, "**", "asr_*.json"), recursive=True):
        m = os.path.basename(f)[4:-5]
        out.setdefault(m, []).append((f, json.load(open(f, encoding="utf-8"))))
    return out


def retry(report, corpus):
    for m, files in load(report).items():
        key = ac.doubao_key() if m == "doubao" else ac.api_key()
        if m == "doubao":
            ac.TWOPASS = True
        for f, rows in files:
            changed = False
            for r in rows:
                if not r["error"]:   # an empty answer is the model hearing nothing: a result, not a failure
                    continue
                sr, x = ac.load(os.path.join(corpus, r["scene"], r["id"] + ".wav"))
                try:
                    hyp = ac.transcribe(x, sr, m, ac.PROMPT + "\n" + ac.HINT, key)
                except Exception as e:
                    print("still failing:", m, r["scene"], r["id"], str(e)[:80])
                    continue
                _, r["edits"], r["chars"] = ac.cer(ac.lenient(r["ref"]), ac.lenient(hyp))
                _, r["edits_strict"], r["chars_strict"] = ac.cer(r["ref"], hyp)
                r["hyp"], r["error"], r["retried"] = hyp, None, True
                changed = True
                print("retried:", m, r["scene"], r["id"], r["edits"], "/", r["chars"], hyp)
            if changed:
                json.dump(rows, open(f, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


def main():
    report = sys.argv[1]
    if "--retry" in sys.argv:
        root = os.path.abspath(report)   # the corpus folder above the report holds variants/
        while not glob.glob(os.path.join(root, "variants", "*", "*.wav")) and os.path.dirname(root) != root:
            root = os.path.dirname(root)
        retry(report, os.path.join(root, "variants"))
    for m, files in load(report).items():
        rows = [r for _, rs in files for r in rs]
        cells = {}
        for r in rows:
            sc, var = r["scene"].split("__")
            c = cells.setdefault((var, sc), [0, 0, 0])
            c[0] += r["edits"]
            c[1] += r["chars"]
            c[2] += 1 if (r["error"] or not r["hyp"].strip()) else 0
        scenes = sorted({k[1] for k in cells})
        vars_ = sorted({k[0] for k in cells}, key=lambda v: (v != "raw", v))
        print(f"\n## {m}: lenient CER %  (empty or failed answers in brackets)")
        print("| variant | " + " | ".join(scenes) + " |")
        print("|---|" + "---|" * len(scenes))
        for v in vars_:
            line = []
            for s in scenes:
                c = cells.get((v, s))
                line.append("" if not c else f"{100 * c[0] / c[1]:.1f}" + (f" [{c[2]}]" if c[2] else ""))
            print(f"| {v} | " + " | ".join(line) + " |")
        raw = [r for r in rows if r["scene"].endswith("__raw")]
        if raw:
            print(f"\n### {m}, raw, per sentence (edits / characters, all runs)")
            ids = sorted({r["id"] for r in raw})
            rs = sorted({r["scene"] for r in raw})
            print("| id | " + " | ".join(s.replace("__raw", "") for s in rs) + " | sentence |")
            print("|---|" + "---|" * len(rs) + "---|")
            for i in ids:
                cols, ref = [], ""
                for s in rs:
                    x = [r for r in raw if r["scene"] == s and r["id"] == i]
                    ref = x[0]["ref"] if x else ref
                    cols.append(f"{sum(r['edits'] for r in x)}/{sum(r['chars'] for r in x)}" if x else "")
                print(f"| {i} | " + " | ".join(cols) + f" | {ref} |")


if __name__ == "__main__":
    main()
