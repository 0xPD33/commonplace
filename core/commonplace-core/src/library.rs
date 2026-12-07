//! The installed library: `<root>/packs/<pack_id>/` for knowledge, Wikidata and model packs.

use crate::pack::{self, Embedder, Manifest, ModelRole, Pack, PackType};
use crate::tools::wikidata::WikidataDb;
use anyhow::{Result, bail};
use std::path::{Path, PathBuf};

/// Bounty cap on the total footprint (app + models + packs).
pub const FOOTPRINT_CAP: u64 = 50_000_000_000;

pub struct ModelPack {
    pub dir: PathBuf,
    pub manifest: Manifest,
}

impl ModelPack {
    pub fn role(&self) -> Option<&ModelRole> {
        self.manifest.model.as_ref().map(|m| &m.role)
    }
    pub fn file(&self) -> Option<PathBuf> {
        self.manifest.model.as_ref().map(|m| self.dir.join(&m.file))
    }
    pub fn profile(&self) -> &'static crate::profiles::ModelProfile {
        let m = self.manifest.model.as_ref();
        crate::profiles::for_model(m.and_then(|m| m.profile.as_deref()), m.map_or("", |m| m.file.as_str()))
    }
}

pub struct Library {
    pub root: PathBuf,
    pub packs: Vec<Pack>,
    pub wikidata: Option<(Manifest, WikidataDb)>,
    pub models: Vec<ModelPack>,
    pub embedder: Option<Embedder>,
    /// Packs that were found but not loaded, with the reason.
    pub skipped: Vec<(String, String)>,
    /// Knowledge and Wikidata packs the user switched off (`disabled.json`). Manifest only: not opened or searched.
    pub disabled: Vec<Manifest>,
}

impl Library {
    pub fn packs_dir(root: &Path) -> PathBuf {
        root.join("packs")
    }

    /// Ids in `<root>/disabled.json`; a missing or unreadable file means everything is enabled.
    pub fn disabled_ids(root: &Path) -> Vec<String> {
        std::fs::read(root.join("disabled.json")).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    /// Record `pack_id` as on or off. Takes effect on the next `open`.
    pub fn set_enabled(root: &Path, pack_id: &str, enabled: bool) -> Result<()> {
        let mut ids = Self::disabled_ids(root);
        if ids.iter().any(|i| i == pack_id) == enabled {
            if enabled {
                ids.retain(|i| i != pack_id);
            } else {
                ids.push(pack_id.to_string());
            }
            std::fs::write(root.join("disabled.json"), serde_json::to_vec(&ids)?)?;
        }
        Ok(())
    }

    /// Clears what a killed process left in the pack directory, and puts back a pack that a killed update moved aside.
    /// Call it once at process start, before any import: `.staging` and `.building-*` are live during one.
    pub fn sweep(root: &Path) {
        let dir = Self::packs_dir(root);
        for e in std::fs::read_dir(&dir).into_iter().flatten().flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            if !name.starts_with('.') {
                continue;
            }
            if let Some(id) = name.strip_prefix(".old-")
                && !dir.join(id).exists()
                && std::fs::rename(e.path(), dir.join(id)).is_ok()
            {
                continue;
            }
            let _ = std::fs::remove_dir_all(e.path());
        }
    }

    pub fn open(root: &Path) -> Result<Self> {
        let dir = Self::packs_dir(root);
        std::fs::create_dir_all(&dir)?;
        let mut entries: Vec<PathBuf> = std::fs::read_dir(&dir)?
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir() && !p.file_name().is_some_and(|n| n.to_string_lossy().starts_with('.')))
            .collect();
        entries.sort();
        let manifests: Vec<(PathBuf, Result<Manifest>)> = entries.into_iter().map(|p| (p.clone(), Manifest::read(&p))).collect();
        let off = Self::disabled_ids(root);
        // A switched-off pack must not hide the pack it replaces.
        let replaced: Vec<String> = manifests
            .iter()
            .filter_map(|(_, m)| m.as_ref().ok())
            .filter(|m| !off.contains(&m.pack_id))
            .flat_map(|m| m.replaces.clone())
            .collect();

        let mut lib =
            Library { root: root.to_path_buf(), packs: vec![], wikidata: None, models: vec![], embedder: None, skipped: vec![], disabled: vec![] };
        let mut to_open: Vec<(PathBuf, Manifest)> = Vec::new();
        for (path, m) in manifests {
            let name = path.file_name().unwrap().to_string_lossy().into_owned();
            let m = match m {
                Ok(m) => m,
                Err(e) => {
                    lib.skipped.push((name, format!("{e:#}")));
                    continue;
                }
            };
            if replaced.contains(&m.pack_id) {
                lib.skipped.push((m.pack_id.clone(), "replaced by a larger pack".into()));
                continue;
            }
            if m.pack_type != PackType::Model && off.contains(&m.pack_id) {
                lib.disabled.push(m);
                continue;
            }
            match m.pack_type {
                PackType::Model => lib.models.push(ModelPack { dir: path, manifest: m }),
                PackType::Wikidata | PackType::Knowledge => to_open.push((path, m)),
            }
        }
        // Open knowledge and Wikidata packs in parallel, then commit them in sorted order so embedder
        // compatibility and pack indices stay deterministic.
        use rayon::prelude::*;
        enum Opened {
            Wikidata(Manifest, Result<WikidataDb>),
            Knowledge(Manifest, Result<Pack>),
        }
        let opened: Vec<Opened> = to_open
            .into_par_iter()
            .map(|(path, m)| match m.pack_type {
                PackType::Wikidata => {
                    let db = WikidataDb::open(&path.join("wikidata.sqlite"));
                    Opened::Wikidata(m, db)
                }
                _ => {
                    let p = Pack::open(&path);
                    Opened::Knowledge(m, p)
                }
            })
            .collect();
        for item in opened {
            match item {
                Opened::Wikidata(m, Ok(db)) => lib.wikidata = Some((m, db)),
                Opened::Wikidata(m, Err(e)) => lib.skipped.push((m.pack_id, format!("{e:#}"))),
                Opened::Knowledge(m, res) => {
                    if !m.user_document
                        && let (Some(have), Some(e)) = (&lib.embedder, &m.embedder)
                        && have != e
                    {
                        lib.skipped.push((m.pack_id, "embedder differs from the installed packs".into()));
                        continue;
                    }
                    if lib.packs.len() >= u8::MAX as usize {
                        lib.skipped.push((m.pack_id, "too many packs".into()));
                        continue;
                    }
                    match res {
                        Ok(p) => {
                            if lib.embedder.is_none() && !p.manifest.user_document {
                                lib.embedder = p.manifest.embedder.clone();
                            }
                            lib.packs.push(p);
                        }
                        Err(e) => lib.skipped.push((m.pack_id, format!("{e:#}"))),
                    }
                }
            }
        }
        Ok(lib)
    }

    /// The knowledge packs a question searches, with their index: those in `scope`, or all when it is empty.
    pub fn scoped<'a>(&'a self, scope: &'a [String]) -> impl Iterator<Item = (u8, &'a Pack)> + 'a {
        self.packs.iter().enumerate().filter(move |(_, p)| scope.is_empty() || scope.contains(&p.manifest.pack_id)).map(|(i, p)| (i as u8, p))
    }

    /// Refuse a knowledge pack whose embedder differs from the installed ones. A user document is
    /// searched on its own and fused by rank, so it never conflicts (its codes share the leaf-mt space).
    pub fn check_compatible(&self, m: &Manifest) -> Result<()> {
        if m.pack_type == PackType::Knowledge
            && !m.user_document
            && let (Some(have), Some(e)) = (&self.embedder, &m.embedder)
            && have != e
            && !self.packs.iter().all(|p| m.replaces.contains(&p.manifest.pack_id))
        {
            bail!("pack {} uses embedder {} but installed packs use {}", m.pack_id, e.doc, have.doc);
        }
        Ok(())
    }

    /// The GGUF model pack with `role`. LiteRT packs (`.litertlm`) and the voice packs (`Stt`, `Tts`) belong to the Kotlin side.
    pub fn model(&self, role: &ModelRole) -> Option<&ModelPack> {
        self.models.iter().find(|m| m.role() == Some(role) && !m.file().is_some_and(|f| f.extension().is_some_and(|e| e == "litertlm")))
    }

    /// The drafter pack of model pack `mp`, by the name `<pack_id>-dspark`.
    pub fn drafter_for(&self, mp: &ModelPack) -> Option<PathBuf> {
        let id = format!("{}-dspark", mp.manifest.pack_id);
        self.models.iter().find(|m| m.role() == Some(&ModelRole::Drafter) && m.manifest.pack_id == id)?.file()
    }

    pub fn total_bytes(&self) -> u64 {
        pack::installed_size(&Self::packs_dir(&self.root), &[])
    }

    /// How rare `word` is in the library: ln(passages ÷ (1 + passages that hold it)). 0 for a stopword.
    pub fn rarity(&self, word: &str) -> f32 {
        let (df, n) = self.packs.iter().filter_map(|p| p.sparse.as_ref()?.doc_freq(word)).fold((0, 0), |(a, b), (d, n)| (a + d, b + n));
        if n == 0 { 0.0 } else { (n as f32 / (1 + df) as f32).ln().max(0.0) }
    }

    /// Snapshot date of the largest knowledge pack.
    pub fn snapshot_date(&self) -> String {
        self.packs
            .iter()
            .max_by_key(|p| p.manifest.counts.as_ref().map(|c| c.passages).unwrap_or(0))
            .map(|p| p.manifest.snapshot_date.clone())
            .unwrap_or_else(|| "unknown".into())
    }
}
