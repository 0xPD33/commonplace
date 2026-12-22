# Changelog

Each release is on [GitHub Releases](https://github.com/0xPD33/commonplace/releases) with its signed APK and SHA-256. All releases use the same signing certificate, so each one installs over the one before and keeps the installed packs. The packs are in the Hugging Face dataset [0xPD33/commonplace-packs](https://huggingface.co/datasets/0xPD33/commonplace-packs), folder `packs-2026-09`. After 0.1.1 the folder got two new files: `minicpm5-2b.tar` and `commonplace-starter-small.tar`. Since 0.4.0 the Reference shelf (`commonplace-breadth.tar`) is in the folder `packs-2026-11`, and since 0.4.1 the MiniCPM speed pack (`minicpm5-2b-dspark.tar`) too. Since 0.5.0 the Tensor G5 Gemma pack (`gemma4-e2b-npu.tar`) is in `packs-2026-12`; the old files stay in their folders for older app versions.

## [0.5.0] - 2026-12-22

### Added

- **EPUB, HTML, multi-file, and linked folder import in My documents.** Import `.epub` and `.html` files next to PDF, text, and Markdown, pick several files at once, or link a folder such as an Obsidian vault for on-device sync. You can ask questions scoped to one folder or to all personal documents.
- **On-device soft-prompt patch for Gemma 4 E2B (Tensor G5).** The app applies a 453 KB binary patch (`gemma4_soft64_v2.patch`) once in place to Google's November 5 Tensor G5 bundle (`packs-2026-12/gemma4-e2b-npu.tar`, 3.21 GB). The patch keeps 98% of prompts inside the 640-token KV cache bucket. Library lists the updated Gemma pack under Updates; older Gemma packs keep working with the stock prompt until you update.
- **Trained pack calibration and abstention head.** A pack-by-intent calibration model and cross-pack title diversity stop optional packs from crowding out Wikipedia. A 16-weight entity-coverage head drops mismatched passages before the model writes, which cuts invented answers on out-of-corpus questions.

### Changed

- **About 2× faster answers on Pixel 10 (Tensor G5 NPU).** The app ships LiteRT-LM 0.20.1, Tensor NPU runtime 2.4.2, a slim 12 MB arm64 `#4831` JNI override (cached DMA-BUF outputs and early-exit greedy verification), and the `soft64 v2` prompt patch. On a Pixel 10, on 9 demanding prompts (`perf.jsonl`), Gemma 4 E2B rose from 22.7 to 39.7 tokens per second, median first word dropped to 1.0 s, median total time fell from 9.8 s to 4.2 s, and peak RSS dropped by 337 MB.
- **44% smaller release APK (96.5 MB).** Replaced the 90.5 MB DeBERTa extractive reader with a 1.39 MB top-3 Ettin span head (`span_head_int8.onnx`) with zero retrieval drift, and enabled R8 code and resource shrinking on release builds.
- **Faster search and CPU answers.** Pack opening runs in parallel, entity lookups cache, search overlaps with routing, reranker input caps at 160 tokens when the sentence head is off, Ling scores its output head on a 1-bit sketched shortlist (4,096 rows), and llama.cpp trims the live KV cache in place when the system prompt matches.
- **Updated runtimes and UI.** Upgraded AGP (9.5.3), Kotlin (2.5.0), Compose BOM (2026.12.00), ONNX Runtime (1.32.0), `ort` (2.0.0-rc.15), Moonshine (0.1.6), and Phonon (0.8.5). Removed ONNX Runtime's unused `TelemetryInitializer` provider and Moonshine's unused download permission and activity from the manifest.

### Fixed

- **Stray `<think>` stop.** Stops an answer if a model emits `<think>` while thinking mode is off.
- **Ling's squeaky door hinge answer (`seed-how-02`).** Now gives lubrication steps instead of door-fitting steps (desktop score 1.5 → 7.0).

### Known issues

- Ling's answer to "Which country won the Eurovision Song Contest 2025, and with which song?" still names the singer instead of the country and gives the wrong song.
- A citation can point to the wrong article, so a higher citation count does not prove that each citation is right.
- MiniCPM5 2B with the speed pack stays close to Android's 3 GiB limit for a hidden app (tested only on a Pixel 10, where it stayed alive at 2.44 GB PSS).

Quality: on a Pixel 10, on 62 questions with all 19 packs (`x-inapp-gemma-nov5-soft64-v2`), Gemma 4 E2B passed canary 12 of 12, abstention 25 of 30 (up from 21 of 30 on the October 23 bundle, 0 invented on false premises), and unverified sentences 1.2%, with blind pairwise on `recent` 3 better, 10 tied, 7 worse against October 23 (p = 0.344); Diagnostics canary passed 12 of 12 on the minified release build. On the desktop (142 questions), Ling (`x-050-ling` vs `v4-rc-ling`) scored 0 errors, canary 12 of 12, expected answers 48 of 53 vs 47, abstention 26 of 30 vs 25, and locked-test pairwise 14 better, 35 tied, 11 worse (p = 0.690, diff +0.16); `report.py --gate` flagged pooled unverified sentences at 11.8% vs 10.0% (on the 60 locked test queries raw unverified count fell 23 of 210 vs 26 of 236, both 11.0%). MiniCPM (`x-050-minicpm` vs `x-ds-off`) scored 0 errors, canary 12 of 12, unverified 3.4% vs 4.1%, abstention 26 of 30 vs 23 (15 of 15 out-of-corpus, 0 invented), and locked-test pairwise 18 better, 17 tied, 25 worse (p = 0.360, diff −0.28); `report.py --gate` flagged expected answers at 45 of 53 vs 47 (`+seed-how-09`, regex misses on `rec-13` and `seed-exp-13`, one real miss on `rec-04`). Full numbers are in [BENCHMARKS](docs/BENCHMARKS.md).

## [0.4.1] - 2026-11-13

### Added

- **Faster writing with MiniCPM.** The Library lists the optional speed pack `minicpm5-2b-dspark` (187 MB). With it installed, a small draft model by OpenBMB proposes the next 3 tokens and MiniCPM checks them in one step. On a Pixel 10, MiniCPM wrote 15.1 instead of 10.0 tokens per second on 9 demanding prompts, and the first word did not come later. The answers change a little, but the release gate found the same quality (142 questions). Settings > Advanced > Speculative decoding turns it off.
- **Guided first run.** A new first run guides you through the setup. A model load shows its real progress.
- **Ask about other apps' text.** Select text in another app, or share it, and pick "Ask Commonplace". The app also takes shared PDF and Markdown files after you confirm.
- **Diagnostics checks.** Diagnostics runs a speed test (5 fixed questions) and an accuracy check (the 12 canary questions). Share, Copy or "Report on GitHub" sends the report, which holds none of your questions. The GitHub button opens your browser, so the app stays offline.
- **History keeps more.** Stopped and failed questions are saved, and History has Undo.

### Changed

- **A folding answer card.** The answer card folds, a sheet shows each citation with fixed actions, and a status line counts the citations. Settings is simpler.
- **Your own document comes first.** When your document is the top search result, the card shows it, not an article that matches one word.
- **Smoother streaming.** The app redraws an answer at most 10 times a second, and the search models load in parallel. On the desktop, the start time fell from 0.72 to 0.55 s. The phone is not measured.
- **A switch toggles with a tap anywhere on its row,** and TalkBack reads its label.

### Fixed

- **Safer pack installs.** The app installs a pack only after it reads and checks the whole file. A full disk or a killed app leaves no partial files, and a pack that an update moved aside comes back. A pack that does not load gets a Remove button. An empty pack id can no longer delete every pack.
- **No lost conversations.** A full disk or a kill keeps the last saved conversation, and the app says when a save fails. The conversation, the draft and an unanswered question come back after Android kills the app in the background.
- **A failed model load no longer leaves the app stuck.** The app loads another installed model and names it. Settings explains the failure and retries when you choose the model again.
- **Stop and Unload work at once.** Stop ends an answer during the prefill too. Unload in the notification stops a running answer and unloads the model when it ends; before, the model unloaded up to 30 s later.
- **Correct calculator numbers.** "2,5% of 200" is 5, not 50, and "1,500" stays fifteen hundred. "0.1% of 2" is 0.002, not 0, and very small results keep three significant digits.
- **Better citation checks.** A rounded figure such as "16.4" counts as supported by 16,431,599 only when the sentence names the scale. Brackets inside code no longer count as citations.
- **Privacy.** Release builds keep no question text in the speed log and delete an old log that has it.
- Questions over 4,000 characters get a note instead of an error. Two fast taps on Back no longer leave a blank screen.

### Known issues

- The speed pack is tested only on a Pixel 10 (12 GB). With it, MiniCPM uses about 3.0 GB, close to Android's 3 GiB limit for a hidden app. On the Pixel 10 the app was not killed, and Android swapped about 190 MB of it out. On a phone with less memory, turn off Speculative decoding if the app closes in the background.
- The known issues of 0.4.0 with Ling's squeaky-hinge and Eurovision answers and with wrong-article citations remain.

## [0.4.0] - 2026-11-06

### Added

- **Pack updates.** When this version of the app lists a newer build of a pack you have, the Library shows it under Updates. Download it and install it: it replaces the old pack. The app has no internet access, so it learns of new builds only from a new app version.
- **Read aloud.** A speaker button under each answer reads it aloud, on the phone. By default the app uses the phone's own offline voice for the answer's language. The optional `tts-en` pack (65 MB) adds a bundled English voice, Phonon, which Settings offers once the pack is installed. It needs an arm64 phone and holds about 0.2 GB of memory while it reads, and it frees that memory after each answer. Reading stops when you ask a new question or leave the Ask screen.

### Changed

- **Faster answers with Ling.** Ling has a shorter prompt, reads 400 evidence tokens (450 on how-to questions) and computes only the output it needs. On a Pixel 10, against a build that already had the llama.cpp patches below, the first word came 12.7% sooner, prefill ran 11.9% faster and decode 16% faster, on 9 demanding prompts from a cool phone. Those prompts took 173 s and now take 142 s, partly because their answers came out 12% shorter. These runs were not interleaved with that build, so they carry more noise. Across 142 questions the answers are about 8% shorter.
- **llama.cpp b12032 with speed patches.** The CPU models run on the newer llama.cpp, with patches in `patches/llama.cpp/` and the `fp16` CPU feature on arm64. In `llama-bench` on a Pixel 10, Ling's prefill is 50% faster on a new prompt and about 2 times faster with the system prompt cached, and its decode with that prompt cached is about 60% faster. MiniCPM's decode with that prompt cached is about 30% faster. MiniCPM's decode on an empty context measured lower; that test ran on a warm phone, and a cool retest is still open.
- **Gemma starts sooner on a Pixel 10.** For the first question of a chat, Gemma on the NPU reads the system prompt and the question while the search runs. The median first word went from 1.87 s to 1.28 s, sooner on 17 of 17 questions, with the same decode speed. Later questions and Think it through work as before.
- **Better search and evidence with Ling.** A small learned scorer merges keyword and semantic results, and a trained head picks one connected window from each passage. Evidence is shorter, with no measurable quality change. Gemma and MiniCPM failed the release gate with these changes, so they keep the old search.
- **Follow-up requests.** All models use a retrained head for requests to rewrite an answer, such as "shorter" or "as a list". With the follow-up check, which only Ling uses, the app recognizes 16 of 22 such requests instead of 13 of 22. The count without that check is not measured.
- **Better how-to answers.** A question that starts with "How do I", "How can I" or "How to" gets the steps in order. The model writes the method it knows and checks it against the sources, which win for health and safety steps. On 34 how-to questions with Ling, the first version of this prompt raised Claude's grade from 4.18 to 4.90 of 10. With Gemma the average stayed the same, and the first-aid answers got more correct. Ling's final prompt asks for numbered steps and a citation at each step that a source covers. On 29 other how-to questions it scored the same as the first version (mean 0.00, 95% interval −0.74 to +0.68), numbered 23.5 answers instead of 16.5 and cited about 2.8 times as often. Steps that no source supports show as unverified.
- **Wikibooks without folk remedies.** The Reference shelf now leaves out the Wikibooks alternative-medicine books (482 of 83,521 pages). Their home remedies, such as raw onion on a burn, reached first-aid answers. The Library lists the Reference shelf under Updates until you install the new one.
- **Think it through** is now one of the follow-up chips, so it no longer covers the answer's buttons.

### Fixed

- **Ling no longer stays loaded while the app is hidden.** Android 17 limits a hidden app to 3 GiB. Ling holds about 5 GB, so the phone swapped about 2 GB of it out, and Android could kill other apps and this one. The app now unloads Ling as soon as it goes off screen, or when a running answer ends, and loads it again when it comes back. An answer keeps running while the app is off screen. A process that starts hidden no longer loads a model. Gemma and MiniCPM are below the limit and stay loaded. On a Pixel 10, the app's memory fell from 4,897 MB to 327 MB within 5 s of hiding it.

### Known issues

- Ling's answer to "How do I fix a squeaky door hinge?" got worse: it can give door-fitting steps instead of the fix.
- Ling's answer to "Which country won the Eurovision Song Contest 2025, and with which song?" names the singer instead of the country, and it gives the wrong song.
- Until you install the new Reference shelf, Ling's answer to "How do I treat a minor burn at home?" can suggest a slice of onion. The source is a Wikibooks page that the new shelf removes. With the new shelf, the answer has no onion and the evidence has none of the removed pages, on all three models on the desktop.
- A citation can point to the wrong article. For example, a leaking-tap answer cites `Hot tapping`, a pipe-welding article, for steps that it does not support. A higher citation count does not prove that each citation is right.

Quality: the release gate compared Ling with the same build on the old prompt at 400 tokens, the limit a warm phone already used, on 142 questions and two runs of each: canary 24 of 24, expected answers 95 of 106 against 95, abstention 52 of 60 against 45, unverified sentences 10.2% against 10.7%, and Claude's pairwise grade 20 better, 18 tied, 22 worse (mean +0.03, 95% interval −0.27 to +0.40). This result is not a clean test: I read test answers before I wrote the final how-to prompt, and the gate's rule of one pairwise result per question dates from the same day. Against the old prompt at 500 tokens, on 142 questions outside the locked test split, the same prompt at 400 tokens scored −0.14 of 10 (95% interval −0.46 to +0.18). On the desktop, against the same build without the new search, Gemma failed the gate on one expected answer (95 of 106 against 96), and MiniCPM failed on canary (22 of 24) and abstention (45 of 60 against 49). So only Ling uses the new search. In the app on a Pixel 10, on 62 questions, all three models passed canary 12 of 12, and abstention was 26 of 30 for Ling and Gemma and 23 for MiniCPM. Claude did not grade the Gemma answers from the new NPU path, so these checks are the only evidence for them ([BENCHMARKS](docs/BENCHMARKS.md)).

## [0.3.2] - 2026-10-24

### Changed

- **Cited sources come first.** Under a finished answer, the Sources row shows the sources that the answer cites, in the order it cites them. The other sources follow. Each source keeps its number.
- **Get started lists the Reference shelf.** On a phone with no packs, the Get started card lists the Reference shelf (2.0 GB) next to the starter set. The shelf adds travel guides, textbooks and how-to guides. With it, travel answers score 0.53 of Claude's score instead of 0.41.

## [0.3.1] - 2026-10-24

### Changed

- **Travel times are computed.** A question with a speed, such as "how long to walk the Great Wall at 5 km an hour", gets the time from Wikidata's length and your speed. Before, Gemma sometimes used Wikidata's walking speed of 0.9 m/s instead of yours.
- **Decimals in Wikidata facts get thousands separators** ("4,043.27"), so the model copies them as written.

### Fixed

- **Cleaner number answers from Gemma.** The app removes a copied "COMPUTED:" label from the answer and turns LaTeX math, such as `$\times$` and `\text{km}`, into plain text.

Quality: on the 13 numeric and comparison seeds on a Pixel 10, Gemma with these changes won 2, tied 9 and lost 1 against 0.3.0 (mean 8.6 against 7.6). The Great Wall seed rose from 2.0 to 9.5. With the Reference shelf, Gemma's travel answers rise from 0.41 to 0.53 of Claude's score ([BENCHMARKS](docs/BENCHMARKS.md#litert-lm-gemma-4-on-the-gpu-and-the-tensor-npu-2026-10-22-to-2026-10-23)).

## [0.3.0] - 2026-10-23

### Added

- **Gemma 4 E2B on the Tensor chip.** On a Pixel 10, the new Gemma pack (3.1 GB) runs Gemma 4 E2B on the Tensor G5 NPU. The first word comes after 1.4–3.1 s and the full answer after 5–8 s, against 17–29 s with Ling on the CPU. With the pack installed, Gemma is the answer model. The Library lists the pack only on phones with a Tensor G5 chip and marks it "For this phone", and the Get started card on such a phone names it.
- **Speculative decoding** for Gemma on the NPU, on by default. It writes about 1.5 times faster. Settings can switch it off.
- **Think with Gemma.** The Think button and "Think it through" work with Gemma: it reasons for at most the thinking budget, and the answer shows "Thought for N s".
- **Defaults for each model.** The evidence budget in Settings shows the loaded model's default, and "Use the model's default" removes your own value.

### Changed

- **One model list in Settings.** Gemma and the CPU models are choices in one list, and the separate engine choice is gone. An engine choice saved by an older version no longer keeps a phone with the Gemma pack on the CPU model.
- **Gemma reads the full evidence on a warm phone.** The CPU models still read less when the phone is warm, because a hot CPU reads slowly. The NPU does not slow down.
- **Get started on a Pixel 10** lists the Gemma pack next to the starter set.
- **Exact token counts for Gemma** in the timings line, from LiteRT-LM's own counter.
- LiteRT-LM 0.18.1, with a Tensor dispatch library built from the LiteRT commit that it pins.

### Fixed

- **A Gemma file that cannot load no longer stops the app on every start.** If Gemma fails or stops the app while it loads, the app answers with the CPU model, and Settings says why. Choose Gemma in Settings to try again.

Quality: on 63 seed questions asked in the app on a Pixel 10, Gemma scores 0.499 of Claude's score, and Ling 0.533 on the desktop. Head to head, Ling wins 33 and Gemma 21, which is not significant. On 30 conversation threads, Gemma scores 0.640 and Ling 0.646 ([BENCHMARKS](docs/BENCHMARKS.md#litert-lm-gemma-4-on-the-gpu-and-the-tensor-npu-2026-10-22-to-2026-10-23)).

## [0.2.4] - 2026-10-22

### Added

- **"Are you sure?" checks the answer.** A doubt such as "are you sure?", "that's wrong" or "double check that" searches the last question and its answer's first claim again, and the model checks its answer against the sources. Before, the app often replied "I'm confident!" and did nothing.

### Changed

- **Answers beyond the sources are marked.** When the sources do not answer a question, the model says so first and can then answer from general knowledge. The app underlines those sentences: a sentence without a citation gets the underline when the evidence does not have most of its rare words.
- **Rounded numbers are not underlined.** "26.5 times" matches 26.52 in the evidence, and "16.4 million km²" matches 16,431,599 km².
- **Recent opens the conversation.** A question under Recent on the home screen opens its saved conversation, and "All conversations" opens the history. Before, the question started a new conversation.
- **Shorter topic chips.** Chapter and page titles, such as "Microbiology (Boundless): 12.1D: Vaccine Safety", no longer appear as chips.
- **The TPU engine choice is off.** LiteRT-LM cannot use the Pixel's Tensor chip yet, so Settings shows the choice greyed out and every answer uses the CPU.

### Fixed

- **Questions that start with "Should I".** "Should I get one before my holiday?" no longer links the song "Should I Stay or Should I Go", so the next question searches the right topic.
- **Follow-ups after "The sources do not…".** A follow-up no longer searches with a sentence about the sources from the last answer. "What if I don't have it?" after a question about vaccines now answers about the vaccine.
- **A second download imports.** The browser saves a second copy of a file as `commonplace-starter (1).tar`. The app now imports it, and no longer says that no selected file belongs to a pack.
- **Diagnostics shows the build.** It showed "Build dev" in every release. It now shows the git hash of the release.
- **One downloaded file is singular.** After an import of one file, the app asks "Delete the downloaded file?" and no longer says "The 1 downloaded files".

## [0.2.3] - 2026-10-19

### Added

- **A starter set for 8 GB phones** (8.1 GB): Wikipedia, Wikidata facts and the small model, MiniCPM5-2B. The set for 12 GB phones (11.3 GB) keeps Ling-3.0-tiny. The app shows the set for your phone first and marks it "For this phone".

### Changed

- **MiniCPM5-2B replaces LFM2.5-1.2B as the small model.** On 63 seed questions it scores 0.485 against 0.345, and its Apache-2.0 license has no revenue limit. A phone with less than 10 GB of RAM uses it by default and does not load Ling by itself: Ling needs about 5.5 GB of RAM, and MiniCPM about 2.6 GB.
- **Better routing.** "How do I reverse a list in Python?" is a question, not a request to rewrite the last answer. "What should I know before I go?" no longer links the film "Before I Go". "And in the world?" asks the last question again for the new place.
- **Exact calculations.** "What is 15 percent of 240?" and "How many cups are in a liter?" get the exact value at once, with no model call. A longer question with such a calculation no longer runs a second model call to compute it.
- **Faster on a warm phone.** The app sends less evidence from a thermal headroom of 0.70, not 0.85. On a Pixel 10 with MiniCPM, the first word came after 5.9–7.5 s in 6 questions.
- **No duplicate topic chips.** "About Angkor Wat" no longer appears for the band "Angkor Wat" under an answer about the temple.

## [0.2.2] - 2026-10-16

### Changed

- **Faster in long sessions.** A hot phone reads its prompt slowly, so the app sends less evidence when the phone reports heat: 400 instead of 600 tokens.
- **Number tables are counted correctly.** Ling reads each digit as one token. A table of exchange rates was 2.5 times larger than the app thought, and the app now cuts such a table to the budget. On a Pixel 10, "What is the exchange rate of the yen to the euro?" shows its first word after 12 s instead of 39 s.
- **Unit questions without a number.** "How many cups are in a liter?" gets a calculated line (1 L = 4.227 US cups). The answer says 4.23 US cups instead of 2.11.
- **Follow-ups after a surname.** When an answer names its subject only by a surname ("Armstrong played the trumpet…"), a follow-up such as "Was he also a singer?" still finds the right person.

### Removed

- **The planner**, an extra model call before some follow-ups. On a hot Pixel it took 35 to 66 s and mostly repeated the question. "Explain it for a ten year old" now takes 41 s from tap to answer instead of about two minutes.
- **Deep mode** ("Think harder"). It needed a model pack that does not fit in phone RAM, so no one could use it. Thinking mode gives a more careful answer.

Measured on a Pixel 10 with 29 questions in one conversation: no crash, first word after 18 s and the full answer after 41 s (medians), against 29 s and 67 s for 0.2.1. Part of the gain comes from a cooler phone at the start ([BENCHMARKS](docs/BENCHMARKS.md#long-sessions-and-heat)).

## [0.2.1] - 2026-10-15

### Changed

- **Follow-up questions find the right topic.** A follow-up searches with the first sentence of the answer it refers to, which usually names the subject. "Which countries does it flow through?" after "What is the longest river in Europe?" answers about the Volga, not the Danube.
- **A question two turns back works.** The app checks the last two answers and takes the one that the question fits best.
- **A new question keeps its own topic.** "What are the symptoms of dehydration?" asked after another topic no longer searches with that topic.

Measured on a Pixel 10 with 75 questions in three long conversations: correct answers rose from 27 to 37, and answers about the wrong topic fell from 3 to 1 ([BENCHMARKS](docs/BENCHMARKS.md#answers-on-the-pixel)).

## [0.2.0] - 2026-10-14

### Changed

- **Faster answers.** On a Pixel 10, the first card shows after 0.50 s at the median (0.91 s in 0.1.1). A new reranker, Ettin-17m distilled from Ettin-400m on passages from our own packs, ranks better and reranks 24 passages in about 300 ms. The APK is 38 MB smaller (285 MB).
- **Faster model start.** The app saves the prepared answer prompt to storage. After the app was closed, the model starts in about 16 s instead of 24–26 s.
- **Conversations.** A new question on another topic no longer carries the old topic. "Tell me more" brings new passages instead of the same ones.
- **Wikidata.** Facts are numbered sources that you can open and check. For a question such as "the country that hosted the 1964 Summer Olympics", the app follows one more fact (Japan) to find the answer.
- **Answer prompt.** The model sees two worked examples, and the question comes before and after the sources.
- **Think.** The Think switch is in the question box. A thinking answer shows its reasoning while it runs and folds it to "Thought for N s". "Think it through" asks the last question again with reasoning.
- **Interface.** New answers and sources come in with a short motion, which "Remove animations" in Android turns off. The source cards, the offline badge and the welcome screen are quieter. The timings line under answers is off for new installs.

Quality: on 63 seed questions with the phone's settings and the Starter set, Commonplace gets 53% of the score of Claude Opus 5.5 with web search ([EVAL](docs/EVAL.md)).

## [0.1.1] - 2026-10-06

### Fixed

- 0.1.0 installed only 2 of the 3 packs in the Starter set. Some published pack files store files with holes as GNU sparse tar entries, which 0.1.0 did not read. Install 0.1.1 over 0.1.0 and run Install from Downloads again.

## [0.1.0] - 2026-10-06

The first release.

- Answers from Wikipedia, Wikidata and other reference packs on the phone, with numbered citations and a source reader.
- No `INTERNET` permission. The packs come from Hugging Face through the browser, and the app checks every byte with SHA-256 during the import.
- An answer card with the best passage and Wikidata facts before the model writes. Ling-3.0-tiny writes the answer, and a small model pack serves phones with 8 GB of RAM.
- Comparisons, follow-up questions, thinking mode, voice input (a separate pack) and "My documents" for your own PDF, text and Markdown files.
- The Library with an on/off switch for each pack and a 50 GB limit.

[0.4.1]: https://github.com/0xPD33/commonplace/releases/tag/v0.4.1
[0.4.0]: https://github.com/0xPD33/commonplace/releases/tag/v0.4.0
[0.3.2]: https://github.com/0xPD33/commonplace/releases/tag/v0.3.2
[0.3.1]: https://github.com/0xPD33/commonplace/releases/tag/v0.3.1
[0.3.0]: https://github.com/0xPD33/commonplace/releases/tag/v0.3.0
[0.2.4]: https://github.com/0xPD33/commonplace/releases/tag/v0.2.4
[0.2.3]: https://github.com/0xPD33/commonplace/releases/tag/v0.2.3
[0.2.2]: https://github.com/0xPD33/commonplace/releases/tag/v0.2.2
[0.2.1]: https://github.com/0xPD33/commonplace/releases/tag/v0.2.1
[0.2.0]: https://github.com/0xPD33/commonplace/releases/tag/v0.2.0
[0.1.1]: https://github.com/0xPD33/commonplace/releases/tag/v0.1.1
[0.1.0]: https://github.com/0xPD33/commonplace/releases/tag/v0.1.0
