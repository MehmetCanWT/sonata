use super::*;

impl SessionActor {
    pub(super) async fn handle_command(&mut self, cmd: SessionCommand) {
        match cmd {
            SessionCommand::RestoreQueue {
                tracks,
                current_index,
                history,
                position_secs,
                stream_badge,
            } => {
                if !self.playback.queue.is_empty()
                    || self.playback.current_index.is_some()
                    || tracks.is_empty()
                {
                    return;
                }
                let idx = current_index.map(|i| i.min(tracks.len() - 1)).or(Some(0));
                self.playback.queue = tracks;
                self.playback.current_index = idx;
                let mut valid_history: Vec<usize> = history
                    .into_iter()
                    .filter(|&i| i < self.playback.queue.len())
                    .collect();
                if valid_history.len() > crate::player::persistence::MAX_PERSISTED_HISTORY_INDICES {
                    let excess = valid_history.len()
                        - crate::player::persistence::MAX_PERSISTED_HISTORY_INDICES;
                    valid_history.drain(..excess);
                }
                self.playback.history = valid_history;
                self.playback.clear_upcoming();
                self.playback.active_stream = None;
                self.playback.base_stream = None;
                self.playback.paused = true;
                self.playback.loading_track = false;
                self.awaiting_playback_start = false;

                let active_track = idx.and_then(|i| self.playback.queue.get(i));
                let duration_opt = active_track.and_then(|t| t.duration_secs);
                let sanitized_pos = crate::player::persistence::sanitize_resume_position_secs(
                    position_secs,
                    duration_opt,
                );
                self.playback.duration_secs = duration_opt.unwrap_or(0) as f64;
                self.playback.position_secs = sanitized_pos;
                self.playback.stream_badge = stream_badge.clone();
                self.pos_anchor = None;
                self.pending_restore_position_secs = active_track
                    .filter(|_| sanitized_pos >= 0.05)
                    .map(|t| (t.id.clone(), sanitized_pos));

                self.publish_progress();
                self.emit(SessionEvent::SessionRestored {
                    queue: self.playback.queue.clone(),
                    current_index: self.playback.current_index,
                    history: self.playback.history.clone(),
                    position_secs: self.playback.position_secs,
                    stream_badge,
                })
                .await;
            }
            SessionCommand::SnapshotPersistence(reply) => {
                let snapshot = crate::player::persistence::PersistedPlaybackSession::from_playback(
                    &self.playback.queue,
                    self.playback.current_index,
                    &self.playback.history,
                    self.interpolated_position(),
                    None,
                    self.playback.stream_badge.clone(),
                );
                let _ = reply.send(snapshot);
            }
            SessionCommand::PlayQueue {
                tracks,
                start_index,
                push_history,
            } => {
                if tracks.is_empty() {
                    return;
                }
                self.pending_restore_position_secs = None;
                PlaybackCoordinator::apply(
                    &mut self.playback,
                    PlaybackCommand::QueueChanged(tracks),
                );
                let idx = start_index.min(self.playback.queue.len() - 1);
                self.emit(SessionEvent::QueueChanged {
                    queue: self.playback.queue.clone(),
                    current_index: self.playback.current_index,
                    status: None,
                })
                .await;
                self.play_index_with_stream(idx, push_history, None).await;
            }
            SessionCommand::PlayIndex {
                index,
                push_history,
            } => {
                if index < self.playback.queue.len() {
                    self.pending_restore_position_secs = None;
                    self.play_index_with_stream(index, push_history, None).await;
                }
            }
            SessionCommand::PlayTrackNext(track) => {
                let title = track.title.clone();
                if self.playback.queue.is_empty() {
                    self.pending_restore_position_secs = None;
                    self.playback.queue.push(track);
                    self.emit(SessionEvent::QueueChanged {
                        queue: self.playback.queue.clone(),
                        current_index: self.playback.current_index,
                        status: Some(QueueStatusNotice::PlayingNext(title)),
                    })
                    .await;
                    self.play_index_with_stream(0, false, None).await;
                } else {
                    let insert_at = self
                        .playback
                        .current_index
                        .map(|i| (i + 1).min(self.playback.queue.len()))
                        .unwrap_or(0);
                    self.playback.queue.insert(insert_at, track);
                    self.playback.on_insert(insert_at);
                    self.prepared_crossfade_next = None;
                    if self.crossfade_exit_active
                        && !matches!(
                            self.evaluate_current_crossfade_policy(),
                            CrossfadeDecision::Apply { .. }
                        )
                    {
                        self.cancel_crossfade(true).await;
                    }
                    self.emit(SessionEvent::QueueChanged {
                        queue: self.playback.queue.clone(),
                        current_index: self.playback.current_index,
                        status: Some(QueueStatusNotice::PlayingNext(title)),
                    })
                    .await;
                    self.maybe_precache_next().await;
                }
            }
            SessionCommand::AddTrackToQueue(track) => {
                let title = track.title.clone();
                self.playback.queue.push(track);
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                self.emit(SessionEvent::QueueChanged {
                    queue: self.playback.queue.clone(),
                    current_index: self.playback.current_index,
                    status: Some(QueueStatusNotice::AddedToQueue(title)),
                })
                .await;
                self.maybe_precache_next().await;
            }
            SessionCommand::RemoveFromQueue(idx) => {
                if idx < self.playback.queue.len() && Some(idx) != self.playback.current_index {
                    self.playback.queue.remove(idx);
                    self.playback.on_remove(idx);
                    self.prepared_crossfade_next = None;
                    if self.crossfade_exit_active
                        && !matches!(
                            self.evaluate_current_crossfade_policy(),
                            CrossfadeDecision::Apply { .. }
                        )
                    {
                        self.cancel_crossfade(true).await;
                    }
                    self.emit(SessionEvent::QueueChanged {
                        queue: self.playback.queue.clone(),
                        current_index: self.playback.current_index,
                        status: None,
                    })
                    .await;
                    self.maybe_precache_next().await;
                }
            }
            SessionCommand::MoveQueueItem { from, to } => {
                let len = self.playback.queue.len();
                if from < len && to < len && from != to {
                    let item = self.playback.queue.remove(from);
                    self.playback.queue.insert(to, item);
                    self.playback.on_move(from, to);
                    self.prepared_crossfade_next = None;
                    if self.crossfade_exit_active
                        && !matches!(
                            self.evaluate_current_crossfade_policy(),
                            CrossfadeDecision::Apply { .. }
                        )
                    {
                        self.cancel_crossfade(true).await;
                    }
                    self.emit(SessionEvent::QueueChanged {
                        queue: self.playback.queue.clone(),
                        current_index: self.playback.current_index,
                        status: None,
                    })
                    .await;
                    self.maybe_precache_next().await;
                }
            }
            SessionCommand::ClearQueue => {
                self.pending_restore_position_secs = None;
                if let Some(cur_idx) = self.playback.current_index {
                    if let Some(cur) = self.playback.queue.get(cur_idx).cloned() {
                        self.playback.queue = vec![cur];
                        self.playback.current_index = Some(0);
                    } else {
                        self.playback.queue.clear();
                        self.playback.current_index = None;
                    }
                } else {
                    self.playback.queue.clear();
                }
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                if self.crossfade_exit_active
                    && !matches!(
                        self.evaluate_current_crossfade_policy(),
                        CrossfadeDecision::Apply { .. }
                    )
                {
                    self.cancel_crossfade(true).await;
                }
                self.emit(SessionEvent::QueueChanged {
                    queue: self.playback.queue.clone(),
                    current_index: self.playback.current_index,
                    status: Some(QueueStatusNotice::ClearedUpcoming),
                })
                .await;
                self.maybe_precache_next().await;
            }
            SessionCommand::ShuffleQueue => {
                if self.playback.shuffle_queue() {
                    self.prepared_crossfade_next = None;
                    self.emit(SessionEvent::QueueChanged {
                        queue: self.playback.queue.clone(),
                        current_index: self.playback.current_index,
                        status: Some(QueueStatusNotice::ShuffledQueue),
                    })
                    .await;
                    self.maybe_precache_next().await;
                }
            }
            SessionCommand::UpdateTrackThumbnail { track_id, url } => {
                if let Some(track) = self
                    .playback
                    .queue
                    .iter_mut()
                    .find(|track| track.id == track_id)
                {
                    track.thumbnail_url = Some(url);
                }
            }
            SessionCommand::UpdateTrackLiked { track_id, liked } => {
                for track in self
                    .playback
                    .queue
                    .iter_mut()
                    .filter(|track| track.id == track_id)
                {
                    track.liked = liked;
                }
            }
            SessionCommand::ClearTrackLikes => {
                for track in &mut self.playback.queue {
                    track.liked = false;
                }
            }
            SessionCommand::SetPaused(paused) => {
                self.set_paused(paused).await;
            }
            SessionCommand::TogglePause => {
                self.set_paused(!self.playback.paused).await;
            }
            SessionCommand::Stop => {
                self.stop_playback().await;
            }
            SessionCommand::Next => {
                self.pending_restore_position_secs = None;
                if let Some(transition) =
                    PlaybackCoordinator::apply(&mut self.playback, PlaybackCommand::Next)
                {
                    self.crossfade_pending_entry = false;
                    self.start_play_transition(transition, None).await;
                } else {
                    self.cancel_crossfade(true).await;
                    self.prepared_crossfade_next = None;
                    self.playback.paused = true;
                    self.pos_anchor = None;
                    self.publish_progress();
                    self.emit(SessionEvent::PausedChanged {
                        generation: self.generation,
                        paused: true,
                        position_secs: self.playback.position_secs,
                    })
                    .await;
                }
            }
            SessionCommand::Previous {
                restart_if_after_secs,
            } => {
                self.pending_restore_position_secs = None;
                if let Some(threshold) = restart_if_after_secs {
                    if self.interpolated_position() > threshold {
                        self.seek_absolute(0.0).await;
                        return;
                    }
                }
                if let Some(transition) =
                    PlaybackCoordinator::apply(&mut self.playback, PlaybackCommand::Previous)
                {
                    self.crossfade_pending_entry = false;
                    self.start_play_transition(transition, None).await;
                }
            }
            SessionCommand::SeekAbsolute(secs) => {
                if secs.is_finite() {
                    self.seek_absolute(secs).await;
                }
            }
            SessionCommand::SeekRelative(delta) => {
                if delta.is_finite() {
                    let target = self.interpolated_position() + delta;
                    self.seek_absolute(target).await;
                }
            }
            SessionCommand::SetVolume(vol) => {
                self.set_volume(vol).await;
            }
            SessionCommand::SetMuted(muted) => {
                self.set_muted(muted).await;
            }
            SessionCommand::ToggleMute => {
                self.set_muted(!self.muted).await;
            }
            SessionCommand::SetShuffle(on) => {
                self.playback.shuffle = on;
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                self.emit_mode_changed().await;
                self.maybe_precache_next().await;
            }
            SessionCommand::ToggleShuffle => {
                self.playback.shuffle = !self.playback.shuffle;
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                self.emit_mode_changed().await;
                self.maybe_precache_next().await;
            }
            SessionCommand::SetRepeat(mode) => {
                self.playback.repeat = mode;
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                if self.crossfade_exit_active
                    && !matches!(
                        self.evaluate_current_crossfade_policy(),
                        CrossfadeDecision::Apply { .. }
                    )
                {
                    self.cancel_crossfade(true).await;
                }
                self.emit_mode_changed().await;
                self.maybe_precache_next().await;
            }
            SessionCommand::CycleRepeat => {
                self.playback.repeat = self.playback.repeat.next();
                self.playback.history.clear();
                self.playback.clear_upcoming();
                self.prepared_crossfade_next = None;
                if self.crossfade_exit_active
                    && !matches!(
                        self.evaluate_current_crossfade_policy(),
                        CrossfadeDecision::Apply { .. }
                    )
                {
                    self.cancel_crossfade(true).await;
                }
                self.emit_mode_changed().await;
                self.maybe_precache_next().await;
            }
            SessionCommand::SetPlaybackSpeed(speed) => {
                self.set_playback_speed(speed).await;
            }
            SessionCommand::SetSkipSilence(enabled) => {
                self.set_skip_silence(enabled).await;
            }
            SessionCommand::SetGapless(enabled) => {
                self.gapless_enabled = enabled;
                self.driver.set_gapless(enabled);
            }
            SessionCommand::SetCrossfade(secs) => {
                self.set_crossfade(secs).await;
            }
            SessionCommand::SetAutomix(enabled) => {
                self.set_automix(enabled).await;
            }
            SessionCommand::SetClap(enabled) => {
                self.clap_enabled = enabled;
            }
            SessionCommand::SetDiscovery(enabled) => {
                self.discovery_enabled = enabled;
            }
            SessionCommand::SetHfAutoUpdate(enabled) => {
                self.hf_auto_update_models = enabled;
            }
            SessionCommand::SetEqualizer { enabled, bands_db } => {
                let sanitized = sanitize_eq_bands(bands_db);
                self.eq_enabled = enabled;
                self.eq_bands_db = sanitized;
                if !self.audio_exclusive {
                    self.driver
                        .set_equalizer(enabled, sanitized, self.eq_preamp_db);
                }
                self.maybe_emit_audio_pipeline().await;
            }
            SessionCommand::SetEqualizerPreamp(preamp_db) => {
                let sanitized = sanitize_eq_preamp_db(preamp_db);
                self.eq_preamp_db = sanitized;
                if !self.audio_exclusive {
                    self.driver
                        .set_equalizer(self.eq_enabled, self.eq_bands_db, sanitized);
                }
                self.maybe_emit_audio_pipeline().await;
            }
            SessionCommand::SetNormalizationMode(mode) => {
                self.normalization_mode = mode;
                if !self.audio_exclusive {
                    self.driver.set_normalization_mode(mode);
                }
                self.maybe_emit_audio_pipeline().await;
            }
            SessionCommand::SetAudioDevice(device) => {
                self.dac_contention_notice = None;
                self.configured_audio_device = sanitize_audio_device(&device);
                self.reconcile_audio_devices(true).await;
            }
            SessionCommand::SetAudioExclusive(enabled) => {
                self.audio_exclusive = enabled;
                self.dac_contention_notice = None;
                if enabled {
                    self.cancel_crossfade(true).await;
                    self.prepared_crossfade_next = None;
                    self.driver.teardown_secondary_deck().await;
                }
                self.sync_effective_dsp_to_driver();
                self.driver.set_audio_exclusive(enabled);
                self.maybe_emit_audio_pipeline().await;
            }
            SessionCommand::RefreshAudioDevices => {
                self.driver.refresh_audio_devices();
            }
            SessionCommand::SetSleepTimer(seconds) => {
                self.set_sleep_timer(seconds).await;
            }
            SessionCommand::SetVideoMode {
                enabled,
                url,
                headers,
                seek_secs,
            } => {
                self.set_video_mode(enabled, url, headers, seek_secs).await;
            }
            SessionCommand::UpdatePolicy {
                policy,
                trigger_upgrade,
            } => {
                self.config.policy = policy;
                if trigger_upgrade {
                    self.start_hifi_upgrade().await;
                }
                self.maybe_precache_next().await;
            }
            SessionCommand::UpdateStreamSource(source) => {
                self.source = source;
            }
            SessionCommand::Shutdown(_) => {}
        }
    }

    pub(super) async fn handle_mpv_event(&mut self, ev: MpvEvent) {
        match ev {
            MpvEvent::Position(pos) => {
                if self.playback.loading_track || self.awaiting_playback_start || !pos.is_finite() {
                    return;
                }
                let pos = pos.max(0.0);
                if !self.playback.paused {
                    let next_pos = if self.config.position_steering {
                        let current = self.interpolated_position();
                        let err = pos - current;
                        if err.abs() > 0.35 || self.pos_anchor.is_none() {
                            pos
                        } else {
                            (current + err * 0.25).max(0.0)
                        }
                    } else {
                        pos
                    };
                    self.playback.position_secs = next_pos;
                    self.pos_anchor = Some((next_pos, Instant::now()));
                } else {
                    self.playback.position_secs = pos;
                }
                self.publish_progress();
                self.poll_adopted_precache().await;
                self.maybe_precache_next().await;
                self.maybe_prepare_crossfade_next().await;
                self.maybe_trigger_dual_crossfade().await;
            }
            MpvEvent::Duration(dur) => {
                if self.playback.loading_track || !dur.is_finite() || dur <= 1.0 {
                    return;
                }
                self.playback.duration_secs = dur;
                let dur_u64 = dur.round() as u64;
                let mut updated_track = None;
                let mut track_id = String::new();
                if let Some(track) = self
                    .playback
                    .current_index
                    .and_then(|idx| self.playback.queue.get_mut(idx))
                {
                    track_id = track.id.clone();
                    if track
                        .duration_secs
                        .is_none_or(|prev| prev.abs_diff(dur_u64) > 3)
                    {
                        track.duration_secs = Some(dur_u64);
                        updated_track = Some(track.clone());
                    }
                }
                self.publish_progress();
                if !track_id.is_empty() {
                    self.emit(SessionEvent::DurationChanged {
                        generation: self.generation,
                        track_id,
                        duration_secs: dur,
                        updated_track,
                    })
                    .await;
                }
                self.refresh_measured_audio_quality().await;
            }
            MpvEvent::Paused(paused) => {
                if self.playback.current_track().is_none() {
                    if !self.playback.paused || self.pos_anchor.is_some() {
                        self.playback.paused = true;
                        self.pos_anchor = None;
                        self.publish_progress();
                    }
                    return;
                }
                if self.awaiting_playback_start {
                    if paused && self.dual_overlap.is_none() {
                        self.playback.paused = true;
                        self.publish_progress();
                    }
                    return;
                }
                if !paused && self.preserve_paused_on_restart && self.playback.paused {
                    return;
                }
                if self.playback.loading_track {
                    return;
                }
                if paused != self.playback.paused {
                    if let Some(overlap) = self.dual_overlap.as_mut() {
                        if paused {
                            if !overlap.waiting_for_playback_start {
                                overlap.paused_elapsed_secs +=
                                    overlap.started_at.elapsed().as_secs_f64();
                            }
                        } else {
                            overlap.started_at = Instant::now();
                            overlap.wait_started_at = Instant::now();
                        }
                        self.driver.set_outgoing_paused(paused);
                    }
                }
                if paused {
                    self.playback.position_secs = self.interpolated_position();
                    self.pos_anchor = None;
                } else {
                    self.pos_anchor = Some((self.playback.position_secs, Instant::now()));
                }
                self.playback.paused = paused;
                self.publish_progress();
                self.emit(SessionEvent::PausedChanged {
                    generation: self.generation,
                    paused,
                    position_secs: self.playback.position_secs,
                })
                .await;
            }
            MpvEvent::PlaybackStarted => {
                let was_initial_start = self.awaiting_playback_start;
                self.awaiting_playback_start = false;
                if self.preserve_paused_on_restart {
                    self.preserve_paused_on_restart = false;
                    if self.playback.paused {
                        self.pos_anchor = None;
                        self.driver.set_paused(true);
                        self.publish_progress();
                        return;
                    }
                }
                if let Some(overlap) = self.dual_overlap.as_mut() {
                    if overlap.waiting_for_playback_start {
                        overlap.waiting_for_playback_start = false;
                        overlap.started_at = Instant::now();
                        overlap.paused_elapsed_secs = 0.0;
                    }
                    if self.playback.paused {
                        self.pos_anchor = None;
                        self.driver.set_paused(true);
                        self.driver.set_outgoing_paused(true);
                        self.publish_progress();
                        return;
                    }
                }
                self.playback.paused = false;
                self.pos_anchor = Some((self.playback.position_secs, Instant::now()));
                if was_initial_start && self.dual_overlap.is_none() {
                    self.begin_crossfade_entry_if_pending();
                }
                self.publish_progress();

                let first_audio_ms = if was_initial_start {
                    self.play_requested_at
                        .take()
                        .map(|at| at.elapsed().as_millis())
                } else {
                    None
                };

                if let Some(track) = self.playback.current_track().cloned() {
                    if was_initial_start {
                        tracing::info!(
                            event = "playing",
                            client = self.config.client_name,
                            track_id = %track.id,
                            title = %track.title,
                            artist = %track.artist,
                            provider = ?track.source,
                            play_seq = self.generation.value(),
                            quality = %self.playback.stream_badge,
                            first_audio_ms = first_audio_ms.unwrap_or(0),
                            pending_tasks = self.playback_tasks.pending_count(),
                            "playback started"
                        );
                    }
                    self.emit(SessionEvent::PlaybackStarted {
                        generation: self.generation,
                        track,
                        badge: self.playback.stream_badge.clone(),
                        first_audio_ms,
                        was_initial_start,
                    })
                    .await;
                }
                self.start_hifi_upgrade().await;
            }
            MpvEvent::TrackEnded => {
                let pos = self.interpolated_position();
                self.pos_anchor = None;
                if PlaybackSession::should_ignore_stale_track_end(
                    self.playback.loading_track,
                    self.stream_loaded_at,
                    self.config.stale_error_grace,
                ) {
                    tracing::debug!(
                        event = "stale_track_end",
                        client = self.config.client_name,
                        play_seq = self.generation.value(),
                        loading = self.playback.loading_track,
                        stream_loaded = self.stream_loaded_at.is_some(),
                        "ignored stale track-end event"
                    );
                    return;
                }
                if !PlaybackSession::is_natural_track_end(pos, self.playback.duration_secs) {
                    let is_remote = self
                        .playback
                        .active_stream
                        .as_ref()
                        .is_some_and(|s| s.url.starts_with("http"));
                    if is_remote && self.playback.duration_secs > 0.0 {
                        tracing::warn!(
                            event = "premature_track_end",
                            client = self.config.client_name,
                            track_id = self
                                .playback
                                .current_track()
                                .map(|t| t.id.as_str())
                                .unwrap_or("-"),
                            play_seq = self.generation.value(),
                            position_secs = pos,
                            duration_secs = self.playback.duration_secs,
                            remote = is_remote,
                            "mpv reported premature EOF before track end; recovering at current position"
                        );
                        self.playback.position_secs = pos;
                        let active_url =
                            self.playback.active_stream.as_ref().map(|s| s.url.clone());
                        self.handle_playback_error(
                            "stream interrupted while seeking".to_string(),
                            active_url,
                        )
                        .await;
                        return;
                    }
                    tracing::warn!(
                        event = "non_recoverable_eof",
                        client = self.config.client_name,
                        track_id = self
                            .playback
                            .current_track()
                            .map(|t| t.id.as_str())
                            .unwrap_or("-"),
                        play_seq = self.generation.value(),
                        position_secs = pos,
                        duration_secs = self.playback.duration_secs,
                        remote = is_remote,
                        "mpv reported EOF without recoverable duration; advancing or finishing cleanly"
                    );
                }

                let track_id = self
                    .playback
                    .current_track()
                    .map(|t| t.id.clone())
                    .unwrap_or_default();
                if !track_id.is_empty() {
                    tracing::info!(
                        event = "track_ended",
                        client = self.config.client_name,
                        track_id = %track_id,
                        play_seq = self.generation.value(),
                        position_secs = self.playback.position_secs,
                        duration_secs = self.playback.duration_secs,
                        "track ended"
                    );
                }

                if let Some(next_idx) = self.playback.peek_next_index() {
                    self.emit(SessionEvent::TrackEnded {
                        generation: self.generation,
                        track_id,
                        advancing: true,
                    })
                    .await;
                    self.prepare_next_before_advance(next_idx).await;
                } else {
                    self.cancel_crossfade(true).await;
                    self.playback.paused = true;
                    self.playback.position_secs = 0.0;
                    self.playback.stream_badge.clear();
                    self.publish_progress();
                    self.emit(SessionEvent::TrackEnded {
                        generation: self.generation,
                        track_id,
                        advancing: false,
                    })
                    .await;
                    self.emit(SessionEvent::QueueFinished {
                        generation: self.generation,
                    })
                    .await;
                }
            }
            MpvEvent::PlaybackError { error, file } => {
                self.handle_playback_error(error, file).await;
            }
            MpvEvent::AudioBitrate(bps) => {
                if self.playback.loading_track || self.playback.current_track().is_none() {
                    return;
                }
                self.audio_quality.live_bitrate_bps = bps;
                self.refresh_measured_audio_quality().await;
            }
            MpvEvent::AudioCodec(codec) => {
                if self.playback.loading_track || self.playback.current_track().is_none() {
                    return;
                }
                self.audio_quality.codec = codec;
                self.refresh_measured_audio_quality().await;
            }
            MpvEvent::AudioParams(params) => {
                if self.playback.loading_track || self.playback.current_track().is_none() {
                    return;
                }
                match params {
                    Some(p) => {
                        self.audio_quality.sample_rate_hz = p.sample_rate_hz;
                        self.audio_quality.bit_depth = p.bit_depth;
                        self.audio_quality.channels = p.channels;
                    }
                    None => {
                        self.audio_quality.sample_rate_hz = None;
                        self.audio_quality.bit_depth = None;
                        self.audio_quality.channels = None;
                    }
                }
                self.refresh_measured_audio_quality().await;
            }
            MpvEvent::AudioOutParams(params) => {
                match params {
                    Some(p) => {
                        self.output_sample_rate_hz = p.sample_rate_hz;
                        self.output_bit_depth = p.bit_depth;
                        self.output_channels = p.channels;
                    }
                    None => {
                        self.output_sample_rate_hz = None;
                        self.output_bit_depth = None;
                        self.output_channels = None;
                    }
                }
                self.maybe_emit_audio_pipeline().await;
            }
            MpvEvent::AudioDevices(devices) => {
                self.available_audio_devices = devices;
                self.reconcile_audio_devices(false).await;
            }
            MpvEvent::CurrentAo(ao) => {
                self.current_ao = ao;
                self.maybe_emit_audio_pipeline().await;
            }
            MpvEvent::FileSize(bytes) => {
                if self.playback.loading_track || self.playback.current_track().is_none() {
                    return;
                }
                if self.audio_quality.local_file_bytes.is_none() && bytes.is_some() {
                    self.audio_quality.local_file_bytes = bytes;
                    self.refresh_measured_audio_quality().await;
                }
            }
            MpvEvent::AudioOutputBusy(notice) => {
                tracing::warn!(
                    event = "audio_output_busy_fallback",
                    client = self.config.client_name,
                    active_device = %self.active_audio_device,
                    audio_exclusive = self.audio_exclusive,
                    notice = %notice,
                    "audio output busy; falling back to shared auto device to prevent silent fast-forward"
                );
                let needs_fallback =
                    self.audio_exclusive || self.active_audio_device != DEFAULT_AUDIO_DEVICE;
                self.dac_contention_notice = Some(notice);
                if needs_fallback {
                    self.audio_exclusive = false;
                    self.active_audio_device = DEFAULT_AUDIO_DEVICE.to_string();
                    self.device_fallback_active = true;
                    self.driver.set_audio_exclusive(false);
                    self.driver.set_audio_device(DEFAULT_AUDIO_DEVICE);
                    if let Some(stream) = self.playback.active_stream.clone() {
                        if !self.playback.paused && !self.playback.loading_track {
                            let restart_at = if self
                                .stream_loaded_at
                                .is_some_and(|t| t.elapsed() < Duration::from_secs(4))
                            {
                                0.0
                            } else {
                                self.playback.position_secs.max(0.0)
                            };
                            self.driver.load_stream_at(&stream, restart_at);
                        }
                    }
                    self.emit(SessionEvent::AudioDevicesUpdated {
                        devices: self.available_audio_devices.clone(),
                        active_device: self.active_audio_device.clone(),
                        fallback_active: self.device_fallback_active,
                    })
                    .await;
                }
                self.maybe_emit_audio_pipeline().await;
            }
        }
    }
}
