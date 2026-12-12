//! On-device ONNX encoders: leaf-mt query embedder, the Ettin cross-encoder reranker, and the
//! extractive reader for the featured snippet.

use anyhow::{Context, Result, anyhow, ensure};
use ort::environment::Environment;
use ort::session::Session;
use ort::session::builder::GraphOptimizationLevel;
use ort::value::TensorRef;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use tokenizers::{PaddingParams, PaddingStrategy, Tokenizer, TruncationParams, TruncationStrategy};

/// mxbai query prompt; leaf-mt is distilled from mxbai and uses the same one.
pub const QUERY_PROMPT: &str = "Represent this sentence for searching relevant passages: ";
const QUERY_MAX_TOKENS: usize = 128;
const DOC_MAX_TOKENS: usize = 512;
const DOC_BATCH: usize = 8;
const RERANK_MAX_TOKENS: usize = 256;
/// Truncation length when `sentence_head` is off (Gemma NPU, MiniCPM): 1.79x faster rerank with -0.004 R@8.
const RERANK_SHORT_MAX_TOKENS: usize = 160;

static ORT_ENV: OnceLock<Environment> = OnceLock::new();
static ORT_INIT_LOCK: Mutex<()> = Mutex::new(());

fn ort_env(dylib: Option<&Path>) -> Result<&'static Environment> {
    if let Some(env) = ORT_ENV.get() {
        return Ok(env);
    }
    let _guard = ORT_INIT_LOCK.lock().unwrap();
    if let Some(env) = ORT_ENV.get() {
        return Ok(env);
    }
    let path = dylib
        .map(Path::to_path_buf)
        .or_else(|| std::env::var_os("ORT_DYLIB_PATH").map(PathBuf::from))
        .unwrap_or_else(|| PathBuf::from("libonnxruntime.so"));
    let env = ort::init_from(&path)
        .map_err(|e| anyhow!("load {}: {e}", path.display()))?
        .with_name("commonplace")
        .build()
        .map_err(|e| anyhow!("init onnxruntime: {e}"))?;
    Ok(ORT_ENV.get_or_init(|| env))
}

/// Load ONNX Runtime once. `dylib` overrides the default library name/path.
pub fn init_ort(dylib: Option<&Path>) -> Result<()> {
    ort_env(dylib).map(|_| ())
}

fn session(model: &Path, threads: usize) -> Result<Session> {
    Session::builder(ort_env(None)?)
        .map_err(|e| anyhow!("{e}"))?
        .with_optimization_level(GraphOptimizationLevel::Level3)
        .map_err(|e| anyhow!("{e}"))?
        .with_intra_threads(threads)
        .map_err(|e| anyhow!("{e}"))?
        .commit_from_file(model)
        .with_context(|| format!("load {}", model.display()))
}

fn tokenizer(dir: &Path) -> Result<Tokenizer> {
    Tokenizer::from_file(dir.join("tokenizer.json")).map_err(|e| anyhow!("tokenizer {}: {e}", dir.display()))
}

pub struct QueryEncoder {
    session: Mutex<Session>,
    tok: Tokenizer,
    doc_tok: Tokenizer,
    pub dims: usize,
}

impl QueryEncoder {
    /// `model` is an ONNX file inside a leaf-mt directory that also holds `tokenizer.json`.
    pub fn load(dir: &Path, model: &str, threads: usize, dims: usize) -> Result<Self> {
        let mut doc_tok = tokenizer(dir)?;
        let mut tok = doc_tok.clone();
        tok.with_truncation(Some(TruncationParams { max_length: QUERY_MAX_TOKENS, ..Default::default() }))
            .map_err(|e| anyhow!("{e}"))?;
        tok.with_padding(None);
        doc_tok
            .with_truncation(Some(TruncationParams { max_length: DOC_MAX_TOKENS, ..Default::default() }))
            .map_err(|e| anyhow!("{e}"))?;
        let pad_id = doc_tok.token_to_id("[PAD]").unwrap_or(0);
        doc_tok.with_padding(Some(PaddingParams {
            strategy: PaddingStrategy::BatchLongest,
            pad_id,
            pad_token: "[PAD]".into(),
            ..Default::default()
        }));
        Ok(Self { session: Mutex::new(session(&dir.join(model), threads)?), tok, doc_tok, dims })
    }

    /// Embed a query: first `dims` dims of the 1024-d output, L2-normalized.
    pub fn encode(&self, query: &str) -> Result<Vec<f32>> {
        let enc = self.tok.encode(format!("{QUERY_PROMPT}{query}"), true).map_err(|e| anyhow!("{e}"))?;
        let n = enc.get_ids().len();
        let ids: Vec<i64> = enc.get_ids().iter().map(|&x| x as i64).collect();
        let mask: Vec<i64> = enc.get_attention_mask().iter().map(|&x| x as i64).collect();
        let types = vec![0i64; n];
        let mut s = self.session.lock().unwrap();
        let out = s.run(ort::inputs![
            "input_ids" => TensorRef::from_array_view(([1usize, n], &ids[..]))?,
            "attention_mask" => TensorRef::from_array_view(([1usize, n], &mask[..]))?,
            "token_type_ids" => TensorRef::from_array_view(([1usize, n], &types[..]))?,
        ])?;
        let (_, emb) = out["sentence_embedding"].try_extract_tensor::<f32>()?;
        ensure!(emb.len() >= self.dims, "embedding has {} dims, need {}", emb.len(), self.dims);
        let mut v = emb[..self.dims].to_vec();
        let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt().max(1e-12);
        v.iter_mut().for_each(|x| *x /= norm);
        Ok(v)
    }

    /// Embed passages as the pack builder does: no prompt, up to 512 tokens, same dims and
    /// normalization as `encode`. Texts of similar length share a batch to limit padding;
    /// `on_batch` gets the number of texts of each finished batch.
    pub fn encode_docs(&self, texts: &[String], on_batch: &mut dyn FnMut(usize)) -> Result<Vec<Vec<f32>>> {
        let mut order: Vec<usize> = (0..texts.len()).collect();
        order.sort_by_key(|&i| texts[i].len());
        let mut out = vec![Vec::new(); texts.len()];
        for batch in order.chunks(DOC_BATCH) {
            let encs = self.doc_tok.encode_batch(batch.iter().map(|&i| texts[i].as_str()).collect::<Vec<_>>(), true).map_err(|e| anyhow!("{e}"))?;
            let (b, n) = (encs.len(), encs[0].get_ids().len());
            let ids: Vec<i64> = encs.iter().flat_map(|e| e.get_ids().iter().map(|&x| x as i64)).collect();
            let mask: Vec<i64> = encs.iter().flat_map(|e| e.get_attention_mask().iter().map(|&x| x as i64)).collect();
            let types = vec![0i64; b * n];
            let mut s = self.session.lock().unwrap();
            let res = s.run(ort::inputs![
                "input_ids" => TensorRef::from_array_view(([b, n], &ids[..]))?,
                "attention_mask" => TensorRef::from_array_view(([b, n], &mask[..]))?,
                "token_type_ids" => TensorRef::from_array_view(([b, n], &types[..]))?,
            ])?;
            let (shape, emb) = res["sentence_embedding"].try_extract_tensor::<f32>()?;
            let full = shape[1] as usize;
            ensure!(full >= self.dims, "embedding has {full} dims, need {}", self.dims);
            for (row, &i) in batch.iter().enumerate() {
                let mut v = emb[row * full..row * full + self.dims].to_vec();
                let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt().max(1e-12);
                v.iter_mut().for_each(|x| *x /= norm);
                out[i] = v;
            }
            on_batch(b);
        }
        Ok(out)
    }
}

/// Softmax head over `QueryEncoder::encode`, trained by `pipeline/commonplace_pipeline/heads.py`. `turn()` sorts a
/// chat message into question, expand ("tell me more"), reformat or chat; `follow_up()` tells whether a question
/// needs the last turn; `intent()` sorts a standalone question into lookup, explain, compare or calc.
#[derive(serde::Deserialize)]
pub struct Head {
    labels: Vec<String>,
    /// Labels whose mistakes are costly: `classify` takes one only at its bar or above.
    strict: Vec<String>,
    /// The bar of a strict label without its own entry in `min_probs`.
    min_prob: f32,
    #[serde(default)]
    min_probs: std::collections::HashMap<String, f32>,
    w: Vec<Vec<f32>>,
    b: Vec<f32>,
}

static TURN_HEAD: std::sync::LazyLock<Head> =
    std::sync::LazyLock::new(|| serde_json::from_str(include_str!("turn_kind_head.json")).expect("turn_kind_head.json"));
static INTENT_HEAD: std::sync::LazyLock<Head> =
    std::sync::LazyLock::new(|| serde_json::from_str(include_str!("intent_head.json")).expect("intent_head.json"));
static FOLLOW_UP_HEAD: std::sync::LazyLock<Head> =
    std::sync::LazyLock::new(|| serde_json::from_str(include_str!("follow_up_head.json")).expect("follow_up_head.json"));

impl Head {
    pub fn turn() -> &'static Head {
        &TURN_HEAD
    }

    pub fn intent() -> &'static Head {
        &INTENT_HEAD
    }

    pub fn follow_up() -> &'static Head {
        &FOLLOW_UP_HEAD
    }

    /// Probabilities in `labels` order; empty when the embedding does not fit.
    pub fn probs(&self, emb: &[f32]) -> Vec<f32> {
        if self.w.first().is_none_or(|row| row.len() != emb.len()) {
            return vec![];
        }
        let logits: Vec<f32> = self.w.iter().zip(&self.b).map(|(row, b)| row.iter().zip(emb).map(|(w, x)| w * x).sum::<f32>() + b).collect();
        let max = logits.iter().copied().fold(f32::NEG_INFINITY, f32::max);
        let sum: f32 = logits.iter().map(|z| (z - max).exp()).sum();
        logits.iter().map(|z| (z - max).exp() / sum).collect()
    }

    /// Labels with their probabilities, most likely first; empty when the embedding does not fit.
    fn ranked(&self, emb: &[f32]) -> Vec<(&str, f32)> {
        let mut out: Vec<(&str, f32)> = self.labels.iter().zip(self.probs(emb)).map(|(l, p)| (l.as_str(), p)).collect();
        out.sort_by(|a, b| b.1.total_cmp(&a.1));
        out
    }

    /// The probability of `label`; 0 when the embedding does not fit.
    pub fn prob(&self, emb: &[f32], label: &str) -> f32 {
        self.ranked(emb).into_iter().find(|(l, _)| *l == label).map_or(0.0, |x| x.1)
    }

    /// The most likely label; the first label when the embedding does not fit.
    pub fn best(&self, emb: &[f32]) -> &str {
        self.ranked(emb).first().map_or(self.labels[0].as_str(), |x| x.0)
    }

    /// The most likely label that is not strict or reaches its bar.
    pub fn classify(&self, emb: &[f32]) -> &str {
        let bar = |l: &str| self.min_probs.get(l).copied().unwrap_or(self.min_prob);
        self.ranked(emb).into_iter().find(|(l, p)| !self.strict.iter().any(|s| s == l) || *p >= bar(l)).map_or(self.labels[0].as_str(), |x| x.0)
    }
}

/// Sentence-transformers head: CLS → Dense(256, GELU) → LayerNorm → Dense(1).
struct RerankHead {
    w1: Vec<f32>,
    ln_w: Vec<f32>,
    ln_b: Vec<f32>,
    w2: Vec<f32>,
    b2: f32,
    d: usize,
}

fn load_tensor(path: &Path, name: &str) -> Result<Vec<f32>> {
    let bytes = std::fs::read(path).with_context(|| format!("read {}", path.display()))?;
    let st = safetensors::SafeTensors::deserialize(&bytes)?;
    let t = st.tensor(name)?;
    ensure!(t.dtype() == safetensors::Dtype::F32, "{name}: expected f32");
    Ok(t.data().chunks_exact(4).map(|c| f32::from_le_bytes(c.try_into().unwrap())).collect())
}

/// erf with max error 1.5e-7 (Abramowitz & Stegun 7.1.26), enough for exact-GELU parity.
fn erf(x: f32) -> f32 {
    let t = 1.0 / (1.0 + 0.3275911 * x.abs());
    let y = 1.0 - (((((1.061_405_4 * t - 1.453_152_1) * t) + 1.421_413_8) * t - 0.284_496_72) * t + 0.254_829_6) * t * (-x * x).exp();
    y.copysign(x)
}

impl RerankHead {
    fn load(dir: &Path) -> Result<Self> {
        let w1 = load_tensor(&dir.join("2_Dense/model.safetensors"), "linear.weight")?;
        let d = (w1.len() as f64).sqrt() as usize;
        ensure!(d * d == w1.len(), "2_Dense must be square");
        Ok(Self {
            w1,
            ln_w: load_tensor(&dir.join("3_LayerNorm/model.safetensors"), "norm.weight")?,
            ln_b: load_tensor(&dir.join("3_LayerNorm/model.safetensors"), "norm.bias")?,
            w2: load_tensor(&dir.join("4_Dense/model.safetensors"), "linear.weight")?,
            b2: load_tensor(&dir.join("4_Dense/model.safetensors"), "linear.bias")?[0],
            d,
        })
    }

    fn score(&self, cls: &[f32]) -> f32 {
        let d = self.d;
        let mut h: Vec<f32> = (0..d)
            .map(|o| {
                let x: f32 = self.w1[o * d..(o + 1) * d].iter().zip(cls).map(|(a, b)| a * b).sum();
                0.5 * x * (1.0 + erf(x / std::f32::consts::SQRT_2))
            })
            .collect();
        let mean = h.iter().sum::<f32>() / d as f32;
        let var = h.iter().map(|x| (x - mean) * (x - mean)).sum::<f32>() / d as f32;
        let inv = 1.0 / (var + 1e-5).sqrt();
        for (i, x) in h.iter_mut().enumerate() {
            *x = (*x - mean) * inv * self.ln_w[i] + self.ln_b[i];
        }
        h.iter().zip(&self.w2).map(|(a, b)| a * b).sum::<f32>() + self.b2
    }
}

/// Sentence head, trained by `pipeline/commonplace_pipeline/sentsel.py` on Claude's labels: how much an answer
/// needs a sentence piece. Input: the mean of the piece's token states from the reranker pass; a head with a
/// hidden layer also reads the CLS state.
#[derive(serde::Deserialize)]
struct SentenceHead {
    /// 0: one linear layer on the mean alone.
    hidden: usize,
    #[serde(default)]
    w1: Vec<f32>,
    #[serde(default)]
    b1: Vec<f32>,
    w2: Vec<f32>,
    b2: f32,
}

static SENTENCE_HEAD: std::sync::LazyLock<SentenceHead> =
    std::sync::LazyLock::new(|| serde_json::from_str(include_str!("sentence_head.json")).expect("sentence_head.json"));

impl SentenceHead {
    fn logit(&self, mean: &[f32], cls: &[f32]) -> f32 {
        if self.hidden == 0 {
            return self.w2.iter().zip(mean).map(|(w, x)| w * x).sum::<f32>() + self.b2;
        }
        let k = mean.len() + cls.len();
        (0..self.hidden)
            .map(|o| {
                let row = &self.w1[o * k..(o + 1) * k];
                let x = row.iter().zip(mean.iter().chain(cls)).map(|(w, x)| w * x).sum::<f32>() + self.b1[o];
                0.5 * x * (1.0 + erf(x / std::f32::consts::SQRT_2)) * self.w2[o]
            })
            .sum::<f32>()
            + self.b2
    }

    /// One logit per span: the mean state of the doc tokens that start inside it. Doc offsets count from the doc's start.
    fn score_spans(&self, enc: &tokenizers::Encoding, states: &[f32], d: usize, spans: &[(usize, usize)]) -> Vec<Option<f32>> {
        let mut sums = vec![vec![0f32; d]; spans.len()];
        let mut counts = vec![0usize; spans.len()];
        let n = states.len() / d;
        for (t, (seq, off)) in enc.get_sequence_ids().iter().zip(enc.get_offsets()).enumerate().take(n) {
            if *seq != Some(1) {
                continue;
            }
            let k = spans.partition_point(|s| s.0 <= off.0);
            if k > 0 && off.0 < spans[k - 1].1 {
                sums[k - 1].iter_mut().zip(&states[t * d..(t + 1) * d]).for_each(|(s, x)| *s += x);
                counts[k - 1] += 1;
            }
        }
        sums.iter_mut()
            .zip(&counts)
            .map(|(s, &c)| {
                (c > 0).then(|| {
                    s.iter_mut().for_each(|x| *x /= c as f32);
                    self.logit(s, &states[..d])
                })
            })
            .collect()
    }
}

/// Per doc, one sentence-head logit per span; `None` past the 256-token cut.
pub type SpanScores = Vec<Vec<Option<f32>>>;

enum RerankEngine {
    /// Shipped ONNX graph outputting `last_hidden_state`, scored by external `2_Dense/3_LayerNorm/4_Dense`,
    /// with an optional lightweight `span_head_int8.onnx` (~1.3 MB) run only on the top-3 winning passages.
    Legacy {
        session: Mutex<Session>,
        head: RerankHead,
        span_head: Option<Mutex<Session>>,
    },
    /// Unified ONNX graph outputting `last_hidden_state`, `l6_logits`, `start_logits`, and `end_logits`.
    Unified {
        session: Mutex<Session>,
    },
}

pub struct Reranker {
    engine: RerankEngine,
    tok: Tokenizer,
    tok_short: Tokenizer,
    pub batch: usize,
}

fn decode_span(start: &[f32], end: &[f32], enc: &tokenizers::Encoding, text: &str) -> Option<Span> {
    let n = start.len().min(end.len()).min(enc.get_ids().len());
    if n == 0 {
        return None;
    }
    let null = start[0] + end[0];
    let in_passage: Vec<bool> = enc.get_sequence_ids().iter().take(n).map(|s| *s == Some(1)).collect();
    let mut best: Option<(f32, usize, usize)> = None;
    for i in (0..n).filter(|&i| in_passage[i]) {
        for j in (i..(i + READER_MAX_SPAN).min(n)).take_while(|&j| in_passage[j]) {
            let sc = start[i] + end[j];
            if best.is_none_or(|b| sc > b.0) {
                best = Some((sc, i, j));
            }
        }
    }
    let (sc, i, j) = best.filter(|b| b.0 > null)?;
    let (a, b) = (enc.get_offsets()[i].0, enc.get_offsets()[j].1);
    let out = text.get(a..b).unwrap_or_default().trim().to_string();
    (!out.is_empty()).then(|| Span { text: out, margin: sc - null })
}

impl Reranker {
    pub fn load(dir: &Path, model: &str, threads: usize) -> Result<Self> {
        let mut tok = tokenizer(dir)?;
        let pad_id = tok.token_to_id("[PAD]").unwrap_or(50283);
        tok.with_padding(Some(PaddingParams {
            strategy: PaddingStrategy::BatchLongest,
            pad_id,
            pad_token: "[PAD]".into(),
            ..Default::default()
        }));
        let mut tok_short = tok.clone();
        tok.with_truncation(Some(TruncationParams {
            max_length: RERANK_MAX_TOKENS,
            strategy: TruncationStrategy::OnlySecond,
            ..Default::default()
        }))
        .map_err(|e| anyhow!("{e}"))?;
        tok_short
            .with_truncation(Some(TruncationParams {
                max_length: RERANK_SHORT_MAX_TOKENS,
                strategy: TruncationStrategy::OnlySecond,
                ..Default::default()
            }))
            .map_err(|e| anyhow!("{e}"))?;

        let model_path = dir.join(model);
        let sess = session(&model_path, threads)?;
        let unified = sess.outputs().iter().any(|o| o.name() == "start_logits");
        let engine = if unified {
            RerankEngine::Unified { session: Mutex::new(sess) }
        } else {
            let span_path = model_path.parent().unwrap_or(dir).join("span_head_int8.onnx");
            let span_head = if span_path.exists() { Some(Mutex::new(session(&span_path, threads)?)) } else { None };
            RerankEngine::Legacy { session: Mutex::new(sess), head: RerankHead::load(dir)?, span_head }
        };
        Ok(Self { engine, tok, tok_short, batch: 8 })
    }

    /// True when the loaded reranker already produces extractive answer spans (replaces the standalone Reader).
    pub fn has_spans(&self) -> bool {
        match &self.engine {
            RerankEngine::Unified { .. } => true,
            RerankEngine::Legacy { span_head, .. } => span_head.is_some(),
        }
    }

    /// Relevance logits for (query, doc) pairs, in input order. Each batch holds pairs of similar length,
    /// so a short pair is not padded to the longest one.
    pub fn score(&self, query: &str, docs: &[String]) -> Result<Vec<f32>> {
        Ok(self.score_all(query, docs, &[], false)?.0)
    }

    /// `score`, plus a sentence-head logit for each byte span of each doc (`spans[i]` belongs to `docs[i]`;
    /// empty `spans` scores none). A span that the 256-token cut left without tokens gets `None`.
    pub fn score_spans(&self, query: &str, docs: &[String], spans: &[Vec<(usize, usize)>]) -> Result<(Vec<f32>, SpanScores)> {
        let (scores, sents, _) = self.score_all(query, docs, spans, false)?;
        Ok((scores, sents))
    }

    /// Full rerank pass: relevance logits, optional sentence-head logits, and (on unified v2 models) extractive spans.
    pub fn score_all(&self, query: &str, docs: &[String], spans: &[Vec<(usize, usize)>], want_spans: bool) -> Result<(Vec<f32>, SpanScores, Vec<Option<Span>>)> {
        let pairs: Vec<(String, String)> = docs.iter().map(|d| (query.to_string(), d.clone())).collect();
        let tok = if spans.is_empty() { &self.tok_short } else { &self.tok };
        let encs = tok.encode_batch(pairs, true).map_err(|e| anyhow!("{e}"))?;
        // Padding is on the right, so the first `len` tokens of a padded pair are the pair itself.
        let lens: Vec<usize> = encs.iter().map(|e| e.get_attention_mask().iter().filter(|&&m| m != 0).count()).collect();
        let mut order: Vec<usize> = (0..docs.len()).collect();
        order.sort_by_key(|&i| lens[i]);
        let mut scores = vec![0f32; docs.len()];
        let mut sent: Vec<Vec<Option<f32>>> = vec![Vec::new(); docs.len()];
        let mut qa_spans: Vec<Option<Span>> = vec![None; docs.len()];

        // Keep hidden states for top-3 passages when running the standalone top-3 span head on frozen Ettin.
        let save_top3 = want_spans && matches!(&self.engine, RerankEngine::Legacy { span_head: Some(_), .. });
        let mut saved_h: Vec<Option<Vec<f32>>> = if save_top3 { vec![None; docs.len()] } else { Vec::new() };
        let mut hidden_d = 0usize;

        for chunk in order.chunks(self.batch) {
            let (b, n) = (chunk.len(), chunk.iter().map(|&i| lens[i]).max().unwrap_or(0));
            let ids: Vec<i64> = chunk.iter().flat_map(|&i| encs[i].get_ids()[..n].iter().map(|&x| x as i64)).collect();
            let mask: Vec<i64> = chunk.iter().flat_map(|&i| encs[i].get_attention_mask()[..n].iter().map(|&x| x as i64)).collect();
            match &self.engine {
                RerankEngine::Legacy { session, head, .. } => {
                    let mut s = session.lock().unwrap();
                    let out = s.run(ort::inputs![
                        "input_ids" => TensorRef::from_array_view(([b, n], &ids[..]))?,
                        "attention_mask" => TensorRef::from_array_view(([b, n], &mask[..]))?,
                    ])?;
                    let (shape, hidden) = out["last_hidden_state"].try_extract_tensor::<f32>()?;
                    let d = shape[2] as usize;
                    hidden_d = d;
                    ensure!(d == head.d, "hidden size {d} != head size {}", head.d);
                    for (j, &i) in chunk.iter().enumerate() {
                        let states = &hidden[j * n * d..(j + 1) * n * d];
                        scores[i] = head.score(&states[..d]);
                        if let Some(sp) = spans.get(i).filter(|sp| !sp.is_empty()) {
                            sent[i] = SENTENCE_HEAD.score_spans(&encs[i], states, d, sp);
                        }
                        if save_top3 {
                            let li = lens[i];
                            saved_h[i] = Some(states[..li * d].to_vec());
                        }
                    }
                }
                RerankEngine::Unified { session } => {
                    let mut s = session.lock().unwrap();
                    let out = s.run(ort::inputs![
                        "input_ids" => TensorRef::from_array_view(([b, n], &ids[..]))?,
                        "attention_mask" => TensorRef::from_array_view(([b, n], &mask[..]))?,
                    ])?;
                    let (shape, hidden) = out["last_hidden_state"].try_extract_tensor::<f32>()?;
                    let (_, l6) = out["l6_logits"].try_extract_tensor::<f32>()?;
                    let (_, sl) = out["start_logits"].try_extract_tensor::<f32>()?;
                    let (_, el) = out["end_logits"].try_extract_tensor::<f32>()?;
                    let d = shape[2] as usize;
                    for (j, &i) in chunk.iter().enumerate() {
                        scores[i] = l6[j];
                        if let Some(sp) = spans.get(i).filter(|sp| !sp.is_empty()) {
                            let states = &hidden[j * n * d..(j + 1) * n * d];
                            sent[i] = SENTENCE_HEAD.score_spans(&encs[i], states, d, sp);
                        }
                        if want_spans {
                            let li = lens[i];
                            qa_spans[i] = decode_span(&sl[j * n..j * n + li], &el[j * n..j * n + li], &encs[i], &docs[i]);
                        }
                    }
                }
            }
        }
        if save_top3
            && !docs.is_empty()
            && let RerankEngine::Legacy { span_head: Some(sh), .. } = &self.engine
        {
            let mut top3: Vec<usize> = (0..docs.len()).collect();
            top3.sort_unstable_by(|&a, &b| scores[b].total_cmp(&scores[a]));
            top3.truncate(3);
            let b = top3.len();
            let n = top3.iter().map(|&i| lens[i]).max().unwrap_or(0);
            let mut h_in = vec![0f32; b * n * hidden_d];
            let mut m_in = vec![0i64; b * n];
            let mut t_in = vec![0i64; b * n];
            for (j, &i) in top3.iter().enumerate() {
                let li = lens[i];
                if let Some(h) = &saved_h[i] {
                    h_in[j * n * hidden_d..j * n * hidden_d + li * hidden_d].copy_from_slice(h);
                }
                let seq = encs[i].get_sequence_ids();
                for t in 0..li {
                    m_in[j * n + t] = 1;
                    t_in[j * n + t] = if seq[t] == Some(1) { 1 } else { 0 };
                }
            }
            let mut s = sh.lock().unwrap();
            let out = s.run(ort::inputs![
                "hidden_states" => TensorRef::from_array_view(([b, n, hidden_d], &h_in[..]))?,
                "attention_mask" => TensorRef::from_array_view(([b, n], &m_in[..]))?,
                "token_type_ids" => TensorRef::from_array_view(([b, n], &t_in[..]))?,
            ])?;
            let (_, sl) = out["start_logits"].try_extract_tensor::<f32>()?;
            let (_, el) = out["end_logits"].try_extract_tensor::<f32>()?;
            for (j, &i) in top3.iter().enumerate() {
                let li = lens[i];
                qa_spans[i] = decode_span(&sl[j * n..j * n + li], &el[j * n..j * n + li], &encs[i], &docs[i]);
            }
        }
        Ok((scores, sent, qa_spans))
    }
}

const READER_MAX_TOKENS: usize = 384;
/// Longest answer span the reader may return, in tokens.
const READER_MAX_SPAN: usize = 30;

/// A reader answer: a passage substring and its margin over "no answer" (logit units).
#[derive(Debug, Clone)]
pub struct Span {
    pub text: String,
    pub margin: f32,
}

/// SQuAD2 extractive reader: the best answer span in a passage, or none.
pub struct Reader {
    session: Mutex<Session>,
    tok: Tokenizer,
    types: bool,
}

impl Reader {
    pub fn load(dir: &Path, model: &str, threads: usize) -> Result<Self> {
        let mut tok = tokenizer(dir)?;
        tok.with_truncation(Some(TruncationParams {
            max_length: READER_MAX_TOKENS,
            strategy: TruncationStrategy::OnlySecond,
            ..Default::default()
        }))
        .map_err(|e| anyhow!("{e}"))?;
        tok.with_padding(None);
        let session = session(&dir.join(model), threads)?;
        let types = session.inputs().iter().any(|i| i.name() == "token_type_ids");
        Ok(Self { session: Mutex::new(session), tok, types })
    }

    /// The best span of `passage` answering `question`, if it beats the "no answer" score.
    pub fn read(&self, question: &str, passage: &str) -> Result<Option<Span>> {
        let enc = self.tok.encode((question, passage), true).map_err(|e| anyhow!("{e}"))?;
        let n = enc.get_ids().len();
        let ids: Vec<i64> = enc.get_ids().iter().map(|&x| x as i64).collect();
        let mask: Vec<i64> = enc.get_attention_mask().iter().map(|&x| x as i64).collect();
        let types: Vec<i64> = enc.get_type_ids().iter().map(|&x| x as i64).collect();
        let mut s = self.session.lock().unwrap();
        let out = if self.types {
            s.run(ort::inputs![
                "input_ids" => TensorRef::from_array_view(([1usize, n], &ids[..]))?,
                "attention_mask" => TensorRef::from_array_view(([1usize, n], &mask[..]))?,
                "token_type_ids" => TensorRef::from_array_view(([1usize, n], &types[..]))?,
            ])?
        } else {
            s.run(ort::inputs![
                "input_ids" => TensorRef::from_array_view(([1usize, n], &ids[..]))?,
                "attention_mask" => TensorRef::from_array_view(([1usize, n], &mask[..]))?,
            ])?
        };
        let (_, start) = out["start_logits"].try_extract_tensor::<f32>()?;
        let (_, end) = out["end_logits"].try_extract_tensor::<f32>()?;
        // SQuAD2: the "no answer" score sits on the first token.
        let null = start[0] + end[0];
        let in_passage: Vec<bool> = enc.get_sequence_ids().iter().map(|s| *s == Some(1)).collect();
        let mut best: Option<(f32, usize, usize)> = None;
        for i in (0..n).filter(|&i| in_passage[i]) {
            for j in (i..(i + READER_MAX_SPAN).min(n)).take_while(|&j| in_passage[j]) {
                let sc = start[i] + end[j];
                if best.is_none_or(|b| sc > b.0) {
                    best = Some((sc, i, j));
                }
            }
        }
        let Some((sc, i, j)) = best.filter(|b| b.0 > null) else { return Ok(None) };
        let (a, b) = (enc.get_offsets()[i].0, enc.get_offsets()[j].1);
        let text = passage.get(a..b).unwrap_or_default().trim().to_string();
        Ok((!text.is_empty()).then(|| Span { text, margin: sc - null }))
    }
}
