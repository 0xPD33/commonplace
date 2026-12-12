//! The orchestrator: Route → Retrieve → Compute → Synthesize, with streaming events.

use crate::citations::{self, Segment};
use crate::encoders::{Head, QueryEncoder, Reader, Reranker};
use crate::evidence::{self, Evidence};
use crate::library::{Library, ModelPack};
use crate::llm::{GenParams, GenStats, LlmBackend};
use crate::pack::{ModelRole, normalize_title};
use crate::profiles::{self, ModelProfile};
use crate::prompts;
use crate::retrieval::{Fusion, Hit, RetrievalSettings, Retriever, select_diverse};
use crate::route::{self, Route};
use crate::telemetry::{self, QueryRecord};
use crate::tools::{calc, units, wikidata::PropScore, wikidata::WdFact, wikidata::format_num, wikidata::prop_scores};
use anyhow::{Context, Result, anyhow, ensure};
use serde::{Deserialize, Serialize};
use std::collections::{HashSet, VecDeque};
use std::path::PathBuf;
use regex::Regex;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, LazyLock, Mutex, OnceLock, RwLock};
use std::time::Instant;

#[derive(Debug, Clone)]
pub struct EngineConfig {
    pub library_dir: PathBuf,
    /// Directory with leaf-mt `tokenizer.json` and ONNX file `leaf_model` (relative).
    pub leaf_dir: Option<PathBuf>,
    pub leaf_model: String,
    pub ettin_dir: Option<PathBuf>,
    pub ettin_model: String,
    /// Directory with the extractive reader `tokenizer.json` and ONNX file `reader_model` (relative).
    pub reader_dir: Option<PathBuf>,
    pub reader_model: String,
    pub ort_dylib: Option<PathBuf>,
    pub encoder_threads: usize,
    pub telemetry_path: Option<PathBuf>,
    /// Telemetry lines hold the question. Release builds on a phone keep the timings only.
    pub telemetry_text: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct Settings {
    pub retrieval: RetrievalSettings,
    /// The user's evidence budget; `None` takes the loaded model's (`profiles::ModelProfile::evidence_tokens`).
    pub evidence_tokens: Option<usize>,
    /// Leave out passages whose rerank score is more than this below the best one (keeps at least 3).
    pub evidence_score_gap: Option<f32>,
    /// Answer "how do I" questions with `prompts::how_to_system`. On 34 how-to questions it raised the judge's mean
    /// from 4.18 to 4.90 of 10 (eval run `v2-A-ref`); the model's own steps show as unverified.
    pub how_to_steps: bool,
    pub max_answer_tokens: u32,
    /// Let the model rewrite each message into a standalone, typo-free search query first.
    pub rewrite: bool,
    /// Use a model's drafter pack when it has one. A model load reads this.
    pub speculative: bool,
    pub use_compute: bool,
    pub use_cards: bool,
    pub llm_threads: u32,
    /// Reasoning-token cap in thinking mode (~14 tok/s on a warm Pixel: 256 tokens ≈ 18 s).
    pub think_budget: u32,
    /// A reformat request that links a name still rewrites the last answer when the follow-up head reads that it
    /// needs the last turn ("in simpler words?" links "Simplicity"). Off: any linked name makes it a question.
    pub reformat_followup: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            retrieval: RetrievalSettings::default(),
            evidence_tokens: None,
            evidence_score_gap: None,
            how_to_steps: true,
            max_answer_tokens: 400,
            // Off: on the Pixel it doubles the card time (2.0 vs 1.0 s) and did not raise the seeds score (docs/BENCHMARKS.md).
            rewrite: false,
            speculative: true,
            use_compute: true,
            use_cards: true,
            llm_threads: 4,
            think_budget: 256,
            reformat_followup: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Turn {
    pub query: String,
    pub answer: String,
    /// The answer's numbered sources; a reformat keeps them, so its citations stay valid.
    #[serde(default)]
    pub sources: Vec<SourceRef>,
}

/// What a message asks for: a question to search and answer, a rewrite of the last answer ("make it
/// shorter"), or small talk. The turn-kind head decides (`encoders::Head::turn`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize)]
pub enum TurnKind {
    #[default]
    Question,
    Reformat,
    Chat,
}

/// The rewrite model's reading of a question: a standalone search query, its topics, and whether it
/// compares things.
struct Rewrite {
    compare: bool,
    query: String,
    topics: Vec<String>,
}

#[derive(Debug, Clone, Default)]
pub struct AskRequest {
    pub query: String,
    pub history: Vec<Turn>,
    /// Let the model reason before it answers (slower; capped by `Settings::think_budget`).
    pub think: bool,
    /// Pack ids this question searches (retrieval, entity linking, Wikidata). Empty: every enabled pack.
    pub packs: Vec<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum Stage {
    Searching,
    Reading,
    Computing,
    Thinking,
    Writing,
    Done,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SourceRef {
    /// Citation number, or 0 on the instant card before evidence is numbered.
    pub n: u32,
    pub pack_id: String,
    pub pack_title: String,
    pub passage_id: u32,
    pub article_id: u32,
    pub title: String,
    pub section: String,
    pub snippet: String,
    pub score: f32,
    /// The pack's license and the article's web page, for the source list. Empty when unknown.
    #[serde(default)]
    pub license: String,
    #[serde(default)]
    pub source_url: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct CardPassage {
    pub source: SourceRef,
    pub text: String,
    pub highlight: String,
    pub from_cards: bool,
}

/// Reader margin (answer vs "no answer" logits) a span needs to be shown. It filters weak spans but not
/// confident wrong ones (seen: 17.4 for a wrong answer), so the UI always names the source.
const FEATURED_MIN_MARGIN: f32 = 3.0;

/// Intent-head probability of "compare" at which a question that names two things compares them, and a
/// follow-up that names one thing is compared with the last topic: "Is France bigger?" scores 0.38, "How big
/// is France?" 0.03. "Is Saturn bigger than Neptune?" scores 0.38 though it reads more like calc (0.45).
const COMPARE_PROB: f32 = 0.25;

/// Follow-up-head probability at which a message that names nothing continues a last question that named
/// exactly one thing ("How many books did he write?" after "Who is Stephen King?"). New topics after such a
/// question scored up to 0.29 in the conversation set; the head's own bar is 0.5.
const FOLLOW_UP_LOW: f32 = 0.35;

/// `wikidata::prop_scores` score at which the question asks about a property. In a 77-question check, the
/// asked property of 43 of 47 answerable questions was among an entity's 3 best facts at this score or above.
const FACT_RELEVANCE: f32 = 0.10;
/// The same for the best passage's entity, which the question may not be about ("part of" scores 0.105 for
/// "When was the US created?" and the article "History of the United States").
const GUESSED_FACT_RELEVANCE: f32 = 0.15;
/// Item-valued facts per entity that a Wikidata hop follows, best match first.
const HOP_BRIDGES: usize = 8;
/// Reranker score at which a hop's chain of facts is relevant. In a check on 155 seed and conversation turns,
/// the three right chains scored 11.0 to 11.6, the best wrong one 10.0 ("2016 United States presidential
/// election — country: United States. United States — head of government: Donald Trump").
const HOP_RELEVANCE: f32 = 10.5;
/// Reranker margin (logits) by which the answer before the last must read closer to a follow-up to be its topic.
/// On 39 held-out and phone follow-ups whose topic was in only one of the two turns, it picked the older turn
/// for 7 of 10 that needed it and wrongly for 2 of 29 that did not. At 1.0 "Compare it with Canada" (1.09) left Australia.
const REFERENT_MARGIN: f32 = 1.5;
/// Asked-about facts per entity in the evidence.
const FACTS_PER_ENTITY: usize = 3;
/// Numbers every compared entity has, in the evidence of a comparison.
const SHARED_NUMBERS: usize = 3;
/// `wikidata::prop_scores` score of the best quantity at which a question without its names asks for a number
/// ("which was bigger, the or the ?" 0.189, "compare and" 0.120). Set on 26 comparisons; on 22 others it let
/// through 12 of 12 that ask for a number and 1 of 10 that do not.
const NUMBER_ASKED: f32 = 0.16;
/// Thermal headroom above which the model uses one thread less. In a 75-question Pixel session it stayed at 0.89–0.90
/// from the tenth question on, and prefill fell from 75 to 23 tok/s.
const HOT_HEADROOM: f32 = 0.85;
/// Longer questions get an error: they would crowd out the sources and the answer in the model's context.
const MAX_QUESTION_CHARS: usize = 4000;
/// A large evidence setting never cuts the evidence below this to make room for the answer.
const MIN_EVIDENCE_TOKENS: usize = 200;
/// Thermal headroom above which the evidence shrinks. On the Pixel 10, prefill already fell to 47–61 tok/s at
/// 0.76 (92 tok/s cool).
const WARM_HEADROOM: f32 = 0.70;
/// The evidence budget of a warm phone: the evidence is most of the new prompt, and prefill sets the first word.
const HOT_EVIDENCE_TOKENS: usize = 400;
/// The budgets of `ModelProfile::lean`. A warm phone read 400 already, and on 142 questions 400 held. With its own prompt,
/// how-to at 450 scored level with today's 500 and cited 3.29 against 1.19 times (docs/BENCHMARKS.md, 2026-11-05).
const LEAN_EVIDENCE_TOKENS: usize = 400;
const LEAN_HOW_TO_EVIDENCE_TOKENS: usize = 450;

/// Featured snippet: a short answer span, the sentence around it, and where it came from.
#[derive(Debug, Clone, Serialize)]
pub struct Featured {
    pub text: String,
    pub sentence: String,
    pub source: SourceRef,
    pub margin: f32,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct Card {
    pub query: String,
    pub top: Option<CardPassage>,
    pub facts: Vec<WdFact>,
    pub computed: Vec<String>,
    pub sources: Vec<SourceRef>,
    pub entities: Vec<String>,
    pub card_ms: f64,
    /// Featured snippet: the reader's answer span, set in a second `Card` event.
    pub featured: Option<Featured>,
}

#[derive(Debug, Clone)]
pub enum Event {
    Stage { stage: Stage, detail: String },
    Card(Card),
    Sources(Vec<SourceRef>),
    /// The model's reasoning so far (thinking mode); `done` when the answer starts.
    Thinking { text: String, done: bool },
    /// `raw` is the model text so far; `segments` is the checked rendering of it.
    Answer { segments: Vec<Segment>, raw: String, done: bool },
}

pub trait EventSink: Send + Sync {
    fn event(&self, e: Event);
    fn cancelled(&self) -> bool {
        false
    }
    /// The flag behind `cancelled`, for a backend that can stop in the middle of a prefill.
    fn cancel_flag(&self) -> Option<Arc<AtomicBool>> {
        None
    }
}

#[derive(Debug, Clone)]
pub struct AskOutcome {
    pub kind: TurnKind,
    pub card: Card,
    pub sources: Vec<SourceRef>,
    pub segments: Vec<Segment>,
    pub record: QueryRecord,
}

#[derive(Debug, Clone, Deserialize)]
struct Calc {
    label: String,
    expr: String,
}

#[derive(Debug, Clone, Deserialize)]
struct Calcs {
    #[serde(default)]
    calcs: Vec<Calc>,
}

/// Parse the first JSON object in `s` (tolerant of prose around it).
fn parse_json<T: for<'de> Deserialize<'de>>(s: &str) -> Option<T> {
    let (a, b) = (s.find('{')?, s.rfind('}')?);
    serde_json::from_str(&s[a..=b]).ok()
}

/// Takes the model pack, its drafter file if it has one and should use it, and the thread count.
pub type LlmLoader = Box<dyn Fn(&ModelPack, Option<PathBuf>, u32) -> Result<Arc<dyn LlmBackend>> + Send + Sync>;

pub struct Engine {
    pub cfg: EngineConfig,
    lib: RwLock<Arc<Library>>,
    enc: Option<QueryEncoder>,
    rr: Option<Reranker>,
    reader: OnceLock<Option<Reader>>,
    llm: RwLock<Option<(ModelRole, Arc<dyn LlmBackend>)>>,
    /// The loaded model's defaults; set with the model.
    profile: RwLock<&'static ModelProfile>,
    loader: Option<LlmLoader>,
    pub settings: RwLock<Settings>,
    recent: Mutex<VecDeque<QueryRecord>>,
    thermal: Mutex<Option<f32>>,
}

const RECENT: usize = 20;

impl Engine {
    pub fn new(cfg: EngineConfig, loader: Option<LlmLoader>) -> Result<Self> {
        let needs_ort = cfg.leaf_dir.is_some() || cfg.ettin_dir.is_some() || cfg.reader_dir.is_some();
        if needs_ort {
            crate::encoders::init_ort(cfg.ort_dylib.as_deref())?;
        }
        // The reranker needs nothing from the library, so it loads while it opens. The extractive reader loads on
        // first use so startup does not pay its load time or RAM.
        let (lib, enc, rr) = std::thread::scope(|s| -> Result<_> {
            let rr = s.spawn(|| cfg.ettin_dir.as_ref().map(|d| Reranker::load(d, &cfg.ettin_model, cfg.encoder_threads)).transpose());
            let lib = Library::open(&cfg.library_dir);
            let enc = lib.as_ref().ok().and_then(|lib| {
                let dims = lib.embedder.as_ref().map(|e| e.dims as usize).unwrap_or(512);
                cfg.leaf_dir.as_ref().map(|d| QueryEncoder::load(d, &cfg.leaf_model, cfg.encoder_threads, dims))
            });
            let rr = rr.join().map_err(|_| anyhow::anyhow!("the reranker load panicked"))??;
            Ok((lib?, enc.transpose()?, rr))
        })?;
        Ok(Self {
            cfg,
            lib: RwLock::new(Arc::new(lib)),
            enc,
            rr,
            reader: OnceLock::new(),
            llm: RwLock::new(None),
            profile: RwLock::new(&profiles::DEFAULT),
            loader,
            settings: RwLock::new(Settings::default()),
            recent: Mutex::new(VecDeque::new()),
            thermal: Mutex::new(None),
        })
    }

    fn reader(&self) -> Option<&Reader> {
        self.reader
            .get_or_init(|| {
                self.cfg
                    .reader_dir
                    .as_deref()
                    .and_then(|d| Reader::load(d, &self.cfg.reader_model, self.cfg.encoder_threads).inspect_err(|e| log::warn!("reader load failed: {e:#}")).ok())
            })
            .as_ref()
    }

    /// Stage 2b: extractive span in the top passages. Emits an updated card when a span passes agreement.
    fn run_reader(&self, lib: &Library, query: &str, hits: &[Hit], mut card: Card, sink: &dyn EventSink) -> Option<(f64, Option<Card>)> {
        let t = Instant::now();
        let ms = |t: Instant| t.elapsed().as_secs_f64() * 1000.0;
        let mut best: Option<(crate::encoders::Span, &Hit)> = None;
        if self.rr.as_ref().is_some_and(|r| r.has_spans()) {
            for h in hits.iter().take(3) {
                if let Some(span) = &h.span
                    && best.as_ref().is_none_or(|b| span.margin > b.0.margin)
                {
                    best = Some((span.clone(), h));
                }
            }
        } else {
            let reader = self.reader()?;
            for h in hits.iter().take(3) {
                if sink.cancelled() {
                    return Some((ms(t), None));
                }
                if let Ok(Some(span)) = reader.read(query, &h.passage.text)
                    && best.as_ref().is_none_or(|b| span.margin > b.0.margin)
                {
                    best = Some((span, h));
                }
            }
        }
        let elapsed = ms(t);
        if sink.cancelled() {
            return Some((elapsed, None));
        }
        // Agreement: the span must appear in two passages or in a Wikidata fact.
        // One passage alone can name the wrong claimant ("John W. Starr" invented a light bulb too).
        let agrees = |span: &str| {
            let s = span.to_lowercase();
            // A lone common word ("two") agrees with everything; a name or a number is specific.
            let specific = span.chars().any(|c| c.is_uppercase() || c.is_ascii_digit());
            specific
                && (hits.iter().filter(|h| h.passage.text.to_lowercase().contains(&s)).count() >= 2
                    || card.facts.iter().any(|f| f.value.to_lowercase().contains(&s)))
        };
        let updated = best.filter(|(s, _)| s.margin >= FEATURED_MIN_MARGIN && agrees(&s.text)).map(|(span, h)| {
            let sentence = crate::text::sentences(&h.passage.text).into_iter().find(|s| s.contains(&span.text)).unwrap_or(&span.text).to_string();
            if let Some(top) = card.top.as_mut().filter(|t| t.source.passage_id == h.pid && t.source.pack_id == lib.packs[h.pack as usize].manifest.pack_id && !t.from_cards) {
                top.highlight = sentence.clone();
            }
            card.featured = Some(Featured { text: span.text, sentence, margin: span.margin, source: Self::source_ref(lib, h, 0) });
            sink.event(Event::Card(card.clone()));
            card
        });
        Some((elapsed, updated))
    }

    pub fn library(&self) -> Arc<Library> {
        self.lib.read().unwrap().clone()
    }

    /// The fused pool the reranker would see for `query` (no rewrite, no follow-up context), in fusion
    /// order with the reranker's scores. Builds reranker training data (`commonplace pool`).
    /// With `depth`, the learned-fusion candidates (`Retriever::candidate_dump`) with their features.
    pub fn pool_with(&self, query: &str, depth: Option<usize>) -> Result<(Arc<Library>, Vec<(Hit, Vec<f32>)>)> {
        let lib = self.library();
        let s = self.settings.read().unwrap().clone();
        let route = route::route(&lib, query, self.rr.as_ref(), &[], &[]);
        let retriever = Retriever { lib: &lib, enc: self.enc.as_ref(), rr: self.rr.as_ref(), s: &s.retrieval, scope: &[], query_emb: None, intent_probs: None, want_spans: false };
        let mut st = Default::default();
        let mut hits = match depth {
            Some(d) => retriever.candidate_dump(&route.query, &route.entities, d)?,
            None => retriever.fused(&route.query, &route.entities, &mut st)?.into_iter().map(|h| (h, vec![])).collect(),
        };
        if let Some(rr) = self.rr.as_ref().filter(|_| s.retrieval.use_rerank) {
            let s_head = s.retrieval.sentence_head;
            let docs: Vec<String> = hits.iter().map(|h| h.0.rerank_text()).collect();
            let spans: Vec<Vec<(usize, usize)>> = if s_head { hits.iter().map(|h| evidence::piece_spans(&h.0)).collect() } else { vec![] };
            let (scores, sents) = rr.score_spans(query, &docs, &spans)?;
            for ((h, s), sent) in hits.iter_mut().zip(scores).zip(sents) {
                h.0.rerank = Some(s);
                h.0.sentence_scores = s_head.then_some(sent);
            }
        }
        Ok((lib, hits))
    }

    /// Re-scan the pack directory (after an import or removal). Keeps the loaded LLM.
    pub fn reload_library(&self) -> Result<()> {
        let lib = Library::open(&self.cfg.library_dir)?;
        *self.lib.write().unwrap() = Arc::new(lib);
        Ok(())
    }

    /// Switch a knowledge or Wikidata pack on or off, then reload. Keeps the loaded LLM.
    pub fn set_pack_enabled(&self, pack_id: &str, enabled: bool) -> Result<()> {
        let lib = self.library();
        let known = lib.packs.iter().map(|p| &p.manifest).chain(lib.wikidata.iter().map(|(m, _)| m)).chain(&lib.disabled).any(|m| m.pack_id == pack_id);
        ensure!(known, "{pack_id} is not an installed knowledge or Wikidata pack");
        Library::set_enabled(&self.cfg.library_dir, pack_id, enabled)?;
        self.reload_library()
    }

    /// Index a document the user added (text per page) as a knowledge pack and reload the library.
    /// Keeps the loaded LLM. `progress(done, total)` counts embedded passages. Returns the pack id.
    pub fn add_document(&self, title: &str, pages: &[String], progress: &mut dyn FnMut(usize, usize)) -> Result<String> {
        let enc = self.enc.as_ref().ok_or_else(|| anyhow!("the search model is not installed"))?;
        let id = crate::userdoc::build(&self.cfg.library_dir, title, pages, enc, progress)?;
        self.reload_library()?;
        Ok(id)
    }

    /// Index or replace a linked folder of documents as one knowledge pack (`folder-<hash>`) and reload the library.
    pub fn sync_folder(
        &self,
        pack_id: &str,
        title: &str,
        docs: &[crate::userdoc::FolderDocument],
        progress: &mut dyn FnMut(usize, usize),
    ) -> Result<()> {
        let enc = self.enc.as_ref().ok_or_else(|| anyhow!("the search model is not installed"))?;
        let old = crate::userdoc::build_folder(&self.cfg.library_dir, pack_id, title, docs, enc, progress)?;
        self.reload_library()?;
        if let Some(dir) = old {
            let _ = std::fs::remove_dir_all(dir);
        }
        Ok(())
    }

    pub fn set_llm(&self, role: ModelRole, llm: Option<Arc<dyn LlmBackend>>) {
        *self.llm.write().unwrap() = llm.map(|l| (role, l));
    }

    /// The defaults of the model set with `set_llm`; `load_model` sets them itself.
    pub fn set_profile(&self, p: &'static ModelProfile) {
        *self.profile.write().unwrap() = p;
    }

    pub fn profile(&self) -> &'static ModelProfile {
        *self.profile.read().unwrap()
    }

    /// The user's settings as a question reads them under the loaded model's profile.
    fn question_settings(&self) -> Settings {
        let mut s = self.settings.read().unwrap().clone();
        if !self.profile().learned_search {
            s.retrieval.sentence_head = false;
            s.retrieval.fusion = Fusion::Rrf;
            s.reformat_followup = false;
        }
        s
    }

    pub fn llm(&self) -> Option<(ModelRole, Arc<dyn LlmBackend>)> {
        self.llm.read().unwrap().clone()
    }

    /// Load the model pack with `role` through the configured loader, unloading the current one first.
    pub fn load_model(&self, role: ModelRole) -> Result<()> {
        let loader = self.loader.as_ref().context("no model loader configured")?;
        let lib = self.library();
        let mp = lib.model(&role).with_context(|| format!("no {role:?} model installed"))?;
        *self.llm.write().unwrap() = None;
        let (threads, rewrite, speculative) = {
            let s = self.settings.read().unwrap();
            (s.llm_threads, s.rewrite, s.speculative)
        };
        let llm = loader(mp, lib.drafter_for(mp).filter(|_| speculative), threads)?;
        self.set_profile(mp.profile());
        Self::warm_up(llm.as_ref(), &lib.snapshot_date(), rewrite, self.profile().lean);
        *self.llm.write().unwrap() = Some((role, llm));
        Ok(())
    }

    /// Prefill the fixed answer prompt once, and the rewrite prompt when that step is on, so the first
    /// question does not pay for them (the backend caches a system prompt's state after its first use, and
    /// with a state directory loads the answer prompt's state from disk instead of prefilling it).
    /// Seconds on a phone CPU.
    pub fn warm_up(llm: &dyn LlmBackend, snapshot_date: &str, rewrite: bool, lean: bool) {
        let one = GenParams::greedy(1);
        if rewrite {
            let _ = llm.generate(prompts::REWRITE_SYSTEM, "Message: hello", &one, &mut |_| false);
        }
        let answer = GenParams { keep_prefix: true, ..one };
        let _ = llm.generate(&prompts::synthesis_system(snapshot_date, lean), "Question: hello", &answer, &mut |_| false);
    }

    pub fn unload_model(&self) {
        *self.llm.write().unwrap() = None;
    }

    pub fn set_thermal_headroom(&self, h: Option<f32>) {
        *self.thermal.lock().unwrap() = h;
    }

    pub fn recent(&self) -> Vec<QueryRecord> {
        self.recent.lock().unwrap().iter().cloned().collect()
    }

    fn source_ref(lib: &Library, h: &Hit, n: u32) -> SourceRef {
        let pack = &lib.packs[h.pack as usize].manifest;
        let snippet: String = h.passage.text.chars().take(160).collect();
        SourceRef {
            n,
            pack_id: pack.pack_id.clone(),
            pack_title: pack.title.clone(),
            passage_id: h.pid,
            article_id: h.article.id,
            title: h.article.title.clone(),
            section: h.passage.section_path.clone(),
            snippet,
            score: h.score(),
            license: pack.license.clone(),
            source_url: crate::pack::source_url(&pack.pack_id, &h.article.title, h.article.url_title.as_deref().unwrap_or_default()).unwrap_or_default(),
        }
    }

    /// The history turn a follow-up refers to: the last one, unless the one before reads clearly closer to the
    /// message ("Was he also a singer?" two turns after Louis Armstrong, with a sum in between). The reranker reads
    /// the message against the first sentence of each answer. An expand request always means the last turn.
    fn referent(&self, history: &[Turn], message: &str, expand: bool) -> usize {
        let last = history.len().saturating_sub(1);
        let Some(rr) = self.rr.as_ref().filter(|_| !expand && history.len() >= 2) else { return last };
        let first = |t: &Turn| claims(&t.answer).into_iter().next().unwrap_or_default();
        match rr.score(message, &[first(&history[last - 1]), first(&history[last])]) {
            Ok(s) if s[0] > s[1] + REFERENT_MARGIN => last - 1,
            _ => last,
        }
    }

    /// A Wikidata entity in the source list: its facts are the snippet, and the QID is the passage and article id.
    fn wikidata_ref(lib: &Library, w: &evidence::WdSource) -> SourceRef {
        let (pack_id, pack_title, license) = lib.wikidata.as_ref().map(|(m, _)| (m.pack_id.clone(), m.title.clone(), m.license.clone())).unwrap_or_default();
        let f = &w.facts[0];
        SourceRef {
            n: w.n,
            pack_id,
            pack_title,
            passage_id: f.qid_num(),
            article_id: f.qid_num(),
            title: f.entity.clone(),
            section: String::new(),
            snippet: w.shown.join("; ").chars().take(160).collect(),
            score: 0.0,
            license,
            source_url: format!("https://www.wikidata.org/wiki/{}", f.qid),
        }
    }

    /// The Wikidata pack, unless a pack scope leaves it out.
    fn wikidata<'a>(lib: &'a Library, scope: &[String]) -> Option<&'a crate::tools::wikidata::WikidataDb> {
        let (m, wd) = lib.wikidata.as_ref()?;
        (scope.is_empty() || scope.contains(&m.pack_id)).then_some(wd)
    }

    /// The card's facts and the evidence's facts. The card shows up to `total` facts of the named entities,
    /// those the question asks about first. The evidence keeps only the asked-about facts and, for a
    /// comparison, the numbers every entity has. `scores` are `wikidata::prop_scores` of the question.
    fn wikidata_facts(lib: &Library, route: &Route, top: Option<&Hit>, scores: &[PropScore], compare: bool, total: usize, scope: &[String]) -> (Vec<WdFact>, Vec<WdFact>) {
        let Some(wd) = Self::wikidata(lib, scope) else { return (vec![], vec![]) };
        let mut qids: Vec<&str> = route.entities.iter().filter_map(|e| e.article.qid.as_deref()).collect();
        let named = qids.len();
        // The best passage's article joins with the facts the question clearly asks about: the question may name
        // nothing, or name something else ("the inventor of the World Wide Web").
        if let Some(q) = top.and_then(|h| h.article.qid.as_deref()).filter(|q| !qids.contains(q) && !scores.is_empty()) {
            qids.push(q);
        }
        if qids.is_empty() {
            return (vec![], vec![]);
        }
        let all: Vec<Vec<WdFact>> = qids
            .iter()
            .map(|q| {
                wd.facts(q, 40)
                    .unwrap_or_default()
                    .into_iter()
                    // "Malta — country: Malta" and class labels tell the reader nothing.
                    .filter(|f| f.value != f.entity && !matches!(f.label.as_str(), "instance of" | "official name" | "country"))
                    .collect()
            })
            .collect();
        let score = |f: &WdFact| scores.iter().find(|s| s.id == f.pid).map(|s| s.score);
        let asked = |f: &WdFact| score(f).filter(|s| *s >= FACT_RELEVANCE);
        let bar = |i: usize| if i < named { FACT_RELEVANCE } else { GUESSED_FACT_RELEVANCE };
        let shared = |f: &WdFact| all[..named].iter().all(|o| o.iter().any(|g| g.pid == f.pid));
        let mut card = Vec::new();
        let mut evidence = Vec::new();
        let per = (total / named.max(1)).max(3);
        // A comparison lines up the numbers every named entity has, best match first.
        let mut numbers: Vec<&WdFact> = if named >= 2 && compare { all[0].iter().filter(|f| f.value_num.is_some() && shared(f)).collect() } else { vec![] };
        numbers.sort_by(|a, b| score(b).unwrap_or(f32::MIN).total_cmp(&score(a).unwrap_or(f32::MIN)));
        numbers.truncate(SHARED_NUMBERS);
        for (i, facts) in all.iter().enumerate() {
            let mut facts = facts.clone();
            // Asked-about facts first (best first), then properties every entity has (so a comparison lines
            // up), then the pack's priority order (stable sort).
            facts.sort_by(|a, b| {
                let key = |f: &WdFact| (-asked(f).unwrap_or(f32::NEG_INFINITY), !shared(f));
                let (x, y) = (key(a), key(b));
                x.0.total_cmp(&y.0).then(x.1.cmp(&y.1))
            });
            let picked: Vec<&WdFact> = if scores.is_empty() {
                facts.iter().take(per).collect()
            } else {
                let mut p: Vec<&WdFact> = facts.iter().filter(|f| score(f).is_some_and(|s| s >= bar(i))).take(FACTS_PER_ENTITY).collect();
                if i < named {
                    let lined_up: Vec<&WdFact> = facts.iter().filter(|f| numbers.iter().any(|n| n.pid == f.pid) && !p.iter().any(|g| g.pid == f.pid)).collect();
                    p.extend(lined_up);
                }
                p
            };
            evidence.extend(picked.into_iter().cloned());
            if i < named {
                card.extend(facts.into_iter().take(per));
            } else if named == 0 {
                card.extend(evidence.iter().cloned());
            }
        }
        card.truncate(total.max(per));
        if scores.is_empty() {
            evidence = card.clone();
        }
        (card, evidence)
    }

    /// The property the question asks about most, when no entity has it, from an entity one item-valued fact
    /// away: "the country that hosted the 1964 Summer Olympics" gives "country: Japan", then Japan's "highest
    /// point". Returns the bridge fact and the asked fact when the reranker finds the chain relevant.
    fn wikidata_hop(lib: &Library, rr: &Reranker, route: &Route, top: Option<&Hit>, scores: &[PropScore], scope: &[String]) -> Result<Vec<WdFact>> {
        let Some(wd) = Self::wikidata(lib, scope) else { return Ok(vec![]) };
        let Some(want) = scores.iter().filter(|s| !s.id.contains('/')).max_by(|a, b| a.score.total_cmp(&b.score)).filter(|s| s.score >= FACT_RELEVANCE) else {
            return Ok(vec![]);
        };
        let mut qids: Vec<&str> = route.entities.iter().filter_map(|e| e.article.qid.as_deref()).collect();
        if let Some(q) = top.and_then(|h| h.article.qid.as_deref()).filter(|q| !qids.contains(q)) {
            qids.push(q);
        }
        let raw: Vec<Vec<WdFact>> = qids.iter().map(|q| wd.facts(q, 40).unwrap_or_default()).collect();
        if raw.iter().flatten().any(|f| f.pid == want.id) {
            return Ok(vec![]);
        }
        let score = |f: &WdFact| scores.iter().find(|s| s.id == f.pid).map_or(f32::MIN, |s| s.score);
        let mut chains: Vec<[WdFact; 2]> = Vec::new();
        'entities: for facts in &raw {
            // A class's facts do not hold for its members.
            let mut bridges: Vec<&WdFact> = facts.iter().filter(|f| f.value_num.is_none() && f.value != f.entity && !matches!(f.pid.as_str(), "P31" | "P279")).collect();
            bridges.sort_by(|a, b| score(b).total_cmp(&score(a)));
            for b in bridges.into_iter().take(HOP_BRIDGES) {
                for v in b.value.split(", ") {
                    let found = lib.scoped(scope).filter_map(|(_, p)| p.meta.lookup_title(&normalize_title(v)).ok().flatten()).max_by_key(|a| a.popularity);
                    let Some(q) = found.and_then(|a| a.qid).filter(|q| *q != b.qid) else { continue };
                    let asked = wd.facts(&q, 100).unwrap_or_default().into_iter().find(|f| f.pid == want.id && !f.value.split(", ").any(|v| v == b.entity));
                    if let Some(f) = asked {
                        chains.push([b.clone(), f]);
                        continue 'entities;
                    }
                }
            }
        }
        if chains.is_empty() {
            return Ok(vec![]);
        }
        let docs: Vec<String> = chains.iter().map(|[b, f]| format!("{}. {}", b.line(), f.line())).collect();
        let rel = rr.score(&route.query, &docs)?;
        let best = (0..chains.len()).max_by(|&a, &b| rel[a].total_cmp(&rel[b])).filter(|&i| rel[i] >= HOP_RELEVANCE);
        Ok(best.map(|i| chains.swap_remove(i).to_vec()).unwrap_or_default())
    }

    /// Ratios, differences and derived values (population density) from Wikidata numbers, computed in Rust,
    /// for the number the question asks about. Entities keep their order in the question, so "Russia than
    /// France" divides Russia by France.
    fn wikidata_calcs(lib: &Library, route: &Route, scores: &[PropScore], scope: &[String]) -> Vec<String> {
        let Some(wd) = Self::wikidata(lib, scope) else { return vec![] };
        let lower = route.query.to_lowercase();
        let mut ents: Vec<(usize, &str, Vec<WdFact>)> = route
            .entities
            .iter()
            .filter_map(|e| {
                let facts = wd.facts(e.article.qid.as_deref()?, 60).ok()?;
                Some((lower.find(&e.surface.to_lowercase()).unwrap_or(usize::MAX), e.article.title.as_str(), facts))
            })
            .collect();
        ents.sort_by_key(|e| e.0);
        let pid_num = |facts: &[WdFact], pid: &str| {
            facts.iter().find(|f| f.pid == pid).and_then(|f| {
                let v = f.value_num?;
                Some((v, f.value.strip_prefix(&format_num(v)).unwrap_or("").trim().to_string()))
            })
        };
        // (value, unit) of a property, or of a ratio of two ("P1082/P2046").
        let value = |facts: &[WdFact], id: &str| match id.split_once('/') {
            Some((a, b)) => {
                let ((x, _), (y, uy)) = (pid_num(facts, a)?, pid_num(facts, b)?);
                (y > 0.0).then(|| (x / y, format!("per {uy}").trim().to_string()))
            }
            None => pid_num(facts, id),
        };
        // Each entity's best-matching number. A comparison needs the same one for both: "How far is Mars from
        // the Sun?" matches the distance, which only Mars has, so the areas are not compared.
        let best = |facts: &[WdFact]| scores.iter().filter(|s| value(facts, s.id).is_some()).max_by(|a, b| a.score.total_cmp(&b.score));
        // A small ratio keeps its digits for `format_num`: Malta's area is not 0 times Russia's.
        let round2 = |x: f64| if x.abs() < 0.01 { x } else { (x * 100.0).round() / 100.0 };
        let mut out = Vec::new();
        // "Walking 5 km an hour, how long …": the user's speed, not a Wikidata one ("walking: speed 0.9 m/s"),
        // over each entity's best-matching length.
        let asks_time = ["how long", "how much time", "how many hours", "how many days"].iter().any(|w| lower.contains(w));
        if let Some((mps, speed)) = units::speed_in(&route.query).filter(|_| asks_time) {
            for (_, name, facts) in &ents {
                let len = scores
                    .iter()
                    .filter_map(|s| pid_num(facts, s.id).and_then(|(v, u)| Some((s, v, units::metres(v, &u)?, u))))
                    .max_by(|a, b| a.0.score.total_cmp(&b.0.score));
                if let Some((s, v, m, u)) = len {
                    let h = m / mps / 3600.0;
                    out.push(format!("{} of {name} ÷ {speed} = {} {u} ÷ {speed} = {} hours = {} days", s.label, format_num(v), format_num(round2(h)), format_num(round2(h / 24.0))));
                }
            }
        }
        let Some(prop) = ents.first().and_then(|(_, _, f)| best(f)).filter(|p| p.score >= FACT_RELEVANCE) else { return out };
        let label = prop.label;
        if let Some((pa, pb)) = prop.id.split_once('/') {
            for (_, name, facts) in &ents {
                if let (Some((x, ux)), Some((y, uy)), Some((v, u))) = (pid_num(facts, pa), pid_num(facts, pb), value(facts, prop.id)) {
                    let ux = if ux.is_empty() { String::new() } else { format!(" {ux}") };
                    out.push(format!("{label} of {name} = {}{ux} ÷ {} {uy} = {} {u}", format_num(x), format_num(y), format_num(round2(v))));
                }
            }
        }
        if let [(_, a, fa), (_, b, fb), ..] = ents.as_slice()
            && best(fb).is_some_and(|p| p.id == prop.id)
            && let (Some((x, ux)), Some((y, uy))) = (value(fa, prop.id), value(fb, prop.id))
            && ux == uy
            && y != 0.0
        {
            let unit = if ux.is_empty() { String::new() } else { format!(" {ux}") };
            out.push(format!("{label} of {a} ÷ {label} of {b} = {}", format_num(round2(x / y))));
            out.push(format!("{label} of {a} − {label} of {b} = {}{unit}", format_num(round2(x - y))));
            // In words too: the model misreads a negative difference ("Is France bigger?" → "Yes").
            let rel = if x > y { "greater than" } else if x < y { "less than" } else { "equal to" };
            out.push(format!("{label} of {a} is {rel} {label} of {b}"));
        }
        out
    }

    /// The turn-kind head's label for a message, and the kind of turn the engine makes of it.
    pub fn turn(&self, lib: &Library, req: &AskRequest) -> Result<(&'static str, TurnKind)> {
        let emb = self.enc.as_ref().map(|e| e.encode(&req.query)).transpose()?;
        Ok(self.turn_from(lib, req, emb.as_deref()))
    }

    /// [`Self::turn`] with the message's embedding already made; `None` when no search model is installed.
    fn turn_from(&self, lib: &Library, req: &AskRequest, emb: Option<&[f32]>) -> (&'static str, TurnKind) {
        let Some(emb) = emb else { return ("question", TurnKind::Question) };
        let label = Head::turn().classify(emb);
        // "How do I reverse a list in Python?" reads like "as a list", but names a thing and stands alone. A
        // name alone is no proof: "in simpler words?" links to "Simplicity", yet the follow-up head reads that it
        // needs the last turn.
        let follows = self.question_settings().reformat_followup && Head::follow_up().classify(emb) == "followup";
        let stands_alone = || !follows && !route::link_entities(lib, &req.query, &req.packs).is_empty();
        (label, match label {
            "reformat" if !req.history.is_empty() && !stands_alone() => TurnKind::Reformat,
            "chat" => TurnKind::Chat,
            "check" if req.history.is_empty() => TurnKind::Chat,
            _ => TurnKind::Question,
        })
    }

    pub fn ask(&self, req: &AskRequest, sink: &dyn EventSink) -> Result<AskOutcome> {
        let chars = req.query.chars().count();
        ensure!(chars <= MAX_QUESTION_CHARS, "This question is too long: {chars} characters. The limit is {MAX_QUESTION_CHARS}.");
        let t0 = Instant::now();
        let ms = |t: Instant| t.elapsed().as_secs_f64() * 1000.0;
        let lib = self.library();
        let s = self.question_settings();
        let llm = self.llm();
        let mut rec = QueryRecord {
            ts_ms: telemetry::now_ms(),
            query: req.query.clone(),
            think: req.think,
            build: telemetry::BUILD.to_string(),
            thermal_headroom: *self.thermal.lock().unwrap(),
            model_id: llm.as_ref().map(|(_, l)| l.id()),
            profile: self.profile().name.to_string(),
            ..Default::default()
        };
        let stage = |rec: &mut QueryRecord, st: Stage, detail: String| {
            rec.stages.push((format!("{st:?}"), ms(t0)));
            sink.event(Event::Stage { stage: st, detail });
        };
        let finish = |mut rec: QueryRecord, segments: Vec<Segment>, sources: Vec<SourceRef>, card: Card| {
            rec.total_ms = ms(t0);
            rec.peak_rss_mb = telemetry::peak_rss_mb();
            sink.event(Event::Stage { stage: Stage::Done, detail: String::new() });
            if let Some(p) = &self.cfg.telemetry_path {
                let _ = telemetry::append_jsonl(p, &rec, self.cfg.telemetry_text);
            }
            let mut r = self.recent.lock().unwrap();
            r.push_back(rec.clone());
            while r.len() > RECENT {
                r.pop_front();
            }
            AskOutcome { kind: TurnKind::Question, card, sources, segments, record: rec }
        };

        // Small talk and reformat requests ("make it shorter") need no search, but a model to write the
        // reply. The empty card lets the app show it; a reformat also sends the last turn's sources, which
        // its citations use. An expand request ("tell me more") is a question about the last topic, and so is a
        // check request ("are you sure?").
        let msg_emb = self.enc.as_ref().map(|e| e.encode(&req.query)).transpose()?;
        let (label, kind) = self.turn_from(&lib, req, msg_emb.as_deref());
        if let Some((_, l)) = llm.as_ref().filter(|_| kind != TurnKind::Question) {
            let card = Card { query: req.query.clone(), ..Default::default() };
            sink.event(Event::Card(card.clone()));
            stage(&mut rec, Stage::Writing, String::new());
            let (segments, sources) = match req.history.last().filter(|_| kind == TurnKind::Reformat) {
                Some(prev) => Self::reformat(l.as_ref(), prev, &req.query, s.max_answer_tokens, sink, &mut rec, t0)?,
                None => {
                    let mut raw = String::new();
                    rec.synthesis = Some(l.generate(prompts::CHAT_SYSTEM, &req.query, &GenParams::synthesis(48), &mut |t| {
                        raw.push_str(t);
                        !sink.cancelled()
                    })?);
                    // Small talk states no facts, so any number in the reply shows as unverified.
                    let segments = citations::check(raw.trim(), 0, &HashSet::new());
                    sink.event(Event::Answer { segments: segments.clone(), raw, done: true });
                    (segments, vec![])
                }
            };
            return Ok(AskOutcome { kind, ..finish(rec, segments, sources, card) });
        }

        // Stage 0-1: route, retrieve, instant card.
        stage(&mut rec, Stage::Searching, String::new());
        // Stage 0: the model rewrites the message into a standalone, typo-free search query using the last
        // turns. The user's own words and the history still go to the answer.
        let rewritten = match llm.as_ref().filter(|_| s.rewrite) {
            Some((_, l)) => Self::rewrite(l.as_ref(), req, &mut rec),
            None => None,
        };
        let (search_text, topics) = match &rewritten {
            Some(rw) => (rw.query.clone(), rw.topics.clone()),
            None => (req.query.clone(), vec![]),
        };
        rec.topics = topics.clone();
        let norm_query = route::normalize(&search_text);
        // The intent head reads the standalone question. Its best guess sets the cheap choices; only a
        // confident "calc" may start the slow LLM compute call.
        let emb = match msg_emb {
            Some(e) if norm_query == req.query => Some(e),
            _ => self.enc.as_ref().map(|e| e.encode(&norm_query)).transpose()?,
        };
        let intent = emb.as_deref().map_or("lookup", |e| Head::intent().best(e));
        let calc_sure = emb.as_deref().is_some_and(|e| Head::intent().classify(e) == "calc");
        // A first question's answer prompt starts with the system prompt and the question: the backend can
        // prefill them on its own chip while entity linking and search run.
        if let Some((_, l)) = llm.as_ref().filter(|_| req.history.is_empty() && !req.think) {
            let system = if s.how_to_steps && is_how_to(&req.query) { prompts::how_to_system(self.profile().lean).to_string() } else { prompts::synthesis_system(&lib.snapshot_date(), self.profile().lean) };
            l.prepare(&system, &prompts::synthesis_user_prefix(&norm_query, &[]), &GenParams::synthesis(s.max_answer_tokens));
        }
        // On a standalone question, sparse and dense search do not depend on linked entities, so run them in
        // parallel with entity linking (which hits SQLite and may run Ettin disambiguation).
        let (mut route, pre_search) = if req.history.is_empty() && rewritten.is_none() {
            let pre_retriever = Retriever {
                lib: &lib,
                enc: self.enc.as_ref(),
                rr: self.rr.as_ref(),
                s: &s.retrieval,
                scope: &req.packs,
                query_emb: emb.as_deref().map(|e| (norm_query.as_str(), e)),
                intent_probs: None,
                want_spans: false,
            };
            let (route, search_res) = std::thread::scope(|sc| {
                let r = sc.spawn(|| route::route(&lib, &search_text, self.rr.as_ref(), &topics, &req.packs));
                let mut st = crate::retrieval::RetrievalStats::default();
                let s_res = pre_retriever.search(&norm_query, &mut st).map(|lists| (lists, st));
                (r.join().unwrap(), s_res)
            });
            (route, Some(search_res?))
        } else {
            (route::route(&lib, &search_text, self.rr.as_ref(), &topics, &req.packs), None)
        };
        // The rewrite model also marks comparisons, with the conversation in view ("is K2 much shorter?").
        route.compare |= intent == "compare" || rewritten.as_ref().is_some_and(|rw| rw.compare);
        route.complex |= route.compare || intent != "lookup";
        rec.intent = intent.to_string();
        let raw_query = route.query.clone();
        // Follow-ups without the rewrite step. A message that the follow-up head reads as needing the last turn
        // takes its topic, and its entities when the message names at most one thing; so does a comparison that
        // names one thing ("Is France bigger?"). An expand or check request searches the last question again.
        let prev = req.history.last().filter(|_| rewritten.is_none());
        let check = label == "check" && prev.is_some();
        let expand = (label == "expand" || check) && prev.is_some();
        let compares = !expand && emb.as_deref().is_some_and(|e| Head::intent().prob(e, "compare") >= COMPARE_PROB);
        if (route.compare || compares) && route.entities.len() < 2 {
            // A comparison of common nouns ("Compare lions and tigers") names its things in lowercase.
            let things = route::compared_things(&lib, &route.query, self.rr.as_ref(), &req.packs);
            if things.len() >= 2 {
                route.entities = things;
                route.entities.truncate(3);
            }
        }
        let own = route.entities.len();
        let follow = emb.as_deref().map_or(0.0, |e| Head::follow_up().prob(e, "followup"));
        // A last question that named nothing ("And in the world?") is about the thing the one before named.
        let named = |t: &Turn| route::route(&lib, &t.query, self.rr.as_ref(), &[], &req.packs).entities.len();
        let about_one = || req.history.iter().rev().take(2).map(named).find(|&n| n > 0) == Some(1);
        route.needs_rewrite = prev.is_some() && (expand || follow >= 0.5 || (own == 0 && follow >= FOLLOW_UP_LOW && about_one()));
        let inherit = expand || (own == 0 && route.needs_rewrite) || (prev.is_some() && own == 1 && (route.needs_rewrite || compares));
        let mut focus: Option<String> = None;
        let mut referent = req.history.len().saturating_sub(1);
        // The earlier question that named the topic, when the referred one only followed it up.
        let mut older: Option<&Turn> = None;
        if (inherit || route.needs_rewrite) && prev.is_some() {
            let at = self.referent(&req.history, &raw_query, expand);
            referent = at;
            let prev = &req.history[at];
            // The topic is what the last question names. A last question that named nothing and followed up
            // itself ("What did she discover?" after "Who was Marie Curie?") passes on the one before.
            let mut prev_entities = vec![];
            let mut topic = prev;
            for t in req.history[..=at].iter().rev().take(2) {
                topic = t;
                prev_entities = route::route(&lib, &t.query, self.rr.as_ref(), &[], &req.packs).entities;
                let follows = |enc: &QueryEncoder| -> Result<bool> { Ok(Head::follow_up().classify(&enc.encode(&t.query)?) == "followup") };
                if !prev_entities.is_empty() || !self.enc.as_ref().map(follows).transpose()?.unwrap_or(false) {
                    break;
                }
            }
            older = (!std::ptr::eq(topic, prev)).then_some(topic);
            let mut from_answer = prev_entities.is_empty();
            if from_answer {
                // "Who invented the telephone?" has no name in it, but the first sentence of its answer does.
                let first = claims(&prev.answer).into_iter().next().unwrap_or_default();
                let first = first.as_str();
                prev_entities = route::link_entities(&lib, first, &req.packs);
                prev_entities.sort_by_key(|e| first.find(&e.surface));
                prev_entities.truncate(2);
            }
            // The last question's own words steer better than names picked from its answer ("What is a leopard?"
            // answered "…genus Panthera, found in Africa…").
            let names: Vec<String> = if from_answer { vec![] } else { prev_entities.iter().map(|e| e.article.title.clone()).collect() };
            // A bare follow-up that names one new thing of the old one's kind ("What about Venus?" after "How hot is
            // Mars?") asks the last question about it alone: the new name replaces the old one there.
            let swap = match (prev_entities.as_slice(), route.entities.as_slice()) {
                ([old], [new])
                    if !expand
                        && !from_answer
                        && !(route.compare || compares)
                        && (old.pack, old.article.id) != (new.pack, new.article.id)
                        && topic.query.contains(&old.surface)
                        && route.query.replacen(&new.surface, "", 1).split_whitespace().filter(|w| w.chars().any(char::is_alphanumeric)).count() <= 2
                        && route::same_kind(&lib, &req.packs, &old.article, &new.article) =>
                {
                    Some(topic.query.replacen(&old.surface, &new.surface, 1))
                }
                _ => None,
            };
            // "And in the world?" asks the last question again; its search must not name the old answer's subject.
            let reask = if expand || swap.is_some() || route.compare || compares { None } else { route::reask(&topic.query, &route.query) };
            // The first sentence of the referred answer usually states its subject ("The longest river in Europe is
            // the Volga."), where its question's names can be a list or another sense. It needs an answer from this
            // engine (with sources); a comparison keeps the names it compared, and a message that names the referred
            // question's thing ("Tell me more about Everest") keeps that name.
            let renamed = route.entities.iter().any(|e| prev_entities.iter().any(|p| (p.pack, p.article.id) == (e.pack, e.article.id)));
            let said = if expand || swap.is_some() || reask.is_some() || route.compare || compares || renamed || (!from_answer && prev_entities.len() >= 2) || prev.sources.is_empty() {
                None
            } else {
                let first = claims(&prev.answer).into_iter().next().unwrap_or_default();
                let mut ents = route::link_entities(&lib, &first, &req.packs);
                ents.sort_by_key(|e| first.find(&e.surface));
                ents.truncate(2);
                // When the earlier question named nothing either, an unlinked sentence ("Armstrong played the
                // trumpet.") still names the subject in its words.
                (!ents.is_empty() || (from_answer && !first.is_empty())).then_some((first, ents))
            };
            if expand {
                // A check searches what the answer claimed: "are you sure?" after "What if I don't have it?" must still
                // find vaccines.
                let claim = if check { claims(&prev.answer).into_iter().next().unwrap_or_default() } else { String::new() };
                route.query = format!("{} {} {claim}", names.join(" "), prev.query).trim().to_string();
                route.entities.clear();
                route.needs_rewrite = false;
                route.compare = false;
            } else if let Some(q) = &swap {
                route.query = q.clone();
            } else if let Some(q) = &reask {
                route.entities = route::route(&lib, q, self.rr.as_ref(), &[], &req.packs).entities;
                route.query = q.clone();
            } else if let Some((first, ents)) = said {
                // The search reads the whole sentence; the evidence and the answer read the earlier question and this one.
                focus = Some(format!("{} {}", prev.query.trim(), route.query));
                route.query = if ents.is_empty() { format!("{} {first} {}", prev.query.trim(), route.query) } else { format!("{first} {}", route.query) };
                prev_entities = ents;
                from_answer = true;
            } else if !names.is_empty() {
                route.query = format!("{} {}", names.join(" "), route.query);
            } else {
                // "Should I get one before my holiday?" names nothing: the older question it followed up names the topic.
                let topic_words = older.map_or(String::new(), |o| format!("{} ", o.query.trim()));
                route.query = format!("{topic_words}{} {}", prev.query.trim(), route.query);
            }
            // Names read from an answer steer the search, but take no slot among compared things: "What is a
            // crocodile?" answered "…in Africa, Asia…" compares no continent.
            if inherit && swap.is_none() && reask.is_none() && !(from_answer && (route.compare || compares)) {
                route.entities.extend(prev_entities);
                route.entities.truncate(3);
            }
        }
        route.compare |= compares && route.entities.len() >= 2;
        route.complex |= route.compare;
        rec.complex = route.complex;
        rec.search_query = route.query.clone();
        // A follow-up searched with an earlier answer's sentence: the evidence windows and the answer read the
        // earlier question and this one instead, so that sentence does not pull them back to the old answer.
        let question = focus.unwrap_or_else(|| route.query.clone());
        // A new how-to question in a running chat counts; a follow-up of the last answer keeps the general prompt.
        let how_to = s.how_to_steps && !route.needs_rewrite && !inherit && is_how_to(&req.query);
        let system = if how_to { prompts::how_to_system(self.profile().lean).to_string() } else { prompts::synthesis_system(&lib.snapshot_date(), self.profile().lean) };
        // Keep the user's own words in front of the model; a rewritten question can drift.
        let asked = if raw_query != question && !req.history.is_empty() { format!("{} ({question})", req.query.trim()) } else { question.clone() };
        // The exchange the follow-up refers to, so it builds on it. Its citations point at another turn's sources.
        // The answer's opening sentences, and any later one that shares a word with this message ("What did you
        // mean by the evaporator?").
        let asked_terms: HashSet<String> = crate::text::terms(&req.query).into_iter().collect();
        let earlier_owned: Vec<(&str, String)> = req.history.get(referent).map_or_else(Vec::new, |t| {
            let sents = claims(&t.answer);
            let picked: Vec<&str> =
                sents.iter().enumerate().filter(|(i, s)| *i < 2 || crate::text::terms(s).iter().any(|w| asked_terms.contains(w))).map(|(_, s)| s.as_str()).collect();
            let mut turns: Vec<(&str, String)> = older.iter().map(|o| (o.query.as_str(), String::new())).collect();
            turns.push((t.query.as_str(), trunc(&picked.join(" "), 500)));
            turns
        });
        let earlier: Vec<(&str, &str)> = earlier_owned.iter().map(|(q, a)| (*q, a.as_str())).collect();
        if let Some((_, l)) = llm.as_ref().filter(|_| !req.history.is_empty() && !req.think) {
            l.prepare(&system, &prompts::synthesis_user_prefix(&asked, &earlier), &GenParams::synthesis(s.max_answer_tokens));
        }
        let intent_probs: Option<Vec<f32>> = emb.as_deref().map(|e| Head::intent().probs(e)).filter(|v| !v.is_empty());
        let retriever = Retriever {
            lib: &lib,
            enc: self.enc.as_ref(),
            rr: self.rr.as_ref(),
            s: &s.retrieval,
            scope: &req.packs,
            query_emb: emb.as_deref().map(|e| (raw_query.as_str(), e)),
            intent_probs: intent_probs.as_deref(),
            want_spans: !route.complex,
        };
        let ranked = match pre_search {
            Some(((sparse, dense), st)) if route.query == norm_query => {
                rec.retrieval = st;
                let hits = retriever.fused_from(&sparse, &dense, &route.query, &route.entities, &mut rec.retrieval)?;
                retriever.rerank(&route.query, hits, usize::MAX, &mut rec.retrieval)?
            }
            _ => retriever.ranked(&route.query, &route.entities, &mut rec.retrieval)?,
        };
        // One passage per title on pass 1, falling back up to two per article when pools are short.
        let shown: HashSet<(&str, u32)> = prev.filter(|_| expand && !check).map_or_else(HashSet::new, |p| p.sources.iter().map(|r| (r.pack_id.as_str(), r.passage_id)).collect());
        let pick = |ranked: &[Hit]| {
            let (old, fresh): (Vec<Hit>, Vec<Hit>) = ranked.iter().cloned().partition(|h| shown.contains(&(lib.packs[h.pack as usize].manifest.pack_id.as_str(), h.pid)));
            let mut hits = select_diverse(&fresh, s.retrieval.rerank_keep, 2, &[]);
            hits.extend(select_diverse(&old, s.retrieval.rerank_keep - hits.len(), 2, &[]));
            hits
        };
        let mut hits = pick(&ranked);
        let scores = emb.as_deref().map(prop_scores).unwrap_or_default();
        let (card_facts, mut wd) = Self::wikidata_facts(&lib, &route, hits.first(), &scores, route.compare || intent == "calc", 6, &req.packs);
        let line = units::convert_query(&route.query).or_else(|| calc::percent_query(&route.query));
        let bare = line.as_ref().is_some_and(|(_, b)| *b) && route.query == raw_query;
        let unit_line = line.map(|(l, _)| l);
        let card = {
            let top = card_passage(&lib, &hits, &route.entities).map(|h| {
                let facts = if s.use_cards { lib.packs[h.pack as usize].facts(h.pid).unwrap_or_default() } else { vec![] };
                let (text, from_cards) = if facts.is_empty() {
                    (h.passage.text.clone(), false)
                } else {
                    (facts.iter().map(|f| f.text.clone()).collect::<Vec<_>>().join("\n"), true)
                };
                let scored = h.sentence_scores.as_deref().filter(|_| !from_cards).and_then(|sc| evidence::best_scored_sentence(&text, sc));
                let highlight = scored.unwrap_or_else(|| evidence::best_sentence(&text, &route.query));
                CardPassage { source: Self::source_ref(&lib, h, 0), text, highlight, from_cards }
            });
            Card {
                query: req.query.clone(),
                top,
                facts: card_facts,
                computed: unit_line.iter().cloned().collect(),
                sources: hits.iter().map(|h| Self::source_ref(&lib, h, 0)).collect(),
                entities: route.entities.iter().map(|e| e.article.title.clone()).collect(),
                card_ms: ms(t0),
                featured: None,
            }
        };
        rec.card_ms = card.card_ms;
        sink.event(Event::Card(card.clone()));
        // A bare calculation ("15% of 240", "How many cups are in a liter?") is its own answer: a model can
        // only get it wrong, and small models ignore a COMPUTED line.
        if let Some(text) = unit_line.as_ref().filter(|_| bare).map(|l| format!("{l}.")) {
            let segments = citations::check(&text, 0, &crate::text::numbers(&text).into_iter().collect());
            sink.event(Event::Answer { segments: segments.clone(), raw: text, done: true });
            return Ok(finish(rec, segments, vec![], card));
        }

        // Stage 2b: featured snippet, the reader's answer span in the top passages.
        // Only simple lookups: why/how and multi-part questions have no single span. When an LLM runs, the reader
        // runs off the critical path in parallel with synthesis instead of blocking prefill.
        let mut card = card;
        let has_reader = self.cfg.reader_dir.is_some() || self.rr.as_ref().is_some_and(|r| r.has_spans());
        let reader_hits = (!route.complex && has_reader).then(|| hits.clone());

        // After the card: each chain the hop reranks costs ~18 ms on the Pixel.
        if let Some(rr) = self.rr.as_ref() {
            let chain = Self::wikidata_hop(&lib, rr, &route, hits.first(), &scores, &req.packs)?;
            if let Some((bridge, asked)) = chain.split_first() {
                if !wd.iter().any(|f| f.qid == bridge.qid && f.pid == bridge.pid) {
                    let at = wd.iter().rposition(|f| f.qid == bridge.qid).map_or(wd.len(), |i| i + 1);
                    wd.insert(at, bridge.clone());
                }
                wd.extend(asked.iter().cloned());
            }
        }

        let Some((_, llm)) = llm.filter(|_| !sink.cancelled()) else {
            if let Some(rh) = reader_hits.as_deref().filter(|_| !sink.cancelled())
                && let Some((elapsed, updated)) = self.run_reader(&lib, &route.query, rh, card.clone(), sink)
            {
                rec.reader_ms = Some(elapsed);
                if let Some(c) = updated {
                    rec.featured_margin = c.featured.as_ref().map(|f| f.margin);
                    card = c;
                }
            }
            let sources = hits.iter().enumerate().map(|(i, h)| Self::source_ref(&lib, h, i as u32 + 1)).collect();
            return Ok(finish(rec, vec![], sources, card));
        };
        let hot = rec.thermal_headroom.is_some_and(|h| h > HOT_HEADROOM);
        if rec.thermal_headroom.is_some() {
            let n = if hot { s.llm_threads.saturating_sub(1).max(2) } else { s.llm_threads };
            llm.set_threads(n);
            rec.threads = Some(n);
        }

        // Stage 2: a comparison gets one more search per compared thing.
        let mut subqueries: Vec<String> = Vec::new();
        if route.compare && route.entities.len() >= 2 {
            let attr = route::attribute(&route);
            // The user's words, not the linked title: a wrong link ("Nile (band)") must not steer the search.
            subqueries = route.entities.iter().map(|e| format!("{} {attr}", e.surface).trim().to_string()).collect();
            rec.subqueries = subqueries.clone();
        }
        if !subqueries.is_empty() {
            // The first search's pool keeps its rerank scores.
            let mut pool: Vec<Hit> = if route.needs_rewrite { Vec::new() } else { ranked.clone() };
            let mut queries = subqueries;
            if route.needs_rewrite {
                queries.push(route.query.clone());
            }
            for q in &queries {
                let ents = route::link_entities(&lib, q, &req.packs);
                let mut st = Default::default();
                for h in retriever.fused(q, &ents, &mut st)? {
                    if !pool.iter().any(|p| p.pack == h.pack && p.pid == h.pid) {
                        pool.push(h);
                    }
                }
            }
            pool.sort_by(|a, b| b.fused.total_cmp(&a.fused));
            pool.truncate(s.retrieval.fuse_keep * 2);
            let mut reranked = retriever.rerank(&route.query, pool, 24, &mut rec.retrieval)?;
            let must: Vec<(u8, u32)> = if route.compare { route.entities.iter().map(|e| (e.pack, e.article.id)).collect() } else { vec![] };
            if route.compare {
                // A compared thing that no passage in the pool covers still gets its article's lead.
                for e in &route.entities {
                    if !reranked.iter().any(|h| (h.pack, h.article.id) == (e.pack, e.article.id)) {
                        reranked.extend(retriever.load(&[((e.pack, e.article.first_passage), 0.0)])?);
                    }
                }
            }
            hits = select_diverse(&reranked, 10, 2, &must);
        }
        if sink.cancelled() {
            return Ok(finish(rec, vec![], vec![], card));
        }

        // Stage 3: evidence.
        let profile = self.profile();
        let lean = s.retrieval.sentence_head && profile.lean;
        let lean_budget = if s.how_to_steps && is_how_to(&req.query) { LEAN_HOW_TO_EVIDENCE_TOKENS } else { LEAN_EVIDENCE_TOKENS };
        let base = s.evidence_tokens.unwrap_or(if lean { lean_budget } else { profile.evidence_tokens });
        let warm = !lean && profile.warm_evidence_cut && rec.thermal_headroom.is_some_and(|h| h > WARM_HEADROOM);
        let budget = if warm { base.min(HOT_EVIDENCE_TOKENS) } else { base };
        // The prompt and the answer share the model's context, so a large evidence setting must leave the answer its room.
        let budget = llm.n_ctx().map_or(budget, |n| {
            let reasoning = if req.think { s.think_budget as usize } else { 0 };
            let others = crate::text::approx_tokens(&prompts::synthesis_system(&lib.snapshot_date(), profile.lean)) + crate::text::approx_tokens(&req.query) + s.max_answer_tokens as usize + reasoning + 256;
            budget.min(n.saturating_sub(others).max(MIN_EVIDENCE_TOKENS))
        });
        if let (Some(gap), Some(best)) = (s.evidence_score_gap, hits.iter().filter_map(|h| h.rerank).reduce(f32::max)) {
            let mut kept = 0;
            hits.retain(|h| {
                kept += 1;
                kept <= 3 || h.rerank.is_none_or(|r| r >= best - gap)
            });
        }
        if question != route.query {
            // The sentence scores belong to the search text; fall back to the word-overlap windows.
            hits.iter_mut().for_each(|h| h.sentence_scores = None);
        }
        let mut ev: Evidence = evidence::assemble(&lib, &hits, &question, budget, wd);
        if !s.use_cards {
            for src in &mut ev.sources {
                if src.from_cards {
                    src.shown = evidence::sentence_window(&src.hit.passage.text, &crate::text::terms(&question).into_iter().collect(), 120);
                    src.from_cards = false;
                }
            }
        }
        if let Some(u) = unit_line {
            ev.add_computed(u);
        }
        // High-confidence abstention gate: drop mismatched passages (e.g. a lookalike drug) before synthesis
        // so small models cannot attribute them to an out-of-corpus subject.
        if req.history.is_empty() && !ev.sources.is_empty() && ev.computed.is_empty() {
            let mut ev_text = String::new();
            for src in &ev.sources {
                ev_text.push_str(&src.hit.article.title);
                ev_text.push(' ');
                ev_text.push_str(&src.shown);
                ev_text.push(' ');
            }
            if crate::retrieval::should_drop_evidence(&question, &rec.retrieval.rerank_top, intent, route.entities.len(), &ev_text) {
                ev.sources.clear();
                ev.wikidata.clear();
            }
        }
        // The user's own numbers ("walking 5 km an hour") are known, to the compute check and the answer check.
        ev.numbers.extend(crate::text::numbers(&req.query));
        ev.numbers.extend(crate::text::numbers(&question));
        stage(&mut rec, Stage::Reading, ev.count().to_string());

        // Stage 3b: compute. Wikidata values first (no LLM); the LLM compute call re-reads the whole evidence
        // (10–13 s on the Pixel), so it runs only for an explicit calculation that Wikidata cannot answer.
        let wants_numbers = intent == "calc";
        // Only a question that asks for a number gets one computed: "Compare Mars and Venus" would get the ratio of
        // whichever number matches best, and the answer would lead with it.
        let asks_number = |e: &QueryEncoder| -> Result<bool> {
            let masked = prop_scores(&e.encode(&without_names(&route))?);
            Ok(masked.iter().any(|s| s.quantity && s.score >= NUMBER_ASKED))
        };
        let calcs = match &self.enc {
            Some(e) if (wants_numbers || route.compare || route.entities.len() >= 2) && !route.entities.is_empty() && asks_number(e)? => {
                Self::wikidata_calcs(&lib, &route, &scores, &req.packs)
            }
            _ => vec![],
        };
        for c in calcs {
            ev.add_computed(c);
        }
        // A unit or percent line also answers the calculation: no model-written expression is needed.
        let deterministic = !ev.computed.is_empty();
        if s.use_compute && calc_sure && !deterministic && !ev.numbers.is_empty() {
            stage(&mut rec, Stage::Computing, String::new());
            let mut out = String::new();
            let st = llm.generate(
                prompts::COMPUTE_SYSTEM,
                &prompts::compute_user(&ev.render(&lib), &question),
                &GenParams { cancel: sink.cancel_flag(), ..GenParams::json(200, prompts::COMPUTE_GRAMMAR) },
                &mut |t| {
                    out.push_str(t);
                    !sink.cancelled()
                },
            )?;
            rec.compute = Some(st);
            if let Some(c) = parse_json::<Calcs>(&out) {
                for calc in c.calcs.into_iter().take(4) {
                    let lits = calc::literals(&calc.expr);
                    // One-digit integers are constants ("/ 2", "4 / 3"), not data the model could make up.
                    let known = |l: &String| {
                        let short = l.trim_end_matches(".0");
                        ev.numbers.contains(short) || ev.numbers.contains(l) || (short.len() == 1 && short.as_bytes()[0].is_ascii_digit())
                    };
                    if lits.is_empty() || !lits.iter().all(known) {
                        continue;
                    }
                    if let Ok(v) = calc::eval(&calc.expr) {
                        ev.add_computed(format!("{} = {}", calc.label.trim(), format_num(v)));
                    }
                }
            }
            if sink.cancelled() {
                return Ok(finish(rec, vec![], vec![], card));
            }
        }

        let mut sources: Vec<SourceRef> = ev.sources.iter().map(|src| Self::source_ref(&lib, &src.hit, src.n)).collect();
        sources.extend(ev.wikidata.iter().map(|w| Self::wikidata_ref(&lib, w)));
        sink.event(Event::Sources(sources.clone()));
        rec.n_sources = sources.len();

        // Stage 4: synthesis with the cached system prefix (after the reasoning, in thinking mode).
        stage(&mut rec, if req.think { Stage::Thinking } else { Stage::Writing }, String::new());
        let rendered = ev.render(&lib);
        rec.evidence = rendered.clone();
        rec.evidence_tokens = crate::text::approx_tokens(&rendered);
        ev.numbers.extend(crate::text::numbers(&lib.snapshot_date()));
        let user = prompts::synthesis_user(&rendered, &asked, &earlier);
        let n = ev.count();
        let mut params = GenParams::synthesis(s.max_answer_tokens);
        params.think_budget = req.think.then_some(s.think_budget);
        params.keep_prefix = true;
        params.cancel = sink.cancel_flag();
        let mut raw = String::new();
        let mut first: Option<f64> = None;
        let mut thought_done = !req.think;
        let mut closes = 0;
        let mut last_event: Option<Instant> = None;
        let (st, reader_out) = std::thread::scope(|sc| {
            let reader_job = reader_hits.as_deref().map(|rh| {
                let card_snap = card.clone();
                sc.spawn(|| self.run_reader(&lib, &route.query, rh, card_snap, sink))
            });
            let st = llm.generate(&system, &user, &params, &mut |t| {
                raw.push_str(t);
                let (thought, answer) = split_thinking(&raw);
                if !thought_done {
                    thought_done = raw.contains("</think>");
                    closes = raw.matches("</think>").count();
                    // The limit of the answer events below. The last reasoning event always goes, and it opens the gate for the first answer word.
                    if thought_done || !last_event.is_some_and(|t: Instant| t.elapsed().as_millis() < 100) {
                        last_event = (!thought_done).then(Instant::now);
                        sink.event(Event::Thinking { text: thought.trim().to_string(), done: thought_done });
                    }
                    if thought_done {
                        stage(&mut rec, Stage::Writing, String::new());
                    }
                    return !sink.cancelled();
                }
                if req.think && raw.matches("</think>").count() > closes {
                    // The model kept reasoning after the forced close: that text moves back to the reasoning.
                    closes = raw.matches("</think>").count();
                    sink.event(Event::Thinking { text: thought.trim().to_string(), done: true });
                }
                if answer.trim().is_empty() {
                    return !sink.cancelled();
                }
                if first.is_none() {
                    first = Some(ms(t0));
                }
                // A stray <think> after visible answer text is dropped by split_thinking; stop instead of burning tokens.
                if !req.think && raw.contains("<think>") {
                    return false;
                }
                // Each event carries the whole answer and redraws it, so send at most 10 a second; the done event follows.
                if last_event.is_some_and(|t: Instant| t.elapsed().as_millis() < 100) {
                    return !sink.cancelled();
                }
                last_event = Some(Instant::now());
                let answer = tidy(answer);
                sink.event(Event::Answer { segments: citations::check(strip_echo(&answer, &[&question, &raw_query]), n, &ev.numbers), raw: answer.clone(), done: false });
                !sink.cancelled()
            });
            let reader_out = reader_job.and_then(|j| j.join().ok().flatten());
            (st, reader_out)
        });
        let st: GenStats = st?;
        if let Some((elapsed, updated)) = reader_out {
            rec.reader_ms = Some(elapsed);
            if let Some(c) = updated {
                rec.featured_margin = c.featured.as_ref().map(|f| f.margin);
                card = c;
            }
        }
        let mut text = tidy(split_thinking(&raw).1);
        if st.truncated {
            text = complete_part(&text).to_string();
        }
        rec.ttft_ms = first;
        rec.synthesis = Some(st);
        // Words a supported sentence takes from: the evidence, the question and the earlier answer.
        let known: HashSet<String> = crate::text::terms(&format!("{rendered} {} {question} {}", req.query, req.history.get(referent).map_or("", |t| t.answer.as_str()))).into_iter().collect();
        let segments = citations::check_supported(strip_echo(text.trim(), &[&question, &raw_query]), n, &ev.numbers, &|s| supported(&lib, s, &known));
        rec.unverified_sentences = segments.iter().filter(|s| matches!(s, Segment::Unverified(_))).count();
        sink.event(Event::Answer { segments: segments.clone(), raw: text.clone(), done: true });
        let mut card = card;
        card.computed = ev.computed.clone();
        Ok(finish(rec, segments, sources, card))
    }
}

/// A practical task ("How do I bleed a radiator?"). Phrasebook questions ("How do I say …") are travel lookups.
fn is_how_to(query: &str) -> bool {
    let q = query.trim().to_lowercase();
    ["how do i ", "how can i ", "how should i ", "how to "].iter().any(|p| q.starts_with(p)) && !q.contains(" say ")
}

/// The sentences of an earlier answer without citations. Those about the sources ("The sources do not say …")
/// name no topic, so they are left out.
fn claims(answer: &str) -> Vec<String> {
    let plain = citations::plain_text(&citations::check(answer, 0, &HashSet::new()));
    crate::text::sentences(&plain).into_iter().filter(|s| !s.to_lowercase().contains("source")).map(str::to_string).collect()
}

/// Share of an uncited sentence's word rarity that the evidence must hold for the answer check to accept it. On 123
/// uncited sentences that Claude labeled against the evidence, 0.6 underlined 49: 37 were from outside the evidence, of
/// 54 such sentences in all. At 0.5 it underlined 33, 25 of them correctly.
const MIN_SUPPORT: f32 = 0.6;

/// Whether `known` (stemmed terms) holds enough of `sentence`. Each word counts by its rarity in the library, so
/// "lubricate" weighs much and "provide" little. A sentence about the sources ("The sources do not say …") claims nothing.
fn supported(lib: &Library, sentence: &str, known: &HashSet<String>) -> bool {
    if sentence.to_lowercase().contains("source") {
        return true;
    }
    let (mut have, mut all, mut words) = (0.0, 0.0, 0);
    for w in sentence.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty() && !w.chars().all(|c| c.is_ascii_digit())) {
        let w = w.to_lowercase();
        if crate::text::STOPWORDS.contains(w.as_str()) {
            continue;
        }
        let r = lib.rarity(&w);
        all += r;
        words += 1;
        if known.contains(&w.chars().take(6).collect::<String>()) {
            have += r;
        }
    }
    // Two words ("Yes, I am sure.") claim too little to check.
    words < 3 || all == 0.0 || have >= MIN_SUPPORT * all
}

/// The question without the names of its entities: "which was bigger, the or the ?".
fn without_names(route: &Route) -> String {
    let mut q = route.query.to_lowercase();
    for e in &route.entities {
        q = q.replace(&e.surface.to_lowercase(), " ");
    }
    q.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Drop a first line that only repeats the question (some models echo it before answering).
fn strip_echo<'a>(text: &'a str, questions: &[&str]) -> &'a str {
    let key = |s: &str| s.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect::<String>();
    let t = text.trim_start();
    // The echo ends at the first line break or question mark, whichever comes first.
    let end = t.find(['\n', '?']).map(|i| i + 1).unwrap_or(t.len());
    let (first, rest) = t.split_at(end);
    if questions.iter().any(|q| !q.is_empty() && key(first) == key(q)) { rest.trim_start() } else { text }
}

static COMPUTED_LABEL: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s*\[COMPUTED[^\]]*\]|\bCOMPUTED:\s*").unwrap());
static LATEX_MATH: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\$([^$\n]*\\[^$\n]*)\$").unwrap());
static LATEX_TEXT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\\(?:text|mathrm)\{\s*([^}]*?)\s*\}").unwrap());

/// Model habits the reader should not see: the prompt's COMPUTED label copied into the answer, and LaTeX math
/// ("$0.9 \text{ m/s}$"), which the app shows as raw text. A "$" pair without a backslash is money, not math.
fn tidy(text: &str) -> String {
    let t = COMPUTED_LABEL.replace_all(text, "");
    let t = LATEX_MATH.replace_all(&t, "$1");
    let t = LATEX_TEXT.replace_all(&t, "$1");
    t.replace("\\times", "×").replace("\\approx", "≈").replace("\\div", "÷").replace("\\cdot", "·").replace("\\,", " ")
}

fn trunc(s: &str, n: usize) -> String {
    if s.chars().count() <= n { s.to_string() } else { format!("{}…", s.chars().take(n).collect::<String>()) }
}

/// Split a thinking-mode stream `<think>reasoning</think>answer` into (reasoning, answer).
/// Without the `<think>` opener the whole text is the answer. The last `</think>` counts: a model that keeps
/// reasoning after a forced close writes its own later. Text after a stray `<think>` in the answer is reasoning too.
fn split_thinking(raw: &str) -> (&str, &str) {
    let (thought, answer) = match raw.strip_prefix("<think>") {
        Some(rest) => match rest.rfind("</think>") {
            Some(i) => (&rest[..i], &rest[i + "</think>".len()..]),
            None => (rest, ""),
        },
        None => ("", raw),
    };
    (thought, answer.split("<think>").next().unwrap_or(""))
}

/// An answer cut off at the token limit, without its unfinished last sentence or list line. Keeps everything
/// when the cut would remove more than two thirds.
fn complete_part(text: &str) -> &str {
    let t = text.trim_end();
    let b = t.as_bytes();
    let mut end = t.rfind('\n').unwrap_or(0);
    for (i, c) in t.char_indices().rev() {
        if matches!(c, '.' | '!' | '?') {
            // A sentence end may carry citations: "… light.[2][3]".
            let mut j = i + 1;
            while j < b.len() && b[j] == b'[' {
                match t[j..].find(']') {
                    Some(k) => j += k + 1,
                    None => break,
                }
            }
            if j == b.len() || b[j].is_ascii_whitespace() {
                end = end.max(j);
                break;
            }
        }
    }
    if end * 3 < t.len() { text } else { t[..end].trim_end() }
}

/// The card's passage: the named entity's article when it is among the hits; otherwise the best passage
/// of the article with the strongest set of hits (best score plus half of the rest). Relevant passages
/// score within tenths of each other, so the single top one is often a page that only mentions the topic.
fn card_passage<'a>(lib: &Library, hits: &'a [Hit], entities: &[crate::route::Entity]) -> Option<&'a Hit> {
    // The article the question names ("St Augustine" → Augustine of Hippo) wins when it is among the hits.
    // Not when the user's own document is the top hit: a link from one of its words ("Lighthouse") would hide it.
    let doc_first = hits.first().is_some_and(|h| lib.packs[h.pack as usize].manifest.user_document);
    if let Some(h) = entities.first().filter(|_| !doc_first).and_then(|e| hits.iter().find(|h| h.pack == e.pack && h.article.id == e.article.id)) {
        return Some(h);
    }
    let mut by_article: Vec<((u8, u32), f32, &Hit)> = Vec::new();
    for h in hits {
        match by_article.iter_mut().find(|(k, _, _)| *k == (h.pack, h.article.id)) {
            Some((_, sum, _)) => *sum += 0.5 * h.score(),
            None => by_article.push(((h.pack, h.article.id), h.score(), h)),
        }
    }
    by_article.into_iter().max_by(|a, b| a.1.total_cmp(&b.1)).map(|(_, _, h)| h)
}

impl Engine {
    /// Rewrite the last answer as asked. Valid citations are the ones it used, and its numbers are the
    /// only verified ones: a reformat adds no facts.
    fn reformat(
        llm: &dyn LlmBackend,
        prev: &Turn,
        request: &str,
        max_tokens: u32,
        sink: &dyn EventSink,
        rec: &mut QueryRecord,
        t0: Instant,
    ) -> Result<(Vec<Segment>, Vec<SourceRef>)> {
        let n = citations::check(&prev.answer, u32::MAX, &HashSet::new())
            .iter()
            .filter_map(|s| if let Segment::Cite(n) = s { Some(*n) } else { None })
            .max()
            .unwrap_or(0);
        let numbers: HashSet<String> = crate::text::numbers(&prev.answer).into_iter().collect();
        sink.event(Event::Sources(prev.sources.clone()));
        let mut raw = String::new();
        let mut last_event: Option<Instant> = None;
        let st = llm.generate(prompts::REFORMAT_SYSTEM, &prompts::reformat_user(&prev.query, &prev.answer, request), &GenParams { cancel: sink.cancel_flag(), ..GenParams::synthesis(max_tokens) }, &mut |t| {
            raw.push_str(t);
            if rec.ttft_ms.is_none() && !raw.trim().is_empty() {
                rec.ttft_ms = Some(t0.elapsed().as_secs_f64() * 1000.0);
            }
            // At most 10 events a second, as for a question; the done event follows.
            if !last_event.is_some_and(|t: Instant| t.elapsed().as_millis() < 100) {
                last_event = Some(Instant::now());
                sink.event(Event::Answer { segments: citations::check(&raw, n, &numbers), raw: raw.clone(), done: false });
            }
            !sink.cancelled()
        })?;
        rec.synthesis = Some(st);
        let segments = citations::check(raw.trim(), n, &numbers);
        sink.event(Event::Answer { segments: segments.clone(), raw, done: true });
        Ok((segments, prev.sources.clone()))
    }

    /// One short, greedy call: the message plus the last two turns in; whether it compares things, a
    /// standalone search query and the Wikipedia titles of its topics out. `None` when the output is
    /// unusable (the raw message is searched).
    fn rewrite(llm: &dyn LlmBackend, req: &AskRequest, rec: &mut QueryRecord) -> Option<Rewrite> {
        let turns: String =
            req.history.iter().rev().take(2).rev().map(|t| format!("User: {}\nAssistant: {}\n", t.query, trunc(&t.answer, 200))).collect();
        let mut out = String::new();
        let st = llm
            .generate(prompts::REWRITE_SYSTEM, &prompts::rewrite_user(&turns, &req.query), &GenParams::greedy(80), &mut |t| {
                out.push_str(t);
                // Stop once the "Topics:" line is complete.
                !out.split_once("Topics:").is_some_and(|(_, rest)| rest.contains('\n'))
            })
            .ok()?;
        rec.rewrite = Some(st);
        let field = |name: &str| out.lines().find_map(|l| l.trim().strip_prefix(name)).map(|v| v.trim().trim_matches('"').trim().to_string());
        // The model sometimes drops the "Query:" label; the first other line is the query then.
        let first = out
            .lines()
            .map(str::trim)
            .find(|l| !l.is_empty() && !l.starts_with("Topics:") && !l.starts_with("Kind:"))
            .map(|l| l.trim_matches('"').to_string());
        // One query only: the model sometimes lists variants separated by "; ".
        let query = field("Query:").or(first).map(|q| q.split("; ").next().unwrap_or("").trim().to_string());
        let query = query.filter(|q| !q.is_empty() && q.len() <= 2 * req.query.len() + 80)?;
        let topics = field("Topics:")
            .filter(|t| !t.eq_ignore_ascii_case("none"))
            .map(|t| t.split(';').map(|x| x.trim().to_string()).filter(|x| !x.is_empty()).take(3).collect())
            .unwrap_or_default();
        let compare = field("Kind:").is_some_and(|k| k.to_lowercase().starts_with("compare"));
        Some(Rewrite { compare, query, topics })
    }
}
