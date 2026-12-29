use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::{Duration, Instant};

use gpui::{App, Context, Entity, EventEmitter, Task};
use music::{Player, Track, TrackId};
use sonata_core::automix::{
    AutomixInferenceBackend, AutomixInferenceError, BEAT_THIS_MODEL_VERSION, BeatThisOutput,
    CLAP_AUDIO_MODEL_VERSION, HfUpdateStatus, SileroVadOutput, SonataModelKind, TrackAnalysis,
    analyze_track_mel_with_beat_this, dsp, merge_track_analyses, rebase_window_analysis,
};
use sonata_core::cache::CacheDb;
use sonata_core::discovery::profile::encode_embedding_fp16;
use sonata_core::stats::canonical_track_key;
use sonata_runtime::models::SonataModelsOwner;

use crate::{AppSettings, Io, Playback, Queue, Shelf, Sonata, join};

const FAILURE_COOLDOWN: Duration = Duration::from_secs(10 * 60);
const WINDOW_SECS: f64 = 45.0;
const WARMUP_DELAY: Duration = Duration::from_millis(500);

/// Event emitted whenever Beat This! or CLAP writes a fresh analysis result.
#[derive(Clone, Debug)]
pub struct ModelAnalysisUpdated {
    pub kind: SonataModelKind,
    pub track_id: String,
    pub canonical_key: String,
}

struct BeatThisSileroBackend<'a>(&'a SonataModelsOwner);

impl AutomixInferenceBackend for BeatThisSileroBackend<'_> {
    fn is_available(&self) -> bool {
        self.0.is_model_available(SonataModelKind::BeatThis)
    }

    fn run_beat_this(
        &self,
        mel: &[f32],
        frames: usize,
        _n_mels: usize,
    ) -> Result<BeatThisOutput, AutomixInferenceError> {
        self.0
            .infer_beat_this(mel, frames)
            .map_err(|err| AutomixInferenceError::inference_failed("beat_this", format!("{err:#}")))
    }

    fn run_silero_vad(&self, mono_16k: &[f32]) -> Result<SileroVadOutput, AutomixInferenceError> {
        if !self.0.is_model_available(SonataModelKind::SileroVad) {
            return Err(AutomixInferenceError::unavailable(
                "Silero VAD model unavailable",
            ));
        }
        self.0.infer_silero_vad(mono_16k).map_err(|err| {
            AutomixInferenceError::inference_failed("silero_vad", format!("{err:#}"))
        })
    }
}

/// Runs the auto-updating 3-model Hugging Face Sonata stack (`BeatThis`, `SileroVad`, `ClapAudio`)
/// in the background for local, vault-cached, and streaming tracks via
/// `Player::decode_mono_pcm_window` (with local ffmpeg fallback), caching results in the shared
/// `CacheDb` without blocking playback.
pub struct ModelAnalyzer {
    playback: Entity<Playback>,
    queue: Entity<Queue>,
    settings: Entity<AppSettings>,
    models: Arc<SonataModelsOwner>,
    cache_db: Option<Arc<CacheDb>>,
    io: Io,
    in_flight: HashSet<String>,
    analyzed: HashSet<String>,
    last_error: HashMap<SonataModelKind, String>,
    last_skip_reason: HashMap<SonataModelKind, String>,
    cooldown_until: HashMap<(String, SonataModelKind), Instant>,
    active: Option<Task<()>>,
    active_key: Option<String>,
    next_active: Option<Task<()>>,
    next_active_key: Option<String>,
    warmup_task: Option<Task<()>>,
    warming_up: bool,
    hf_sync_task: Option<Task<()>>,
    hf_syncing: bool,
    last_sync_summary: Option<String>,
}

impl EventEmitter<ModelAnalysisUpdated> for ModelAnalyzer {}

struct AnalysisTarget {
    id: TrackId,
    track: Track,
    is_outro: bool,
    start_secs: f64,
    player: Option<Arc<dyn Player>>,
}

struct AnalysisOutcome {
    beat_this_saved: bool,
    clap_saved: bool,
    beat_this_err: Option<String>,
    clap_err: Option<String>,
    beat_this_skip: Option<String>,
    clap_skip: Option<String>,
    silero_skip: Option<String>,
    silero_ran: bool,
    decode_err: Option<String>,
}

impl ModelAnalyzer {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        playback: Entity<Playback>,
        queue: Entity<Queue>,
        settings: Entity<AppSettings>,
        models: Arc<SonataModelsOwner>,
        cache_db: Option<Arc<CacheDb>>,
        io: Io,
        cx: &mut Context<Self>,
    ) -> Self {
        cx.observe(&playback, |this, _, cx| {
            this.maybe_analyze(cx);
        })
        .detach();
        cx.observe(&queue, |this, _, cx| {
            this.maybe_analyze_next(cx);
        })
        .detach();
        cx.observe(&settings, |this, _, cx| {
            this.maybe_analyze(cx);
        })
        .detach();
        let auto_update = {
            let s = settings.read(cx);
            s.ai_hf_auto_update_models() && !s.offline_mode()
        };
        let mut this = Self {
            playback,
            queue,
            settings,
            models,
            cache_db,
            io,
            in_flight: HashSet::new(),
            analyzed: HashSet::new(),
            last_error: HashMap::new(),
            last_skip_reason: HashMap::new(),
            cooldown_until: HashMap::new(),
            active: None,
            active_key: None,
            next_active: None,
            next_active_key: None,
            warmup_task: None,
            warming_up: false,
            hf_sync_task: None,
            hf_syncing: false,
            last_sync_summary: None,
        };
        if auto_update {
            this.sync_hf_models(false, cx);
        }
        this
    }

    pub fn last_error(&self, kind: SonataModelKind) -> Option<&str> {
        self.last_error.get(&kind).map(String::as_str)
    }

    pub fn last_skip_reason(&self, kind: SonataModelKind) -> Option<&str> {
        self.last_skip_reason.get(&kind).map(String::as_str)
    }

    pub fn is_warming_up(&self) -> bool {
        self.warming_up
    }

    pub fn is_syncing(&self) -> bool {
        self.hf_syncing
    }

    pub fn last_sync_summary(&self) -> Option<&str> {
        self.last_sync_summary.as_deref()
    }

    /// Broadcasts an external analysis update and clears any stale error/skip diagnostics for
    /// that model.
    pub fn report_external_update(
        &mut self,
        kind: SonataModelKind,
        track_id: String,
        canonical_key: String,
        cx: &mut Context<Self>,
    ) {
        self.last_error.remove(&kind);
        self.last_skip_reason.remove(&kind);
        cx.emit(ModelAnalysisUpdated {
            kind,
            track_id,
            canonical_key,
        });
        cx.notify();
    }

    /// Synchronizes `ClapAudio`, `BeatThis`, and `SileroVad` against Hugging Face in the
    /// background, unloading cached ONNX sessions for any updated revision.
    pub fn sync_hf_models(&mut self, force: bool, cx: &mut Context<Self>) {
        if self.hf_syncing {
            return;
        }
        self.hf_syncing = true;
        self.last_sync_summary = Some("Syncing Hugging Face models...".to_owned());
        cx.notify();

        let models = self.models.clone();
        let io = self.io.clone();
        self.hf_sync_task = Some(cx.spawn(async move |this, cx| {
            let worker = io.spawn(async move {
                let client = reqwest::Client::builder()
                    .user_agent(sonata_core::SONATA_REPO_USER_AGENT)
                    .build()
                    .unwrap_or_default();
                Ok(models.sync_hf_models(&client, force).await)
            });

            let result = join(worker).await;
            this.update(cx, |this, cx| {
                this.hf_syncing = false;
                match result {
                    Ok(results) => {
                        let mut updated = 0usize;
                        let mut installed = 0usize;
                        let mut up_to_date = 0usize;
                        let mut skipped = 0usize;
                        let mut failed = 0usize;
                        let mut changed_kinds = HashSet::new();
                        for res in results {
                            match res.status {
                                HfUpdateStatus::Updated => {
                                    updated += 1;
                                    this.last_error.remove(&res.kind);
                                    this.last_skip_reason.remove(&res.kind);
                                    changed_kinds.insert(res.kind);
                                }
                                HfUpdateStatus::Installed => {
                                    installed += 1;
                                    this.last_error.remove(&res.kind);
                                    this.last_skip_reason.remove(&res.kind);
                                    changed_kinds.insert(res.kind);
                                }
                                HfUpdateStatus::UpToDate => up_to_date += 1,
                                HfUpdateStatus::SkippedCooldown => skipped += 1,
                                HfUpdateStatus::Failed => {
                                    failed += 1;
                                    this.last_error.insert(res.kind, res.message);
                                }
                            }
                        }
                        if !changed_kinds.is_empty() {
                            this.cooldown_until
                                .retain(|(_, kind), _| !changed_kinds.contains(kind));
                            this.analyzed.clear();
                        }
                        let summary = if failed > 0 {
                            format!(
                                "HF sync: {installed} new, {updated} updated, {up_to_date} ok, {skipped} skipped, {failed} failed"
                            )
                        } else {
                            format!(
                                "HF sync: {installed} new, {updated} updated, {up_to_date} ok, {skipped} skipped"
                            )
                        };
                        log::info!("models: {summary}");
                        this.last_sync_summary = Some(summary);
                        if !changed_kinds.is_empty() {
                            this.maybe_analyze(cx);
                        }
                    }
                    Err(err) => {
                        let msg = format!("HF sync failed: {err:#}");
                        log::debug!("models: {msg}");
                        this.last_sync_summary = Some(msg);
                    }
                }
                cx.notify();
            })
            .ok();
        }));
    }

    fn on_cooldown(&self, track_id: &str, kind: SonataModelKind, now: Instant) -> bool {
        self.cooldown_until
            .get(&(track_id.to_owned(), kind))
            .is_some_and(|until| *until > now)
    }

    fn enabled_flags(&self, cx: &App) -> (bool, bool) {
        let settings = self.settings.read(cx);
        (settings.ai_beat_this_enabled(), settings.ai_clap_enabled())
    }

    fn maybe_analyze(&mut self, cx: &mut Context<Self>) {
        self.maybe_analyze_current(cx);
        self.maybe_analyze_next(cx);
    }

    fn maybe_analyze_current(&mut self, cx: &mut Context<Self>) {
        let (beat_this_enabled, clap_enabled) = self.enabled_flags(cx);
        if !beat_this_enabled && !clap_enabled {
            return;
        }
        let Some(track) = self.playback.read(cx).shown_track(cx) else {
            return;
        };
        let Some(id) = track.id.clone().filter(|id| !id.is_station()) else {
            return;
        };
        let duration_secs = track.duration.as_secs_f64();
        let is_outro = duration_secs > WINDOW_SECS;
        let start_secs = if is_outro {
            (duration_secs - WINDOW_SECS).max(0.0)
        } else {
            0.0
        };
        let player = self.playback.read(cx).player_for(&id);
        let spawned = self.spawn_target_analysis(
            AnalysisTarget {
                id,
                track,
                is_outro,
                start_secs,
                player,
            },
            beat_this_enabled,
            clap_enabled,
            cx,
        );
        if let Some((key, task)) = spawned {
            if let Some(prev) = self.active_key.replace(key) {
                self.in_flight.remove(&prev);
            }
            self.active = Some(task);
        }
    }

    fn maybe_analyze_next(&mut self, cx: &mut Context<Self>) {
        let (beat_this_enabled, clap_enabled) = self.enabled_flags(cx);
        if !beat_this_enabled && !clap_enabled {
            return;
        }
        let Some(track) = self.queue.read(cx).upcoming().next().cloned() else {
            return;
        };
        let Some(id) = track.id.clone().filter(|id| !id.is_station()) else {
            return;
        };
        let player = self.playback.read(cx).player_for(&id);
        let spawned = self.spawn_target_analysis(
            AnalysisTarget {
                id,
                track,
                is_outro: false,
                start_secs: 0.0,
                player,
            },
            beat_this_enabled,
            clap_enabled,
            cx,
        );
        if let Some((key, task)) = spawned {
            if let Some(prev) = self.next_active_key.replace(key) {
                self.in_flight.remove(&prev);
            }
            self.next_active = Some(task);
        }
    }

    fn spawn_target_analysis(
        &mut self,
        target: AnalysisTarget,
        beat_this_enabled: bool,
        clap_enabled: bool,
        cx: &mut Context<Self>,
    ) -> Option<(String, Task<()>)> {
        let track_id = target.id.to_string();
        let now = Instant::now();
        let want_beat_this =
            beat_this_enabled && !self.on_cooldown(&track_id, SonataModelKind::BeatThis, now);
        let want_clap =
            clap_enabled && !self.on_cooldown(&track_id, SonataModelKind::ClapAudio, now);
        if !want_beat_this && !want_clap {
            return None;
        }
        let role = if target.is_outro { "outro" } else { "intro" };
        let attempt_key = format!(
            "{track_id}:{role}:{}:{}",
            u8::from(want_beat_this),
            u8::from(want_clap)
        );
        if self.analyzed.contains(&attempt_key) || self.in_flight.contains(&attempt_key) {
            return None;
        }
        self.in_flight.insert(attempt_key.clone());

        let track_name = target.track.name.clone();
        let artist_name = target.track.artists.to_string();
        let canonical_key = canonical_track_key(&track_name, &artist_name);
        let duration_secs = target.track.duration.as_secs_f64();
        let local_path = target.id.local().map(|p| p.to_path_buf());
        let id = target.id;
        let is_outro = target.is_outro;
        let start_secs = target.start_secs;
        let player = target.player;
        let models = self.models.clone();
        let cache_db = self.cache_db.clone();
        let io = self.io.clone();
        let track_id_bg = track_id.clone();
        let canonical_bg = canonical_key.clone();
        let key_ret = attempt_key.clone();

        let task = cx.spawn(async move |this, cx| {
            let worker = io.spawn(async move {
                analyze_window_job(
                    id,
                    track_id_bg,
                    track_name,
                    canonical_bg,
                    duration_secs,
                    is_outro,
                    start_secs,
                    want_beat_this,
                    want_clap,
                    player,
                    local_path,
                    models,
                    cache_db,
                )
                .await
            });

            let result = join(worker).await;
            this.update(cx, |this, cx| {
                this.in_flight.remove(&attempt_key);
                if this.active_key.as_deref() == Some(attempt_key.as_str()) {
                    this.active_key = None;
                }
                if this.next_active_key.as_deref() == Some(attempt_key.as_str()) {
                    this.next_active_key = None;
                }
                match result {
                    Ok(outcome) => {
                        this.apply_outcome(
                            &track_id,
                            &canonical_key,
                            &attempt_key,
                            want_beat_this,
                            want_clap,
                            outcome,
                            cx,
                        );
                    }
                    Err(err) => {
                        let msg = format!("{err:#}");
                        log::debug!("models: background analyzer worker failed: {msg}");
                        let until = Instant::now() + FAILURE_COOLDOWN;
                        if want_beat_this {
                            this.last_error
                                .insert(SonataModelKind::BeatThis, msg.clone());
                            this.cooldown_until
                                .insert((track_id.clone(), SonataModelKind::BeatThis), until);
                        }
                        if want_clap {
                            this.last_error.insert(SonataModelKind::ClapAudio, msg);
                            this.cooldown_until
                                .insert((track_id.clone(), SonataModelKind::ClapAudio), until);
                        }
                        cx.notify();
                    }
                }
            })
            .ok();
        });
        Some((key_ret, task))
    }

    #[allow(clippy::too_many_arguments)]
    fn apply_outcome(
        &mut self,
        track_id: &str,
        canonical_key: &str,
        attempt_key: &str,
        want_beat_this: bool,
        want_clap: bool,
        outcome: AnalysisOutcome,
        cx: &mut Context<Self>,
    ) {
        let mut changed = false;
        let until = Instant::now() + FAILURE_COOLDOWN;

        if let Some(err) = outcome.decode_err {
            if want_beat_this {
                self.last_error
                    .insert(SonataModelKind::BeatThis, err.clone());
                self.cooldown_until
                    .insert((track_id.to_owned(), SonataModelKind::BeatThis), until);
            }
            if want_clap {
                self.last_error.insert(SonataModelKind::ClapAudio, err);
                self.cooldown_until
                    .insert((track_id.to_owned(), SonataModelKind::ClapAudio), until);
            }
            cx.notify();
            return;
        }

        if let Some(reason) = outcome.beat_this_skip {
            self.last_skip_reason
                .insert(SonataModelKind::BeatThis, reason);
            changed = true;
        }
        if let Some(reason) = outcome.clap_skip {
            self.last_skip_reason
                .insert(SonataModelKind::ClapAudio, reason);
            changed = true;
        }
        if let Some(reason) = outcome.silero_skip {
            self.last_skip_reason
                .insert(SonataModelKind::SileroVad, reason);
            changed = true;
        }
        if let Some(ref err) = outcome.beat_this_err {
            self.last_error
                .insert(SonataModelKind::BeatThis, err.clone());
            self.cooldown_until
                .insert((track_id.to_owned(), SonataModelKind::BeatThis), until);
            changed = true;
        }
        if let Some(ref err) = outcome.clap_err {
            self.last_error
                .insert(SonataModelKind::ClapAudio, err.clone());
            self.cooldown_until
                .insert((track_id.to_owned(), SonataModelKind::ClapAudio), until);
            changed = true;
        }

        if outcome.beat_this_saved {
            self.last_error.remove(&SonataModelKind::BeatThis);
            self.last_skip_reason.remove(&SonataModelKind::BeatThis);
            if outcome.silero_ran {
                self.last_error.remove(&SonataModelKind::SileroVad);
                self.last_skip_reason.remove(&SonataModelKind::SileroVad);
            }
            cx.emit(ModelAnalysisUpdated {
                kind: SonataModelKind::BeatThis,
                track_id: track_id.to_owned(),
                canonical_key: canonical_key.to_owned(),
            });
            changed = true;
        }
        if outcome.clap_saved {
            self.last_error.remove(&SonataModelKind::ClapAudio);
            self.last_skip_reason.remove(&SonataModelKind::ClapAudio);
            cx.emit(ModelAnalysisUpdated {
                kind: SonataModelKind::ClapAudio,
                track_id: track_id.to_owned(),
                canonical_key: canonical_key.to_owned(),
            });
            changed = true;
        }

        if outcome.beat_this_err.is_none() && outcome.clap_err.is_none() {
            self.analyzed.insert(attempt_key.to_owned());
        }
        if changed {
            cx.notify();
        }
    }

    /// Walks liked + history tracks one at a time in the background and computes missing
    /// CLAP embeddings (`model_version == CLAP_AUDIO_MODEL_VERSION`), emitting
    /// `ModelAnalysisUpdated` as each track completes. Overlapping invocations are ignored.
    pub fn warm_up_library(&mut self, cx: &mut Context<Self>) {
        if self.warming_up || !cx.has_global::<Sonata>() {
            return;
        }
        if !self.models.is_model_available(SonataModelKind::ClapAudio) {
            self.last_skip_reason.insert(
                SonataModelKind::ClapAudio,
                "CLAP Audio model unavailable or ONNX Runtime missing".to_owned(),
            );
            cx.notify();
            return;
        }
        let Some(cache_db) = self.cache_db.clone() else {
            return;
        };
        type AnalysisCandidate = (TrackId, Track, Option<Arc<dyn Player>>);
        let mut seen = HashSet::new();
        let mut candidates: Vec<AnalysisCandidate> = Vec::new();
        let now = Instant::now();
        {
            let sonata = Sonata::global(cx);
            let library = sonata.library.read(cx);
            let history = sonata.history.read(cx);
            let playback = self.playback.read(cx);
            let mut push = |track: &Track| {
                let Some(id) = track.id.clone().filter(|id| !id.is_station()) else {
                    return;
                };
                let tid = id.to_string();
                if !seen.insert(tid.clone())
                    || self.on_cooldown(&tid, SonataModelKind::ClapAudio, now)
                {
                    return;
                }
                let player = playback.player_for(&id);
                if player.is_some() || id.local().is_some() {
                    candidates.push((id, track.clone(), player));
                }
            };
            for shelf in [Shelf::Local, Shelf::Streaming] {
                for track in library.state(shelf).tracks() {
                    push(track);
                }
            }
            for track in history.tracks() {
                push(track);
            }
        }
        if candidates.is_empty() {
            return;
        }

        self.warming_up = true;
        cx.notify();
        let models = self.models.clone();
        let io = self.io.clone();
        self.warmup_task = Some(cx.spawn(async move |this, cx| {
            let mut processed = 0usize;
            for (id, track, player) in candidates {
                let track_id = id.to_string();
                let canonical_key = canonical_track_key(&track.name, &track.artists);
                let already = {
                    let db = cache_db.clone();
                    let tid = track_id.clone();
                    io.spawn_blocking(move || {
                        db.get_clap_embedding(&tid)
                            .ok()
                            .flatten()
                            .is_some_and(|m| m.model_version == CLAP_AUDIO_MODEL_VERSION)
                    })
                    .await
                    .unwrap_or(true)
                };
                if already {
                    continue;
                }
                let local_path = id.local().map(|p| p.to_path_buf());
                let models_step = models.clone();
                let db_step = cache_db.clone();
                let track_id_bg = track_id.clone();
                let canonical_bg = canonical_key.clone();
                let track_name = track.name.clone();
                let dur = track.duration.as_secs_f64();
                let outcome = join(io.spawn(async move {
                    analyze_window_job(
                        id,
                        track_id_bg,
                        track_name,
                        canonical_bg,
                        dur,
                        false,
                        0.0,
                        false,
                        true,
                        player,
                        local_path,
                        models_step,
                        Some(db_step),
                    )
                    .await
                }))
                .await;

                let keep_going = this
                    .update(cx, |this, cx| match outcome {
                        Ok(out) if out.clap_saved => {
                            this.last_error.remove(&SonataModelKind::ClapAudio);
                            this.last_skip_reason.remove(&SonataModelKind::ClapAudio);
                            cx.emit(ModelAnalysisUpdated {
                                kind: SonataModelKind::ClapAudio,
                                track_id,
                                canonical_key,
                            });
                            cx.notify();
                        }
                        Ok(out) => {
                            let until = Instant::now() + FAILURE_COOLDOWN;
                            if let Some(err) = out.decode_err.or(out.clap_err) {
                                this.last_error.insert(SonataModelKind::ClapAudio, err);
                                this.cooldown_until
                                    .insert((track_id, SonataModelKind::ClapAudio), until);
                                cx.notify();
                            }
                        }
                        Err(err) => {
                            let until = Instant::now() + FAILURE_COOLDOWN;
                            this.last_error
                                .insert(SonataModelKind::ClapAudio, format!("{err:#}"));
                            this.cooldown_until
                                .insert((track_id, SonataModelKind::ClapAudio), until);
                            cx.notify();
                        }
                    })
                    .is_ok();
                if !keep_going {
                    return;
                }
                processed += 1;
                cx.background_executor().timer(WARMUP_DELAY).await;
            }
            this.update(cx, |this, cx| {
                this.warming_up = false;
                log::info!("models: warm-up complete ({processed} CLAP tracks processed)");
                cx.notify();
            })
            .ok();
        }));
    }
}

fn beat_this_window_cached(
    existing: Option<&TrackAnalysis>,
    is_outro: bool,
    window_start_secs: f64,
) -> bool {
    let Some(existing) = existing else {
        return false;
    };
    if existing.model_version != Some(BEAT_THIS_MODEL_VERSION) {
        return false;
    }
    if is_outro {
        existing.outro_start_secs.is_some()
            && existing
                .beats
                .last()
                .is_some_and(|&t| t >= window_start_secs + 1.0)
    } else {
        existing.intro_end_secs.is_some()
            || existing.beats.first().is_some_and(|&t| t <= WINDOW_SECS)
    }
}

#[allow(clippy::too_many_arguments)]
async fn analyze_window_job(
    id: TrackId,
    track_id: String,
    track_name: String,
    canonical_key: String,
    duration_secs: f64,
    is_outro: bool,
    start_secs: f64,
    want_beat_this: bool,
    want_clap: bool,
    player: Option<Arc<dyn Player>>,
    local_path: Option<std::path::PathBuf>,
    models: Arc<SonataModelsOwner>,
    cache_db: Option<Arc<CacheDb>>,
) -> Result<AnalysisOutcome, anyhow::Error> {
    let existing_beat_this = if want_beat_this {
        cache_db
            .as_ref()
            .and_then(|db| db.get_track_analysis(&track_id))
    } else {
        None
    };
    let need_beat_this = want_beat_this
        && !beat_this_window_cached(existing_beat_this.as_ref(), is_outro, start_secs);
    let need_clap = want_clap
        && !cache_db.as_ref().is_some_and(|db| {
            db.get_clap_embedding(&track_id)
                .ok()
                .flatten()
                .is_some_and(|m| m.model_version == CLAP_AUDIO_MODEL_VERSION)
        });

    let mut outcome = AnalysisOutcome {
        beat_this_saved: false,
        clap_saved: false,
        beat_this_err: None,
        clap_err: None,
        beat_this_skip: None,
        clap_skip: None,
        silero_skip: None,
        silero_ran: false,
        decode_err: None,
    };
    if !need_beat_this && !need_clap {
        return Ok(outcome);
    }

    let beat_this_avail = need_beat_this && models.is_model_available(SonataModelKind::BeatThis);
    let silero_avail = beat_this_avail && models.is_model_available(SonataModelKind::SileroVad);
    let clap_avail = need_clap && models.is_model_available(SonataModelKind::ClapAudio);
    if need_beat_this && !beat_this_avail {
        outcome.beat_this_skip = Some("Beat This! model unavailable".to_owned());
    }
    if beat_this_avail && !silero_avail {
        outcome.silero_skip = Some("Silero VAD model unavailable".to_owned());
    }
    if need_clap && !clap_avail {
        outcome.clap_skip = Some("CLAP Audio model unavailable".to_owned());
    }
    if !beat_this_avail && !clap_avail {
        return Ok(outcome);
    }

    // Decode at 48 kHz when CLAP is needed so it keeps full bandwidth and Beat This!/Silero
    // downsample from the same decoded window; otherwise decode directly at 22.05 kHz.
    let target_rate = if clap_avail {
        dsp::CLAP_SAMPLE_RATE
    } else {
        dsp::SONATA_MEL_SAMPLE_RATE
    };
    let decoded = match player {
        Some(player) => {
            player
                .decode_mono_pcm_window(
                    &id,
                    Duration::from_secs_f64(start_secs.max(0.0)),
                    Duration::from_secs_f64(WINDOW_SECS),
                    target_rate,
                )
                .await
        }
        None => Err(anyhow::anyhow!("no playback engine for track")),
    };

    let (pcm, pcm_rate, actual_start_secs, window_dur, full_dur) = match decoded {
        Ok((pcm, actual_start, win_dur, full_dur)) => {
            (pcm, target_rate, actual_start, win_dur, full_dur)
        }
        Err(player_err) => {
            if let Some(path) = local_path {
                let path_str = path.to_string_lossy().into_owned();
                if clap_avail {
                    let mono_48k = sonata_runtime::automix::decode_audio_clap_ffmpeg(
                        &path_str,
                        &[],
                        start_secs.max(0.0),
                        WINDOW_SECS,
                    )
                    .await
                    .map_err(|err| anyhow::anyhow!("{err}"))?;
                    let win_dur = mono_48k.len() as f64 / f64::from(dsp::CLAP_SAMPLE_RATE);
                    (
                        mono_48k,
                        dsp::CLAP_SAMPLE_RATE,
                        start_secs.max(0.0),
                        win_dur,
                        duration_secs,
                    )
                } else {
                    let window = sonata_runtime::automix::decode_audio_window_ffmpeg(
                        &path_str,
                        &[],
                        is_outro,
                        duration_secs,
                    )
                    .await
                    .map_err(|err| anyhow::anyhow!("{err}"))?;
                    (
                        window.mono_22050,
                        dsp::SONATA_MEL_SAMPLE_RATE,
                        window.window_start_secs,
                        window.window_duration_secs,
                        duration_secs,
                    )
                }
            } else {
                outcome.decode_err = Some(format!("{player_err:#}"));
                return Ok(outcome);
            }
        }
    };

    let full_duration_secs = if full_dur.is_finite() && full_dur > 0.0 {
        full_dur
    } else if duration_secs.is_finite() && duration_secs > 0.0 {
        duration_secs
    } else {
        actual_start_secs + window_dur
    };
    let track_id_bg = track_id.clone();
    let models_bg = models.clone();
    let computed = tokio::task::spawn_blocking(move || {
        let beat_this_res = if beat_this_avail {
            let mono_22k_owned;
            let mono_22k = if pcm_rate == dsp::SONATA_MEL_SAMPLE_RATE {
                &pcm
            } else {
                mono_22k_owned =
                    dsp::downmix_and_resample_mono(&pcm, pcm_rate, 1, dsp::SONATA_MEL_SAMPLE_RATE);
                &mono_22k_owned
            };
            let (mel, frames) = dsp::compute_sonata_mel_128(mono_22k);
            if frames == 0 {
                Some(Err("audio too short for Beat This! mel frames".to_owned()))
            } else {
                let mono_16k = if silero_avail {
                    dsp::downmix_and_resample_mono(&pcm, pcm_rate, 1, dsp::SILERO_SAMPLE_RATE)
                } else {
                    Vec::new()
                };
                let loudness_rms_db = dsp::compute_rms_db(mono_22k);
                let backend = BeatThisSileroBackend(&models_bg);
                Some(
                    analyze_track_mel_with_beat_this(
                        &track_id_bg,
                        mono_22k,
                        &mono_16k,
                        &mel,
                        frames,
                        window_dur,
                        loudness_rms_db,
                        &backend,
                    )
                    .map(|raw| rebase_window_analysis(raw, actual_start_secs, full_duration_secs))
                    .map_err(|err| format!("{err}")),
                )
            }
        } else {
            None
        };

        let clap_res = if clap_avail {
            let (clap_mel, clap_frames) = dsp::compute_clap_mel_64(&pcm);
            if clap_frames == 0 {
                Some(Err("audio too short for CLAP mel frames".to_owned()))
            } else {
                Some(
                    models_bg
                        .infer_clap_audio(&clap_mel, clap_frames)
                        .map_err(|err| format!("{err:#}")),
                )
            }
        } else {
            None
        };
        (beat_this_res, clap_res)
    })
    .await
    .map_err(|err| anyhow::anyhow!("model analyzer task panicked: {err}"))?;

    if let Some(beat_this_res) = computed.0 {
        match beat_this_res {
            Ok(rebased) => {
                outcome.silero_ran = silero_avail && !rebased.vocal_activity.is_empty();
                if let Some(ref db) = cache_db {
                    let final_analysis = match existing_beat_this {
                        Some(existing)
                            if existing.model_version == Some(BEAT_THIS_MODEL_VERSION) =>
                        {
                            merge_track_analyses(existing, rebased, is_outro)
                        }
                        _ => rebased,
                    };
                    db.set_track_analysis_with_key(&final_analysis, &canonical_key);
                    outcome.beat_this_saved = true;
                }
            }
            Err(err) => {
                log::debug!("models: Beat This! failed for {track_name}: {err}");
                outcome.beat_this_err = Some(err);
            }
        }
    }
    if let Some(clap_res) = computed.1 {
        match clap_res {
            Ok(clap) => {
                if let Some(ref db) = cache_db {
                    let fp16 = encode_embedding_fp16(&clap.embedding);
                    let anchors_json = serde_json::to_string(&clap.top_anchors)
                        .unwrap_or_else(|_| "[]".to_owned());
                    match db.upsert_clap_embedding(
                        &track_id,
                        &canonical_key,
                        clap.model_version,
                        &fp16,
                        &anchors_json,
                    ) {
                        Ok(()) => outcome.clap_saved = true,
                        Err(err) => {
                            log::debug!("models: CLAP cache write failed for {track_name}: {err}");
                            outcome.clap_err = Some(err.to_string());
                        }
                    }
                }
            }
            Err(err) => {
                log::debug!("models: CLAP failed for {track_name}: {err}");
                outcome.clap_err = Some(err);
            }
        }
    }
    if outcome.beat_this_saved || outcome.clap_saved {
        log::info!(
            "models: analyzed {} (role={}, beat_this={}, silero={}, clap={})",
            track_name,
            if is_outro { "outro" } else { "intro" },
            outcome.beat_this_saved,
            outcome.silero_ran,
            outcome.clap_saved
        );
    }
    Ok(outcome)
}
