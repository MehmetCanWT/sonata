import { Heart, Maximize2, Pause, Play, SkipBack, SkipForward, X } from "lucide-react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { getStrings } from "@/i18n";
import { windowClose, windowStartDragging } from "@/lib/ipc";
import { cn, formatDuration } from "@/lib/utils";
import { isTrackLikedInStore, useInterpolatedPosition, useSonataStore } from "@/store/useSonataStore";

function MiniPlayerProgressBar({
  durSecs,
  ariaLabel,
  onSeek,
}: {
  durSecs: number;
  ariaLabel: string;
  onSeek: (secs: number) => void;
}) {
  const posSecs = useInterpolatedPosition({ intervalMs: 250 });
  const ratio = durSecs > 0 ? Math.max(0, Math.min(1, posSecs / durSecs)) : 0;

  return (
    <div
      role="slider"
      tabIndex={0}
      data-no-drag
      aria-label={ariaLabel}
      aria-valuemin={0}
      aria-valuemax={durSecs > 0 ? Math.round(durSecs) : 100}
      aria-valuenow={Math.round(Math.min(posSecs, durSecs || 0))}
      onClick={(e) => {
        if (durSecs <= 0) return;
        const rect = e.currentTarget.getBoundingClientRect();
        const clickRatio =
          rect.width > 0 ? Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width)) : 0;
        onSeek(clickRatio * durSecs);
      }}
      onKeyDown={(e) => {
        if (durSecs <= 0) return;
        if (e.key === "ArrowRight") {
          e.preventDefault();
          onSeek(Math.min(durSecs, posSecs + 5));
        } else if (e.key === "ArrowLeft") {
          e.preventDefault();
          onSeek(Math.max(0, posSecs - 5));
        }
      }}
      className="group relative flex h-3 w-full cursor-pointer items-center"
    >
      <div className="relative h-1.5 w-full overflow-hidden rounded-full bg-[var(--border-strong)] transition-[height] group-hover:h-2">
        <div
          className="h-full rounded-full bg-[var(--ink-primary)] transition-[width] duration-150"
          style={{ width: `${ratio * 100}%` }}
        />
      </div>
    </div>
  );
}

function MiniPlayerTimeReadout({ durSecs }: { durSecs: number }) {
  const posSecs = useInterpolatedPosition({ intervalMs: 250 });
  return (
    <span className="shrink-0 text-[11px] font-medium text-[var(--ink-muted)] tabular-nums">
      {formatDuration(posSecs)} / {formatDuration(durSecs)}
    </span>
  );
}

export function MiniPlayerView() {
  const { language, queue, currentIndex, durationSecs, artPath, loadingTrack, paused } =
    useSonataStore(
      useShallow((s) => ({
        language: s.snapshot.config.language,
        queue: s.snapshot.queue,
        currentIndex: s.snapshot.current_index,
        durationSecs: s.snapshot.duration_secs,
        artPath: s.snapshot.art_path,
        loadingTrack: s.snapshot.loading_track,
        paused: s.snapshot.paused,
      })),
    );
  const dispatch = useSonataStore((s) => s.dispatch);
  const setMiniMode = useSonataStore((s) => s.setMiniMode);
  const t = getStrings(language);

  const currentTrack = currentIndex != null ? queue[currentIndex] : undefined;
  const durSecs = Math.max(durationSecs || currentTrack?.duration_secs || 0, 0);
  const liked = useSonataStore((s) =>
    currentTrack ? isTrackLikedInStore(s, currentTrack.id) : false,
  );

  const iconBtn =
    "flex size-7 shrink-0 items-center justify-center rounded-full text-[var(--ink-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)] transition-colors disabled:opacity-35";

  return (
    <section
      aria-label={t.miniPlayer}
      data-testid="mini-player-view"
      data-tauri-drag-region
      onPointerDown={(e) => {
        if (e.button !== 0) return;
        const target = e.target as HTMLElement | null;
        if (target?.closest("button, input, [role='slider'], [data-no-drag]")) return;
        void windowStartDragging();
      }}
      className="h-screen w-screen flex flex-col justify-between bg-[var(--bg-surface)] border border-[var(--border-strong)] rounded-2xl p-2.5 select-none"
    >
      {/* Top row: artwork, track info, expand & close */}
      <div className="flex items-center gap-2.5 min-w-0">
        <ArtworkImage
          src={artPath || currentTrack?.thumbnail_url}
          alt={currentTrack?.title || t.noTrackPlaying}
          className="size-10 shrink-0"
          rounded="rounded-lg"
        />
        <div className="min-w-0 flex-1">
          <div className="truncate text-xs font-semibold text-[var(--ink-primary)]">
            {loadingTrack ? t.loadingStream : currentTrack?.title || t.noTrackPlaying}
          </div>
          <div className="truncate text-[11px] text-[var(--ink-secondary)]">
            {currentTrack ? currentTrack.artist : t.selectTrackToPlay}
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-1" data-no-drag>
          <button
            type="button"
            onClick={() => void setMiniMode(false)}
            aria-label={t.expandWindow}
            title={`${t.expandWindow} (Shift+M)`}
            className={iconBtn}
          >
            <Maximize2 className="size-3.5" />
          </button>
          <button
            type="button"
            onClick={() => void windowClose()}
            aria-label={t.closeWindow}
            title={t.closeWindow}
            className="flex size-7 shrink-0 items-center justify-center rounded-full text-[var(--ink-secondary)] hover:bg-red-500/85 hover:text-white transition-colors"
          >
            <X className="size-3.5" />
          </button>
        </div>
      </div>

      {/* Middle row: compact clickable seek bar */}
      <div className="px-0.5">
        <MiniPlayerProgressBar
          durSecs={durSecs}
          ariaLabel={t.playbackPosition}
          onSeek={(secs) => void dispatch({ type: "SeekAbsolute", secs })}
        />
      </div>

      {/* Bottom row: Prev, Play/Pause, Next, Like/Heart, and elapsed/duration readout */}
      <div className="flex items-center justify-between gap-2" data-no-drag>
        <div className="flex items-center gap-1">
          <button
            type="button"
            onClick={() => void dispatch({ type: "PrevTrack" })}
            disabled={!currentTrack}
            aria-label={t.previousTrack}
            className={iconBtn}
          >
            <SkipBack className="size-3.5 fill-current" />
          </button>
          <button
            type="button"
            onClick={() => void dispatch({ type: "TogglePause" })}
            disabled={!currentTrack && queue.length === 0}
            aria-label={paused ? t.play : t.pause}
            className="matte-btn flex size-8 shrink-0 items-center justify-center rounded-full bg-[var(--ink-primary)] text-[var(--bg-surface)] shadow-sm disabled:opacity-40"
          >
            {paused ? (
              <Play className="size-3.5 fill-current translate-x-[0.5px]" />
            ) : (
              <Pause className="size-3.5 fill-current" />
            )}
          </button>
          <button
            type="button"
            onClick={() => void dispatch({ type: "NextTrack" })}
            disabled={!currentTrack}
            aria-label={t.nextTrack}
            className={iconBtn}
          >
            <SkipForward className="size-3.5 fill-current" />
          </button>
          <button
            type="button"
            onClick={() => {
              if (currentTrack) {
                void dispatch({ type: "ToggleLike", track: currentTrack });
              }
            }}
            disabled={!currentTrack}
            aria-label={t.likeTrack}
            aria-pressed={liked}
            className={cn(iconBtn, liked && "text-[var(--accent)]")}
          >
            <Heart className={cn("size-3.5", liked && "fill-current")} />
          </button>
        </div>

        <MiniPlayerTimeReadout durSecs={durSecs} />
      </div>
    </section>
  );
}
