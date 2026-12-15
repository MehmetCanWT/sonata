import {
  ArrowDown,
  ArrowUp,
  ChevronDown,
  Clock,
  GripVertical,
  Heart,
  Infinity as InfinityIcon,
  ListPlus,
  ListX,
  Mic2,
  Plus,
  Repeat,
  Repeat1,
  Shuffle,
  X,
} from "lucide-react";
import { useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { TrackContextMenu } from "@/components/TrackContextMenu";
import { getIntlLocale, getStrings } from "@/i18n";
import { cn, formatDuration, formatQueueEta } from "@/lib/utils";
import {
  isTrackLikedInStore,
  useInterpolatedPosition,
  useSonataStore,
} from "@/store/useSonataStore";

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
      className="matte-btn inline-flex items-center gap-1.5 rounded-full bg-[var(--md-surface-container-high)] px-3 py-1.5 text-xs font-semibold tabular-nums text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--md-surface-container-highest)] hover:text-[var(--md-on-surface)]"
    >
      <Clock className="h-3.5 w-3.5 shrink-0 text-[var(--md-primary)]" />
      <span className="truncate">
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
  const toggleQueue = useSonataStore((s) => s.toggleQueue);
  const openImmersive = useSonataStore((s) => s.openImmersive);

  const t = getStrings(language);
  const locale = getIntlLocale(language);
  const [dragFromIdx, setDragFromIdx] = useState<number | null>(null);
  const [dragOverIdx, setDragOverIdx] = useState<number | null>(null);
  const dragFromRef = useRef<number | null>(null);

  const currentIdx = currentIndex ?? 0;
  const currentTrack = currentIndex != null ? queue[currentIndex] : undefined;
  const currentLiked = useSonataStore((s) =>
    currentTrack ? isTrackLikedInStore(s, currentTrack.id) : false,
  );
  const upcomingEntries = queue
    .map((track, idx) => ({ track, idx }))
    .filter(({ idx }) => currentIndex == null || idx > currentIdx);

  const upcomingSecs = upcomingEntries.reduce(
    (sum, { track }) => sum + (track.duration_secs ?? 180),
    0,
  );

  const repeatLabel =
    repeat === "all"
      ? t.repeatPlaylist
      : repeat === "one"
        ? t.repeatTrack
        : t.repeatOff;

  return (
    <aside
      aria-label={t.playbackQueue}
      className="@container relative flex h-full w-full flex-col overflow-hidden bg-[var(--md-surface)] select-none"
    >
      {/* Top dismissal bar (Deezer 09-queue-overlay clean top-right chevron) */}
      <div className="flex h-14 shrink-0 items-center justify-between px-6">
        <div className="flex items-center gap-3">
          <h2 className="text-lg font-extrabold tracking-tight text-[var(--md-on-surface)]">
            {t.playbackQueue}
          </h2>
          {queue.length > 0 && (
            <span className="text-xs font-medium tabular-nums text-[var(--md-on-surface-variant)]">
              • {queue.length} {t.tracks} ({upcomingEntries.length} {t.items})
            </span>
          )}
        </div>

        <button
          type="button"
          onClick={toggleQueue}
          aria-label={t.closeQueue}
          className="matte-btn flex size-9 items-center justify-center rounded-full text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
        >
          <ChevronDown className="size-5" />
        </button>
      </div>

      {/* Asymmetric 2-Column Split (Deezer 09: ~36% Now Playing Spotlight | ~64% Queue Timeline) */}
      <div className="grid min-h-0 flex-1 grid-cols-1 overflow-hidden px-6 pb-6 @3xl:grid-cols-[minmax(280px,36%)_minmax(0,64%)] @3xl:gap-10 @3xl:px-10">
        {/* Left Spotlight Column */}
        <div className="hidden flex-col items-center justify-center px-4 @3xl:flex">
          <ArtworkImage
            src={artPath || currentTrack?.thumbnail_url}
            alt={currentTrack?.title || t.noTrackPlaying}
            className="size-[clamp(220px,min(36vh,26vw),320px)] shrink-0 shadow-2xl"
            rounded="rounded-2xl"
          />

          {currentTrack && (
            <>
              <div className="mt-6 flex items-center justify-center gap-4">
                <button
                  type="button"
                  onClick={() => openImmersive("lyrics")}
                  aria-label={t.lyrics}
                  className="flex size-10 items-center justify-center rounded-full text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
                >
                  <Mic2 className="size-5" />
                </button>
                <button
                  type="button"
                  onClick={() => setModal({ type: "addToPlaylist", track: currentTrack })}
                  aria-label={t.addToPlaylist}
                  className="flex size-10 items-center justify-center rounded-full text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
                >
                  <Plus className="size-5" />
                </button>
                <button
                  type="button"
                  onClick={() => void dispatch({ type: "ToggleLike", track: currentTrack })}
                  aria-label={t.likeTrack}
                  className={cn(
                    "flex size-10 items-center justify-center rounded-full transition-colors hover:bg-[var(--bg-hover)]",
                    currentLiked
                      ? "text-[var(--md-primary)]"
                      : "text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)]",
                  )}
                >
                  <Heart className={cn("size-5", currentLiked && "fill-current")} />
                </button>
              </div>

              <div className="mt-4 max-w-[320px] text-center">
                <div className="flex items-center justify-center gap-1.5">
                  {currentTrack.is_explicit && (
                    <span className="inline-flex h-4 min-w-4 shrink-0 items-center justify-center rounded-[3px] bg-[var(--md-on-surface)] px-1 text-[10px] font-bold leading-none text-[var(--md-surface)]">
                      E
                    </span>
                  )}
                  <span className="truncate text-lg font-bold text-[var(--md-on-surface)]">
                    {currentTrack.title}
                  </span>
                </div>
                <div className="mt-1 truncate text-sm text-[var(--md-on-surface-variant)]">
                  {currentTrack.artist}
                </div>
              </div>
            </>
          )}
        </div>

        {/* Right Queue List Column */}
        <div className="flex min-h-0 min-w-0 flex-col">
          {/* Right Toolbar */}
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-hairline)] pb-3">
            <div className="flex items-center gap-2">
              <div className="flex shrink-0 items-center gap-0.5 rounded-full bg-[var(--md-surface-container-high)] p-1">
                <button
                  type="button"
                  onClick={() => void dispatch({ type: "ToggleShuffle" })}
                  aria-label={t.toggleShuffle}
                  className={cn(
                    "flex h-7 w-7 items-center justify-center rounded-full transition-colors",
                    shuffle
                      ? "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)]"
                      : "text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)]",
                  )}
                >
                  <Shuffle className="h-3.5 w-3.5" />
                </button>
                <button
                  type="button"
                  onClick={() => void dispatch({ type: "CycleRepeat" })}
                  aria-label={repeatLabel}
                  title={repeatLabel}
                  className={cn(
                    "flex h-7 w-7 items-center justify-center rounded-full transition-colors",
                    repeat !== "off"
                      ? "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)]"
                      : "text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)]",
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
                    "flex h-7 w-7 items-center justify-center rounded-full transition-colors",
                    autoplay
                      ? "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)]"
                      : "text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)]",
                  )}
                >
                  <InfinityIcon className="h-3.5 w-3.5" />
                </button>
              </div>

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
            </div>

            {queue.length > 0 && (
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={() => setModal({ type: "saveQueueAsPlaylist" })}
                  aria-label={t.saveQueueAsPlaylist}
                  title={t.saveQueueAsPlaylist}
                  className="matte-btn flex size-9 items-center justify-center rounded-full bg-[var(--md-primary)] text-[var(--md-on-primary)] shadow-sm hover:opacity-92"
                >
                  <ListPlus className="h-4 w-4" />
                </button>
                <button
                  type="button"
                  onClick={() => void dispatch({ type: "ClearQueue" })}
                  aria-label={t.clearQueue}
                  title={t.clearQueue}
                  className="matte-btn flex size-9 items-center justify-center rounded-full bg-[var(--md-surface-container-high)] text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--md-error-container)] hover:text-[var(--md-on-error-container)]"
                >
                  <ListX className="h-4 w-4" />
                </button>
              </div>
            )}
          </div>

          {/* Scrollable Queue Rows */}
          <div className="sonata-scroll flex-1 space-y-4 overflow-y-auto pt-3 pb-4">
            {currentTrack && (
              <div>
                <div className="mb-1.5 px-2 text-[11px] font-bold uppercase tracking-wider text-[var(--md-primary)]">
                  {t.nowPlaying}
                </div>
                <TrackContextMenu
                  track={currentTrack}
                  onPlay={() => void dispatch({ type: "TogglePause" })}
                >
                  <div className="flex h-[54px] min-w-0 items-center gap-3 rounded-xl bg-[var(--md-surface-container-low)] px-2.5">
                    {/* Active equalizer circle replacing thumbnail (Deezer 09 signature) */}
                    <div
                      className="flex size-10 shrink-0 items-center justify-center rounded-full bg-[var(--md-primary)] text-[var(--md-on-primary)]"
                      aria-hidden="true"
                    >
                      <span className="flex h-3.5 items-end gap-[2.5px]">
                        <span className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-current" />
                        <span
                          className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-current"
                          style={{ animationDelay: "0.2s" }}
                        />
                        <span
                          className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-current"
                          style={{ animationDelay: "0.42s" }}
                        />
                      </span>
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className="truncate text-[13.5px] font-semibold text-[var(--md-primary)]">
                        {currentTrack.title}
                      </div>
                      <div className="truncate text-xs text-[var(--md-on-surface-variant)]">
                        {currentTrack.artist}
                      </div>
                    </div>
                    <span className="shrink-0 text-xs tabular-nums text-[var(--md-outline)]">
                      {formatDuration(currentTrack.duration_secs)}
                    </span>
                  </div>
                </TrackContextMenu>
              </div>
            )}

            <div>
              <div className="mb-1.5 flex items-center justify-between px-2">
                <span className="text-xs font-semibold text-[var(--md-on-surface-variant)]">
                  {t.playingNext}
                </span>
                {queue.length > 0 && (
                  <span className="text-xs tabular-nums text-[var(--md-outline)]">
                    {(currentIndex ?? 0) + 1} {t.ofSeparator} {queue.length}
                  </span>
                )}
              </div>

              {upcomingEntries.length === 0 ? (
                <div className="rounded-2xl bg-[var(--md-surface-container-low)] p-6 text-center text-xs text-[var(--md-outline)]">
                  {autoplay ? t.autoplayHint : t.emptyQueue}
                </div>
              ) : (
                <div className="space-y-0.5">
                  {upcomingEntries.map(({ track, idx }) => {
                    const isDragging = dragFromIdx === idx;
                    const isDropTarget =
                      dragOverIdx === idx && dragFromIdx !== null && dragFromIdx !== idx;
                    const canMoveUp = currentIndex == null ? idx > 0 : idx > currentIdx + 1;
                    const canMoveDown = idx + 1 < queue.length;
                    return (
                      <TrackContextMenu
                        key={`${track.id}-${idx}`}
                        track={track}
                        onPlay={() => void dispatch({ type: "PlayQueueIndex", index: idx })}
                        canMoveUp={canMoveUp}
                        canMoveDown={canMoveDown}
                        onMoveUp={() =>
                          void dispatch({ type: "MoveQueueItem", from: idx, to: idx - 1 })
                        }
                        onMoveDown={() =>
                          void dispatch({ type: "MoveQueueItem", from: idx, to: idx + 1 })
                        }
                        onRemoveFromQueue={() =>
                          void dispatch({ type: "RemoveFromQueue", index: idx })
                        }
                      >
                        <div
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
                            "group relative flex h-[52px] min-w-0 items-center gap-2.5 rounded-xl px-2.5 transition-colors hover:bg-[var(--md-surface-container-low)]",
                            isDragging && "opacity-50",
                            isDropTarget &&
                              (dragFromIdx !== null && dragFromIdx < idx
                                ? "bg-[var(--md-surface-container-high)] shadow-[inset_0_-2px_0_0_var(--md-primary)]"
                                : "bg-[var(--md-surface-container-high)] shadow-[inset_0_2px_0_0_var(--md-primary)]"),
                          )}
                        >
                          <span
                            aria-label={t.dragToReorder}
                            title={t.dragToReorder}
                            className="flex shrink-0 cursor-grab items-center text-[var(--md-outline)] opacity-0 transition-opacity group-hover:opacity-100 active:cursor-grabbing"
                          >
                            <GripVertical className="h-3.5 w-3.5" />
                          </span>
                          <button
                            type="button"
                            onClick={() => void dispatch({ type: "PlayQueueIndex", index: idx })}
                            className="flex min-w-0 flex-1 items-center gap-3 text-left"
                          >
                            <ArtworkImage
                              src={track.thumbnail_url}
                              alt={track.title}
                              className="size-10 shrink-0"
                              rounded="rounded-md"
                            />
                            <div className="min-w-0 flex-1">
                              <div className="truncate text-[13.5px] font-medium text-[var(--md-on-surface)]">
                                {track.title}
                              </div>
                              <div className="truncate text-xs text-[var(--md-on-surface-variant)]">
                                {track.artist}
                              </div>
                            </div>
                          </button>

                          <span className="shrink-0 text-xs tabular-nums text-[var(--md-outline)] group-hover:opacity-0">
                            {formatDuration(track.duration_secs)}
                          </span>

                          <div className="pointer-events-none absolute right-2 top-1/2 flex -translate-y-1/2 items-center gap-0.5 opacity-0 transition-opacity group-hover:pointer-events-auto group-hover:opacity-100 group-focus-within:pointer-events-auto group-focus-within:opacity-100">
                            {canMoveUp && (
                              <button
                                type="button"
                                onClick={() =>
                                  void dispatch({ type: "MoveQueueItem", from: idx, to: idx - 1 })
                                }
                                aria-label={t.moveUp}
                                className="rounded-full p-1.5 text-[var(--md-outline)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
                              >
                                <ArrowUp className="h-3.5 w-3.5" />
                              </button>
                            )}
                            {canMoveDown && (
                              <button
                                type="button"
                                onClick={() =>
                                  void dispatch({ type: "MoveQueueItem", from: idx, to: idx + 1 })
                                }
                                aria-label={t.moveDown}
                                className="rounded-full p-1.5 text-[var(--md-outline)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
                              >
                                <ArrowDown className="h-3.5 w-3.5" />
                              </button>
                            )}
                            <button
                              type="button"
                              onClick={() =>
                                void dispatch({ type: "RemoveFromQueue", index: idx })
                              }
                              aria-label={t.removeFromQueue}
                              className="rounded-full p-1.5 text-[var(--md-outline)] hover:bg-[var(--md-error-container)] hover:text-[var(--md-on-error-container)]"
                            >
                              <X className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        </div>
                      </TrackContextMenu>
                    );
                  })}
                </div>
              )}
            </div>
          </div>
        </div>
      </div>
    </aside>
  );
}
