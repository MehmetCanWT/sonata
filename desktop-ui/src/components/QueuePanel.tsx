import {
  ArrowDown,
  ArrowUp,
  Clock,
  GripVertical,
  Infinity as InfinityIcon,
  ListPlus,
  ListX,
  Repeat,
  Repeat1,
  Shuffle,
  X,
} from "lucide-react";
import { useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { getIntlLocale, getStrings } from "@/lib/i18n";
import { cn, formatDuration, formatQueueEta } from "@/lib/utils";
import { useInterpolatedPosition, useSonataStore } from "@/store/useSonataStore";

function QueueEtaPill({
  durationSecs,
  upcomingSecs,
  hourUnit,
  minuteUnit,
  locale,
  onOpenSleepTimer,
}: {
  durationSecs: number;
  upcomingSecs: number;
  hourUnit: string;
  minuteUnit: string;
  locale: string;
  onOpenSleepTimer: () => void;
}) {
  const posSecs = useInterpolatedPosition({ intervalMs: 5000 });
  const currentRemaining = Math.max(0, durationSecs - posSecs);
  const eta = formatQueueEta(
    currentRemaining + upcomingSecs,
    { hourUnit, minuteUnit },
    locale,
  );

  return (
    <button
      type="button"
      onClick={onOpenSleepTimer}
      className="absolute bottom-3 left-1/2 -translate-x-1/2 flex items-center gap-2 rounded-full border border-[var(--border-strong)] bg-[var(--bg-dock)] px-3.5 py-1.5 text-[11px] font-medium text-[var(--ink-secondary)] shadow-xl hover:text-[var(--ink-primary)] transition-colors tabular-nums"
    >
      <Clock className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
      <span>
        {eta.durationLabel} → {eta.finishTimeLabel}
      </span>
    </button>
  );
}

export function QueuePanel() {
  const {
    language,
    queue,
    currentIndex,
    shuffle,
    repeat,
    autoplay,
    artPath,
    durationSecs,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      queue: s.snapshot.queue,
      currentIndex: s.snapshot.current_index,
      shuffle: s.snapshot.shuffle,
      repeat: s.snapshot.repeat,
      autoplay: s.snapshot.autoplay,
      artPath: s.snapshot.art_path,
      durationSecs: s.snapshot.duration_secs,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);

  const t = getStrings(language);
  const locale = getIntlLocale(language);
  const [dragFromIdx, setDragFromIdx] = useState<number | null>(null);
  const [dragOverIdx, setDragOverIdx] = useState<number | null>(null);
  const dragFromRef = useRef<number | null>(null);

  const currentIdx = currentIndex ?? 0;
  const currentTrack = currentIndex != null ? queue[currentIndex] : undefined;
  const upcomingEntries = queue
    .map((track, idx) => ({ track, idx }))
    .filter(({ idx }) => currentIndex == null || idx > currentIdx);

  const upcomingSecs = upcomingEntries.reduce(
    (sum, { track }) => sum + (track.duration_secs ?? 180),
    0,
  );

  return (
    <aside
      aria-label={t.playbackQueue}
      className="relative flex h-full w-[288px] xl:w-[312px] shrink-0 flex-col bg-[var(--bg-sidebar)] pl-2.5 pr-1 select-none"
    >
      {/* Top Queue toolbar matching reference screenshot */}
      <div className="flex items-center justify-between gap-2 pb-3 pt-1">
        <div className="flex items-center gap-1 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-1">
          <button
            type="button"
            onClick={() => void dispatch({ type: "ToggleShuffle" })}
            aria-label={t.toggleShuffle}
            className={cn(
              "flex h-6 w-6 items-center justify-center rounded-full transition-colors",
              shuffle
                ? "bg-[var(--bg-hover)] text-[var(--accent)]"
                : "text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]",
            )}
          >
            <Shuffle className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            onClick={() => void dispatch({ type: "CycleRepeat" })}
            aria-label={
              repeat === "all"
                ? t.repeatPlaylist
                : repeat === "one"
                  ? t.repeatTrack
                  : t.repeatOff
            }
            title={
              repeat === "all"
                ? t.repeatPlaylist
                : repeat === "one"
                  ? t.repeatTrack
                  : t.repeatOff
            }
            className={cn(
              "flex h-6 w-6 items-center justify-center rounded-full transition-colors",
              repeat !== "off"
                ? "bg-[var(--bg-hover)] text-[var(--accent)]"
                : "text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]",
            )}
          >
            {repeat === "one" ? (
              <Repeat1 className="h-3.5 w-3.5" />
            ) : (
              <Repeat className="h-3.5 w-3.5" />
            )}
          </button>
          <button
            type="button"
            onClick={() => void dispatch({ type: "ToggleAutoplay" })}
            aria-label={t.toggleAutoplay}
            className={cn(
              "flex h-6 w-6 items-center justify-center rounded-full transition-colors",
              autoplay
                ? "bg-[var(--bg-hover)] text-[var(--accent)]"
                : "text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]",
            )}
          >
            <InfinityIcon className="h-3.5 w-3.5" />
          </button>
        </div>

        <div className="flex items-center gap-1.5">
          <span className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 py-1 text-[11px] font-medium text-[var(--ink-secondary)] tabular-nums">
            {upcomingEntries.length} {t.items}
          </span>
          {queue.length > 0 && (
            <>
              <button
                type="button"
                onClick={() => setModal({ type: "saveQueueAsPlaylist" })}
                aria-label={t.saveQueueAsPlaylist}
                title={t.saveQueueAsPlaylist}
                className="flex h-7 w-7 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
              >
                <ListPlus className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                onClick={() => void dispatch({ type: "ClearQueue" })}
                aria-label={t.clearQueue}
                title={t.clearQueue}
                className="flex h-7 w-7 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
              >
                <ListX className="h-3.5 w-3.5" />
              </button>
            </>
          )}
        </div>
      </div>

      {/* Scrollable queue body */}
      <div className="sonata-scroll flex-1 overflow-y-auto pb-16 space-y-4">
        {currentTrack && (
          <div>
            <div className="mb-1.5 flex items-center justify-between px-1">
              <span className="text-xs font-semibold text-[var(--ink-primary)]">
                {t.nowPlaying}
              </span>
              <span className="text-[11px] text-[var(--ink-muted)] tabular-nums">
                {formatDuration(currentTrack.duration_secs)}
              </span>
            </div>
            <div className="flex items-center gap-2.5 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-2">
              <ArtworkImage
                src={artPath || currentTrack.thumbnail_url}
                alt={currentTrack.title}
                className="h-9 w-9"
                rounded="rounded-md"
              />
              <div className="min-w-0 flex-1">
                <div className="truncate text-xs font-semibold text-[var(--ink-primary)]">
                  {currentTrack.title}
                </div>
                <div className="truncate text-[11px] text-[var(--ink-secondary)]">
                  {currentTrack.artist}
                  {currentTrack.album ? ` — ${currentTrack.album}` : ""}
                </div>
              </div>
            </div>
          </div>
        )}

        <div>
          <div className="mb-1.5 flex items-center justify-between px-1">
            <div>
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                {t.playingNext}
              </div>
              {currentTrack?.album && (
                <div className="text-[11px] text-[var(--ink-muted)] truncate max-w-[190px]">
                  {t.fromPrefix} {currentTrack.album}
                </div>
              )}
            </div>
            {queue.length > 0 && (
              <span className="text-[11px] text-[var(--ink-muted)] tabular-nums">
                {(currentIndex ?? 0) + 1} {t.ofSeparator} {queue.length}
              </span>
            )}
          </div>

          {upcomingEntries.length === 0 ? (
            <div className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)]/60 p-4 text-center text-xs text-[var(--ink-muted)]">
              {autoplay ? t.autoplayHint : t.emptyQueue}
            </div>
          ) : (
            <div className="space-y-0.5">
              {upcomingEntries.map(({ track, idx }) => {
                const isDragging = dragFromIdx === idx;
                const isDropTarget =
                  dragOverIdx === idx && dragFromIdx !== null && dragFromIdx !== idx;
                return (
                  <div
                    key={`${track.id}-${idx}`}
                    draggable
                    data-testid={`queue-upcoming-row-${idx}`}
                    data-drop-target={isDropTarget ? "true" : undefined}
                    onDragStart={(e) => {
                      dragFromRef.current = idx;
                      setDragFromIdx(idx);
                      setDragOverIdx(idx);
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
                      if (dragOverIdx !== idx) {
                        setDragOverIdx(idx);
                      }
                    }}
                    onDrop={(e) => {
                      e.preventDefault();
                      const rawTransfer = e.dataTransfer?.getData("text/plain");
                      const parsedTransfer =
                        rawTransfer != null && rawTransfer !== ""
                          ? Number.parseInt(rawTransfer, 10)
                          : Number.NaN;
                      const fromIdx =
                        dragFromRef.current ??
                        (Number.isInteger(parsedTransfer) ? parsedTransfer : null);
                      dragFromRef.current = null;
                      setDragFromIdx(null);
                      setDragOverIdx(null);
                      if (fromIdx != null && fromIdx !== idx) {
                        void dispatch({ type: "MoveQueueItem", from: fromIdx, to: idx });
                      }
                    }}
                    onDragEnd={() => {
                      dragFromRef.current = null;
                      setDragFromIdx(null);
                      setDragOverIdx(null);
                    }}
                    className={cn(
                      "group flex items-center gap-1.5 rounded-lg px-1.5 py-1.5 hover:bg-[var(--bg-elevated)] transition-colors",
                      isDragging && "opacity-50",
                      isDropTarget &&
                        (dragFromIdx !== null && dragFromIdx < idx
                          ? "bg-[var(--bg-elevated)] shadow-[inset_0_-2px_0_0_var(--accent)]"
                          : "bg-[var(--bg-elevated)] shadow-[inset_0_2px_0_0_var(--accent)]"),
                    )}
                  >
                    <span
                      aria-label={t.dragToReorder}
                      title={t.dragToReorder}
                      className="flex shrink-0 cursor-grab active:cursor-grabbing items-center text-[var(--ink-muted)] opacity-60 group-hover:opacity-100"
                    >
                      <GripVertical className="h-3.5 w-3.5" />
                    </span>
                    <span className="w-4 text-center text-[11px] text-[var(--ink-muted)] tabular-nums">
                      {idx + 1}
                    </span>
                    <button
                      type="button"
                      onClick={() => void dispatch({ type: "PlayQueueIndex", index: idx })}
                      className="flex min-w-0 flex-1 items-center gap-2 text-left"
                    >
                      <ArtworkImage
                        src={track.thumbnail_url}
                        alt={track.title}
                        className="h-8 w-8"
                        rounded="rounded"
                      />
                      <div className="min-w-0 flex-1">
                        <div className="truncate text-xs font-medium text-[var(--ink-primary)]">
                          {track.title}
                        </div>
                        <div className="truncate text-[11px] text-[var(--ink-secondary)]">
                          {track.artist}
                        </div>
                      </div>
                    </button>
                    <div className="hidden group-hover:flex items-center gap-0.5">
                      {idx > currentIdx + 1 && (
                        <button
                          type="button"
                          onClick={() =>
                            void dispatch({ type: "MoveQueueItem", from: idx, to: idx - 1 })
                          }
                          aria-label={t.moveUp}
                          className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)]"
                        >
                          <ArrowUp className="h-3 w-3" />
                        </button>
                      )}
                      {idx + 1 < queue.length && (
                        <button
                          type="button"
                          onClick={() =>
                            void dispatch({ type: "MoveQueueItem", from: idx, to: idx + 1 })
                          }
                          aria-label={t.moveDown}
                          className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)]"
                        >
                          <ArrowDown className="h-3 w-3" />
                        </button>
                      )}
                      <button
                        type="button"
                        onClick={() => void dispatch({ type: "RemoveFromQueue", index: idx })}
                        aria-label={t.removeFromQueue}
                        className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-hover)] hover:text-red-400"
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>

        <div className="px-1 pt-1">
          <div className="flex items-center gap-1.5 text-xs font-semibold text-[var(--ink-primary)]">
            <InfinityIcon className="h-3.5 w-3.5 text-[var(--ink-secondary)]" />
            <span>{t.autoplay}</span>
          </div>
          <p className="mt-0.5 text-[11px] text-[var(--ink-muted)]">
            {autoplay ? t.autoplayHint : t.autoplayPaused}
          </p>
        </div>
      </div>

      {/* Bottom floating ETA & Sleep Timer pill matching reference */}
      {queue.length > 0 && (
        <QueueEtaPill
          durationSecs={durationSecs || currentTrack?.duration_secs || 0}
          upcomingSecs={upcomingSecs}
          hourUnit={t.durationHourShort}
          minuteUnit={t.durationMinuteShort}
          locale={locale}
          onOpenSleepTimer={() => setModal({ type: "sleepTimer" })}
        />
      )}
    </aside>
  );
}
