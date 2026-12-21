use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::{Duration, Instant};

use gpui::{App, Context, Entity, EventEmitter, Task};
use music::{Player, Track, TrackId};
use sonata_core::automix::{
    AutomixInferenceBackend, AutomixInferenceError, CadenceOutput, MOTIF_MODEL_VERSION,
    SonataModelKind, TrackAnalysis, analyze_track_mel_with_cadence, dsp, merge_track_analyses,
    rebase_window_analysis,
};
use sonata_core::cache::CacheDb;
use sonata_core::stats::canonical_track_key;
use sonata_runtime::models::SonataModelsOwner;

use crate::{AppSettings, Io, Playback, Queue, Shelf, Sonata, join};

const FAILURE_COOLDOWN: Duration = Duration::from_secs(10 * 60);
const WINDOW_SECS: f64 = 45.0;
const WARMUP_DELAY: Duration = Duration::from_millis(500);

/// Event emitted whenever Cadence, Motif, or Verse writes a fresh analysis result.
#[derive(Clone, Debug)]
pub struct ModelAnalysisUpdated {
    pub kind: SonataModelKind,
    pub track_id: String,
    pub canonical_key: String,
}

struct CadenceOnlyBackend<'a>(&'a SonataModelsOwner);

impl AutomixInferenceBackend for CadenceOnlyBackend<'_> {
    fn is_available(&self) -> bool {
        self.0.is_model_available(SonataModelKind::Cadence)
    }

    fn run_cadence(
        &self,
        mel: &[f32],
        frames: usize,
        _n_mels: usize,
    ) -> Result<CadenceOutput, AutomixInferenceError> {
        self.0
            .infer_cadence(mel, frames)
            .map_err(|err| AutomixInferenceError::inference_failed("cadence", format!("{err:#}")))
    }
}

/// Runs Sonata Cadence v1 (`track_analysis`) and Motif v2 (`motif_analysis`) in the background
/// for local, vault-cached, and streaming tracks via `Player::decode_mono_pcm_window` (with local
/// ffmpeg fallback), computing the shared 128-bin Slaney Mel spectrogram once per window and
/// caching results in the shared `CacheDb` without blocking playback.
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
    cadence_saved: bool,
    motif_saved: bool,
    cadence_err: Option<String>,
    motif_err: Option<String>,
    cadence_skip: Option<String>,
    motif_skip: Option<String>,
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
        Self {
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
        }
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

    /// Broadcasts an external analysis update (such as Verse v1 alignment from `Lyrics`) and
    /// clears any stale error/skip diagnostics for that model.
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

    fn on_cooldown(&self, track_id: &str, kind: SonataModelKind, now: Instant) -> bool {
        self.cooldown_until
            .get(&(track_id.to_owned(), kind))
            .is_some_and(|until| *until > now)
    }

    fn enabled_flags(&self, cx: &App) -> (bool, bool) {
        let settings = self.settings.read(cx);
        (settings.ai_cadence_enabled(), settings.ai_motif_enabled())
    }

    fn maybe_analyze(&mut self, cx: &mut Context<Self>) {
        self.maybe_analyze_current(cx);
        self.maybe_analyze_next(cx);
    }

    fn maybe_analyze_current(&mut self, cx: &mut Context<Self>) {
        let (cadence_enabled, motif_enabled) = self.enabled_flags(cx);
        if !cadence_enabled && !motif_enabled {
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
            cadence_enabled,
            motif_enabled,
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
        let (cadence_enabled, motif_enabled) = self.enabled_flags(cx);
        if !cadence_enabled && !motif_enabled {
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
            cadence_enabled,
            motif_enabled,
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
        cadence_enabled: bool,
        motif_enabled: bool,
        cx: &mut Context<Self>,
    ) -> Option<(String, Task<()>)> {
        let track_id = target.id.to_string();
        let now = Instant::now();
        let want_cadence =
            cadence_enabled && !self.on_cooldown(&track_id, SonataModelKind::Cadence, now);
        let want_motif = motif_enabled && !self.on_cooldown(&track_id, SonataModelKind::Motif, now);
        if !want_cadence && !want_motif {
            return None;
        }
        let role = if target.is_outro { "outro" } else { "intro" };
        let attempt_key = format!(
            "{track_id}:{role}:{}:{}",
            u8::from(want_cadence),
            u8::from(want_motif)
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
                    want_cadence,
                    want_motif,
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
                            want_cadence,
                            want_motif,
                            outcome,
                            cx,
                        );
                    }
                    Err(err) => {
                        let msg = format!("{err:#}");
                        log::debug!("models: background analyzer worker failed: {msg}");
                        let until = Instant::now() + FAILURE_COOLDOWN;
                        if want_cadence {
                            this.last_error
                                .insert(SonataModelKind::Cadence, msg.clone());
                            this.cooldown_until
                                .insert((track_id.clone(), SonataModelKind::Cadence), until);
                        }
                        if want_motif {
                            this.last_error.insert(SonataModelKind::Motif, msg);
                            this.cooldown_until
                                .insert((track_id.clone(), SonataModelKind::Motif), until);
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
        want_cadence: bool,
        want_motif: bool,
        outcome: AnalysisOutcome,
        cx: &mut Context<Self>,
    ) {
        let mut changed = false;
        let until = Instant::now() + FAILURE_COOLDOWN;

        if let Some(err) = outcome.decode_err {
            if want_cadence {
                self.last_error
                    .insert(SonataModelKind::Cadence, err.clone());
                self.cooldown_until
                    .insert((track_id.to_owned(), SonataModelKind::Cadence), until);
            }
            if want_motif {
                self.last_error.insert(SonataModelKind::Motif, err);
                self.cooldown_until
                    .insert((track_id.to_owned(), SonataModelKind::Motif), until);
            }
            cx.notify();
            return;
        }

        if let Some(reason) = outcome.cadence_skip {
            self.last_skip_reason
                .insert(SonataModelKind::Cadence, reason);
            changed = true;
        }
        if let Some(reason) = outcome.motif_skip {
            self.last_skip_reason
                .insert(SonataModelKind::Motif, reason);
            changed = true;
        }
        if let Some(ref err) = outcome.cadence_err {
            self.last_error
                .insert(SonataModelKind::Cadence, err.clone());
            self.cooldown_until
                .insert((track_id.to_owned(), SonataModelKind::Cadence), until);
            changed = true;
        }
        if let Some(ref err) = outcome.motif_err {
            self.last_error.insert(SonataModelKind::Motif, err.clone());
            self.cooldown_until
                .insert((track_id.to_owned(), SonataModelKind::Motif), until);
            changed = true;
        }

        if outcome.cadence_saved {
            self.last_error.remove(&SonataModelKind::Cadence);
            self.last_skip_reason.remove(&SonataModelKind::Cadence);
            cx.emit(ModelAnalysisUpdated {
                kind: SonataModelKind::Cadence,
                track_id: track_id.to_owned(),
                canonical_key: canonical_key.to_owned(),
            });
            changed = true;
        }
        if outcome.motif_saved {
            self.last_error.remove(&SonataModelKind::Motif);
            self.last_skip_reason.remove(&SonataModelKind::Motif);
            cx.emit(ModelAnalysisUpdated {
                kind: SonataModelKind::Motif,
                track_id: track_id.to_owned(),
                canonical_key: canonical_key.to_owned(),
            });
            changed = true;
        }

        if outcome.cadence_err.is_none() && outcome.motif_err.is_none() {
            self.analyzed.insert(attempt_key.to_owned());
        }
        if changed {
            cx.notify();
        }
    }

    /// Walks liked + history tracks one at a time in the background and computes missing
    /// Motif v2 embeddings (`model_version == 2`), emitting `ModelAnalysisUpdated` as each
    /// track completes. Overlapping invocations are ignored.
    pub fn warm_up_library(&mut self, cx: &mut Context<Self>) {
        if self.warming_up || !cx.has_global::<Sonata>() {
            return;
        }
        if !self.models.is_model_available(SonataModelKind::Motif) {
            self.last_skip_reason.insert(
                SonataModelKind::Motif,
                "Motif v2 model unavailable or ONNX Runtime missing".to_owned(),
            );
            cx.notify();
            return;
        }
        let Some(cache_db) = self.cache_db.clone() else {
            return;
        };
        let mut seen = HashSet::new();
        let mut candidates: Vec<(TrackId, Track, Option<Arc<dyn Player>>)> = Vec::new();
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
                if !seen.insert(tid.clone()) || self.on_cooldown(&tid, SonataModelKind::Motif, now)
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
                        db.get_motif_analysis(&tid)
                            .is_some_and(|m| m.model_version == MOTIF_MODEL_VERSION)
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
                        Ok(out) if out.motif_saved => {
                            this.last_error.remove(&SonataModelKind::Motif);
                            this.last_skip_reason.remove(&SonataModelKind::Motif);
                            cx.emit(ModelAnalysisUpdated {
                                kind: SonataModelKind::Motif,
                                track_id,
                                canonical_key,
                            });
                            cx.notify();
                        }
                        Ok(out) => {
                            let until = Instant::now() + FAILURE_COOLDOWN;
                            if let Some(err) = out.decode_err.or(out.motif_err) {
                                this.last_error.insert(SonataModelKind::Motif, err);
                                this.cooldown_until
                                    .insert((track_id, SonataModelKind::Motif), until);
                                cx.notify();
                            }
                        }
                        Err(err) => {
                            let until = Instant::now() + FAILURE_COOLDOWN;
                            this.last_error
                                .insert(SonataModelKind::Motif, format!("{err:#}"));
                            this.cooldown_until
                                .insert((track_id, SonataModelKind::Motif), until);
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
                log::info!("models: warm-up complete ({processed} Motif v2 tracks processed)");
                cx.notify();
            })
            .ok();
        }));
    }
}

fn cadence_window_cached(
    existing: Option<&TrackAnalysis>,
    is_outro: bool,
    window_start_secs: f64,
) -> bool {
    let Some(existing) = existing else {
        return false;
    };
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
    want_cadence: bool,
    want_motif: bool,
    player: Option<Arc<dyn Player>>,
    local_path: Option<std::path::PathBuf>,
    models: Arc<SonataModelsOwner>,
    cache_db: Option<Arc<CacheDb>>,
) -> Result<AnalysisOutcome, anyhow::Error> {
    let existing_cadence = if want_cadence {
        cache_db
            .as_ref()
            .and_then(|db| db.get_track_analysis(&track_id))
    } else {
        None
    };
    let need_cadence =
        want_cadence && !cadence_window_cached(existing_cadence.as_ref(), is_outro, start_secs);
    let need_motif = want_motif
        && !cache_db.as_ref().is_some_and(|db| {
            db.get_motif_analysis(&track_id)
                .is_some_and(|m| m.model_version == MOTIF_MODEL_VERSION)
        });

    let mut outcome = AnalysisOutcome {
        cadence_saved: false,
        motif_saved: false,
        cadence_err: None,
        motif_err: None,
        cadence_skip: None,
        motif_skip: None,
        decode_err: None,
    };
    if !need_cadence && !need_motif {
        return Ok(outcome);
    }

    let cadence_avail = need_cadence && models.is_model_available(SonataModelKind::Cadence);
    let motif_avail = need_motif && models.is_model_available(SonataModelKind::Motif);
    if need_cadence && !cadence_avail {
        outcome.cadence_skip = Some("Cadence v1 model unavailable".to_owned());
    }
    if need_motif && !motif_avail {
        outcome.motif_skip = Some("Motif v2 model unavailable".to_owned());
    }
    if !cadence_avail && !motif_avail {
        return Ok(outcome);
    }

    let decoded = match player {
        Some(player) => {
            player
                .decode_mono_pcm_window(
                    &id,
                    Duration::from_secs_f64(start_secs.max(0.0)),
                    Duration::from_secs_f64(WINDOW_SECS),
                    dsp::SONATA_MEL_SAMPLE_RATE,
                )
                .await
        }
        None => Err(anyhow::anyhow!("no playback engine for track")),
    };

    let (mono_22k, actual_start_secs, window_dur, full_dur) = match decoded {
        Ok(tuple) => tuple,
        Err(player_err) => {
            if let Some(path) = local_path {
                let path_str = path.to_string_lossy().into_owned();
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
                    window.window_start_secs,
                    window.window_duration_secs,
                    duration_secs,
                )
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
        let (mel, frames) = dsp::compute_sonata_mel_128(&mono_22k);
        if frames == 0 {
            return (
                cadence_avail.then(|| Err("audio too short for mel frames".to_owned())),
                motif_avail.then(|| Err("audio too short for mel frames".to_owned())),
            );
        }
        let loudness_rms_db = dsp::compute_rms_db(&mono_22k);
        let cadence_res = if cadence_avail {
            let backend = CadenceOnlyBackend(&models_bg);
            Some(
                analyze_track_mel_with_cadence(
                    &track_id_bg,
                    &mono_22k,
                    &mel,
                    frames,
                    window_dur,
                    loudness_rms_db,
                    &backend,
                )
                .map(|raw| rebase_window_analysis(raw, actual_start_secs, full_duration_secs))
                .map_err(|err| format!("{err}")),
            )
        } else {
            None
        };
        let motif_res = if motif_avail {
            Some(
                models_bg
                    .infer_motif(&mel, frames)
                    .map_err(|err| format!("{err:#}")),
            )
        } else {
            None
        };
        (cadence_res, motif_res)
    })
    .await
    .map_err(|err| anyhow::anyhow!("model analyzer task panicked: {err}"))?;

    if let Some(cadence_res) = computed.0 {
        match cadence_res {
            Ok(rebased) => {
                if let Some(ref db) = cache_db {
                    let final_analysis = match existing_cadence {
                        Some(existing) => merge_track_analyses(existing, rebased, is_outro),
                        None => rebased,
                    };
                    db.set_track_analysis_with_key(&final_analysis, &canonical_key);
                    outcome.cadence_saved = true;
                }
            }
            Err(err) => {
                log::debug!("models: Cadence v1 failed for {track_name}: {err}");
                outcome.cadence_err = Some(err);
            }
        }
    }
    if let Some(motif_res) = computed.1 {
        match motif_res {
            Ok(motif) => {
                if let Some(ref db) = cache_db {
                    db.set_motif_analysis_with_key(&track_id, &canonical_key, &motif);
                    outcome.motif_saved = true;
                }
            }
            Err(err) => {
                log::debug!("models: Motif v2 failed for {track_name}: {err}");
                outcome.motif_err = Some(err);
            }
        }
    }
    if outcome.cadence_saved || outcome.motif_saved {
        log::info!(
            "models: analyzed {} (role={}, cadence={}, motif={})",
            track_name,
            if is_outro { "outro" } else { "intro" },
            outcome.cadence_saved,
            outcome.motif_saved
        );
    }
    Ok(outcome)
}
