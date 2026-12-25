# Commonplace

Commonplace is an offline research assistant for Android. You ask a question, and it answers from Wikipedia and other reference text stored on your phone. Every answer cites its sources. The app has no `INTERNET` permission, so it cannot use the network.

On a Pixel 10, Gemma 4 E2B writes the answer on the Tensor G5 NPU: the first word comes in about 0.9 seconds and the full answer in about 2.7 seconds (4.2 seconds on demanding multi-part prompts), at about 40 tokens/s. Other phones run Ling-3.0-tiny or MiniCPM5-2B on the CPU through llama.cpp. The arm64 release APK is 96.5 MB.

I built it for the poidh bounty [Build the Best Offline AI Research App for Android](https://poidh.xyz/mainnet/bounty/31). I test it on a Google Pixel 10 with GrapheneOS and 12 GB of RAM.

[Download the APK](https://github.com/0xPD33/commonplace/releases/latest) · [Install](#install-on-a-phone) · [Bounty requirements](#bounty-requirements) · [Under the hood](#under-the-hood) · [Packs on Hugging Face](https://huggingface.co/datasets/0xPD33/commonplace-packs) · [Build from source](docs/INSTALL.md#build-from-source) · [Changelog](CHANGELOG.md)

<p align="center"><img src="docs/images/demo.webp" width="720" alt="Side-by-side real-time comparison of Commonplace 0.4.1 and 0.5.0 on a Pixel 10: Gemma 4 E2B finishes in 2.4 s vs 4.6 s"></p>

*Real screen recordings of 0.4.1 and 0.5.0 on a Pixel 10 (Tensor G5 NPU), synced to the exact Send frame and not sped up: 2.4 s vs 4.6 s (1.9× faster) on the same question ([MP4, 882 KB](docs/media/commonplace-0.5.0-compare.mp4)). An older 95-second tour of 0.4.0 with sound is also available ([MP4, 17 MB](docs/media/commonplace-showcase.mp4)).*

## Screens

All screenshots come from the app in airplane mode. The answers are real.

<table>
  <tr>
    <td width="25%"><img src="docs/images/first-run.png" alt="The first run with the files for a 12 GB phone"></td>
    <td width="25%"><img src="docs/images/answer-explain.png" alt="An answer to 'What causes the northern lights?' with numbered citations"></td>
    <td width="25%"><img src="docs/images/answer-card.png" alt="The best passage card folded open above the answer, with a Wikidata fact"></td>
    <td width="25%"><img src="docs/images/source.png" alt="The citation sheet with the passage, its credit and license"></td>
  </tr>
  <tr>
    <td>The first run lists the files for your phone. Your browser downloads them.</td>
    <td>Every answer cites its sources. Gemma wrote this one in 4.5 s.</td>
    <td>The best passage folds open above the answer.</td>
    <td>Tap a citation to read the source with its credit and license.</td>
  </tr>
  <tr>
    <td width="25%"><img src="docs/images/answer-compare.png" alt="A comparison of Mars and Venus with a warning that some sentences are unverified"></td>
    <td width="25%"><img src="docs/images/library.png" alt="The Library with the storage meter and an on/off switch for each pack"></td>
    <td width="25%"><img src="docs/images/diagnostics.png" alt="The Diagnostics report with speed numbers and a Report on GitHub button"></td>
    <td></td>
  </tr>
  <tr>
    <td>Compare two things. The app marks sentences that it cannot verify.</td>
    <td>Switch each source on or off. The meter shows the 50 GB limit.</td>
    <td>Diagnostics measures speed and accuracy. The report holds none of your questions.</td>
    <td></td>
  </tr>
</table>

## The idea

A phone is too slow to read Wikipedia for every question. So a desktop computer does the reading once: it splits the text into short passages and builds search indexes for them. You download the result one time. After that, your phone looks things up and writes a short answer from what it finds.

```mermaid
flowchart TB
  subgraph once["Once, on a desktop computer"]
    direction LR
    S["Wikipedia, Wikidata and<br/>other open reference works"] --> P["Split into short passages,<br/>build the search indexes"]
  end
  subgraph phone["Every day, on your phone, offline"]
    direction LR
    Q["You ask<br/>a question"] --> F["The app finds the<br/>best passages in ~0.5 s"]
    F --> W["A small AI model<br/>writes the answer"]
    W --> A["You get the answer<br/>with its sources"]
  end
  once -- "one download over Wi-Fi" --> phone
```

You see the best passage and its source in under a second. The written answer follows, and you can open each cited passage to check it.

You do not have to trust a setting: Android itself blocks the network, because the app does not ask for the `INTERNET` permission. You download the packs once with your browser, and the app imports them from the Downloads folder.

## Install on a phone

You need an Android phone with a 64-bit ARM CPU, Android 12 or later and 8 GB of RAM. Google Play Services are not necessary.

| Your phone | Download | Size |
|---|---|---|
| 12 GB of RAM | `commonplace-starter.tar`, with the fast model Ling-3.0-tiny | 11.3 GB |
| 8 GB of RAM | `commonplace-starter-small.tar`, with the small model MiniCPM5-2B | 8.1 GB |
| Any (recommended) | Reference shelf, `commonplace-breadth.tar`: travel guides, textbooks, how-to guides and medical pages | 2.0 GB |
| Pixel 10 | Gemma 4 E2B (Tensor G5), the fastest model (`packs-2026-12/gemma4-e2b-npu.tar`) | 3.2 GB |
| MiniCPM (optional) | MiniCPM5 2B speed pack (`minicpm5-2b-dspark.tar`), 1.5× faster writing | 187 MB |

The first import needs about twice the size of the files in free storage. Use Wi-Fi: on a 2.4 GHz network (about 1 MB/s), the 11.3 GB file took 3 hours.

1. On the phone, open the [latest release](https://github.com/0xPD33/commonplace/releases/latest), download `commonplace-<version>.apk` and install it.
2. Open Commonplace and tap **Open Library**. The **Get started** card lists the files for your phone.
3. Under **Get more**, tap each file, then tap **Download**. The browser saves the files in **Downloads**.
4. Tap **Install from Downloads** and select all the files: long-press one, tap the others, then tap **Select**. The app checks every byte with SHA-256 while it copies.
5. When the app asks, tap **Delete** to remove the downloaded files.
6. Go back and ask a question. The first question is slower, because the app loads the model. The top bar shows **Ready** when the model is loaded.

To check that the app is offline, turn on airplane mode, or open **Settings > Apps > Commonplace > Permissions**.

Questions to try, each in a new conversation:

- "Compare the Nile and the Amazon": Wikidata facts side by side, then a written comparison.
- "Walking 5 km an hour, how long would it take to walk the length of the Great Wall of China?": code computes the time from Wikidata.
- "How do I treat a minor burn?": steps in order, with citations.
- "Do I need to tip in Japan?": a travel answer from Wikivoyage. It needs the Reference shelf.
- "Who built the pyramids of Giza?", then "How long did it take to build them?": a follow-up keeps the topic.

[docs/INSTALL.md](docs/INSTALL.md) has the other packs, the install from a computer and the build from source.

## Bounty requirements

| Requirement | How Commonplace meets it |
|---|---|
| Runs on Android and GrapheneOS hardware | I run it on a Pixel 10 with GrapheneOS (Android 17). The minimum is Android 12 on a 64-bit ARM CPU. |
| At most 12 GB of RAM | Peak memory is 5.4 GB with Ling, 2.2–2.6 GB with Gemma on the NPU and 2.6–2.9 GB with MiniCPM5-2B ([BENCHMARKS](docs/BENCHMARKS.md)). |
| At most 50 GB in total | The starter set uses 11.3 GB (8.1 GB for 8 GB phones). A Pixel 10 with the Reference shelf and the Gemma pack uses 16.5 GB. All packs use 36.5 GB, or 39.8 GB with the Gemma pack, plus the 96.5 MB app. The app refuses an import that takes the total above 50 GB. |
| Offline, with no network requests | The APK has no `INTERNET` permission. The release script stops if the permission appears. |
| No Google Play Services | The APK contains no `com.google.android.gms` classes. |
| Explanation, comparison, synthesis and reasoning | A comparison runs one search for each item and computes ratios from Wikidata in code. Follow-ups use the earlier turns, and "Are you sure?" checks the last answer against the sources. A thinking mode lets the model reason first. |
| Usable speed on a phone | See [Results on the Pixel 10](#results-on-the-pixel-10). |
| Public repository with code, assets and instructions | This repository holds all code, and each release has a tag. The packs are on [Hugging Face](https://huggingface.co/datasets/0xPD33/commonplace-packs). [docs/PACKS.md](docs/PACKS.md) shows how to build them. |
| Documents the models, datasets and indexes | [MODELS](docs/MODELS.md), [DATASETS](docs/DATASETS.md) and [PACKS](docs/PACKS.md). |
| More than 50% as good as internet search with a frontier model | Commonplace with Ling gets **64%** of the score of Claude Opus 5.5 with web search on 100 graded questions (95% interval 59–69%, [EVAL](docs/EVAL.md)). |

### How I measure quality

Claude Opus 5.5 with web search answers each question as the baseline. A second Claude call grades both answers blind on correctness, completeness, grounding and usefulness. The score ratio is our mean score divided by the baseline's mean score.

The 64% comes from the reference run `v2-ref-ling` (2026-11-02, before 0.4.0): Ling with the phone's settings, the Starter set and the Reference shelf, on the desktop.

| Set | Score ratio |
|---|---|
| Numbers | 0.85 |
| Recent events | 0.82 |
| Comparisons | 0.68 |
| Facts | 0.66 |
| Multi-step questions | 0.62 |
| Explanations | 0.58 |
| Rare topics | 0.57 |
| Travel | 0.53 |
| Misspelled or spoken questions | 0.52 |
| How-to | 0.46 |
| Answer not in the library | 0.38 |

- **What the library adds.** The same model with no library gets 0.47 on these questions.
- **Gemma.** A desktop copy of Gemma 4 E2B gets 0.60 on these questions. On the Pixel, 63 older seed questions gave Gemma 0.50, or 0.51 with the Reference shelf.
- **Conversations.** Ling gets 0.65 on 30 locked threads (0.59 without the small-talk threads), and Gemma on the phone 0.605 ([BENCHMARKS](docs/BENCHMARKS.md#conversations)).
- **Other limits.** The baseline wins almost every single question (99 of 100). Commonplace gets a share of the points, not of the wins. Each type has only 3 to 20 questions, so a type moves a lot between runs. The choice of questions gives an uncertainty of about ±0.05.
- **0.5.0.** On a Pixel 10 with all 19 packs (62 questions), Gemma 4 E2B passed 12 of 12 canaries, 25 of 30 abstentions (up from 21 of 30 on the October 23 pack, 0 invented on false premises) and 1.2% unverified sentences. On the desktop (142 questions), Ling scored 48 of 53 expected answers (fixing the squeaky door hinge), 26 of 30 abstentions and +0.16 pairwise against 0.4.0; MiniCPM scored 26 of 30 abstentions (15 of 15 out-of-corpus, 0 invented) and 3.4% unverified sentences. See [BENCHMARKS](docs/BENCHMARKS.md#experiments-and-decisions) for every check and caveat.

### What fits on the phone

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/chart-storage-dark.svg">
  <img src="docs/images/chart-storage-light.svg" width="760" alt="Storage in GB. Starter set 11.3: Wikipedia 3.5, AI model 4.6, Wikidata facts 3.2. Every pack 36.5: Wikipedia 19.2, AI and voice models 6.3, Wikidata facts 3.2, arXiv and Stack Exchange 5.8, Reference shelf 2.0. Limit 50">
</picture>

## Results on the Pixel 10

| Measure | Gemma 4 E2B on the NPU (0.5.0) | Ling-3.0-tiny on the CPU |
|---|---|---|
| Answer card (search, rerank, best passage) | 0.50 s median | 0.50 s median |
| First word | 0.86 s median (62 questions); 1.01 s on 9 demanding prompts | 6.02 s median on a warm phone; 5.4–6.5 s from a cool start |
| Full answer | 2.66 s median (62 questions); 4.20 s on 9 demanding prompts | 10.0 s median |
| Writing speed | 41.7 tokens/s (62 questions); 39.7 tokens/s on 9 demanding prompts | 13.1 tokens/s on a warm phone; 14.9 from a cool start |
| Model start after the app was closed | 6 to 9 s | About 16.5 s (about 25 s without the saved warm-up state) |
| Peak memory | 2.20 GB (62 questions); 2.57 GB on 9 demanding prompts | 5.4 GB |

MiniCPM5-2B on the Pixel 10 writes at 10.0 tokens/s on 9 demanding prompts, or 15.1 tokens/s with the optional 187 MB DSpark speed pack (2.6–2.9 GB peak memory). Gemma 0.5.0 numbers come from the November 5 Tensor G5 bundle with the `soft64 v2` patch and `#4831` JNI override (2026-12-06 and 2026-12-07); Ling numbers come from 2026-11-05 and 2026-11-06. [docs/BENCHMARKS.md](docs/BENCHMARKS.md) records every date and build.

Known limits:

- Ling and MiniCPM get slower when the phone gets hot. On an older build, Ling's median first word rose from 13 s to 28–30 s over 75 questions. Gemma kept its speed over 126 questions in 76 minutes (first word 2.8 s at most), though those runs did not make the phone hot ([BENCHMARKS](docs/BENCHMARKS.md#long-sessions-and-heat)).
- Ling holds about 5 GB while it is loaded. Android 17 limits a hidden app to 3 GiB, so the app unloads Ling when it goes off screen, or when a running answer ends, and loads it again on return. MiniCPM with the speed pack stays close to that 3 GiB limit (tested on a Pixel 10, where it stayed alive at 2.44 GB PSS); turn off Speculative decoding on phones with less memory if Android closes the app in the background.
- Only a Pixel 10 (Tensor G5) runs Gemma on its NPU. Other phones answer on the CPU. On 63 seeds asked on the phone, Ling won more often head to head (33 / 7 / 21, not significant). The judge rates Gemma's answers as correct as Ling's, but less complete.
- A citation can point to the wrong article, for example a pipe-welding article for a leaking tap. Asked who won Eurovision 2025, Ling names the singer instead of the country and gives the wrong song.
- Voice input (Moonshine 0.1.6, the optional `voice-en` pack) is English only. It loads while the mic is active and frees its memory when recording stops.
- Read aloud uses only an offline voice for the answer's language. Without one, the app says so and does not fall back to a network voice. The optional `tts-en` pack adds a bundled English voice (Phonon 31m, Apache-2.0, 65 MB).

## Under the hood

<details>
<summary>Show the technical diagrams</summary>

### System overview

```mermaid
flowchart TB
  subgraph Desktop["Desktop build: pipeline/ and packbuild"]
    direction LR
    SRC["Dumps, ZIMs,<br/>datasets, GGUF, .litertlm"] --> CHUNK["Chunk into<br/>passages"] --> EMB["mxbai embeddings<br/>on the GPU"] --> PB["packbuild: one .tar<br/>per pack, bundles"]
  end
  PB --> HF["Hugging Face dataset: packs-2026-09, packs-2026-11, packs-2026-12"]
  HF --> BR
  subgraph Phone["Phone: no INTERNET permission"]
    direction TB
    BR["Browser download"] --> SAF["Import from Downloads,<br/>SHA-256 checks"]
    SAF --> LIB
    DOCS["Local files (PDF, EPUB, HTML, MD)<br/>and linked SAF folders"] --> LIB
    subgraph LIB["Library"]
      direction LR
      KP["Knowledge packs,<br/>each with a switch"]
      WD["wikidata-facts"]
      MP["Model packs<br/>(LLM, drafter, voice, TTS)"]
      UD["My documents,<br/>indexed on the phone"]
    end
    LIB --> CORE
    subgraph App["App layers"]
      direction LR
      UI["Compose UI,<br/>Kotlin"] --> FFI["UniFFI"] --> CORE["commonplace-core,<br/>Rust"]
      UI --> STT["Moonshine 0.1.6<br/>voice input (JNI)"]
      UI --> TTS["Phonon 0.8.5 (JNA)<br/>or system TTS"]
      CORE --> ORT["ONNX Runtime 1.32:<br/>leaf-mt, Ettin, span head"]
      CORE --> LLM["llama.cpp:<br/>Ling sketch, MiniCPM + DSpark"]
      CORE -.->|"LlmBackend callback"| LRT["LiteRT-LM 0.20.1 + #4831 JNI<br/>+ soft64 v2 on Tensor G5 NPU"]
    end
  end
```

### From a question to a cited answer

`leaf-mt` encodes the question once up front; the turn-kind, follow-up and intent heads classify that embedding, and dense search reuses it.

```mermaid
flowchart TD
  Q["Question"] --> ENC["leaf-mt query encoder (once)"]
  ENC --> TK{"Turn-kind head"}
  TK -->|"reformat or small talk"| GEN
  TK -->|"question, expand, or check"| INT["Intent head: lookup, explain, compare, calc"]
  TK -->|"question, expand, or check"| FU["Follow-up head + referent check"]
  TK -->|"optional (off by default)"| REW["Question rewrite"]
  REW -.-> ENT
  FU -.-> ENT

  INT -->|"first turn: prefill prefix in parallel"| PREP["Backend prefix prefill (Gemma NPU)"]
  INT --> ENT["Entity linking (SQLite + Ettin)"]
  INT --> BM25["BM25 per pack (tantivy)"]
  ENC --> IVF["Binary IVF (512-bit codes)"]
  BM25 --> RRF["Learned fusion (Ling) or RRF"]
  IVF --> RRF
  ENT --> RRF

  RRF --> RR["Ettin-17m rerank (160t cap if no sentence head)<br/>+ pack calibration + title diversity"]
  RR --> CARD
  subgraph CARD["Answer card, emitted before synthesis"]
    P["Best passage + highlighted sentence"]
    F["Wikidata facts"]
    U["Unit / percent line"]
  end
  CARD -->|"bare calc or unit conversion"| ANS["Answer with citations"]

  RR --> HOP["Wikidata second hop"]
  RR --> CMP{"Compare with 2+ entities?"}
  CMP -->|"yes: per-entity search + rerank"| EV
  CMP -->|"no"| EV["Evidence selection (400–600 tokens;<br/>sentence head on Ling)"]
  HOP -.-> EV
  EV --> ABS{"16-weight abstention head"}
  ABS -->|"mismatched subject: drop sources"| COMP
  ABS -->|"keep evidence"| COMP["Compute: Wikidata ratios, units,<br/>or JSON calc (if sure)"]
  INT -.->|"calc"| COMP

  COMP --> GEN["Ling, MiniCPM (+ DSpark), or Gemma NPU<br/>streams answer (stops stray &lt;think&gt;)"]
  PREP -.-> GEN
  THINK["Optional thinking mode"] -.-> GEN
  RR -.->|"simple lookup: runs off critical path"| SPAN["1.39 MB top-3 Ettin span head<br/>+ agreement check"]
  SPAN -.->|"updates card with featured snippet"| CARD
  GEN --> CHK["Citation + number + rarity support check"]
  CHK --> ANS
```

</details>

### Design choices

1. **Search in about half a second.** Keyword search (tantivy BM25) and semantic search (512-bit binary codes in an IVF index, leaf-mt query encoder) run in parallel while routing finishes. With Ling, a small learned scorer merges the two lists from ranks and scores alone. Other models use reciprocal-rank fusion. An Ettin-17m cross-encoder then reranks the top 24 passages on the phone (capped at 160 tokens when the sentence head is off), distilled from Ettin-400m on 23,012 app pools ([model](https://huggingface.co/0xPD33/ettin-reranker-17m-commonplace)). Trained pack-by-intent calibration and cross-pack title diversity stop optional packs from crowding out Wikipedia, and a 16-weight entity-coverage head drops mismatched passages before synthesis.
2. **An answer card before the answer.** The best passage, Wikidata facts and the source list appear before the model writes a word. For a simple lookup, a 1.39 MB top-3 span head (`span_head_int8.onnx`) runs on frozen Ettin states in under 1 ms to pull a featured snippet, replacing the old 90.5 MB DeBERTa reader.
3. **A small model reads short evidence.** The answer model gets short evidence, not whole articles: 400 tokens for Ling (450 on how-to questions), 600 for MiniCPM (400 on a warm phone) and 600 for Gemma on the NPU. With Ling, a trained head picks one connected window from each passage. llama.cpp keeps the system prompt state in memory (trimming the live KV cache in place) and on disk, so each question pays only for its own evidence.
4. **Three models.**
   - Ling-3.0-tiny (7.9B parameters, 1.3B active per token, MIT) runs in RAM. Patches to llama.cpp make its prefill 50% to 2× faster, and a 1-bit sketched shortlist computes only about 4,096 output head rows per token.
   - MiniCPM5-2B (2.5B parameters, Apache-2.0) is for 8 GB phones, with an optional 187 MB DSpark draft pack for 1.5× faster speculative writing.
   - Gemma 4 E2B (Apache-2.0) runs on the Tensor G5 NPU through LiteRT-LM 0.20.1, Google's Tensor NPU runtime 2.4.2 and a slim 12 MB `#4831` JNI override (cached DMA-BUF outputs and early-exit greedy verification). On first load, the app applies a 453 KB in-place soft-prompt patch (`gemma4_soft64_v2.patch`) to 64 unused CPU embedding rows of Google's November 5 bundle, keeping 98% of prompts inside the fast 640-token KV cache bucket without touching the NPU blob ([MODELS](docs/MODELS.md#runtimes)).
5. **Checks in code, not in a second model.** The app removes citations to sources that do not exist. It underlines a sentence when the evidence does not have one of its numbers, or when an uncited sentence lacks most of its rare words in the evidence. When the sources do not answer a question, the model says so first and can then answer from general knowledge, with those sentences underlined. Code computes unit conversions, percentages and Wikidata ratios.
6. **How-to answers.** A "How do I" question gets a separate prompt: the model writes numbered steps and follows the sources for health and safety steps. Steps that no source supports show as unverified.
7. **Comparisons and follow-ups.** A comparison runs one search for each item, and each Wikidata entity is a numbered source. Wikidata follows one link for a related thing ("the highest point of the country that hosted the 1964 Olympics"). A trained head decides if a message continues an earlier turn. "Tell me more" searches again and prefers new passages. "Make it shorter" rewrites the last answer without a search. "Are you sure?" checks the answer against the sources.
8. **Thinking mode.** The brain button lets the model reason before it answers, for 256 tokens by default. Settings has a slider.
9. **Your own documents.** "My documents" imports PDF, EPUB, HTML, text or Markdown files — one or several at once — or links a folder such as an Obsidian vault for on-device sync. Citations show the page or file, and you can scope a conversation to one document, one folder or all personal documents.

## Desktop command line

The same Rust core runs on a desktop computer, and the evaluation uses this build.

```sh
nix develop            # or install the tools listed in docs/INSTALL.md
scripts/fetch-models.sh encoders llm-fast
cd core && cargo build --release -p commonplace-cli -p packbuild && cd ..
core/target/release/commonplace --model data/models/llm/Ling-3.0-tiny-Q4_0.gguf ask "Why is the sky blue?"
```

The command line reads packs from `data/library/packs/`. To install a pack or a bundle there, run `tar -xf <file>.tar -C data/library/packs`.

## Repository

| Path | Contents |
|---|---|
| `core/` | Rust workspace: `commonplace-core`, `commonplace-llm` (llama.cpp bindings), `commonplace-ffi` (UniFFI), `commonplace-cli`, `packbuild` |
| `android/` | Kotlin and Jetpack Compose app |
| `pipeline/` | Python build steps for the packs and the trained heads |
| `eval/` | Evaluation harness and the runs that the docs cite |
| `patches/` | Patches to llama.cpp that the build applies, and tested patches that it does not |
| `scripts/` | Downloads, Android build, emulator, end-to-end test driver, phone benchmarks, release |
| `docs/` | [INSTALL](docs/INSTALL.md), [MODELS](docs/MODELS.md), [DATASETS](docs/DATASETS.md), [PACKS](docs/PACKS.md), [BENCHMARKS](docs/BENCHMARKS.md), [EVAL](docs/EVAL.md) |
| `third_party/llama.cpp` | llama.cpp at tag `b12032` (git submodule) |

## License

The code is under Apache-2.0 ([LICENSE](LICENSE)). The packs and models keep the licenses of their sources: for example, Wikipedia is CC BY-SA 4.0 and GFDL, Wikidata is CC0, Ling-3.0-tiny is MIT, and MiniCPM5-2B and Gemma 4 E2B are Apache-2.0.

Each pack contains a `NOTICE.txt` with its credit and full license texts ([sources](pipeline/notices)). [DATASETS](docs/DATASETS.md) and [MODELS](docs/MODELS.md) list each license. The app shows its dependencies' licenses in **Settings > Open-source licenses** (`scripts/licenses.py`).
