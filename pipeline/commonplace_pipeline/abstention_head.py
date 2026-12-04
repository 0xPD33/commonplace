"""Train the 16-weight CPU entity-coverage + rerank abstention head (`core/commonplace-core/src/abstention_head.json`).

Uses `data/work/heads/answerability.jsonl` (382 training rows, 93 `none`; locked test split held out).
Features (16):
  0..5 : rerank_top[0], rerank_top[1], top0-top1, top0-top4, mean(top5), std(top5)
  6    : has_entities (n_entities > 0)
  7..10: intent one-hot [lookup, explain, compare, calc]
  11..15: deterministic subject-coverage features (non-initial cap coverage, all non-initial caps hit,
          longest alphabetic token hit, len>=5 token coverage, 4-digit year hit).

Pure Python (stdlib only).
"""

from __future__ import annotations

import argparse
import json
import math
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN_REPO = Path("/home/paddy/dev/mobile/android/llm-wiki")
INTENTS = ["lookup", "explain", "compare", "calc"]
TOKEN_RE = re.compile(r"[A-Za-z0-9]+")
YEAR_RE = re.compile(r"\b(?:1[89]\d\d|20\d\d)\b")


def coverage_feats(query: str, ev_text: str) -> list[float]:
    ev_low = ev_text.lower()
    raw_words = re.findall(r"[A-Za-z][A-Za-z0-9'-]*", query)
    non_init_caps = [w for w in raw_words[1:] if any(c.isupper() for c in w) and len(w) >= 3]
    if non_init_caps:
        hits = [1.0 if w.lower() in ev_low else 0.0 for w in non_init_caps]
        cap_cov = sum(hits) / len(hits)
        cap_all = 1.0 if min(hits) > 0.5 else 0.0
    else:
        cap_cov, cap_all = 1.0, 1.0

    alpha = [w for w in TOKEN_RE.findall(query) if w.isalpha()]
    longest = max(alpha, key=len) if alpha else ""
    long_hit = 1.0 if (not longest or longest.lower() in ev_low) else 0.0

    longs = [w.lower() for w in alpha if len(w) >= 5]
    tok_cov = sum(1.0 for w in longs if w in ev_low) / len(longs) if longs else 1.0

    years = YEAR_RE.findall(query)
    year_hit = sum(1.0 for y in years if y in ev_low) / len(years) if years else 1.0
    return [cap_cov, cap_all, long_hit, tok_cov, year_hit]


def extract_feats(r: dict) -> list[float]:
    t = (list(r.get("rerank_top") or []) + [-12.0] * 5)[:5]
    mean_t = sum(t) / 5.0
    std_t = math.sqrt(sum((x - mean_t) ** 2 for x in t) / 5.0)
    ev = r.get("evidence") or {}
    ev_text = " ".join(f"{s.get('title', '')} {s.get('text', '')}" for s in ev.get("sources", []))
    f = [t[0], t[1], t[0] - t[1], t[0] - t[4], mean_t, std_t, 1.0 if r.get("n_entities", 0) > 0 else 0.0]
    f += [1.0 if r.get("intent") == i else 0.0 for i in INTENTS]
    f += coverage_feats(r["query"], ev_text)
    return f


def fit_logreg(X: list[list[float]], y: list[float], l2: float = 0.05, steps: int = 600, lr: float = 0.2):
    n, d = len(X), len(X[0])
    mu = [sum(X[i][j] for i in range(n)) / n for j in range(d)]
    sd = [math.sqrt(sum((X[i][j] - mu[j]) ** 2 for i in range(n)) / n) + 1e-6 for j in range(d)]
    Xn = [[(X[i][j] - mu[j]) / sd[j] for j in range(d)] for i in range(n)]
    w, b = [0.0] * d, 0.0
    for _ in range(steps):
        gw, gb = [l2 * wj for wj in w], 0.0
        for i in range(n):
            z = max(-30.0, min(30.0, sum(Xn[i][j] * w[j] for j in range(d)) + b))
            err = (1.0 / (1.0 + math.exp(-z))) - y[i]
            gb += err / n
            for j in range(d):
                gw[j] += err * Xn[i][j] / n
        for j in range(d):
            w[j] -= lr * gw[j]
        b -= lr * gb
    return mu, sd, w, b


def predict(X: list[list[float]], model) -> list[float]:
    mu, sd, w, b = model
    out = []
    for row in X:
        z = max(-30.0, min(30.0, sum(((row[j] - mu[j]) / sd[j]) * w[j] for j in range(len(w))) + b))
        out.append(1.0 / (1.0 + math.exp(-z)))
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data", type=Path, default=MAIN_REPO / "data/work/heads/answerability.jsonl")
    ap.add_argument("--threshold", type=float, default=0.92)
    ap.add_argument("--write", action="store_true")
    ap.add_argument("--out", type=Path, default=ROOT / "core/commonplace-core/src/abstention_head.json")
    a = ap.parse_args()

    rows = [json.loads(l) for l in a.data.read_text().splitlines() if l.strip()]
    train = [r for r in rows if r["set"] != "test"]
    test = [r for r in rows if r["set"] == "test"]
    Xtr = [extract_feats(r) for r in train]
    ytr = [1.0 if r["sufficiency"] == "none" else 0.0 for r in train]
    Xte = [extract_feats(r) for r in test]
    yte = [1.0 if r["sufficiency"] == "none" else 0.0 for r in test]

    cv_s = [0.0] * len(train)
    for f in range(5):
        tr_i = [i for i in range(len(train)) if i % 5 != f]
        va_i = [i for i in range(len(train)) if i % 5 == f]
        m = fit_logreg([Xtr[i] for i in tr_i], [ytr[i] for i in tr_i])
        for idx, p in zip(va_i, predict([Xtr[i] for i in va_i], m)):
            cv_s[idx] = p
    sel = [i for i, s in enumerate(cv_s) if s >= a.threshold]
    tp = sum(int(ytr[i]) for i in sel)
    model = fit_logreg(Xtr, ytr)
    te_s = predict(Xte, model)
    te_sel = [i for i, s in enumerate(te_s) if s >= a.threshold]
    te_tp = sum(int(yte[i]) for i in te_sel)
    print(f"th={a.threshold:.2f} | 5f-CV: {tp}/{len(sel)} prec={tp/max(len(sel),1):.2f} | locked test: {te_tp}/{len(te_sel)}")

    if a.write:
        mu, sd, w, b = model
        doc = {
            "threshold": a.threshold,
            "intents": INTENTS,
            "mu": [round(x, 6) for x in mu],
            "sd": [round(x, 6) for x in sd],
            "w": [round(x, 6) for x in w],
            "b": round(b, 6),
        }
        a.out.write_text(json.dumps(doc, indent=2) + "\n")
        print(f"Wrote {a.out}")


if __name__ == "__main__":
    main()
