import { useState } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import {
  formatAudioFormatSummary,
  formatSampleRateNumber,
  getActiveDspStages,
  normalizeEqBands,
  resolveDeviceDisplayName,
} from "@/lib/audioPipeline";
import { getStrings, type UiStrings } from "@/lib/i18n";
import { useSonataStore } from "@/store/useSonataStore";
import type { ServerKind, UiSnapshotDto } from "@/types/sonata";

function PipelineStageRow({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex items-center justify-between gap-3 text-xs">
      <span className="text-[var(--ink-muted)] shrink-0">{label}</span>
      <span className="font-medium text-[var(--ink-primary)] text-right truncate tabular-nums">
        {value}
      </span>
    </div>
  );
}

function AudioPipelineModalContent({
  snapshot,
  t,
}: {
  snapshot: UiSnapshotDto;
  t: UiStrings;
}) {
  const pipeline = snapshot.audio_pipeline;
  const isExclusiveActive = pipeline.audio_exclusive && pipeline.exclusive_supported;
  const activeDspStages = getActiveDspStages(
    t,
    snapshot.config.eq_enabled,
    normalizeEqBands(snapshot.config.eq_bands_db),
    snapshot.config.normalization_mode,
    snapshot.skip_silence,
    snapshot.video_mode,
    snapshot.config.crossfade_secs,
    snapshot.playback_speed,
    snapshot.config.audio_exclusive,
  );

  const deliveryLabel =
    pipeline.delivery === "offline"
      ? t.pipelineDeliveryOffline
      : pipeline.delivery === "cached"
        ? t.pipelineDeliveryCached
        : t.pipelineDeliveryStream;

  const bitrateLabel =
    pipeline.bitrate_kbps != null ? `${pipeline.bitrate_kbps} kbps` : t.pipelineVbr;

  const inputFormat = formatAudioFormatSummary(
    pipeline.input_sample_rate_hz,
    pipeline.input_bit_depth,
    pipeline.input_channels,
    t,
  );
  const outputFormat = formatAudioFormatSummary(
    pipeline.output_sample_rate_hz,
    pipeline.output_bit_depth,
    pipeline.output_channels,
    t,
  );

  const inKhz = formatSampleRateNumber(pipeline.input_sample_rate_hz);
  const outKhz = formatSampleRateNumber(pipeline.output_sample_rate_hz);
  const rateIndicator = pipeline.resampled
    ? inKhz && outKhz
      ? `${t.pipelineResampled} (${inKhz} -> ${outKhz} kHz)`
      : t.pipelineResampled
    : t.pipelineNativeRate;

  const deviceLabel = resolveDeviceDisplayName(
    pipeline.active_device || snapshot.config.audio_device,
    snapshot.audio_devices,
    t,
  );
  const showExclusiveUnsupported =
    (pipeline.audio_exclusive || snapshot.config.audio_exclusive) &&
    !pipeline.exclusive_supported;

  return (
    <>
      <DialogHeader>
        <DialogTitle>{t.audioPipelineTitle}</DialogTitle>
        <DialogDescription>{t.audioPipelineSubtitle}</DialogDescription>
        <div className="flex flex-wrap items-center gap-1.5 pt-2">
          {snapshot.bit_transparent_dsp ? (
            <Badge className="border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal">
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-500 dark:bg-emerald-400" aria-hidden="true" />
              {t.bitTransparent}
            </Badge>
          ) : (
            <Badge className="border-[var(--border-strong)] bg-[var(--bg-elevated)] text-[var(--ink-primary)] normal-case tracking-normal">
              {t.dspActiveBadge}
            </Badge>
          )}
          <Badge
            className={
              isExclusiveActive
                ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal"
                : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)] normal-case tracking-normal"
            }
          >
            {isExclusiveActive ? t.pipelineExclusive : t.pipelineShared}
          </Badge>
        </div>
      </DialogHeader>

      <div className="space-y-2.5 max-h-[65vh] overflow-y-auto sonata-scroll pr-0.5">
        {/* 1. Source */}
        <div
          data-testid="pipeline-stage-source"
          className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3.5 space-y-2"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-secondary)]">
              {t.pipelineStageSource}
            </span>
            <Badge className="normal-case tracking-normal text-[var(--ink-primary)]">
              {deliveryLabel}
            </Badge>
          </div>
          <PipelineStageRow
            label={t.pipelineSourceField}
            value={pipeline.source_label.trim() || t.pipelineUnknown}
          />
        </div>

        {/* 2. Decoder */}
        <div
          data-testid="pipeline-stage-decoder"
          className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3.5 space-y-2"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-secondary)]">
              {t.pipelineStageDecoder}
            </span>
            <Badge className="normal-case tracking-normal tabular-nums text-[var(--ink-primary)]">
              {bitrateLabel}
            </Badge>
          </div>
          <PipelineStageRow
            label={t.pipelineCodecField}
            value={pipeline.codec?.trim() || t.pipelineUnknown}
          />
          <PipelineStageRow label={t.pipelineInputFormatField} value={inputFormat} />
        </div>

        {/* 3. Processing (DSP) */}
        <div
          data-testid="pipeline-stage-processing"
          className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3.5 space-y-2"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-secondary)]">
              {t.pipelineStageProcessing}
            </span>
            <Badge
              className={
                snapshot.bit_transparent_dsp
                  ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal"
                  : "border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] normal-case tracking-normal"
              }
            >
              {snapshot.bit_transparent_dsp ? t.bitTransparent : t.dspActiveBadge}
            </Badge>
          </div>
          {!snapshot.bit_transparent_dsp && (
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
              <span className="text-[var(--ink-muted)]">{t.pipelineDspStagesField}</span>
              <div className="flex flex-wrap justify-end gap-1.5">
                {activeDspStages.length > 0 ? (
                  activeDspStages.map((stage) => (
                    <Badge
                      key={stage}
                      className="border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] normal-case tracking-normal"
                    >
                      {stage}
                    </Badge>
                  ))
                ) : (
                  <span className="font-medium text-[var(--ink-primary)]">{t.dspActiveBadge}</span>
                )}
              </div>
            </div>
          )}
        </div>

        {/* 4. Hardware Output */}
        <div
          data-testid="pipeline-stage-output"
          className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3.5 space-y-2"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-secondary)]">
              {t.pipelineStageOutput}
            </span>
            <Badge
              data-testid="pipeline-rate-badge"
              className={
                pipeline.resampled
                  ? "border-amber-500/30 bg-amber-500/10 text-amber-700 dark:text-amber-300 normal-case tracking-normal tabular-nums"
                  : "border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal"
              }
            >
              {rateIndicator}
            </Badge>
          </div>
          <PipelineStageRow label={t.pipelineDeviceField} value={deviceLabel} />
          <PipelineStageRow
            label={t.pipelineDriverField}
            value={pipeline.current_ao?.trim() || t.pipelineUnknown}
          />
          <PipelineStageRow
            label={t.pipelineModeField}
            value={isExclusiveActive ? t.pipelineExclusive : t.pipelineShared}
          />
          <PipelineStageRow label={t.pipelineOutputFormatField} value={outputFormat} />
          {pipeline.device_fallback_active && (
            <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-700 dark:text-amber-200">
              {t.audioDeviceFallbackNotice} {deviceLabel}
            </div>
          )}
          {showExclusiveUnsupported && (
            <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-700 dark:text-amber-200">
              {t.exclusiveModeUnsupportedNotice}
            </div>
          )}
        </div>
      </div>
    </>
  );
}

export function Modals() {
  const snapshot = useSonataStore((s) => s.snapshot);
  const activeModal = useSonataStore((s) => s.activeModal);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);

  const [playlistName, setPlaylistName] = useState("");
  const [serverName, setServerName] = useState("");
  const [serverKind, setServerKind] = useState<ServerKind>("Jellyfin");
  const [serverUrl, setServerUrl] = useState("");
  const [serverUser, setServerUser] = useState("");
  const [serverSecret, setServerSecret] = useState("");
  const [allowInsecureLanHttp, setAllowInsecureLanHttp] = useState(false);

  const t = getStrings(snapshot.config.language);
  const isHttpServerUrl =
    serverKind !== "Smb" && serverUrl.trim().toLowerCase().startsWith("http://");

  if (!activeModal || activeModal.type === "commandPalette") return null;

  return (
    <Dialog
      open={true}
      onOpenChange={(open) => {
        if (!open) {
          setPlaylistName("");
          setModal(null);
        }
      }}
    >
      <DialogContent className={activeModal.type === "audioPipeline" ? "max-w-xl" : undefined}>
        {activeModal.type === "login" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.signInYtmTitle}</DialogTitle>
              <DialogDescription>{t.signInYtmDesc}</DialogDescription>
            </DialogHeader>
            {snapshot.sign_in_error && (
              <div className="mb-3 rounded-lg border border-red-500/30 bg-red-500/10 p-2.5 text-xs text-red-300">
                {snapshot.sign_in_error}
              </div>
            )}
            <div className="space-y-2 max-h-72 overflow-y-auto sonata-scroll">
              {snapshot.available_browsers.map((b) => (
                <button
                  key={b.id}
                  type="button"
                  disabled={snapshot.signing_in}
                  onClick={() => void dispatch({ type: "SignInWithBrowser", browser_id: b.id })}
                  className="flex w-full items-center justify-between rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3.5 py-2.5 text-sm hover:bg-[var(--bg-hover)] disabled:opacity-50"
                >
                  <span className="font-medium">{b.label}</span>
                  <span className="text-xs text-[var(--ink-muted)]">
                    {b.detected ? t.detected : t.notDetected}
                  </span>
                </button>
              ))}
            </div>
          </>
        )}

        {activeModal.type === "createPlaylist" && (
          <>
            <DialogHeader>
              <DialogTitle>
                {activeModal.kind === "ytm"
                  ? t.createYtmPlaylistTitle
                  : t.createLocalPlaylistTitle}
              </DialogTitle>
            </DialogHeader>
            <form
              onSubmit={(e) => {
                e.preventDefault();
                const name = playlistName.trim();
                if (!name) return;
                void dispatch({
                  type: activeModal.kind === "ytm" ? "CreateYtmPlaylist" : "CreatePersonalPlaylist",
                  name,
                });
                setPlaylistName("");
                setModal(null);
              }}
              className="space-y-4"
            >
              <Input
                autoFocus
                value={playlistName}
                onChange={(e) => setPlaylistName(e.target.value)}
                placeholder={t.playlistNamePlaceholder}
              />
              <div className="flex justify-end gap-2">
                <Button type="button" variant="ghost" onClick={() => setModal(null)}>
                  {t.cancel}
                </Button>
                <Button type="submit" variant="accent">
                  {t.create}
                </Button>
              </div>
            </form>
          </>
        )}

        {activeModal.type === "saveQueueAsPlaylist" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.saveQueueAsPlaylistTitle}</DialogTitle>
              <DialogDescription>{t.saveQueueAsPlaylistDesc}</DialogDescription>
            </DialogHeader>
            <form
              onSubmit={(e) => {
                e.preventDefault();
                const name = playlistName.trim();
                if (!name) return;
                void dispatch({
                  type: "SaveQueueAsPersonalPlaylist",
                  name,
                });
                setPlaylistName("");
                setModal(null);
              }}
              className="space-y-4"
            >
              <Input
                autoFocus
                value={playlistName}
                onChange={(e) => setPlaylistName(e.target.value)}
                placeholder={t.playlistNamePlaceholder}
                aria-label={t.playlistNamePlaceholder}
              />
              <div className="flex justify-end gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  onClick={() => {
                    setPlaylistName("");
                    setModal(null);
                  }}
                >
                  {t.cancel}
                </Button>
                <Button type="submit" variant="accent" disabled={!playlistName.trim()}>
                  {t.save}
                </Button>
              </div>
            </form>
          </>
        )}

        {activeModal.type === "addToPlaylist" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.addToPlaylist}</DialogTitle>
              <DialogDescription>{activeModal.track.title}</DialogDescription>
            </DialogHeader>
            <div className="space-y-1.5 max-h-72 overflow-y-auto sonata-scroll">
              {snapshot.personal_playlists.map((pl) => (
                <button
                  key={pl.id}
                  type="button"
                  onClick={() => {
                    void dispatch({
                      type: "AddTrackToPersonalPlaylist",
                      track: activeModal.track,
                      playlist_id: pl.id,
                    });
                    setModal(null);
                  }}
                  className="flex w-full items-center justify-between rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3.5 py-2 text-xs font-medium hover:bg-[var(--bg-hover)]"
                >
                  <span>{pl.name}</span>
                  <span className="text-[var(--ink-muted)]">{t.localTag}</span>
                </button>
              ))}
              {snapshot.ytm_playlists
                .filter((p) => p.is_owned && p.id !== "VLLM")
                .map((pl) => (
                  <button
                    key={pl.id}
                    type="button"
                    onClick={() => {
                      void dispatch({
                        type: "AddTrackToPlaylist",
                        track: activeModal.track,
                        playlist_id: pl.id,
                        playlist_name: pl.name,
                      });
                      setModal(null);
                    }}
                    className="flex w-full items-center justify-between rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3.5 py-2 text-xs font-medium hover:bg-[var(--bg-hover)]"
                  >
                    <span>{pl.name}</span>
                    <span className="text-[var(--ink-muted)]">{t.ytmTag}</span>
                  </button>
                ))}
            </div>
          </>
        )}

        {activeModal.type === "sleepTimer" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.sleepTimer}</DialogTitle>
              <DialogDescription>
                {snapshot.sleep_timer_remaining_secs != null
                  ? `${Math.ceil(snapshot.sleep_timer_remaining_secs / 60)} ${t.minutesRemainingSuffix}`
                  : t.sleepTimerDesc}
              </DialogDescription>
            </DialogHeader>
            <div className="grid grid-cols-3 gap-2">
              {[15, 30, 45, 60, 90].map((mins) => (
                <Button
                  key={mins}
                  variant="secondary"
                  onClick={() => {
                    void dispatch({ type: "SetSleepTimer", minutes: mins });
                    setModal(null);
                  }}
                >
                  {mins}
                  {t.minutesShortSuffix}
                </Button>
              ))}
              <Button
                variant="destructive"
                onClick={() => {
                  void dispatch({ type: "SetSleepTimer", minutes: null });
                  setModal(null);
                }}
              >
                {t.offLabel}
              </Button>
            </div>
          </>
        )}

        {activeModal.type === "serverEditor" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.addMusicServerTitle}</DialogTitle>
            </DialogHeader>
            <form
              onSubmit={(e) => {
                e.preventDefault();
                if (!serverName.trim() || !serverUrl.trim()) return;
                void dispatch({
                  type: "SaveServerProfile",
                  name: serverName.trim(),
                  kind: serverKind,
                  base_url: serverUrl.trim(),
                  username: serverUser.trim() || null,
                  password: serverSecret || null,
                  allow_insecure_lan_http: isHttpServerUrl && allowInsecureLanHttp,
                });
                setServerName("");
                setServerUrl("");
                setServerUser("");
                setServerSecret("");
                setAllowInsecureLanHttp(false);
                setModal(null);
              }}
              className="space-y-3"
            >
              <Select value={serverKind} onValueChange={(v) => setServerKind(v as ServerKind)}>
                <SelectTrigger>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="Jellyfin">Jellyfin</SelectItem>
                  <SelectItem value="Subsonic">Subsonic / Navidrome</SelectItem>
                  <SelectItem value="WebDav">WebDAV</SelectItem>
                  <SelectItem value="Smb">{t.serverTypeSmb}</SelectItem>
                </SelectContent>
              </Select>
              <Input
                value={serverName}
                onChange={(e) => setServerName(e.target.value)}
                placeholder={t.serverNamePlaceholder}
              />
              <Input
                value={serverUrl}
                onChange={(e) => setServerUrl(e.target.value)}
                placeholder={t.serverUrlPlaceholder}
              />
              <Input
                value={serverUser}
                onChange={(e) => setServerUser(e.target.value)}
                placeholder={t.serverUserPlaceholder}
              />
              <Input
                type="password"
                value={serverSecret}
                onChange={(e) => setServerSecret(e.target.value)}
                placeholder={t.serverSecretPlaceholder}
              />
              {isHttpServerUrl && (
                <div className="space-y-2 rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs">
                  <p className="text-amber-200">{t.allowInsecureLanHttpWarning}</p>
                  <label className="flex items-center gap-2 font-medium text-[var(--ink-primary)] cursor-pointer select-none">
                    <input
                      type="checkbox"
                      checked={allowInsecureLanHttp}
                      onChange={(e) => setAllowInsecureLanHttp(e.target.checked)}
                      className="h-4 w-4 accent-[var(--accent)]"
                    />
                    <span>{t.allowInsecureLanHttpLabel}</span>
                  </label>
                </div>
              )}
              <div className="flex justify-end gap-2 pt-1">
                <Button type="button" variant="ghost" onClick={() => setModal(null)}>
                  {t.cancel}
                </Button>
                <Button type="submit" variant="accent">
                  {t.save}
                </Button>
              </div>
            </form>
          </>
        )}

        {activeModal.type === "audioPipeline" && (
          <AudioPipelineModalContent snapshot={snapshot} t={t} />
        )}
      </DialogContent>
    </Dialog>
  );
}
