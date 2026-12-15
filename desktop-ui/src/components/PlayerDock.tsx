import {
  Activity,
  Heart,
  ListMusic,
  Mic2,
  Pause,
  Play,
  Plus,
  Repeat,
  Repeat1,
  Shuffle,
  SkipBack,
  SkipForward,
  SlidersHorizontal,
  Volume1,
  Volume2,
  VolumeX,
} from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { Slider } from "@/components/ui/slider";
import { Switch } from "@/components/ui/switch";
import { WavyScrubber } from "@/components/ui/WavyScrubber";
import { formatMixingLoopBars, getStrings } from "@/i18n";
import { createLeadingTrailingThrottle } from "@/lib/timing";
import { cn, formatDuration, formatRemainingDuration } from "@/lib/utils";
import {
  isTrackLikedInStore,
  useInterpolatedPosition,
  useSonataStore,
} from "@/store/useSonataStore";
import type { StreamQualityTier } from "@/types/sonata";

function PlayerScrubBar({
  durSecs,
  playing,
  ariaLabel,
  onSeek,
}: {
  durSecs: number;
  playing: boolean;
  ariaLabel: string;
  onSeek: (secs: number) => void;
}) {
  const posSecs = useInterpolatedPosition({ intervalMs: 250 });
  const remainingSecs = Math.max(0, durSecs - posSecs);
  const throttledSeek = useMemo(
    () => createLeadingTrailingThrottle((secs: number) => onSeek(secs), 60),
    [onSeek],
  );
  useEffect(() => () => throttledSeek.cancel(), [throttledSeek]);

  return (
    <div className="flex w-full max-w-[440px] items-center gap-2.5">
      <span className="w-9 shrink-0 text-right text-[11px] font-medium tabular-nums text-[var(--md-outline)]">
        {formatDuration(posSecs)}
      </span>
      <WavyScrubber
        ariaLabel={ariaLabel}
        value={durSecs > 0 ? Math.min(posSecs, durSecs) : 0}
        max={durSecs > 0 ? durSecs : 100}
        playing={playing}
        onValueChange={(val) => {
          if (durSecs > 0) {
            throttledSeek.call(val);
          }
        }}
        onValueCommit={(val) => {
          if (durSecs > 0) {
            throttledSeek.flush(val);
          }
        }}
        className="flex-1"
      />
      <span className="w-10 shrink-0 text-left text-[11px] font-medium tabular-nums text-[var(--md-outline)]">
        {formatRemainingDuration(remainingSecs)}
      </span>
    </div>
  );
}

interface PlayerDockProps {
  compact?: boolean;
}

export function PlayerDock({ compact = false }: PlayerDockProps) {
  const {
    language,
    reduceMotion,
    audioQuality,
    normalizationMode,
    audioExclusive,
    queue,
    currentIndex,
    durationSecs,
    mixingState,
    shuffle,
    paused,
    repeat,
    artPath,
    loadingTrack,
    muted,
    volume,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      reduceMotion: s.snapshot.config.reduce_motion,
      audioQuality: s.snapshot.config.audio_quality,
      normalizationMode: s.snapshot.config.normalization_mode,
      audioExclusive: s.snapshot.config.audio_exclusive,
      queue: s.snapshot.queue,
      currentIndex: s.snapshot.current_index,
      durationSecs: s.snapshot.duration_secs,
      mixingState: s.snapshot.mixing_state,
      shuffle: s.snapshot.shuffle,
      paused: s.snapshot.paused,
      repeat: s.snapshot.repeat,
      artPath: s.snapshot.art_path,
      loadingTrack: s.snapshot.loading_track,
      muted: s.snapshot.muted,
      volume: s.snapshot.volume,
    })),
  );
  const queueOpen = useSonataStore((s) => s.queueOpen);
  const immersiveOpen = useSonataStore((s) => s.immersiveOpen);
  const toggleQueue = useSonataStore((s) => s.toggleQueue);
  const openImmersive = useSonataStore((s) => s.openImmersive);
  const setImmersiveOpen = useSonataStore((s) => s.setImmersiveOpen);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);
  const setVolumeOptimistic = useSonataStore((s) => s.setVolumeOptimistic);
  const t = getStrings(language);

  const [audioPopoverOpen, setAudioPopoverOpen] = useState(false);
  const audioPopoverRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!audioPopoverOpen) return;
    const onPointerDown = (e: MouseEvent) => {
      if (
        audioPopoverRef.current &&
        e.target instanceof Node &&
        !audioPopoverRef.current.contains(e.target)
      ) {
        setAudioPopoverOpen(false);
      }
    };
    window.addEventListener("mousedown", onPointerDown);
    return () => window.removeEventListener("mousedown", onPointerDown);
  }, [audioPopoverOpen]);

  const currentTrack = currentIndex != null ? queue[currentIndex] : undefined;
  const durSecs = Math.max(durationSecs || currentTrack?.duration_secs || 0, 0);
  const liked = useSonataStore((s) =>
    currentTrack ? isTrackLikedInStore(s, currentTrack.id) : false,
  );

  const repeatLabel =
    repeat === "all"
      ? t.repeatPlaylist
      : repeat === "one"
        ? t.repeatTrack
        : t.repeatOff;

  const iconBtn =
    "matte-btn flex size-9 shrink-0 items-center justify-center rounded-full text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)] disabled:opacity-35";

  const qualityOptions: { tier: StreamQualityTier; label: string; detail: string }[] = [
    { tier: "lossless", label: t.qualityLossless, detail: t.qualityLosslessDetail },
    { tier: "high", label: t.qualityHigh, detail: "MP3 / Opus" },
    { tier: "medium", label: t.qualityMedium, detail: "AAC / Opus" },
    { tier: "low", label: t.qualityLow, detail: t.qualityLowDetail },
  ];

  const handleToggleQueue = () => {
    if (immersiveOpen) {
      setImmersiveOpen(false);
      if (!queueOpen) toggleQueue();
      return;
    }
    toggleQueue();
  };

  const handleToggleLyrics = () => {
    if (immersiveOpen) {
      setImmersiveOpen(false);
    } else {
      openImmersive("lyrics");
    }
  };

  return (
    <div
      className={cn(
        "@container relative z-40 select-none border-t border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-4 @[760px]:px-6",
        compact ? "mx-auto w-[min(760px,calc(100%-2rem))] rounded-2xl border" : "w-full",
      )}
    >
      {mixingState?.active && (
        <div
          data-testid="mixing-indicator-pill"
          className="flex items-center gap-2.5 border-b border-[var(--border-hairline)] py-1.5 text-[11px] text-[var(--md-on-primary-container)]"
        >
          <span className="size-1.5 shrink-0 rounded-full bg-[var(--md-primary)]" />
          <span className="font-semibold text-[var(--md-primary)]">{t.mixingLabel}</span>
          <span className="text-[var(--md-on-surface-variant)]">
            {mixingState.kind === "loop_mix" && mixingState.loop_bars != null
              ? formatMixingLoopBars(language, mixingState.loop_bars)
              : mixingState.kind === "beat_sync"
                ? t.mixingBeatSync
                : t.mixingCrossfade}
          </span>
          {mixingState.out_bpm != null && mixingState.in_bpm != null && (
            <span className="tabular-nums text-[var(--md-on-surface-variant)]">
              {`${Math.round(mixingState.out_bpm)} → ${Math.round(mixingState.in_bpm)} ${t.mixingBpmUnit}`}
            </span>
          )}
          <div className="ml-auto h-1 w-20 overflow-hidden rounded-full bg-[var(--md-surface-container-highest)]">
            <div
              className="h-full rounded-full bg-[var(--md-primary)]"
              style={{
                width: `${Math.round(Math.max(0, Math.min(1, mixingState.progress)) * 100)}%`,
              }}
            />
          </div>
        </div>
      )}

      {/* Deezer-proportioned 80px 3-zone persistent bottom bar */}
      <div className="grid h-[78px] min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-3 @[720px]:grid-cols-[minmax(0,30%)_minmax(0,42%)_minmax(0,28%)]">
        {/* Left Zone (~30%): 48px Artwork + Track Metadata + Inline Heart & Quick-Add */}
        <div className="flex min-w-0 items-center gap-3">
          <button
            type="button"
            onClick={() => {
              if (currentTrack?.album_id) {
                void dispatch({
                  type: "OpenAlbum",
                  album_id: currentTrack.album_id,
                  title: currentTrack.album,
                  artist: currentTrack.artist,
                  thumbnail_url: currentTrack.thumbnail_url,
                });
              } else if (currentTrack) {
                openImmersive("lyrics");
              }
            }}
            className="flex min-w-0 items-center gap-3 text-left"
          >
            <ArtworkImage
              src={artPath || currentTrack?.thumbnail_url}
              alt={currentTrack?.title || t.noTrackPlaying}
              className="size-12 shrink-0"
              rounded="rounded-lg"
            />
            <div className="min-w-0">
              <div className="flex items-center gap-1.5">
                <span className="truncate text-[13.5px] font-semibold text-[var(--md-on-surface)]">
                  {loadingTrack ? t.loadingStream : currentTrack?.title || "Sonata"}
                </span>
                {currentTrack?.is_explicit && (
                  <span className="inline-flex h-3.5 min-w-3.5 shrink-0 items-center justify-center rounded-[3px] bg-[var(--md-on-surface)] px-1 text-[9px] font-bold leading-none text-[var(--md-surface)]">
                    E
                  </span>
                )}
              </div>
              <div className="truncate text-xs text-[var(--md-on-surface-variant)]">
                {currentTrack ? currentTrack.artist : t.selectTrackToPlay}
              </div>
            </div>
          </button>

          {currentTrack && (
            <div className="flex shrink-0 items-center gap-0.5 pl-1">
              <button
                type="button"
                onClick={() => void dispatch({ type: "ToggleLike", track: currentTrack })}
                aria-label={t.likeTrack}
                className={cn(
                  "matte-btn flex size-8 shrink-0 items-center justify-center rounded-full transition-colors",
                  liked
                    ? "text-[var(--accent)] hover:bg-[var(--bg-hover)]"
                    : "text-[var(--md-on-surface-variant)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]",
                )}
              >
                {liked ? (
                  <Heart className="size-4 fill-current" />
                ) : (
                  <Heart className="size-4" />
                )}
              </button>
              <button
                type="button"
                onClick={() => setModal({ type: "addToPlaylist", track: currentTrack })}
                aria-label={t.addToPlaylist}
                className="matte-btn hidden size-8 shrink-0 items-center justify-center rounded-full text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)] @[840px]:flex"
              >
                <Plus className="size-4" />
              </button>
            </div>
          )}
        </div>

        {/* Center Zone (~42%): Stacked 5-button Transport + Inline Scrubber with Timestamps */}
        <div className="flex min-w-0 flex-col items-center justify-center gap-0.5">
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              onClick={() => void dispatch({ type: "ToggleShuffle" })}
              aria-label={t.shuffle}
              className={cn(
                iconBtn,
                "hidden size-8 @[540px]:flex",
                shuffle && "text-[var(--accent)]",
              )}
            >
              <Shuffle className="size-4" />
            </button>
            <button
              type="button"
              onClick={() => void dispatch({ type: "PrevTrack" })}
              disabled={!currentTrack}
              aria-label={t.previousTrack}
              className={cn(iconBtn, "size-8")}
            >
              <SkipBack className="size-4 fill-current" />
            </button>
            <button
              type="button"
              onClick={() => void dispatch({ type: "TogglePause" })}
              disabled={!currentTrack && queue.length === 0}
              aria-label={paused ? t.play : t.pause}
              className={cn(
                "matte-btn flex size-9 shrink-0 items-center justify-center bg-[var(--md-primary)] text-[var(--md-on-primary)] hover:opacity-92 disabled:opacity-40",
                paused ? "rounded-full" : "rounded-[12px]",
              )}
            >
              {paused ? (
                <Play className="size-4 translate-x-[0.5px] fill-current" />
              ) : (
                <Pause className="size-4 fill-current" />
              )}
            </button>
            <button
              type="button"
              onClick={() => void dispatch({ type: "NextTrack" })}
              disabled={!currentTrack}
              aria-label={t.nextTrack}
              className={cn(iconBtn, "size-8")}
            >
              <SkipForward className="size-4 fill-current" />
            </button>
            <button
              type="button"
              onClick={() => void dispatch({ type: "CycleRepeat" })}
              aria-label={repeatLabel}
              title={repeatLabel}
              className={cn(
                iconBtn,
                "hidden size-8 @[540px]:flex",
                repeat !== "off" && "text-[var(--accent)]",
              )}
            >
              {repeat === "one" ? (
                <Repeat1 className="size-4" />
              ) : (
                <Repeat className="size-4" />
              )}
            </button>
          </div>

          <div className="hidden w-full justify-center @[720px]:flex">
            <PlayerScrubBar
              durSecs={durSecs}
              playing={!paused && Boolean(currentTrack) && !reduceMotion}
              ariaLabel={t.playbackPosition}
              onSeek={(secs) => void dispatch({ type: "SeekAbsolute", secs })}
            />
          </div>
        </div>

        {/* Right Zone (~28%): Lyrics, Queue, Volume, Audio Quality Popover (Screenshot 08) */}
        <div className="hidden items-center justify-end gap-1 @[720px]:flex">
          <button
            type="button"
            onClick={handleToggleLyrics}
            aria-label={t.lyrics}
            title={t.lyrics}
            className={cn(
              iconBtn,
              immersiveOpen && "bg-[var(--md-secondary-container)] text-[var(--md-primary)]",
            )}
          >
            <Mic2 className="size-4" />
          </button>

          <button
            type="button"
            onClick={handleToggleQueue}
            aria-label={t.queueMode}
            title={t.playbackQueue}
            className={cn(
              iconBtn,
              queueOpen && !immersiveOpen && "bg-[var(--md-secondary-container)] text-[var(--md-primary)]",
            )}
          >
            <ListMusic className="size-4" />
          </button>

          <div className="mx-1 hidden w-24 items-center gap-1.5 @[900px]:flex">
            <button
              type="button"
              onClick={() => void dispatch({ type: "ToggleMute" })}
              aria-label={t.toggleMute}
              className={cn(iconBtn, "size-8")}
            >
              {muted || volume === 0 ? (
                <VolumeX className="size-4" />
              ) : volume < 45 ? (
                <Volume1 className="size-4" />
              ) : (
                <Volume2 className="size-4" />
              )}
            </button>
            <Slider
              aria-label={t.volume}
              value={[muted ? 0 : volume]}
              max={100}
              step={1}
              onValueChange={([v]) => setVolumeOptimistic(v)}
              className="flex-1"
            />
          </div>

          {/* Floating Audio Quality Popover anchored above Audio Settings icon (Screenshot 08) */}
          <div ref={audioPopoverRef} className="relative">
            <button
              type="button"
              onClick={() => setAudioPopoverOpen((v) => !v)}
              aria-label={t.audioQuality}
              aria-expanded={audioPopoverOpen}
              data-testid="dock-audio-settings-trigger"
              title={t.audioQuality}
              className={cn(
                iconBtn,
                audioPopoverOpen && "bg-[var(--md-secondary-container)] text-[var(--md-primary)]",
              )}
            >
              <SlidersHorizontal className="size-4" />
            </button>

            {audioPopoverOpen && (
              <div
                data-testid="dock-audio-settings-popover"
                className="absolute bottom-12 right-0 z-50 w-[264px] rounded-2xl border border-[var(--border-hairline)] bg-[var(--md-surface-container-high)] p-4 shadow-2xl"
              >
                <div className="mb-3 text-[13px] font-semibold text-[var(--md-on-surface)]">
                  {t.audioQuality}
                </div>
                <div className="space-y-2.5">
                  {qualityOptions.map((opt) => {
                    const selected = audioQuality === opt.tier;
                    return (
                      <button
                        key={opt.tier}
                        type="button"
                        onClick={() =>
                          void dispatch({ type: "SetAudioQuality", tier: opt.tier })
                        }
                        className="flex w-full items-start gap-2.5 text-left"
                      >
                        <span
                          className={cn(
                            "mt-0.5 flex size-4 shrink-0 items-center justify-center rounded-full border-2 transition-colors",
                            selected
                              ? "border-[var(--md-primary)]"
                              : "border-[var(--md-outline)]",
                          )}
                        >
                          {selected && (
                            <span className="size-2 rounded-full bg-[var(--md-primary)]" />
                          )}
                        </span>
                        <div className="min-w-0 flex-1">
                          <div className="text-[13px] font-medium leading-tight text-[var(--md-on-surface)]">
                            {opt.label}
                          </div>
                          <div className="text-[11px] text-[var(--md-outline)]">
                            {opt.detail}
                          </div>
                        </div>
                      </button>
                    );
                  })}
                </div>

                <div className="my-3.5 h-px bg-[var(--border-hairline)]" />

                <div className="space-y-3">
                  <div className="flex items-center justify-between gap-3">
                    <div className="min-w-0">
                      <div className="text-[13px] font-medium text-[var(--md-on-surface)]">
                        {t.audioNormalization}
                      </div>
                      <div className="text-[11px] leading-snug text-[var(--md-outline)]">
                        {t.normModeReplayGainTrack}
                      </div>
                    </div>
                    <Switch
                      aria-label={t.audioNormalization}
                      checked={normalizationMode !== "off"}
                      onCheckedChange={(checked) =>
                        void dispatch({
                          type: "SetNormalizationMode",
                          mode: checked ? "replaygain_track" : "off",
                        })
                      }
                    />
                  </div>

                  <div className="flex items-center justify-between gap-3">
                    <div className="min-w-0">
                      <div className="text-[13px] font-medium text-[var(--md-on-surface)]">
                        {t.bitPerfectMode}
                      </div>
                      <div className="text-[11px] leading-snug text-[var(--md-outline)]">
                        {t.exclusiveMode}
                      </div>
                    </div>
                    <Switch
                      aria-label={t.bitPerfectMode}
                      checked={audioExclusive}
                      onCheckedChange={() =>
                        void dispatch({ type: "ToggleBitPerfectMode" })
                      }
                    />
                  </div>
                </div>

                <button
                  type="button"
                  onClick={() => {
                    setAudioPopoverOpen(false);
                    setModal({ type: "audioPipeline" });
                  }}
                  className="mt-3.5 flex w-full items-center justify-center gap-1.5 rounded-xl bg-[var(--md-surface-container-highest)] px-3 py-2 text-xs font-semibold text-[var(--md-on-surface)] transition-colors hover:bg-[var(--bg-hover)]"
                >
                  <Activity className="size-3.5 text-[var(--md-primary)]" />
                  <span>{t.audioPipelineTitle}</span>
                </button>
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
