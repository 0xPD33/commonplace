"""Write a MiniCPM5 drafter file that has its own small output head.

The DSpark drafter has no output head: for every draft row it runs the target's head (130,560 rows, 150 MB) and its
own `markov_w2` (19 MB). llama.cpp also reads a drafter with a reduced vocabulary: `d2t` lists the token ids, and
`output.weight` and `markov_w2.weight` hold only those rows. This tool copies the rows of the listed tokens byte for
byte, so the draft logit of a listed token does not change. The target still checks every draft token. A token
outside the list ends a draft early, so judge a list by the tokens per step. The list holds:

  - every token that is not a normal piece (control and added tokens)
  - the tokens of MiniCPM's answers in eval/runs, except the answers to the dev, test, canary and abstention questions
  - the most frequent tokens of a sample of each pack, up to `--rows`

  nix develop -c env PYTHONPATH=$PWD/pipeline:$PWD/third_party/llama.cpp/gguf-py pipeline/.venv/bin/python \
    -m commonplace_pipeline.draft_head --rows 32768 --out data/packs-extra/minicpm5-2b-dspark/dspark-q4-head32k.gguf
"""

import argparse
import collections
import glob
import json

import numpy as np
from gguf import GGMLQuantizationType, GGUFReader, GGUFValueType, GGUFWriter
from tokenizers import Regex, Tokenizer, models, pre_tokenizers

from .head_rows import HELD_OUT, PACKS, ROOT, pack_sample

TARGET = ROOT / "data/packs-extra/minicpm5-2b/MiniCPM5-2B-pureQ4_0.gguf"
DRAFTER = ROOT / "data/packs-extra/minicpm5-2b-dspark/dspark-q4.gguf"
# llama.cpp's two splits for the `minicpm5` vocabulary (llama-vocab.cpp).
SPLITS = (
    r"\p{N}{1,3}",
    r"(?:'[sS]|'[tT]|'[rR][eE]|'[vV][eE]|'[mM]|'[lL][lL]|'[dD])|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}+| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+",
)


def minicpm_answers():
    """MiniCPM's answers in eval/runs: those to open questions, and those to held-out questions."""
    held = {json.loads(l)["id"] for s in HELD_OUT for l in open(ROOT / f"eval/{s}.jsonl")}
    seen, kept = set(), set()
    for path in glob.glob(str(ROOT / "eval/runs/*/answers.jsonl")):
        for line in open(path):
            r = json.loads(line)
            if r.get("answer") and "MiniCPM" in ((r.get("record") or {}).get("model_id") or ""):
                (kept if r.get("id") in held else seen).add(r["answer"])
    return sorted(seen), sorted(kept)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--rows", type=int, required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()

    target, drafter = GGUFReader(TARGET), GGUFReader(DRAFTER)
    names = drafter.fields["tokenizer.ggml.tokens"].contents()
    types = drafter.fields["tokenizer.ggml.token_type"].contents()
    merges = [tuple(m.split(" ", 1)) for m in drafter.fields["tokenizer.ggml.merges"].contents()]
    tok = Tokenizer(models.BPE(vocab={s: i for i, s in enumerate(names)}, merges=merges))
    tok.pre_tokenizer = pre_tokenizers.Sequence(
        [pre_tokenizers.Split(Regex(s), "isolated") for s in SPLITS]
        + [pre_tokenizers.ByteLevel(add_prefix_space=False, use_regex=False)])
    ids = lambda texts: [t for e in tok.encode_batch(texts, add_special_tokens=False) for t in e.ids]

    seen, held = minicpm_answers()
    keep = {i for i, t in enumerate(types) if t != 1} | set(ids(seen))
    assert len(keep) <= a.rows, f"{len(keep)} control and answer tokens do not fit in {a.rows} rows"
    counts = collections.Counter()
    for store in sorted(PACKS.glob("*/store")):
        if (store / "frames.idx").exists():
            counts.update(ids(pack_sample(store)))
    for t, _ in counts.most_common():
        if len(keep) == a.rows:
            break
        keep.add(t)
    rows = np.array(sorted(keep), dtype=np.int64)
    held_ids = ids(held)
    print(f"{len(rows)} rows of {len(names)}; they hold {sum(t in keep for t in held_ids) / len(held_ids):.2%} "
          f"of the tokens in {len(held)} held-out answers")

    head = next(t for t in target.tensors if t.name == "output.weight")
    assert head.tensor_type == GGMLQuantizationType.Q4_0 and head.data.shape[0] == len(names), "unexpected target head"
    out = [(t.name, t.data[rows] if t.name == "markov_w2.weight" else t.data, t.tensor_type) for t in drafter.tensors]
    assert not any(n in ("output.weight", "d2t") for n, _, _ in out), "the drafter has its own head already"
    out += [("output.weight", head.data[rows], head.tensor_type), ("d2t", rows, GGMLQuantizationType.I64)]

    w = GGUFWriter(a.out, arch=drafter.fields["general.architecture"].contents())
    for f in drafter.fields.values():
        if f.name != "general.architecture" and not f.name.startswith("GGUF."):
            w.add_key_value(f.name, f.contents(), f.types[0], sub_type=f.types[-1] if f.types[0] == GGUFValueType.ARRAY else None)
    for name, data, ty in out:
        w.add_tensor_info(name, data.shape, data.dtype, data.nbytes, ty)
    w.write_header_to_file()
    w.write_kv_data_to_file()
    w.write_ti_data_to_file()
    for _, data, _ in out:
        w.write_tensor_data(np.ascontiguousarray(data))
    w.close()
    print(a.out)


if __name__ == "__main__":
    main()
