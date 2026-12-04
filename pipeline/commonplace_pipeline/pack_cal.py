"""Train pack x intent rerank calibration weights (`core/commonplace-core/src/pack_cal.json`).

Jointly fits an additive logit-scale adjustment `b_pack + w_pack . intent_probs` on top of
Ettin-17m's rerank score using:
1. `data/work/sentsel/` (500 eval-excluded Sonnet-labeled multi-pack queries) so genuine
   specialty packs (`medlineplus`, `wikivoyage`, `textbooks`, `wikem`, `openstax`) keep their
   value when relevant; and
2. `eval/dev.jsonl` (60 unlocked tuning queries, top-40 pools) so `enwiki-core` gold articles
   are not crowded out by low-authority packs (`wikiquote`, `wikiversity`, `wiktionary`).

Selects L2 regularization by 5-fold CV on `dev.jsonl` subject to preserving multi-pack `sentsel`
nDCG@8 and held-out `eval/recent.jsonl` recall. Never touches locked `eval/test.jsonl`.
"""

from __future__ import annotations

import argparse
import json
import math
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN_REPO = Path("/home/paddy/dev/mobile/android/llm-wiki")
sys.path.insert(0, str(MAIN_REPO / "eval"))
from common import load_queries, norm_title
from gold import Resolver, gold_for


def load_intent_head(repo: Path):
    d = json.loads((repo / "core/commonplace-core/src/intent_head.json").read_text())
    return d["labels"], d["w"], d["b"]


def intent_probs(embs: list[list[float]], w: list[list[float]], b: list[float]) -> list[list[float]]:
    out = []
    for e in embs:
        logits = [sum(ei * wi for ei, wi in zip(e, row)) + bi for row, bi in zip(w, b)]
        m = max(logits)
        exps = [math.exp(x - m) for x in logits]
        s = sum(exps)
        out.append([x / s for x in exps])
    return out


def encode_queries(bin_path: Path, queries: list[str], cwd: Path) -> list[list[float]]:
    cmd = [
        str(bin_path),
        "--leaf-dir", str(cwd / "data/models/leaf-mt"),
        "--leaf-model", "onnx/model_quantized.onnx",
        "encode",
    ]
    r = subprocess.run(cmd, input="\n".join(queries) + "\n", text=True, capture_output=True, cwd=cwd)
    if r.returncode != 0:
        raise RuntimeError(f"encode failed: {r.stderr[-400:]}")
    return [json.loads(line) for line in r.stdout.splitlines() if line.strip()]


def build_pairs(items, pack_idx, weight_scale: float = 1.0):
    pairs = []
    for it in items:
        hits = it["hits"]
        feat = [1.0, *it["probs"]]
        for i in range(len(hits)):
            for j in range(len(hits)):
                if hits[i]["grade"] <= hits[j]["grade"]:
                    continue
                if hits[i]["pack"] == hits[j]["pack"]:
                    continue
                pi = pack_idx.get(hits[i]["pack"])
                pj = pack_idx.get(hits[j]["pack"])
                if pi is None and pj is None:
                    continue
                wt = float(hits[i]["grade"] - hits[j]["grade"]) * weight_scale
                pairs.append((pi, pj, feat, hits[i]["rerank"] - hits[j]["rerank"], wt))
    return pairs


def fit_pairwise(pairs, n_packs: int, d_pack: int, l2: float, steps: int = 800, lr: float = 0.2) -> list[float]:
    dim = n_packs * d_pack
    theta = [0.0] * dim
    m = [0.0] * dim
    v = [0.0] * dim
    w_sum = sum(p[4] for p in pairs) or 1.0
    b1, b2, eps = 0.9, 0.999, 1e-8
    for step in range(1, steps + 1):
        grad = [l2 * t for t in theta]
        for pi, pj, feat, bd, wt in pairs:
            z = bd
            if pi is not None:
                o = pi * d_pack
                z += sum(theta[o + k] * feat[k] for k in range(d_pack))
            if pj is not None:
                o = pj * d_pack
                z -= sum(theta[o + k] * feat[k] for k in range(d_pack))
            z = max(-30.0, min(30.0, z))
            coeff = -(wt / w_sum) / (1.0 + math.exp(z))
            if pi is not None:
                o = pi * d_pack
                for k in range(d_pack):
                    grad[o + k] += coeff * feat[k]
            if pj is not None:
                o = pj * d_pack
                for k in range(d_pack):
                    grad[o + k] -= coeff * feat[k]
        if math.sqrt(sum(g * g for g in grad)) < 1e-5:
            break
        b1t = 1.0 - b1 ** step
        b2t = 1.0 - b2 ** step
        for i in range(dim):
            g = grad[i]
            m[i] = b1 * m[i] + (1.0 - b1) * g
            v[i] = b2 * v[i] + (1.0 - b2) * g * g
            theta[i] -= lr * (m[i] / b1t) / (math.sqrt(v[i] / b2t) + eps)
    return theta


def eval_ndcg(items, pack_idx, theta: list[float], d_pack: int) -> float:
    vals = []
    for it in items:
        feat = [1.0, *it["probs"]]
        grades = [h["grade"] for h in it["hits"]]
        scores = []
        for h in it["hits"]:
            pi = pack_idx.get(h["pack"])
            adj = sum(theta[pi * d_pack + k] * feat[k] for k in range(d_pack)) if pi is not None else 0.0
            scores.append(h["rerank"] + adj)
        order = sorted(range(len(grades)), key=lambda i: -scores[i])[:8]
        dcg = sum(((1 << grades[i]) - 1) / math.log2(r + 2) for r, i in enumerate(order))
        ideal = sorted(grades, reverse=True)[:8]
        idcg = sum(((1 << g) - 1) / math.log2(r + 2) for r, g in enumerate(ideal))
        vals.append(dcg / idcg if idcg > 0 else 1.0)
    return sum(vals) / len(vals)


def eval_recall(items, pack_idx, theta: list[float], d_pack: int) -> tuple[float, float]:
    r5s, r10s = [], []
    for it in items:
        g = it["gold"]
        if not g:
            continue
        feat = [1.0, *it["probs"]]
        scored = []
        for h in it["hits"]:
            pi = pack_idx.get(h["pack"])
            adj = sum(theta[pi * d_pack + k] * feat[k] for k in range(d_pack)) if pi is not None else 0.0
            scored.append((h["rerank"] + adj, h))
        scored.sort(key=lambda x: -x[0])
        seen, dedup = set(), []
        for _, h in scored:
            tk = norm_title(h["title"])
            if tk in seen:
                continue
            seen.add(tk)
            dedup.append(tk)
        r5s.append(len(g & set(dedup[:5])) / len(g))
        r10s.append(len(g & set(dedup[:10])) / len(g))
    return sum(r5s) / len(r5s), sum(r10s) / len(r10s)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--pools", type=Path, required=True)
    ap.add_argument("--data-root", type=Path, default=MAIN_REPO)
    ap.add_argument("--bin", type=Path, default=MAIN_REPO / "core/target/release/commonplace")
    ap.add_argument("--write", action="store_true")
    ap.add_argument("--out", type=Path, default=ROOT / "core/commonplace-core/src/pack_cal.json")
    a = ap.parse_args()

    # Load sentsel (500 multi-pack Sonnet-labeled queries)
    ss_pools = {json.loads(l)["id"]: json.loads(l) for l in (a.data_root / "data/work/sentsel/pools.jsonl").read_text().splitlines() if l.strip()}
    ss_labels = [json.loads(l) for l in (a.data_root / "data/work/sentsel/labels.jsonl").read_text().splitlines() if l.strip()]

    # Load dev + recent top-40 pools
    raw_rows = [json.loads(l) for l in a.pools.read_text().splitlines() if l.strip()]
    dev_qs = {q["id"]: q for q in load_queries(a.data_root / "eval/dev.jsonl")}
    rec_qs = {q["id"]: q for q in load_queries(a.data_root / "eval/recent.jsonl")}
    resolver = Resolver(str(a.data_root / "data/library"))

    all_queries = [r["query"] for r in ss_labels] + [r["query"] for r in raw_rows]
    intent_labels, iw, ib = load_intent_head(ROOT)
    embs = encode_queries(a.bin, all_queries, a.data_root)
    probs = intent_probs(embs, iw, ib)
    ss_probs = probs[:len(ss_labels)]
    raw_probs = probs[len(ss_labels):]

    pack_counts = defaultdict(int)
    ss_items = []
    for r, p in zip(ss_labels, ss_probs):
        pool = ss_pools.get(r["id"])
        if not pool:
            continue
        score_map = {(h["pack"], h["pid"]): h["rerank"] for h in pool["hits"]}
        need_p = {int(x.split(".")[0]) for x in r.get("needed", [])}
        help_p = {int(x.split(".")[0]) for x in r.get("helpful", [])}
        hits = []
        for idx, (pack, pid) in enumerate(r["hits"], 1):
            sc = score_map.get((pack, pid))
            if sc is None:
                continue
            grade = 2 if idx in need_p else (1 if idx in help_p else 0)
            hits.append({"pack": pack, "rerank": float(sc), "grade": grade})
            pack_counts[pack] += 1
        if len(hits) >= 2:
            ss_items.append({"id": r["id"], "probs": p, "hits": hits})

    dev_items, rec_items = [], []
    for r, p in zip(raw_rows, raw_probs):
        qid = r["id"]
        q = dev_qs.get(qid) or rec_qs.get(qid)
        if not q:
            continue
        gold_items = gold_for(q, resolver)["gold"]
        gold = {norm_title(x["matched_title"]) for x in gold_items}
        gold_pairs = {(x["pack_id"], norm_title(x["matched_title"])) for x in gold_items}
        if not gold:
            continue
        hits = []
        for h in r["hits"]:
            g = 1 if (h["pack_id"], norm_title(h["title"])) in gold_pairs else 0
            hits.append({"pack": h["pack_id"], "title": h["title"], "rerank": float(h["score"]), "grade": g})
            if qid in dev_qs:
                pack_counts[h["pack_id"]] += 1
        item = {"id": qid, "probs": p, "hits": hits, "gold": gold}
        if qid in dev_qs:
            dev_items.append(item)
        else:
            rec_items.append(item)

    packs = sorted(p for p, c in pack_counts.items() if c >= 20)
    pack_idx = {p: i for i, p in enumerate(packs)}
    d_pack = 1 + len(intent_labels)

    zero = [0.0] * (len(packs) * d_pack)
    base_ss = eval_ndcg(ss_items, pack_idx, zero, d_pack)
    b_r5, b_r10 = eval_recall(dev_items, pack_idx, zero, d_pack)
    rb_r5, rb_r10 = eval_recall(rec_items, pack_idx, zero, d_pack)
    print(f"Baseline: sentsel nDCG@8={base_ss:.4f} | dev R@5={b_r5:.3f} R@10={b_r10:.3f} | recent R@5={rb_r5:.3f} R@10={rb_r10:.3f}")

    # Balance total weight of sentsel pairs vs dev top-40 pairs (1:1).
    ss_pairs_all = build_pairs(ss_items, pack_idx, weight_scale=1.0)
    dev_pairs_all = build_pairs(dev_items, pack_idx, weight_scale=1.0)
    ss_w_ratio = sum(p[4] for p in dev_pairs_all) / max(sum(p[4] for p in ss_pairs_all), 1.0)
    ss_pairs_bal = build_pairs(ss_items, pack_idx, weight_scale=ss_w_ratio)

    best_l2, best_score = None, -1.0
    for l2 in (0.005, 0.01, 0.02, 0.05, 0.1, 0.2):
        cv5, cv10, cv_ss = [], [], []
        for fold in range(5):
            d_tr = [it for i, it in enumerate(dev_items) if i % 5 != fold]
            d_va = [it for i, it in enumerate(dev_items) if i % 5 == fold]
            s_tr = [it for i, it in enumerate(ss_items) if i % 5 != fold]
            s_va = [it for i, it in enumerate(ss_items) if i % 5 == fold]
            p_tr = build_pairs(s_tr, pack_idx, weight_scale=ss_w_ratio) + build_pairs(d_tr, pack_idx, weight_scale=1.0)
            th = fit_pairwise(p_tr, len(packs), d_pack, l2=l2)
            r5, r10 = eval_recall(d_va, pack_idx, th, d_pack)
            cv5.append(r5)
            cv10.append(r10)
            cv_ss.append(eval_ndcg(s_va, pack_idx, th, d_pack))
        m5, m10, mss = sum(cv5) / 5, sum(cv10) / 5, sum(cv_ss) / 5
        th_full = fit_pairwise(ss_pairs_bal + dev_pairs_all, len(packs), d_pack, l2=l2)
        rr5, rr10 = eval_recall(rec_items, pack_idx, th_full, d_pack)
        print(f"  l2={l2:5.3f} -> sentsel CV={mss:.4f} | dev CV R@5={m5:.3f} R@10={m10:.3f} | recent R@5={rr5:.3f} R@10={rr10:.3f}")
        if mss >= base_ss - 0.015 and (m5 + m10) > best_score:
            best_score, best_l2 = (m5 + m10), l2

    theta = fit_pairwise(ss_pairs_bal + dev_pairs_all, len(packs), d_pack, l2=best_l2)
    enwiki_i = pack_idx.get("enwiki-core")
    if enwiki_i is not None:
        ref_b = theta[enwiki_i * d_pack]
        ref_w = [theta[enwiki_i * d_pack + 1 + k] for k in range(len(intent_labels))]
        for i in range(len(packs)):
            theta[i * d_pack] -= ref_b
            for k in range(len(intent_labels)):
                theta[i * d_pack + 1 + k] -= ref_w[k]

    print(f"\nSelected l2={best_l2}. Learned offsets (relative to enwiki-core):")
    out_packs = {}
    for p, i in pack_idx.items():
        b_val = theta[i * d_pack]
        w_val = theta[i * d_pack + 1:(i + 1) * d_pack]
        out_packs[p] = {"b": round(b_val, 4), "w": [round(x, 4) for x in w_val]}
        print(f"  {p:16s} (n={pack_counts[p]:4d}): b={b_val:+.3f}  w={[round(x, 3) for x in w_val]}")

    if a.write:
        doc = {"labels": intent_labels, "packs": out_packs}
        a.out.write_text(json.dumps(doc, indent=2) + "\n")
        print(f"\nWrote {a.out}")


if __name__ == "__main__":
    main()
