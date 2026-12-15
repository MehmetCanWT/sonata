import {
  ChevronDown,
  ChevronUp,
  GripVertical,
  ImagePlus,
  Music2,
  X,
} from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import {
  getCatalogProviderLabel,
  StreamingPlatformPicker,
} from "@/components/StreamingPlatformPicker";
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
  formatBitPerfectStateLabel,
  formatDeviceKindLabel,
  formatSampleRateNumber,
  getActiveDspStages,
  normalizeEqBands,
  resolveBitPerfectState,
  resolveDeviceDisplayName,
} from "@/lib/audioPipeline";
import { getStrings, type UiStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import { type ActiveModal, useSonataStore } from "@/store/useSonataStore";
import type { ServerKind } from "@/types/sonata";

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

function AudioPipelineModalContent({ t }: { t: UiStrings }) {
  const snapshot = useSonataStore(
    useShallow((s) => ({
      audio_pipeline: s.snapshot.audio_pipeline,
      audio_devices: s.snapshot.audio_devices,
      config: s.snapshot.config,
      skip_silence: s.snapshot.skip_silence,
      video_mode: s.snapshot.video_mode,
      playback_speed: s.snapshot.playback_speed,
      bit_transparent_dsp: s.snapshot.bit_transparent_dsp,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const pipeline = snapshot.audio_pipeline;
  const isExclusiveActive = pipeline.audio_exclusive && pipeline.exclusive_supported;
  const bpState = resolveBitPerfectState(pipeline, snapshot.bit_transparent_dsp);
  const bpLabel = formatBitPerfectStateLabel(bpState, t);
  const deviceKindLabel = formatDeviceKindLabel(pipeline.device_kind, t);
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
    snapshot.config.eq_preamp_db,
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
        <div className="flex flex-wrap items-center justify-between gap-2 pt-2.5">
          <div className="flex flex-wrap items-center gap-1.5">
            {snapshot.bit_transparent_dsp ? (
              <Badge className="bg-[var(--md-success-container)] text-[var(--md-on-success-container)] normal-case tracking-normal">
                <span className="h-1.5 w-1.5 rounded-full bg-[var(--md-success)]" aria-hidden="true" />
                {t.bitTransparent}
              </Badge>
            ) : (
              <Badge className="bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)] normal-case tracking-normal">
                {t.dspActiveBadge}
              </Badge>
            )}
            <Badge
              className={
                isExclusiveActive
                  ? "bg-[var(--md-success-container)] text-[var(--md-on-success-container)] normal-case tracking-normal"
                  : "bg-[var(--md-surface-container-highest)] text-[var(--md-on-surface-variant)] normal-case tracking-normal"
              }
            >
              {isExclusiveActive ? t.pipelineExclusive : t.pipelineShared}
            </Badge>
            <Badge
              data-testid="pipeline-bitperfect-state-badge"
              className={
                bpState === "active"
                  ? "bg-[var(--md-primary-container)] text-[var(--md-on-primary-container)] normal-case tracking-normal"
                  : "bg-[var(--md-surface-container-highest)] text-[var(--md-on-surface-variant)] normal-case tracking-normal"
              }
            >
              {bpLabel}
            </Badge>
          </div>
          <Button
            type="button"
            size="sm"
            variant={snapshot.config.audio_exclusive ? "default" : "tonal"}
            data-testid="pipeline-bitperfect-toggle"
            onClick={() => void dispatch({ type: "ToggleBitPerfectMode" })}
          >
            {t.bitPerfectMode}
          </Button>
        </div>
      </DialogHeader>

      <div className="sonata-scroll max-h-[65vh] space-y-2.5 overflow-y-auto pr-0.5">
        {/* 1. Source */}
        <div
          data-testid="pipeline-stage-source"
          className="space-y-2 rounded-[20px] bg-[var(--md-surface-container)] p-4"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-bold uppercase tracking-wider text-[var(--md-primary)]">
              {t.pipelineStageSource}
            </span>
            <Badge className="normal-case tracking-normal">{deliveryLabel}</Badge>
          </div>
          <PipelineStageRow
            label={t.pipelineSourceField}
            value={pipeline.source_label.trim() || t.pipelineUnknown}
          />
        </div>

        {/* 2. Decoder */}
        <div
          data-testid="pipeline-stage-decoder"
          className="space-y-2 rounded-[20px] bg-[var(--md-surface-container)] p-4"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-bold uppercase tracking-wider text-[var(--md-primary)]">
              {t.pipelineStageDecoder}
            </span>
            <Badge className="normal-case tracking-normal tabular-nums">{bitrateLabel}</Badge>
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
          className="space-y-2 rounded-[20px] bg-[var(--md-surface-container)] p-4"
        >
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-bold uppercase tracking-wider text-[var(--md-primary)]">
              {t.pipelineStageProcessing}
            </span>
            <Badge
              className={
                snapshot.bit_transparent_dsp
                  ? "bg-[var(--md-success-container)] text-[var(--md-on-success-container)] normal-case tracking-normal"
                  : "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)] normal-case tracking-normal"
              }
            >
              {snapshot.bit_transparent_dsp ? t.bitTransparent : t.dspActiveBadge}
            </Badge>
          </div>
          {snapshot.config.audio_exclusive && (
            <p className="text-[11px] text-[var(--md-on-surface-variant)]">
              {t.bitPerfectAutoBypassNotice}
            </p>
          )}
          {!snapshot.bit_transparent_dsp && (
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
              <span className="text-[var(--md-outline)]">{t.pipelineDspStagesField}</span>
              <div className="flex flex-wrap justify-end gap-1.5">
                {activeDspStages.length > 0 ? (
                  activeDspStages.map((stage) => (
                    <Badge key={stage} className="normal-case tracking-normal">
                      {stage}
                    </Badge>
                  ))
                ) : (
                  <span className="font-medium text-[var(--md-on-surface)]">{t.dspActiveBadge}</span>
                )}
              </div>
            </div>
          )}
        </div>

        {/* 4. Hardware Output */}
        <div
          data-testid="pipeline-stage-output"
          className="space-y-2 rounded-[20px] bg-[var(--md-surface-container)] p-4"
        >
          <div className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2">
              <span className="text-xs font-bold uppercase tracking-wider text-[var(--md-primary)]">
                {t.pipelineStageOutput}
              </span>
              {deviceKindLabel && (
                <Badge className="bg-[var(--md-surface-container-highest)] text-[var(--md-on-surface-variant)] normal-case tracking-normal">
                  {deviceKindLabel}
                </Badge>
              )}
            </div>
            <Badge
              data-testid="pipeline-rate-badge"
              className={
                pipeline.resampled
                  ? "bg-[var(--md-warning-container)] text-[var(--md-warning)] normal-case tracking-normal tabular-nums"
                  : "bg-[var(--md-success-container)] text-[var(--md-on-success-container)] normal-case tracking-normal"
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
            <div className="rounded-2xl bg-[var(--md-warning-container)] px-3 py-2 text-[11px] text-[var(--md-warning)]">
              {t.audioDeviceFallbackNotice} {deviceLabel}
            </div>
          )}
          {showExclusiveUnsupported && (
            <div className="rounded-2xl bg-[var(--md-warning-container)] px-3 py-2 text-[11px] text-[var(--md-warning)]">
              {t.exclusiveModeUnsupportedNotice}
            </div>
          )}
          {pipeline.dac_contention_notice && (
            <div className="rounded-2xl bg-[var(--md-error-container)] px-3 py-2 text-[11px] text-[var(--md-on-error-container)]">
              {t.dacContentionNotice}
            </div>
          )}
        </div>
      </div>
    </>
  );
}

export function Modals() {
  const activeModal = useSonataStore((s) => s.activeModal);
  if (!activeModal || activeModal.type === "commandPalette") return null;
  return <ModalsDialog activeModal={activeModal} />;
}

function ModalsDialog({ activeModal }: { activeModal: NonNullable<ActiveModal> }) {
  const snapshot = useSonataStore(
    useShallow((s) => ({
      config: s.snapshot.config,
      provider_state: s.snapshot.provider_state,
      available_browsers: s.snapshot.available_browsers,
      signing_in: s.snapshot.signing_in,
      sign_in_error: s.snapshot.sign_in_error,
      personal_playlists: s.snapshot.personal_playlists,
      ytm_playlists: s.snapshot.ytm_playlists,
      playlist_id: s.snapshot.playlist_id,
      playlist_cover_url: s.snapshot.playlist_cover_url,
      playlist_tracks: s.snapshot.playlist_tracks,
      playlist_editable: s.snapshot.playlist_editable,
      sleep_timer_remaining_secs: s.snapshot.sleep_timer_remaining_secs,
    })),
  );
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const updateSettings = useSonataStore((s) => s.updateSettings);
  const trackDragIndexRef = useRef<number | null>(null);

  const [playlistName, setPlaylistName] = useState("");
  const [playlistDescription, setPlaylistDescription] = useState("");
  const [playlistPrivacy, setPlaylistPrivacy] = useState<"" | "PRIVATE" | "UNLISTED" | "PUBLIC">("");
  const [coverBase64, setCoverBase64] = useState<string | null>(null);
  const [coverMime, setCoverMime] = useState<string | null>(null);
  const [coverPreviewUrl, setCoverPreviewUrl] = useState<string | null>(null);
  const [coverError, setCoverError] = useState<string | null>(null);
  const [coverDragActive, setCoverDragActive] = useState(false);
  const [trackDragIndex, setTrackDragIndex] = useState<number | null>(null);
  const [trackDropIndex, setTrackDropIndex] = useState<number | null>(null);
  const coverInputRef = useRef<HTMLInputElement | null>(null);
  const [serverName, setServerName] = useState("");
  const [serverKind, setServerKind] = useState<ServerKind>("Jellyfin");
  const [serverUrl, setServerUrl] = useState("");
  const [serverUser, setServerUser] = useState("");
  const [serverSecret, setServerSecret] = useState("");
  const [serverShare, setServerShare] = useState("");
  const [allowInsecureLanHttp, setAllowInsecureLanHttp] = useState(false);

  const t = getStrings(snapshot.config.language);
  const isHttpServerUrl =
    serverKind !== "Smb" && serverUrl.trim().toLowerCase().startsWith("http://");

  useEffect(() => {
    if (activeModal.type === "serverEditor") {
      const p = activeModal.profile;
      setServerName(p?.name ?? "");
      setServerKind(p?.kind ?? "Jellyfin");
      setServerUrl(p?.base_url ?? "");
      setServerUser(p?.username ?? "");
      setServerSecret("");
      setServerShare(p?.share ?? "");
      setAllowInsecureLanHttp(Boolean(p?.allow_insecure_lan_http));
    } else if (activeModal.type === "editPlaylist") {
      setPlaylistName(activeModal.currentTitle);
      setPlaylistDescription("");
      setPlaylistPrivacy("");
      setCoverBase64(null);
      setCoverMime(null);
      setCoverPreviewUrl(null);
      setCoverError(null);
      setCoverDragActive(false);
      setTrackDragIndex(null);
      setTrackDropIndex(null);
    } else if (activeModal.type === "createPlaylist") {
      setPlaylistName("");
      setPlaylistDescription("");
      setPlaylistPrivacy("");
      setCoverBase64(null);
      setCoverMime(null);
      setCoverPreviewUrl(null);
      setCoverError(null);
    }
  }, [activeModal]);

  const handleCoverFile = (file: File | null | undefined) => {
    if (!file) return;
    const rawType = file.type.toLowerCase();
    const ext = file.name.split(".").pop()?.toLowerCase() ?? "";
    const resolvedMime =
      rawType === "image/png" || (rawType === "" && ext === "png")
        ? "image/png"
        : rawType === "image/webp" || (rawType === "" && ext === "webp")
          ? "image/webp"
          : rawType === "image/jpeg" ||
              rawType === "image/jpg" ||
              (rawType === "" && (ext === "jpg" || ext === "jpeg"))
            ? "image/jpeg"
            : null;
    if (!resolvedMime) {
      setCoverError(t.coverInvalidType);
      return;
    }
    if (file.size <= 0 || file.size > 10 * 1024 * 1024) {
      setCoverError(t.coverTooLarge);
      return;
    }
    const reader = new FileReader();
    reader.onload = () => {
      const result = typeof reader.result === "string" ? reader.result : "";
      const comma = result.indexOf(",");
      if (!result || comma < 0) {
        setCoverError(t.coverInvalidType);
        return;
      }
      setCoverBase64(result.slice(comma + 1));
      setCoverMime(resolvedMime);
      setCoverPreviewUrl(result);
      setCoverError(null);
    };
    reader.onerror = () => {
      setCoverError(t.coverInvalidType);
    };
    reader.readAsDataURL(file);
  };

  const closeModal = () => {
    setPlaylistName("");
    setPlaylistDescription("");
    setPlaylistPrivacy("");
    setCoverBase64(null);
    setCoverMime(null);
    setCoverPreviewUrl(null);
    setCoverError(null);
    setCoverDragActive(false);
    setTrackDragIndex(null);
    setTrackDropIndex(null);
    setServerName("");
    setServerKind("Jellyfin");
    setServerUrl("");
    setServerUser("");
    setServerSecret("");
    setServerShare("");
    setAllowInsecureLanHttp(false);
    setModal(null);
  };

  return (
    <Dialog
      open={true}
      onOpenChange={(open) => {
        if (!open) {
          closeModal();
        }
      }}
    >
      <DialogContent
        className={
          activeModal.type === "audioPipeline" ||
          activeModal.type === "editPlaylist" ||
          activeModal.type === "login"
            ? "max-w-xl"
            : undefined
        }
      >
        {activeModal.type === "login" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.streamingPlatforms}</DialogTitle>
              <DialogDescription>{t.streamingPlatformsDesc}</DialogDescription>
            </DialogHeader>
            <div className="max-h-[70vh] overflow-y-auto sonata-scroll pr-0.5">
              <StreamingPlatformPicker compact />
            </div>
          </>
        )}

        {activeModal.type === "createPlaylist" && (
          <>
            <DialogHeader>
              <DialogTitle>
                {activeModal.kind === "ytm"
                  ? t.createYtmPlaylistTitle.replace(
                      "{platform}",
                      getCatalogProviderLabel(
                        snapshot.provider_state?.active_provider ?? "YouTubeMusic",
                      ),
                    )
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
                <Button type="button" variant="ghost" onClick={closeModal}>
                  {t.cancel}
                </Button>
                <Button type="submit" variant="accent" disabled={!playlistName.trim()}>
                  {t.create}
                </Button>
              </div>
            </form>
          </>
        )}

        {activeModal.type === "editPlaylist" && (() => {
          const isPersonalEdit =
            Boolean(activeModal.isPersonal) || activeModal.playlistId.startsWith("personal:");
          const stripVl = (v: string | null | undefined) => (v ?? "").trim().replace(/^VL/, "");
          const isOpenPlaylistMatch = Boolean(
            snapshot.playlist_id &&
              stripVl(snapshot.playlist_id) === stripVl(activeModal.playlistId),
          );
          const matchedYtmCover = snapshot.ytm_playlists.find(
            (p) => stripVl(p.id) === stripVl(activeModal.playlistId),
          )?.thumbnail_url;
          const existingCoverUrl =
            activeModal.currentCoverUrl ??
            (isOpenPlaylistMatch ? snapshot.playlist_cover_url : null) ??
            matchedYtmCover ??
            null;
          const editableTracks =
            isOpenPlaylistMatch &&
            (isPersonalEdit || snapshot.playlist_editable) &&
            snapshot.playlist_tracks.length > 1
              ? snapshot.playlist_tracks
              : [];
          const reorderCmdType = isPersonalEdit
            ? "ReorderPersonalPlaylistTrack"
            : "ReorderPlaylistTrack";

          return (
            <>
              <DialogHeader>
                <DialogTitle>{t.editPlaylist}</DialogTitle>
                {!isPersonalEdit && (
                  <DialogDescription>
                    {t.playlistSyncsToYtmHint.replace(
                      "{platform}",
                      getCatalogProviderLabel(
                        snapshot.provider_state?.active_provider ?? "YouTubeMusic",
                      ),
                    )}
                  </DialogDescription>
                )}
              </DialogHeader>
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  const name = playlistName.trim();
                  if (!name) return;
                  const trimmedDesc = playlistDescription.trim();
                  void dispatch({
                    type: "EditPlaylist",
                    playlist_id: activeModal.playlistId,
                    title: name,
                    ...(!isPersonalEdit && trimmedDesc ? { description: trimmedDesc } : {}),
                    ...(!isPersonalEdit && playlistPrivacy ? { privacy: playlistPrivacy } : {}),
                    ...(!isPersonalEdit && coverBase64
                      ? {
                          cover_base64: coverBase64,
                          ...(coverMime ? { cover_mime: coverMime } : {}),
                        }
                      : {}),
                  });
                  closeModal();
                }}
                className="space-y-4"
              >
                {!isPersonalEdit ? (
                  <div className="flex flex-col sm:flex-row gap-4 items-start">
                    <div className="flex flex-col items-center gap-2 shrink-0">
                      <input
                        ref={coverInputRef}
                        type="file"
                        accept="image/jpeg,image/png,image/webp"
                        aria-label={t.playlistCoverLabel}
                        className="sr-only"
                        onChange={(e) => {
                          handleCoverFile(e.target.files?.[0]);
                          e.target.value = "";
                        }}
                      />
                      <button
                        type="button"
                        onClick={() => coverInputRef.current?.click()}
                        onDragOver={(e) => {
                          e.preventDefault();
                          setCoverDragActive(true);
                        }}
                        onDragLeave={() => setCoverDragActive(false)}
                        onDrop={(e) => {
                          e.preventDefault();
                          setCoverDragActive(false);
                          handleCoverFile(e.dataTransfer.files?.[0]);
                        }}
                        aria-label={coverPreviewUrl ? t.changeCoverImage : t.chooseCoverImage}
                        className={cn(
                          "group relative h-32 w-32 overflow-hidden rounded-xl border bg-[var(--bg-elevated)] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]",
                          coverDragActive
                            ? "border-[var(--accent)] ring-2 ring-[var(--accent)]/40"
                            : "border-[var(--border-hairline)] hover:border-[var(--ink-muted)]",
                        )}
                      >
                        {coverPreviewUrl ? (
                          <img
                            src={coverPreviewUrl}
                            alt={playlistName || activeModal.currentTitle}
                            className="h-full w-full object-cover"
                          />
                        ) : existingCoverUrl ? (
                          <ArtworkImage
                            src={existingCoverUrl}
                            alt={playlistName || activeModal.currentTitle}
                            rounded="rounded-none"
                            className="h-full w-full"
                          />
                        ) : (
                          <div className="flex h-full w-full items-center justify-center text-[var(--ink-muted)]">
                            <Music2 className="h-8 w-8" />
                          </div>
                        )}
                        <div className="absolute inset-0 flex flex-col items-center justify-center gap-1 bg-black/55 opacity-0 transition-opacity group-hover:opacity-100 group-focus-visible:opacity-100 text-white">
                          <ImagePlus className="h-5 w-5" />
                          <span className="text-[11px] font-medium px-2 text-center">
                            {coverPreviewUrl || existingCoverUrl
                              ? t.changeCoverImage
                              : t.chooseCoverImage}
                          </span>
                        </div>
                      </button>
                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          size="sm"
                          variant="secondary"
                          onClick={() => coverInputRef.current?.click()}
                        >
                          <ImagePlus className="h-3.5 w-3.5" />
                          {coverPreviewUrl || existingCoverUrl
                            ? t.changeCoverImage
                            : t.chooseCoverImage}
                        </Button>
                        {coverPreviewUrl && (
                          <Button
                            type="button"
                            size="icon"
                            variant="ghost"
                            aria-label={t.clearCoverSelection}
                            onClick={() => {
                              setCoverBase64(null);
                              setCoverMime(null);
                              setCoverPreviewUrl(null);
                              setCoverError(null);
                            }}
                          >
                            <X className="h-3.5 w-3.5" />
                          </Button>
                        )}
                      </div>
                      <p className="max-w-[144px] text-center text-[11px] leading-tight text-[var(--ink-muted)]">
                        {t.coverDropHint}
                      </p>
                      {coverError && (
                        <p role="alert" className="max-w-[144px] text-center text-[11px] text-red-400">
                          {coverError}
                        </p>
                      )}
                    </div>

                    <div className="flex-1 w-full space-y-3">
                      <div className="space-y-1.5">
                        <label
                          htmlFor="playlist-title-input"
                          className="block text-xs font-medium text-[var(--ink-secondary)]"
                        >
                          {t.playlistTitleLabel}
                        </label>
                        <Input
                          id="playlist-title-input"
                          autoFocus
                          value={playlistName}
                          onChange={(e) => setPlaylistName(e.target.value)}
                          placeholder={t.playlistNamePlaceholder}
                        />
                      </div>

                      <div className="space-y-1.5">
                        <label
                          htmlFor="playlist-description-input"
                          className="block text-xs font-medium text-[var(--ink-secondary)]"
                        >
                          {t.playlistDescriptionLabel}
                        </label>
                        <textarea
                          id="playlist-description-input"
                          rows={2}
                          value={playlistDescription}
                          onChange={(e) => setPlaylistDescription(e.target.value)}
                          placeholder={t.playlistDescriptionPlaceholder}
                          className="w-full resize-none rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3 py-2 text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] focus:border-[var(--accent)] focus:outline-none"
                        />
                      </div>

                      <div className="space-y-1.5">
                        <span className="block text-xs font-medium text-[var(--ink-secondary)]">
                          {t.playlistPrivacyLabel}
                        </span>
                        <div className="flex flex-wrap gap-1.5">
                          {(
                            [
                              { value: "", label: t.playlistPrivacyKeep },
                              { value: "PRIVATE", label: t.playlistPrivacyPrivate },
                              { value: "UNLISTED", label: t.playlistPrivacyUnlisted },
                              { value: "PUBLIC", label: t.playlistPrivacyPublic },
                            ] as const
                          ).map((opt) => (
                            <button
                              key={opt.value || "keep"}
                              type="button"
                              onClick={() => setPlaylistPrivacy(opt.value)}
                              className={cn(
                                "rounded-full border px-3 py-1 text-xs font-medium transition-colors",
                                playlistPrivacy === opt.value
                                  ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                                  : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)] hover:bg-[var(--bg-hover)]",
                              )}
                            >
                              {opt.label}
                            </button>
                          ))}
                        </div>
                      </div>
                    </div>
                  </div>
                ) : (
                  <Input
                    autoFocus
                    value={playlistName}
                    onChange={(e) => setPlaylistName(e.target.value)}
                    placeholder={t.playlistNamePlaceholder}
                  />
                )}

                {editableTracks.length > 0 && (
                  <div className="space-y-2 border-t border-[var(--border-hairline)] pt-3">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-medium text-[var(--ink-secondary)]">
                        {t.playlistTrackOrderLabel}
                      </span>
                      <span className="text-[11px] text-[var(--ink-muted)] tabular-nums">
                        {editableTracks.length} {t.tracks}
                      </span>
                    </div>
                    <div className="max-h-56 space-y-1 overflow-y-auto sonata-scroll pr-1">
                      {editableTracks.map((track, idx) => (
                        <div
                          key={`${track.id}-${idx}`}
                          draggable
                          onDragStart={(e) => {
                            trackDragIndexRef.current = idx;
                            setTrackDragIndex(idx);
                            setTrackDropIndex(idx);
                            if (e.dataTransfer) {
                              e.dataTransfer.effectAllowed = "move";
                              e.dataTransfer.setData("text/plain", String(idx));
                            }
                          }}
                          onDragOver={(e) => {
                            e.preventDefault();
                            if (e.dataTransfer) {
                              e.dataTransfer.dropEffect = "move";
                            }
                            setTrackDropIndex(idx);
                          }}
                          onDrop={(e) => {
                            e.preventDefault();
                            const raw = e.dataTransfer?.getData("text/plain");
                            const parsed =
                              raw != null && raw !== "" ? Number.parseInt(raw, 10) : Number.NaN;
                            const fromIndex =
                              trackDragIndexRef.current ??
                              trackDragIndex ??
                              (Number.isInteger(parsed) ? parsed : null);
                            if (fromIndex !== null && fromIndex !== idx) {
                              void dispatch({
                                type: reorderCmdType,
                                playlist_id: activeModal.playlistId,
                                from_index: fromIndex,
                                to_index: idx,
                              });
                            }
                            trackDragIndexRef.current = null;
                            setTrackDragIndex(null);
                            setTrackDropIndex(null);
                          }}
                          onDragEnd={() => {
                            trackDragIndexRef.current = null;
                            setTrackDragIndex(null);
                            setTrackDropIndex(null);
                          }}
                          className={cn(
                            "flex items-center gap-2 rounded-lg border px-2 py-1.5 text-xs transition-colors",
                            trackDropIndex === idx && trackDragIndex !== null && trackDragIndex !== idx
                              ? "border-[var(--accent)] bg-[var(--accent)]/10"
                              : "border-transparent bg-[var(--bg-elevated)]/70 hover:bg-[var(--bg-hover)]",
                          )}
                        >
                          <span
                            aria-label={t.dragToReorder}
                            className="cursor-grab text-[var(--ink-muted)] shrink-0"
                          >
                            <GripVertical className="h-3.5 w-3.5" />
                          </span>
                          <ArtworkImage
                            src={track.thumbnail_url}
                            alt={track.title}
                            rounded="rounded"
                            className="h-7 w-7 shrink-0"
                          />
                          <div className="min-w-0 flex-1">
                            <p className="truncate font-medium text-[var(--ink-primary)]">
                              {track.title}
                            </p>
                            <p className="truncate text-[11px] text-[var(--ink-muted)]">
                              {track.artist}
                            </p>
                          </div>
                          <div className="flex items-center gap-0.5 shrink-0">
                            <Button
                              type="button"
                              size="icon"
                              variant="ghost"
                              className="h-6 w-6"
                              disabled={idx === 0}
                              aria-label={`${t.moveTrackUp} ${track.title}`}
                              onClick={() =>
                                void dispatch({
                                  type: reorderCmdType,
                                  playlist_id: activeModal.playlistId,
                                  from_index: idx,
                                  to_index: idx - 1,
                                })
                              }
                            >
                              <ChevronUp className="h-3.5 w-3.5" />
                            </Button>
                            <Button
                              type="button"
                              size="icon"
                              variant="ghost"
                              className="h-6 w-6"
                              disabled={idx + 1 >= editableTracks.length}
                              aria-label={`${t.moveTrackDown} ${track.title}`}
                              onClick={() =>
                                void dispatch({
                                  type: reorderCmdType,
                                  playlist_id: activeModal.playlistId,
                                  from_index: idx,
                                  to_index: idx + 1,
                                })
                              }
                            >
                              <ChevronDown className="h-3.5 w-3.5" />
                            </Button>
                          </div>
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                <div className="flex justify-end gap-2 pt-1">
                  <Button type="button" variant="ghost" onClick={closeModal}>
                    {t.cancel}
                  </Button>
                  <Button type="submit" variant="accent" disabled={!playlistName.trim()}>
                    {t.save}
                  </Button>
                </div>
              </form>
            </>
          );
        })()}

        {activeModal.type === "deletePlaylist" && (
          <>
            <DialogHeader>
              <DialogTitle>{t.deletePlaylistTitle}</DialogTitle>
              <DialogDescription>
                {(activeModal.playlistId.startsWith("personal:")
                  ? t.deletePlaylistConfirm
                  : t.deleteRemotePlaylistConfirm
                ).replace("{title}", activeModal.title)}
              </DialogDescription>
            </DialogHeader>
            <div className="flex justify-end gap-2 pt-2">
              <Button type="button" variant="ghost" onClick={closeModal}>
                {t.cancel}
              </Button>
              <Button
                type="button"
                variant="destructive"
                onClick={() => {
                  const targetId = activeModal.playlistId;
                  if (targetId.startsWith("personal:")) {
                    void dispatch({
                      type: "DeletePersonalPlaylist",
                      id: targetId,
                    });
                  } else {
                    void dispatch({
                      type: "DeleteRemotePlaylist",
                      playlist_id: targetId,
                    });
                  }
                  const stripVl = (v: string) => v.trim().replace(/^VL/, "");
                  if (pinnedCollections.some((p) => stripVl(p.id) === stripVl(targetId))) {
                    void updateSettings({
                      pinned_collections: pinnedCollections.filter(
                        (p) => stripVl(p.id) !== stripVl(targetId),
                      ),
                    });
                  }
                  setModal(null);
                }}
              >
                {t.deletePlaylist}
              </Button>
            </div>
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
                  onClick={closeModal}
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
              {!snapshot.config.personal_only_mode &&
                ["YouTubeMusic", "Tidal", "Qobuz", "Deezer"].includes(activeModal.track.source) &&
                !["local:", "jellyfin:", "subsonic:", "smb:", "webdav:", "jiosaavn:"].some(
                  (prefix) => activeModal.track.id.trim().toLowerCase().startsWith(prefix),
                ) &&
                snapshot.ytm_playlists
                  .filter(
                    (p) =>
                      p.is_owned &&
                      p.source === activeModal.track.source &&
                      p.id !== "VLLM" &&
                      p.id !== "LM" &&
                      p.id !== "TIDAL:LIKED" &&
                      p.id !== "QOBUZ:LIKED" &&
                      p.id !== "DEEZER:LIKED",
                  )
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
              <DialogTitle>
                {activeModal.profile ? t.editMusicServerTitle : t.addMusicServerTitle}
              </DialogTitle>
            </DialogHeader>
            <form
              onSubmit={(e) => {
                e.preventDefault();
                if (!serverName.trim() || !serverUrl.trim()) return;
                const trimmedUser = serverUser.trim();
                const trimmedSecret = serverSecret.trim();
                const isTokenOnly = !trimmedUser && Boolean(trimmedSecret);
                const password =
                  isTokenOnly && (serverKind === "Jellyfin" || serverKind === "WebDav")
                    ? null
                    : serverSecret || null;
                const api_key = isTokenOnly && serverKind === "Jellyfin" ? trimmedSecret : null;
                const bearer_token =
                  isTokenOnly && serverKind === "WebDav" ? trimmedSecret : null;
                const editingProfileId = activeModal.profile?.id;
                void dispatch({
                  ...(editingProfileId ? { id: editingProfileId } : {}),
                  type: "SaveServerProfile",
                  name: serverName.trim(),
                  kind: serverKind,
                  base_url: serverUrl.trim(),
                  username: trimmedUser || null,
                  password,
                  api_key,
                  bearer_token,
                  ...(serverKind === "Smb" ? { share: serverShare.trim() || null } : {}),
                  allow_insecure_lan_http: isHttpServerUrl && allowInsecureLanHttp,
                });
                setServerName("");
                setServerUrl("");
                setServerUser("");
                setServerSecret("");
                setServerShare("");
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
              {serverKind === "Smb" && (
                <Input
                  value={serverShare}
                  onChange={(e) => setServerShare(e.target.value)}
                  placeholder={t.serverSharePlaceholder}
                />
              )}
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
                <Button type="button" variant="ghost" onClick={closeModal}>
                  {t.cancel}
                </Button>
                <Button
                  type="submit"
                  variant="accent"
                  disabled={!serverName.trim() || !serverUrl.trim()}
                >
                  {t.save}
                </Button>
              </div>
            </form>
          </>
        )}

        {activeModal.type === "audioPipeline" && <AudioPipelineModalContent t={t} />}
      </DialogContent>
    </Dialog>
  );
}
