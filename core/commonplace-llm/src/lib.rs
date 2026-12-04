//! llama.cpp backend: minimal bindgen FFI, cached system-prompt state, GBNF grammars, streaming.

#![allow(non_upper_case_globals, non_camel_case_types, non_snake_case, dead_code, unnecessary_transmutes, clippy::all)]
mod sys {
    include!(concat!(env!("OUT_DIR"), "/bindings.rs"));
}
mod draft;

use anyhow::{Context, Result, bail, ensure};
use commonplace_core::llm::{GenParams, GenStats, LlmBackend};
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex, Once};
use std::time::Instant;

static INIT: Once = Once::new();

fn init() {
    INIT.call_once(|| unsafe {
        sys::llama_log_set(Some(log_cb), ptr::null_mut());
        sys::llama_backend_init();
    });
}

unsafe extern "C" fn log_cb(level: sys::ggml_log_level, text: *const std::os::raw::c_char, _: *mut std::os::raw::c_void) {
    if text.is_null() || !(level == sys::GGML_LOG_LEVEL_WARN || level == sys::GGML_LOG_LEVEL_ERROR) {
        return;
    }
    let s = unsafe { CStr::from_ptr(text) }.to_string_lossy();
    log::warn!("llama: {}", s.trim_end());
}

/// llama.cpp CPU feature string, e.g. "CPU : NEON = 1 | ARM_FMA = 1 | DOTPROD = 1 | ...".
pub fn system_info() -> String {
    init();
    unsafe { CStr::from_ptr(sys::llama_print_system_info()) }.to_string_lossy().into_owned()
}

/// On arm64 the fast Q4_0 kernels need DOTPROD and MATMUL_INT8.
pub fn check_cpu_features() -> Result<()> {
    if cfg!(target_arch = "aarch64") {
        let info = system_info();
        for f in ["DOTPROD = 1", "MATMUL_INT8 = 1"] {
            ensure!(info.contains(f), "llama.cpp built without {f}: {info}");
        }
    }
    Ok(())
}

/// CPUs whose capacity is at least half of the biggest core (X + A7xx on Tensor; skips A5xx).
pub fn big_cores() -> Vec<usize> {
    let caps: Vec<(usize, u32)> = (0..64)
        .filter_map(|i| {
            std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{i}/cpu_capacity")).ok().and_then(|s| s.trim().parse().ok()).map(|c| (i, c))
        })
        .collect();
    let max = caps.iter().map(|c| c.1).max().unwrap_or(0);
    caps.into_iter().filter(|c| c.1 * 2 >= max).map(|c| c.0).collect()
}

/// Chat-template text that switches reasoning off (`off_*`) or on (`on_*`): appended to the system
/// message and after the assistant header.
#[derive(Clone, Copy)]
struct ThinkStyle {
    off_system: &'static str,
    off_open: &'static str,
    on_system: &'static str,
    on_open: &'static str,
}

struct Cached {
    tokens: usize,
    state: Vec<u8>,
    /// The drafter's state for the same tokens, when it read them.
    draft_state: Option<Vec<u8>>,
    /// `Inner::uses` at the last use: the least recent entry goes first when the cache is full.
    used: u64,
    /// Never evicted (`GenParams::keep_prefix`).
    keep: bool,
}

/// System prefix currently live at positions `0..tokens` in `ctx` (and `drafter.ctx` when `drafted`).
struct LivePrefix {
    system: String,
    tokens: usize,
    drafted: bool,
}

/// The cache holds at most this many system prompts. The engine uses seven, so a full cache drops the least
/// recently used one that is not kept.
const CACHE_ENTRIES: usize = 6;

/// Saved prompt states kept in `LoadOptions::state_dir`; the oldest go first.
const STATE_FILES: usize = 4;

/// Stands for the user message while the chat template is applied.
const USER_SLOT: &str = "\u{1}user\u{1}";

struct Inner {
    model: *mut sys::llama_model,
    ctx: *mut sys::llama_context,
    threadpool: *mut sys::ggml_threadpool,
    batch_pool: *mut sys::ggml_threadpool,
    cache: HashMap<String, Cached>,
    uses: u64,
    /// How the chat template switches reasoning on and off; `None` for models without a thinking mode.
    think: Option<ThinkStyle>,
    /// `</think>` as one special token, when the vocabulary has it.
    think_end: Option<i32>,
    batch_threads: u32,
    n_batch: usize,
    state_dir: Option<PathBuf>,
    /// Model file name and size: a saved state only fits the weights that made it.
    model_key: String,
    /// The chat template writes `bos_token` but the vocabulary does not add it (MiniCPM5, LFM3).
    template_bos: bool,
    /// Proposes tokens for the answer prompt (`GenParams::keep_prefix`).
    drafter: Option<draft::Drafter>,
    /// Rows of the output head that get exact logits for each token (patch `0018-head-sketch`). 0: all rows.
    head_sketch_rows: i32,
    live_prefix: Option<LivePrefix>,
}

// SAFETY: all access to the raw pointers goes through the Mutex in LlamaBackend.
unsafe impl Send for Inner {}

impl Drop for Inner {
    fn drop(&mut self) {
        self.drafter = None;
        unsafe {
            if !self.ctx.is_null() {
                sys::llama_free(self.ctx);
            }
            for p in [self.threadpool, self.batch_pool] {
                if !p.is_null() {
                    sys::ggml_threadpool_free(p);
                }
            }
            if !self.model.is_null() {
                sys::llama_model_free(self.model);
            }
        }
    }
}

pub struct LlamaBackend {
    id: String,
    n_ctx: usize,
    inner: Mutex<Inner>,
}

/// What `llama_decode` returns when the abort callback stopped it.
const DECODE_ABORTED: i32 = 2;
/// The prompt must leave the answer at least this many tokens.
const MIN_ANSWER_ROOM: usize = 32;

/// The user stopped the answer during a decode.
#[derive(Debug)]
struct Cancelled;

impl std::fmt::Display for Cancelled {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("cancelled")
    }
}

impl std::error::Error for Cancelled {}

/// ggml's main compute thread calls this between graph nodes. `data` is the `AtomicBool` of `GenParams::cancel`.
unsafe extern "C" fn cancel_requested(data: *mut std::os::raw::c_void) -> bool {
    unsafe { &*(data as *const AtomicBool) }.load(Ordering::Relaxed)
}

pub struct LoadOptions {
    pub n_ctx: u32,
    /// Decode threads. Decode is memory-bound: on Tensor G5, 4 beat 6 (25 vs 17 tok/s).
    pub threads: u32,
    /// Prefill threads. Prefill is compute-bound: 6 beat 4 (120 vs 102 tok/s).
    pub batch_threads: u32,
    /// Pin threads to these CPUs (empty: OS default).
    pub cpus: Vec<usize>,
    /// Read the weights into RAM (fast model). Memory-mapping plus weight repacking keeps the file
    /// mapped next to the repacked copy: 7.0 GB peak instead of 4.9 GB.
    pub in_ram: bool,
    /// Save kept system-prompt states (`GenParams::keep_prefix`) here, so a new process loads them instead of
    /// prefilling the prompt again (seconds on a phone).
    pub state_dir: Option<PathBuf>,
    /// DSpark drafter for this model. Without one, or if it fails to load, the model decodes one token at a time.
    pub drafter: Option<PathBuf>,
}

/// How much of the weights the current load has read, in thousandths. One model loads at a time.
static LOAD_PROGRESS: AtomicU32 = AtomicU32::new(0);

/// The fraction of the weights that the running load has read, from 0 to 1. It stays at 1 until `reset_load_progress`.
pub fn load_progress() -> f32 {
    LOAD_PROGRESS.load(Ordering::Relaxed) as f32 / 1000.0
}

pub fn reset_load_progress() {
    LOAD_PROGRESS.store(0, Ordering::Relaxed);
}

unsafe extern "C" fn on_load_progress(progress: f32, _: *mut std::os::raw::c_void) -> bool {
    LOAD_PROGRESS.store((progress.clamp(0.0, 1.0) * 1000.0) as u32, Ordering::Relaxed);
    true
}

impl LlamaBackend {
    pub fn load(path: &Path, opts: &LoadOptions) -> Result<Self> {
        init();
        let cpath = CString::new(path.to_string_lossy().as_bytes())?;
        let mut mp = unsafe { sys::llama_model_default_params() };
        mp.load_mode = if opts.in_ram { sys::LLAMA_LOAD_MODE_NONE } else { sys::LLAMA_LOAD_MODE_MMAP };
        // Ling's vocabulary ids: tokens seen at least twice in the packs and in earlier answers (docs/BENCHMARKS.md, 2026-11-05).
        let head_rows: Vec<i32> = include_bytes!("ling_head_rows.bin").chunks_exact(4).map(|b| i32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect();
        let ling = opts.in_ram && path.file_name().is_some_and(|f| f.to_string_lossy().starts_with("Ling-3.0-tiny"));
        if ling {
            mp.head_rows = head_rows.as_ptr();
            mp.n_head_rows = head_rows.len() as i32;
        }
        // Of the loaded rows, a cheap first pass picks the rows that get exact logits (docs/BENCHMARKS.md, 2026-11-24).
        let head_sketch_rows = if ling { 4096 } else { 0 };
        unsafe { sys::ggml_cpu_set_head_sketch_rows(head_sketch_rows) };
        mp.progress_callback = Some(on_load_progress);
        let model = unsafe { sys::llama_model_load_from_file(cpath.as_ptr(), mp) };
        ensure!(!model.is_null(), "failed to load model {}", path.display());
        // llama.cpp can stop short of 1 (Ling's head rows skip part of a tensor), and the caller waits for 1.
        LOAD_PROGRESS.store(1000, Ordering::Relaxed);

        let mut cp = unsafe { sys::llama_context_default_params() };
        cp.n_ctx = opts.n_ctx;
        cp.n_batch = 512;
        cp.n_ubatch = 512;
        cp.n_seq_max = 1;
        cp.n_threads = opts.threads as i32;
        cp.n_threads_batch = opts.batch_threads.max(1) as i32;
        if opts.drafter.is_some() {
            cp.n_outputs_max = draft::DRAFT_LEN + 1;
            cp.n_outputs_max_per_seq = draft::DRAFT_LEN + 1;
        }
        let ctx = unsafe { sys::llama_init_from_model(model, cp) };
        if ctx.is_null() {
            unsafe { sys::llama_model_free(model) };
            bail!("failed to create llama context");
        }
        let (mut threadpool, mut batch_pool) = (ptr::null_mut(), ptr::null_mut());
        if !opts.cpus.is_empty() {
            let pool = |n: u32| unsafe {
                let mut tp = std::mem::zeroed::<sys::ggml_threadpool_params>();
                tp.n_threads = n as i32;
                tp.prio = sys::GGML_SCHED_PRIO_NORMAL;
                tp.poll = 50;
                tp.strict_cpu = false;
                for &c in &opts.cpus {
                    if c < tp.cpumask.len() {
                        tp.cpumask[c] = true;
                    }
                }
                sys::ggml_threadpool_new(&mut tp)
            };
            threadpool = pool(opts.threads);
            batch_pool = pool(opts.batch_threads.max(1));
            if !threadpool.is_null() && !batch_pool.is_null() {
                unsafe { sys::llama_attach_threadpool(ctx, threadpool, batch_pool) };
            }
        }
        let mut desc = vec![0u8; 256];
        let n = unsafe { sys::llama_model_desc(model, desc.as_mut_ptr() as *mut _, desc.len()) };
        desc.truncate(n.max(0) as usize);
        let desc = String::from_utf8_lossy(&desc).into_owned();
        let name = path.file_name().map(|f| f.to_string_lossy().into_owned()).unwrap_or_default();
        let model_key = format!("{name} {}", std::fs::metadata(path).map(|m| m.len()).unwrap_or(0));
        // Reasoning models (LFM2.5-8B-A1B, Qwen3.x) skip thinking when handed an empty think block.
        // Ling 3.0 also needs "detailed thinking off" in the system turn; llama.cpp maps its template to Ling 2.0's.
        let tmpl = unsafe { sys::llama_model_chat_template(model, ptr::null()) };
        let tmpl = if tmpl.is_null() { String::new() } else { unsafe { CStr::from_ptr(tmpl) }.to_string_lossy().into_owned() };
        let think = if tmpl.contains("detailed thinking") {
            Some(ThinkStyle { off_system: "\ndetailed thinking off", off_open: "\n<think></think>", on_system: "\ndetailed thinking on", on_open: "\n<think>" })
        } else if tmpl.contains("</think>") {
            Some(ThinkStyle { off_system: "", off_open: "<think>\n\n</think>\n\n", on_system: "", on_open: "<think>\n" })
        } else {
            None
        };
        let mut inner = Inner { model, ctx, threadpool, batch_pool, cache: HashMap::new(), uses: 0, think, think_end: None, batch_threads: opts.batch_threads.max(1), n_batch: 512, state_dir: opts.state_dir.clone(), model_key, template_bos: false, drafter: None, head_sketch_rows, live_prefix: None };
        inner.template_bos = tmpl.contains("bos_token") && !unsafe { sys::llama_vocab_get_add_bos(inner.vocab()) };
        inner.think_end = inner.tokenize("</think>", false).ok().filter(|t| t.len() == 1).map(|t| t[0]);
        if opts.in_ram {
            // One tiny decode warms the kernels.
            let _ = inner.decode_tokens(&[inner.bos()], 0);
            unsafe { sys::llama_memory_clear(sys::llama_get_memory(ctx), true) };
        }
        if let Some(d) = &opts.drafter {
            inner.drafter = draft::Drafter::load(d, model, ctx, opts).inspect_err(|e| log::warn!("no drafter: {e:#}")).ok();
            inner.set_decoding(false);
        }
        let n_ctx = unsafe { sys::llama_n_ctx(ctx) } as usize;
        Ok(Self { id: format!("{name} ({desc})"), n_ctx, inner: Mutex::new(inner) })
    }
}

impl Inner {
    fn vocab(&self) -> *const sys::llama_vocab {
        unsafe { sys::llama_model_get_vocab(self.model) }
    }

    fn bos(&self) -> i32 {
        unsafe { sys::llama_vocab_bos(self.vocab()) }
    }

    fn tokenize(&self, text: &str, add_special: bool) -> Result<Vec<i32>> {
        self.tokenize_with(text, add_special, true)
    }

    /// `parse_special` false keeps control-token text ("</think>", "<|im_end|>") as plain text.
    fn tokenize_with(&self, text: &str, add_special: bool, parse_special: bool) -> Result<Vec<i32>> {
        let n_max = text.len() as i32 + 16;
        let mut toks = vec![0i32; n_max as usize];
        let n = unsafe {
            sys::llama_tokenize(self.vocab(), text.as_ptr() as *const _, text.len() as i32, toks.as_mut_ptr(), n_max, add_special, parse_special)
        };
        ensure!(n >= 0, "tokenize failed");
        toks.truncate(n as usize);
        if add_special && self.template_bos {
            toks.insert(0, self.bos());
        }
        Ok(toks)
    }

    fn piece(&self, tok: i32, out: &mut Vec<u8>) {
        let mut buf = [0u8; 256];
        let n = unsafe { sys::llama_token_to_piece(self.vocab(), tok, buf.as_mut_ptr() as *mut _, buf.len() as i32, 0, false) };
        if n > 0 {
            out.extend_from_slice(&buf[..n as usize]);
        }
    }

    fn apply_template(&self, msgs: &[(&str, &str)], add_ass: bool) -> Result<String> {
        let tmpl = unsafe { sys::llama_model_chat_template(self.model, ptr::null()) };
        let roles: Vec<CString> = msgs.iter().map(|m| CString::new(m.0).unwrap()).collect();
        let contents: Vec<CString> = msgs.iter().map(|m| CString::new(m.1.replace('\0', "")).unwrap()).collect();
        let chat: Vec<sys::llama_chat_message> =
            roles.iter().zip(&contents).map(|(r, c)| sys::llama_chat_message { role: r.as_ptr(), content: c.as_ptr() }).collect();
        let mut buf = vec![0u8; msgs.iter().map(|m| m.1.len()).sum::<usize>() * 2 + 512];
        let mut n = unsafe { sys::llama_chat_apply_template(tmpl, chat.as_ptr(), chat.len(), add_ass, buf.as_mut_ptr() as *mut _, buf.len() as i32) };
        if n > buf.len() as i32 {
            buf.resize(n as usize, 0);
            n = unsafe { sys::llama_chat_apply_template(tmpl, chat.as_ptr(), chat.len(), add_ass, buf.as_mut_ptr() as *mut _, buf.len() as i32) };
        }
        if n < 0 {
            // Unknown template: Gemma 4 uses <|turn>role … <turn|>; otherwise ChatML, which LFM2 and Qwen use.
            let gemma4 = !tmpl.is_null() && unsafe { CStr::from_ptr(tmpl) }.to_string_lossy().contains("<|turn>");
            let mut s = String::new();
            for (r, c) in msgs {
                if gemma4 {
                    let r = if *r == "assistant" { "model" } else { r };
                    s.push_str(&format!("<|turn>{r}\n{c}<turn|>\n"));
                } else {
                    s.push_str(&format!("<|im_start|>{r}\n{c}<|im_end|>\n"));
                }
            }
            if add_ass {
                s.push_str(if gemma4 { "<|turn>model\n" } else { "<|im_start|>assistant\n" });
            }
            return Ok(s);
        }
        buf.truncate(n as usize);
        Ok(String::from_utf8_lossy(&buf).into_owned())
    }

    /// The saved state's file name. The hash may change with the Rust release; that only costs one prefill.
    fn state_name(&self, system: &str) -> String {
        state_name(&self.model_key, system)
    }

    /// Loads a saved state into sequence 0. False (and the memory may hold partial state) unless the file
    /// was made from exactly `toks`.
    fn load_state(ctx: *mut sys::llama_context, file: &Path, toks: &[i32]) -> bool {
        let Ok(c) = CString::new(file.to_string_lossy().as_bytes()) else { return false };
        let mut got = vec![0i32; toks.len()];
        let mut n = 0usize;
        let size = unsafe { sys::llama_state_seq_load_file(ctx, c.as_ptr(), 0, got.as_mut_ptr(), got.len(), &mut n) };
        size > 0 && got[..n.min(got.len())] == *toks
    }

    /// Writes sequence 0's state, then drops the oldest files beyond `STATE_FILES`. Failures only cost a later prefill.
    fn save_state(ctx: *mut sys::llama_context, file: &Path, toks: &[i32]) {
        let Some(dir) = file.parent() else { return };
        let tmp = file.with_extension("tmp");
        let Ok(c) = CString::new(tmp.to_string_lossy().as_bytes()) else { return };
        // Written aside and renamed, so a process killed mid-write leaves no half file under the real name.
        let ok = std::fs::create_dir_all(dir).is_ok() && unsafe { sys::llama_state_seq_save_file(ctx, c.as_ptr(), 0, toks.as_ptr(), toks.len()) } > 0;
        if !ok || std::fs::rename(&tmp, file).is_err() {
            let _ = std::fs::remove_file(&tmp);
            return;
        }
        let mut saved: Vec<_> = std::fs::read_dir(dir)
            .into_iter()
            .flatten()
            .flatten()
            .filter(|e| e.path().extension().is_some_and(|x| x == "state"))
            .filter_map(|e| Some((e.metadata().ok()?.modified().ok()?, e.path())))
            .collect();
        saved.sort_by(|a, b| b.0.cmp(&a.0));
        for (_, old) in saved.into_iter().skip(STATE_FILES) {
            let _ = std::fs::remove_file(old);
        }
    }

    /// Decode tokens starting at position `pos`, in n_batch chunks.
    fn decode_tokens(&mut self, toks: &[i32], _pos: usize) -> Result<()> {
        for chunk in toks.chunks(self.n_batch) {
            let mut c = chunk.to_vec();
            let next = unsafe { sys::llama_memory_seq_pos_max(sys::llama_get_memory(self.ctx), 0) } + 1;
            let batch = unsafe { sys::llama_batch_get_one(c.as_mut_ptr(), c.len() as i32) };
            let rc = unsafe { sys::llama_decode(self.ctx, batch) };
            if rc == DECODE_ABORTED {
                return Err(Cancelled.into());
            }
            ensure!(rc == 0, "llama_decode failed ({rc})");
            if let Some(d) = self.drafter.as_mut().filter(|d| d.feeding()) {
                d.inject(self.ctx, next, chunk.len())?;
            }
        }
        Ok(())
    }

    /// Prefill uses the batch threads. A verify batch has several tokens, so llama.cpp would also give it the batch
    /// threads; decoding uses the decode threads and pool for both models, because a second pool would fight the first.
    fn set_decoding(&self, decoding: bool) {
        let Some(d) = &self.drafter else { return };
        let n = unsafe { sys::llama_n_threads(self.ctx) };
        let (n_batch, pool) = if decoding { (n, self.threadpool) } else { (self.batch_threads as i32, self.batch_pool) };
        for c in [self.ctx, d.ctx] {
            unsafe {
                sys::llama_set_n_threads(c, n, n_batch);
                if !self.threadpool.is_null() && !pool.is_null() {
                    sys::llama_attach_threadpool(c, self.threadpool, pool);
                }
            }
        }
    }

    /// The answer with drafts: each step proposes tokens, checks them in one batch and keeps those the sampler also picks.
    fn write_drafted(&mut self, smpl: *mut sys::llama_sampler, p: &GenParams, st: &mut GenStats, on_token: &mut dyn FnMut(&str) -> bool) -> Result<()> {
        let mem = unsafe { sys::llama_get_memory(self.ctx) };
        let mut pos = unsafe { sys::llama_memory_seq_pos_max(mem, 0) } + 1;
        let mut pending: Vec<u8> = Vec::new();
        let vocab = self.vocab();
        let mut ids = vec![unsafe { sys::llama_sampler_sample(smpl, self.ctx, -1) }];
        self.set_decoding(true);
        loop {
            for &tok in &ids {
                if unsafe { sys::llama_vocab_is_eog(vocab, tok) } {
                    return Ok(());
                }
                st.gen_tokens += 1;
                if st.gen_tokens > p.max_tokens {
                    st.truncated = true;
                    return Ok(());
                }
                self.piece(tok, &mut pending);
                if let Some(s) = take_utf8(&mut pending)
                    && !on_token(&s)
                {
                    return Ok(()); // cancelled
                }
            }
            let last = *ids.last().unwrap();
            let d = self.drafter.as_mut().context("the drafter went away")?;
            let room = p.max_tokens - st.gen_tokens;
            let draft = d.draft(last, pos, draft::DRAFT_LEN.min(room))?;
            unsafe {
                sys::llama_batch_ext_clear(d.verify);
                for (i, &t) in std::iter::once(&last).chain(&draft).enumerate() {
                    let idx = sys::llama_batch_ext_add_token(d.verify, 0, t);
                    ensure!(idx >= 0, "cannot add a token to the verify batch ({idx})");
                    let at = pos + i as i32;
                    sys::llama_batch_ext_set_pos(d.verify, idx, &at);
                    sys::llama_batch_ext_set_output_logits(d.verify, idx, true);
                }
                let rc = sys::llama_process(self.ctx, sys::LLAMA_PROCESS_TYPE_DECODE, d.verify);
                ensure!(rc == 0, "verify failed ({rc})");
            }
            d.inject(self.ctx, pos, draft.len() + 1)?;
            ids.clear();
            for i in 0..=draft.len() {
                let tok = unsafe { sys::llama_sampler_sample(smpl, self.ctx, i as i32) };
                ids.push(tok);
                if i < draft.len() && (tok != draft[i] || unsafe { sys::llama_vocab_is_eog(vocab, tok) }) {
                    break;
                }
            }
            pos += ids.len() as i32;
            ensure!(unsafe { sys::llama_memory_seq_rm(mem, 0, pos, -1) }, "cannot drop rejected tokens");
            d.remove_from(pos)?;
            st.draft_steps += 1;
        }
    }

    fn sampler(&self, p: &GenParams) -> Result<*mut sys::llama_sampler> {
        // Fallible steps run before the chain exists, so an early return cannot leak it.
        let grammar = p.grammar.as_deref().map(CString::new).transpose()?;
        let root = CString::new("root")?;
        unsafe {
            let chain = sys::llama_sampler_chain_init(sys::llama_sampler_chain_default_params());
            if let Some(gs) = &grammar {
                let s = sys::llama_sampler_init_grammar(self.vocab(), gs.as_ptr(), root.as_ptr());
                if s.is_null() {
                    sys::llama_sampler_free(chain);
                    bail!("invalid grammar");
                }
                sys::llama_sampler_chain_add(chain, s);
            }
            if p.repeat_penalty != 1.0 {
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_penalties(sys::llama_vocab_n_tokens(self.vocab()), 64, p.repeat_penalty, 0.0, 0.0));
            }
            if p.temperature <= 0.0 {
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_greedy());
            } else {
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_top_k(40));
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_top_p(p.top_p, 1));
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_temp(p.temperature));
                sys::llama_sampler_chain_add(chain, sys::llama_sampler_init_dist(0x5eed));
            }
            Ok(chain)
        }
    }

    /// `run`, which a set `GenParams::cancel` can stop in the middle of a decode. The next call restores the context.
    fn generate(&mut self, system: &str, user: &str, p: &GenParams, on_token: &mut dyn FnMut(&str) -> bool) -> Result<GenStats> {
        let flag = p.cancel.as_ref().map(Arc::as_ptr);
        unsafe { sys::llama_set_abort_callback(self.ctx, flag.map(|_| cancel_requested as _), flag.map_or(ptr::null_mut(), |f| f as *mut _)) };
        let result = self.run(system, user, p, on_token);
        unsafe { sys::llama_set_abort_callback(self.ctx, None, ptr::null_mut()) };
        match result {
            Err(e) if e.is::<Cancelled>() => Ok(GenStats::default()),
            other => other,
        }
    }

    fn run(&mut self, system: &str, user: &str, p: &GenParams, on_token: &mut dyn FnMut(&str) -> bool) -> Result<GenStats> {
        let mut st = GenStats::default();
        // Thinking runs only when asked for and the model has a thinking mode.
        let budget = p.think_budget.filter(|_| self.think.is_some());
        let (sys_suffix, open) = match (self.think, budget) {
            (Some(t), Some(_)) => (t.on_system, t.on_open),
            (Some(t), None) => (t.off_system, t.off_open),
            (None, _) => ("", ""),
        };
        let system = format!("{system}{sys_suffix}");
        let prefix = self.apply_template(&[("system", &system)], false)?;
        // The template wraps a placeholder that the user text replaces as plain text: a passage that contains
        // "</think>" or a role tag must not become a control token.
        let marked = self.apply_template(&[("system", &system), ("user", USER_SLOT)], true)?;
        let (head, tail) = marked.split_once(USER_SLOT).context("the chat template dropped the user message")?;
        let tail = format!("{tail}{open}");
        let user_toks = self.tokenize_with(user, false, false)?;
        unsafe { sys::llama_head_extra_tokens(self.ctx, user_toks.as_ptr(), user_toks.len() as i32) };
        // A grammar can force a token that the first pass ranks low, so those prompts compute every row.
        unsafe { sys::ggml_cpu_set_head_sketch_rows(if p.grammar.is_some() { 0 } else { self.head_sketch_rows }) };
        let prev_live = self.live_prefix.take();
        let mem = unsafe { sys::llama_get_memory(self.ctx) };
        // Only the answer prompt drafts: the other prompts write a few tokens, too few to pay for the feature copies.
        let drafting = p.keep_prefix && p.grammar.is_none() && budget.is_none() && self.drafter.is_some();
        let ctx = self.ctx;
        let draft_mem = self.drafter.as_mut().map(|d| {
            d.set_feeding(ctx, drafting);
            unsafe { sys::llama_get_memory(d.ctx) }
        });
        let clear = || unsafe {
            sys::llama_memory_clear(mem, true);
            if let Some(m) = draft_mem {
                sys::llama_memory_clear(m, true);
            }
        };
        self.set_decoding(false);

        let t = Instant::now();
        self.uses += 1;
        let mut live_tokens: Option<usize> = None;
        let suffix_toks = if let Some(rest) = head.strip_prefix(prefix.as_str()) {
            // Pure-attention models (MiniCPM + DSpark) can keep the live prefix via seq_rm instead of copying state.
            // Hybrid/recurrent models (Ling) reject seq_rm and fall through to the cached state restore.
            let kept = prev_live.filter(|live| live.system == system && (!drafting || live.drafted)).and_then(|live| {
                let pos = live.tokens as i32;
                let mut ok = unsafe { sys::llama_memory_seq_rm(mem, 0, pos, -1) }
                    && unsafe { sys::llama_memory_seq_pos_max(mem, 0) } == pos - 1;
                if let Some(m) = draft_mem {
                    if drafting {
                        ok &= unsafe { sys::llama_memory_seq_rm(m, 0, pos, -1) }
                            && unsafe { sys::llama_memory_seq_pos_max(m, 0) } == pos - 1;
                    } else {
                        unsafe { sys::llama_memory_clear(m, true) };
                    }
                }
                if ok {
                    if let Some(c) = self.cache.get_mut(system.as_str()) {
                        c.used = self.uses;
                        c.keep |= p.keep_prefix;
                    }
                    Some(live.tokens)
                } else {
                    None
                }
            });
            let restored = match kept {
                Some(n) => Some(n),
                None => {
                    clear();
                    match self.cache.get_mut(system.as_str()) {
                        Some(c) if !drafting || c.draft_state.is_some() => {
                            let mut ok = unsafe { sys::llama_state_seq_set_data(self.ctx, c.state.as_ptr(), c.state.len(), 0) } > 0;
                            if let (true, Some(d), Some(s)) = (drafting, &self.drafter, &c.draft_state) {
                                ok &= unsafe { sys::llama_state_seq_set_data(d.ctx, s.as_ptr(), s.len(), 0) } > 0;
                            }
                            c.used = self.uses;
                            c.keep |= p.keep_prefix;
                            if ok { Some(c.tokens) } else { None }
                        }
                        _ => None,
                    }
                }
            };
            match restored {
                Some(n) => st.cached_tokens = n as u32,
                None => {
                    clear();
                    let ptoks = self.tokenize(&prefix, true)?;
                    let file = self.state_dir.as_ref().filter(|_| p.keep_prefix).map(|d| d.join(self.state_name(&system)));
                    // Beside the main state, in a folder of its own: the two files must not take each other's place in the limit.
                    let live_drafter = self.drafter.as_ref().filter(|_| drafting);
                    let draft_file = live_drafter.zip(file.as_deref()).and_then(|(d, f)| Some(f.parent()?.join("draft").join(state_name(&d.key, &system))));
                    let draft_ctx = live_drafter.map(|d| d.ctx);
                    let draft_loaded = match (draft_ctx, &draft_file) {
                        (Some(c), Some(f)) => Self::load_state(c, f, &ptoks),
                        (Some(_), None) => false,
                        _ => true,
                    };
                    if draft_loaded && file.as_deref().is_some_and(|f| Self::load_state(self.ctx, f, &ptoks)) {
                        st.cached_tokens = ptoks.len() as u32;
                    } else {
                        clear();
                        self.decode_tokens(&ptoks, 0)?;
                        st.prompt_tokens += ptoks.len() as u32;
                        if let Some(f) = &file {
                            Self::save_state(self.ctx, f, &ptoks);
                        }
                        if let (Some(c), Some(f)) = (draft_ctx, &draft_file) {
                            Self::save_state(c, f, &ptoks);
                        }
                    }
                    let state = seq_state(self.ctx);
                    let draft_state = draft_ctx.map(seq_state);
                    if self.cache.len() >= CACHE_ENTRIES
                        && let Some(old) = self.cache.iter().filter(|(_, c)| !c.keep).min_by_key(|(_, c)| c.used).map(|(k, _)| k.clone())
                    {
                        self.cache.remove(&old);
                    }
                    self.cache.insert(system.clone(), Cached { tokens: ptoks.len(), state, draft_state, used: self.uses, keep: p.keep_prefix });
                }
            }
            st.prompt_tokens += st.cached_tokens;
            live_tokens = Some(st.prompt_tokens as usize);
            [self.tokenize(rest, false)?, user_toks, self.tokenize(&tail, false)?].concat()
        } else {
            clear();
            [self.tokenize(head, true)?, user_toks, self.tokenize(&tail, false)?].concat()
        };
        let n_ctx = unsafe { sys::llama_n_ctx(self.ctx) } as usize;
        // The answer gets what the context has left. The loop below stops before the context is full.
        let mut used = st.prompt_tokens as usize + suffix_toks.len();
        ensure!(
            used + MIN_ANSWER_ROOM <= n_ctx,
            "The question and its sources do not fit the model's memory: {used} of {n_ctx} tokens. Lower the evidence budget in Settings, or ask a shorter question."
        );
        self.decode_tokens(&suffix_toks, 0)?;
        st.prompt_tokens += suffix_toks.len() as u32;
        st.prefill_ms = t.elapsed().as_secs_f64() * 1000.0;

        let smpl = self.sampler(p)?;
        let t = Instant::now();
        if drafting {
            let result = self.write_drafted(smpl, p, &mut st, on_token);
            unsafe { sys::llama_sampler_free(smpl) };
            result?;
            if let Some(tokens) = live_tokens {
                self.live_prefix = Some(LivePrefix { system, tokens, drafted: true });
            }
            st.decode_ms = t.elapsed().as_secs_f64() * 1000.0;
            return Ok(st);
        }
        let mut pending: Vec<u8> = Vec::new();
        // Reasoning is streamed between "<think>" and "</think>" so the caller can show it apart.
        let mut thinking = budget.is_some();
        let mut tail = String::new();
        if thinking {
            on_token("<think>");
        }
        // Answer tokens since the reasoning last closed. A model that keeps reasoning after a forced close and
        // then writes its own "</think>" gets its full answer budget after that (the caller drops the text before it).
        let mut answer_tokens = 0u32;
        let mut aborted = false;
        let result = (|| -> Result<()> {
            for _ in 0..p.max_tokens + 2 * budget.unwrap_or(0) {
                if used + 1 >= n_ctx {
                    st.truncated = true;
                    return Ok(());
                }
                let tok = unsafe { sys::llama_sampler_sample(smpl, self.ctx, -1) };
                if unsafe { sys::llama_vocab_is_eog(self.vocab(), tok) } {
                    return Ok(());
                }
                st.gen_tokens += 1;
                if !thinking {
                    if budget.is_some() && (Some(tok) == self.think_end || tail.contains("</think>")) {
                        answer_tokens = 0;
                        tail.clear();
                    }
                    answer_tokens += 1;
                    if answer_tokens > p.max_tokens {
                        st.truncated = true;
                        return Ok(());
                    }
                }
                if thinking {
                    st.think_tokens += 1;
                    if Some(tok) == self.think_end || tail.contains("</think>") {
                        thinking = false;
                        if Some(tok) == self.think_end {
                            // Announce the end once, whether or not the token renders as text.
                            if !on_token("</think>") {
                                return Ok(()); // cancelled
                            }
                            self.decode_tokens(&[tok], 0)?;
                            used += 1;
                            continue;
                        }
                    } else if st.think_tokens >= budget.unwrap_or(0) {
                        // Over budget: close the reasoning ourselves and let the model answer. A bare "</think>" is
                        // often ignored (the model keeps reasoning in the answer); a closing sentence is followed.
                        thinking = false;
                        let close = self.tokenize("\n\nI have to give the answer now, based on the reasoning so far.\n</think>\n\n", false)?;
                        if used + close.len() + 1 >= n_ctx {
                            st.truncated = true;
                            return Ok(());
                        }
                        self.decode_tokens(&close, 0)?;
                        used += close.len();
                        if !on_token("</think>") {
                            return Ok(()); // cancelled
                        }
                        continue;
                    }
                }
                self.piece(tok, &mut pending);
                if let Some(s) = take_utf8(&mut pending) {
                    if budget.is_some() {
                        // Enough text to spot a "</think>" written as several ordinary tokens.
                        tail.push_str(&s);
                        let cut = tail.len().saturating_sub(16);
                        tail = tail[tail.ceil_char_boundary(cut)..].to_string();
                    }
                    if !on_token(&s) {
                        return Ok(()); // cancelled
                    }
                }
                let mut one = [tok];
                let batch = unsafe { sys::llama_batch_get_one(one.as_mut_ptr(), 1) };
                let rc = unsafe { sys::llama_decode(self.ctx, batch) };
                if rc == DECODE_ABORTED {
                    aborted = true;
                    return Ok(()); // cancelled
                }
                ensure!(rc == 0, "llama_decode failed ({rc})");
                used += 1;
            }
            st.truncated = true; // ran out of tokens before the end token
            Ok(())
        })();
        unsafe { sys::llama_sampler_free(smpl) };
        result?;
        if !aborted
            && let Some(tokens) = live_tokens
        {
            self.live_prefix = Some(LivePrefix { system, tokens, drafted: false });
        }
        st.decode_ms = t.elapsed().as_secs_f64() * 1000.0;
        Ok(st)
    }
}

/// The complete characters at the start of `pending`. A character that a later token finishes stays there.
fn take_utf8(pending: &mut Vec<u8>) -> Option<String> {
    let valid = match std::str::from_utf8(pending) {
        Ok(_) => pending.len(),
        Err(e) if e.error_len().is_none() => e.valid_up_to(),
        Err(_) => pending.len(),
    };
    (valid > 0).then(|| {
        let s = String::from_utf8_lossy(&pending[..valid]).into_owned();
        pending.drain(..valid);
        s
    })
}

fn state_name(key: &str, system: &str) -> String {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    (key, system).hash(&mut h);
    format!("{:016x}.state", h.finish())
}

fn seq_state(ctx: *mut sys::llama_context) -> Vec<u8> {
    let size = unsafe { sys::llama_state_seq_get_size(ctx, 0) };
    let mut state = vec![0u8; size];
    let got = unsafe { sys::llama_state_seq_get_data(ctx, state.as_mut_ptr(), size, 0) };
    state.truncate(got);
    state
}

impl LlmBackend for LlamaBackend {
    fn id(&self) -> String {
        self.id.clone()
    }

    fn n_ctx(&self) -> Option<usize> {
        Some(self.n_ctx)
    }

    fn generate(&self, system: &str, user: &str, params: &GenParams, on_token: &mut dyn FnMut(&str) -> bool) -> Result<GenStats> {
        self.inner.lock().unwrap().generate(system, user, params, on_token).context("llama generate")
    }

    /// Decode threads only: prefill keeps its own (larger) count from `LoadOptions::batch_threads`.
    fn set_threads(&self, n: u32) {
        let g = self.inner.lock().unwrap();
        unsafe { sys::llama_set_n_threads(g.ctx, n as i32, g.batch_threads as i32) };
    }
}
