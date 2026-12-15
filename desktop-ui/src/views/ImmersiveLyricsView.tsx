import {
  Activity,
  ChevronDown,
  ChevronUp,
  Disc3,
  Globe,
  Languages,
  Layers,
  ListMusic,
  LocateFixed,
  MessageSquareQuote,
  X,
} from "lucide-react";
import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { TrackContextMenu } from "@/components/TrackContextMenu";
import { getLanguageLabel, getStrings } from "@/i18n";
import { windowToggleFullscreen } from "@/lib/ipc";
import {
  buildKaraokeTokens,
  computeInstrumentalDotState,
  isBackgroundLine,
  isCounterSpeaker,
  resolveActiveLineIndex,
} from "@/lib/lyricsSync";
import {
  cn,
  formatDuration,
  sanitizeAmbientBgRgb,
} from "@/lib/utils";
import { useInterpolatedPosition, useSonataStore } from "@/store/useSonataStore";
import {
  LYRIC_OFFSET_STEP_MS,
  MAX_LYRIC_OFFSET_MS,
  MIN_LYRIC_OFFSET_MS,
  type TimedLine,
} from "@/types/sonata";

function formatLyricsOffset(offsetMs: number, secondsUnit: string): string {
  if (offsetMs === 0) return `0.0${secondsUnit}`;
  const sign = offsetMs > 0 ? "+" : "-";
  const absMs = Math.abs(offsetMs);
  const secs =
    absMs % 100 === 0 ? (absMs / 1000).toFixed(1) : (absMs / 1000).toFixed(2);
  return `${sign}${secs}${secondsUnit}`;
}

type DisplayRow =
  | { kind: "instrumental"; startMs: number; endMs: number }
  | { kind: "verse"; index: number; line: TimedLine; nextLineStartMs?: number };

const INSTRUMENTAL_GAP_MS = 5000;

function buildDisplayRows(lines: TimedLine[]): DisplayRow[] {
  const rows: DisplayRow[] = [];
  let runningMaxEnd = 0;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const nextLineStartMs = lines[i + 1]?.start_ms;
    if (i === 0 && line.start_ms >= INSTRUMENTAL_GAP_MS) {
      rows.push({ kind: "instrumental", startMs: 0, endMs: line.start_ms });
    } else if (i > 0 && line.start_ms - runningMaxEnd >= INSTRUMENTAL_GAP_MS) {
      rows.push({ kind: "instrumental", startMs: runningMaxEnd, endMs: line.start_ms });
    }
    const lineEnd = line.end_ms > line.start_ms ? line.end_ms : line.start_ms + 3000;
    if (lineEnd > runningMaxEnd) {
      runningMaxEnd = lineEnd;
    }
    if (line.text.trim()) {
      rows.push({ kind: "verse", index: i, line, nextLineStartMs });
    }
  }
  return rows;
}

/**
 * Lightweight active-line karaoke highlight.
 * Uses pure color/opacity stepping (NO textShadow, NO backgroundClip:text, NO willChange,
 * NO 60fps requestAnimationFrame) so WebKitGTK stays silky smooth on CPU or GPU.
 */
function LightKaraokeVerse({
  line,
  nextLineStartMs,
  lyricsOffsetMs,
  isCounter,
  isBg,
  hasDuets,
}: {
  line: TimedLine;
  nextLineStartMs?: number;
  lyricsOffsetMs: number;
  isCounter: boolean;
  isBg: boolean;
  hasDuets: boolean;
}) {
  const posSecs = useInterpolatedPosition({ enabled: true, intervalMs: 120 });
  const posMs = Math.round(Math.max(0, posSecs - lyricsOffsetMs / 1000) * 1000);
  const tokens = useMemo(
    () => buildKaraokeTokens(line, nextLineStartMs),
    [line, nextLineStartMs],
  );
  const sizeClass = isBg
    ? "text-xl xl:text-[24px] font-bold leading-[1.2] tracking-tight"
    : "text-[28px] xl:text-[36px] font-extrabold leading-[1.15] tracking-[-0.02em]";

  if (tokens.length === 0) {
    return (
      <p
        className={cn(
          sizeClass,
          "text-white",
          (isCounter || isBg) && "italic",
          hasDuets ? (isCounter ? "text-right" : "text-left") : "text-center",
        )}
      >
        {line.text}
      </p>
    );
  }

  return (
    <p
      className={cn(
        sizeClass,
        "flex flex-wrap gap-x-[0.26em]",
        (isCounter || isBg) && "italic",
        hasDuets ? (isCounter ? "justify-end" : "justify-start") : "justify-center",
      )}
    >
      {tokens.map((tok, wi) => {
        const reached = posMs >= tok.startMs;
        return (
          <span
            key={`${tok.startMs}-${wi}`}
            className={cn(
              "inline-block transition-colors duration-150",
              reached ? "text-white" : "text-white/45",
            )}
          >
            {tok.text}
          </span>
        );
      })}
    </p>
  );
}

function LiveInstrumentalBreakDots({
  startMs,
  endMs,
  lyricsOffsetMs,
  reduceMotion,
  isActive,
}: {
  startMs: number;
  endMs: number;
  lyricsOffsetMs: number;
  reduceMotion: boolean;
  isActive: boolean;
}) {
  const posSecs = useInterpolatedPosition({ enabled: isActive, intervalMs: 180 });
  const posMs = isActive ? Math.round(Math.max(0, posSecs - lyricsOffsetMs / 1000) * 1000) : 0;
  const levels = computeInstrumentalDotState(posMs, startMs, endMs);
  const activeBreak = isActive && posMs >= startMs && posMs < endMs;

  return (
    <div aria-hidden="true" className="flex items-center justify-center gap-2.5 py-2">
      {levels.map((level, idx) => {
        const opacity = activeBreak ? 0.3 + 0.7 * level : 0.18;
        const scale = activeBreak && !reduceMotion ? 0.85 + 0.25 * level : 0.85;
        return (
          <span
            key={idx}
            className="inline-block size-2.5 rounded-full bg-white transition-opacity duration-200"
            style={{
              opacity,
              transform: `scale(${scale.toFixed(2)})`,
            }}
          />
        );
      })}
    </div>
  );
}

const MemoLyricVerseRow = memo(function MemoLyricVerseRow({
  line,
  nextLineStartMs,
  lyricsOffsetMs,
  isScrollAnchor,
  isActive,
  isAdjacent,
  isCounter,
  isBg,
  hasDuets,
  translated,
  romanized,
  activeLineRef,
  onSelectLine,
}: {
  line: TimedLine;
  nextLineStartMs?: number;
  lyricsOffsetMs: number;
  isScrollAnchor: boolean;
  isActive: boolean;
  isAdjacent: boolean;
  isCounter: boolean;
  isBg: boolean;
  hasDuets: boolean;
  translated?: string;
  romanized?: string;
  activeLineRef: React.RefObject<HTMLButtonElement | null>;
  onSelectLine: (startMs: number) => void;
}) {
  return (
    <button
      ref={isScrollAnchor ? activeLineRef : undefined}
      type="button"
      onClick={() => onSelectLine(line.start_ms)}
      className={cn(
        "lyric-verse-row block w-full rounded-xl px-3 py-1.5 hover:bg-white/[0.06]",
        isBg && "-mt-3",
        hasDuets ? (isCounter ? "text-right pl-8 sm:pl-14" : "text-left pr-8 sm:pr-14") : "text-center",
      )}
    >
      {isActive ? (
        <LightKaraokeVerse
          line={line}
          nextLineStartMs={nextLineStartMs}
          lyricsOffsetMs={lyricsOffsetMs}
          isCounter={isCounter}
          isBg={isBg}
          hasDuets={hasDuets}
        />
      ) : (
        <p
          className={cn(
            isBg
              ? "text-xl xl:text-[24px] font-bold leading-[1.2] tracking-tight"
              : "text-[28px] xl:text-[36px] font-extrabold leading-[1.15] tracking-[-0.02em]",
            (isCounter || isBg) && "italic",
            /* Pure opacity stepping matching Deezer 10-lyrics-fullscreen (ZERO blur filter lag) */
            isAdjacent ? "text-white/45" : "text-white/24",
          )}
        >
          {line.text}
        </p>
      )}
      {romanized && <p className="mt-1.5 text-sm text-white/50">{romanized}</p>}
      {translated && <p className="mt-1 text-base font-medium text-white/68">{translated}</p>}
    </button>
  );
});

/**
 * Animated lyrics loading stage: pure CSS opacity/transform breathing verse bars + pulsing pill.
 */
function AnimatedLyricsLoading({ label }: { label: string }) {
  const skeletonWidths = ["64%", "82%", "56%", "76%", "48%"];
  return (
    <div
      data-testid="lyrics-loading-animated"
      className="flex h-full w-full flex-col items-center justify-center gap-8 px-6"
    >
      <div className="flex w-full max-w-[480px] flex-col items-center gap-5" aria-hidden="true">
        {skeletonWidths.map((width, idx) => (
          <div
            key={idx}
            className="sonata-lyric-skeleton-line h-7 rounded-full bg-white/20"
            style={{
              width,
              animationDelay: `${idx * 140}ms`,
            }}
          />
        ))}
      </div>
      <div className="inline-flex items-center gap-3 rounded-full border border-white/15 bg-black/25 px-5 py-2.5 text-sm font-semibold text-white/90">
        <span className="flex items-center gap-1" aria-hidden="true">
          <span className="sonata-loading-dot size-1.5 rounded-full bg-white" />
          <span
            className="sonata-loading-dot size-1.5 rounded-full bg-white"
            style={{ animationDelay: "0.2s" }}
          />
          <span
            className="sonata-loading-dot size-1.5 rounded-full bg-white"
            style={{ animationDelay: "0.4s" }}
          />
        </span>
        <span>{label}</span>
      </div>
    </div>
  );
}

/**
 * Tracks ONLY the active lyric line index and instrumental break state.
 * Never triggers 10–60fps full-list React reconciliations while the line index is unchanged!
 */
function useActiveLyricIndices(lines: TimedLine[], rows: DisplayRow[], lyricsOffsetMs: number) {
  const paused = useSonataStore((s) => s.progress.paused);
  const compute = useCallback(() => {
    const progress = useSonataStore.getState().progress;
    const elapsed = progress.paused
      ? 0
      : Math.max(0, (performance.now() - progress.syncedAtMs) / 1000) * progress.playback_speed;
    const rawSecs =
      progress.duration_secs > 0
        ? Math.min(progress.duration_secs, Math.max(0, progress.position_secs + elapsed))
        : Math.max(0, progress.position_secs + elapsed);
    const effectiveMs = Math.round(Math.max(0, rawSecs - lyricsOffsetMs / 1000) * 1000);
    const activeIdx = resolveActiveLineIndex(lines, effectiveMs);
    let activeBreakRow = -1;
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      if (r.kind === "instrumental" && effectiveMs >= r.startMs && effectiveMs < r.endMs) {
        activeBreakRow = i;
        break;
      }
    }
    return { activeIdx, activeBreakRow };
  }, [lines, rows, lyricsOffsetMs]);

  const [polled, setPolled] = useState(compute);

  useEffect(() => {
    const refresh = () => {
      const next = compute();
      setPolled((prev) =>
        prev.activeIdx === next.activeIdx && prev.activeBreakRow === next.activeBreakRow
          ? prev
          : next,
      );
    };
    refresh();
    return useSonataStore.subscribe((state, prevState) => {
      if (state.progress !== prevState.progress) {
        refresh();
      }
    });
  }, [compute]);

  useEffect(() => {
    if (paused) return;
    const id = window.setInterval(() => {
      const next = compute();
      setPolled((prev) =>
        prev.activeIdx === next.activeIdx && prev.activeBreakRow === next.activeBreakRow
          ? prev
          : next,
      );
    }, 140);
    return () => window.clearInterval(id);
  }, [compute, paused]);

  return paused ? compute() : polled;
}

function ImmersiveSyncedLyricsPanel({
  lines,
  lyricsOffsetMs,
  translatedLyrics,
  romanizedLyrics,
  reduceMotion,
  trackId,
  syncLyricsLabel,
  onSeek,
}: {
  lines: TimedLine[];
  lyricsOffsetMs: number;
  translatedLyrics?: string[] | null;
  romanizedLyrics?: string[] | null;
  reduceMotion: boolean;
  trackId?: string;
  syncLyricsLabel: string;
  onSeek: (secs: number) => void;
}) {
  const activeLineRef = useRef<HTMLButtonElement | null>(null);
  const scrollerRef = useRef<HTMLDivElement | null>(null);
  const touchStartYRef = useRef<number | null>(null);

  const displayRows = useMemo(() => buildDisplayRows(lines), [lines]);
  const hasDuets = useMemo(() => lines.some(isCounterSpeaker), [lines]);
  const { activeIdx, activeBreakRow } = useActiveLyricIndices(lines, displayRows, lyricsOffsetMs);
  const activeIdxRef = useRef(activeIdx);
  activeIdxRef.current = activeIdx;

  const [autoFollow, setAutoFollow] = useState(true);
  const autoRealignTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clearAutoRealignTimer = useCallback(() => {
    if (autoRealignTimerRef.current !== null) {
      clearTimeout(autoRealignTimerRef.current);
      autoRealignTimerRef.current = null;
    }
  }, []);

  const scrollToActiveLine = useCallback(
    (instant = false) => {
      const target = activeLineRef.current;
      if (!target) return;
      target.scrollIntoView({
        behavior: instant || reduceMotion ? "auto" : "smooth",
        block: "center",
      });
    },
    [reduceMotion],
  );

  const pauseAutoFollowWithRealign = useCallback(() => {
    setAutoFollow(false);
    clearAutoRealignTimer();
    autoRealignTimerRef.current = setTimeout(() => {
      autoRealignTimerRef.current = null;
      setAutoFollow(true);
      if (activeIdxRef.current >= 0) {
        scrollToActiveLine(false);
      }
    }, 5000);
  }, [clearAutoRealignTimer, scrollToActiveLine]);

  useEffect(() => () => clearAutoRealignTimer(), [clearAutoRealignTimer]);

  const handleSelectLine = useCallback(
    (lineStartMs: number) => {
      clearAutoRealignTimer();
      setAutoFollow(true);
      const seekTargetSecs = Math.max(0, lineStartMs / 1000 + lyricsOffsetMs / 1000);
      onSeek(seekTargetSecs);
    },
    [clearAutoRealignTimer, lyricsOffsetMs, onSeek],
  );

  useEffect(() => {
    clearAutoRealignTimer();
    setAutoFollow(true);
  }, [clearAutoRealignTimer, trackId]);

  useEffect(() => {
    if (autoFollow && activeIdx >= 0) {
      scrollToActiveLine(false);
    }
  }, [activeIdx, autoFollow, scrollToActiveLine]);

  return (
    <div className="relative flex-1 min-h-0 h-full">
      {!autoFollow && (
        <div className="pointer-events-none absolute inset-x-0 top-4 z-20 flex justify-center">
          <button
            type="button"
            onClick={() => {
              clearAutoRealignTimer();
              setAutoFollow(true);
              scrollToActiveLine(false);
            }}
            className="pointer-events-auto flex items-center gap-1.5 rounded-full border border-white/20 bg-black/65 px-4 py-1.5 text-xs font-semibold text-white shadow-lg hover:bg-black/80 transition-colors"
          >
            <LocateFixed className="size-3.5" />
            <span>{syncLyricsLabel}</span>
          </button>
        </div>
      )}

      {/* Zero CSS mask-image, zero blur filters -> zero WebKitGTK scroll lag */}
      <div
        ref={scrollerRef}
        onWheel={(e) => {
          if (Math.abs(e.deltaY) >= 4) {
            pauseAutoFollowWithRealign();
          }
        }}
        onTouchStart={(e) => {
          touchStartYRef.current = e.touches[0]?.clientY ?? null;
        }}
        onTouchMove={(e) => {
          if (touchStartYRef.current === null) return;
          const y = e.touches[0]?.clientY;
          if (typeof y === "number" && Math.abs(y - touchStartYRef.current) >= 12) {
            pauseAutoFollowWithRealign();
          }
        }}
        onTouchEnd={() => {
          touchStartYRef.current = null;
        }}
        onTouchCancel={() => {
          touchStartYRef.current = null;
        }}
        className="no-scrollbar h-full overflow-y-auto px-4 sm:px-8"
      >
        <div className="mx-auto flex max-w-[620px] flex-col gap-7 py-[26vh]">
          {displayRows.map((row, rIdx) => {
            if (row.kind === "instrumental") {
              return (
                <LiveInstrumentalBreakDots
                  key={`inst-${rIdx}`}
                  startMs={row.startMs}
                  endMs={row.endMs}
                  lyricsOffsetMs={lyricsOffsetMs}
                  reduceMotion={reduceMotion}
                  isActive={activeBreakRow === rIdx}
                />
              );
            }

            const { index, line, nextLineStartMs } = row;
            const isActive = index === activeIdx;
            const isAdjacent = activeIdx >= 0 && Math.abs(index - activeIdx) === 1;
            const translated = translatedLyrics?.[index];
            const romanized = romanizedLyrics?.[index];

            return (
              <MemoLyricVerseRow
                key={`${line.start_ms}-${index}`}
                line={line}
                nextLineStartMs={nextLineStartMs}
                lyricsOffsetMs={lyricsOffsetMs}
                isScrollAnchor={isActive}
                isActive={isActive}
                isAdjacent={isAdjacent}
                isCounter={isCounterSpeaker(line)}
                isBg={isBackgroundLine(line)}
                hasDuets={hasDuets}
                translated={translated}
                romanized={romanized}
                activeLineRef={activeLineRef}
                onSelectLine={handleSelectLine}
              />
            );
          })}
        </div>
      </div>
    </div>
  );
}

export function ImmersiveLyricsView() {
  const {
    language,
    reduceMotion,
    motionCovers,
    lyricsRomanize,
    lyricsTranslate,
    lyricsProviderOrder,
    lyricsOffsetMsRaw,
    lyrics,
    lyricsProviders,
    activeLyricsProviderId,
    translatedLyrics,
    romanizedLyrics,
    currentIndex,
    queue,
    ambientRgb,
    artPath,
    motionCoverPath,
    paused,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      reduceMotion: s.snapshot.config.reduce_motion,
      motionCovers: s.snapshot.config.motion_covers,
      lyricsRomanize: s.snapshot.config.lyrics_romanize,
      lyricsTranslate: s.snapshot.config.lyrics_translate,
      lyricsProviderOrder: s.snapshot.config.lyrics_provider_order,
      lyricsOffsetMsRaw: s.snapshot.lyrics_offset_ms,
      lyrics: s.snapshot.lyrics,
      lyricsProviders: s.snapshot.lyrics_providers,
      activeLyricsProviderId: s.snapshot.active_lyrics_provider_id,
      translatedLyrics: s.snapshot.translated_lyrics,
      romanizedLyrics: s.snapshot.romanized_lyrics,
      currentIndex: s.snapshot.current_index,
      queue: s.snapshot.queue,
      ambientRgb: s.snapshot.ambient_rgb,
      artPath: s.snapshot.art_path,
      motionCoverPath: s.snapshot.motion_cover_path,
      paused: s.snapshot.paused,
    })),
  );
  const tab = useSonataStore((s) => s.immersiveTab);
  const setTab = useSonataStore((s) => s.setImmersiveTab);
  const setImmersiveOpen = useSonataStore((s) => s.setImmersiveOpen);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);

  const rawLyricsOffsetMs = lyricsOffsetMsRaw ?? 0;
  const lyricsOffsetMs = Math.max(
    MIN_LYRIC_OFFSET_MS,
    Math.min(MAX_LYRIC_OFFSET_MS, Math.round(rawLyricsOffsetMs)),
  );
  const osFullscreenRef = useRef(false);
  const providerPopoverRef = useRef<HTMLDivElement | null>(null);
  const [providerMenuOpen, setProviderMenuOpen] = useState(false);

  useEffect(() => {
    if (!providerMenuOpen) return;
    const onPointerDown = (e: MouseEvent) => {
      if (
        providerPopoverRef.current &&
        e.target instanceof Node &&
        !providerPopoverRef.current.contains(e.target)
      ) {
        setProviderMenuOpen(false);
      }
    };
    window.addEventListener("mousedown", onPointerDown);
    return () => window.removeEventListener("mousedown", onPointerDown);
  }, [providerMenuOpen]);

  const t = getStrings(language);
  const activeLyricsProvider = (lyricsProviders ?? []).find(
    (p) => p.provider_id === activeLyricsProviderId,
  );

  const moveLyricsProviderPriority = (providerId: string, direction: -1 | 1) => {
    const baseOrder =
      lyricsProviderOrder && lyricsProviderOrder.length > 0
        ? [...lyricsProviderOrder]
        : (lyricsProviders ?? []).map((p) => p.provider_id);
    for (const p of lyricsProviders ?? []) {
      if (!baseOrder.includes(p.provider_id)) {
        baseOrder.push(p.provider_id);
      }
    }
    const idx = baseOrder.indexOf(providerId);
    const targetIdx = idx + direction;
    if (idx < 0 || targetIdx < 0 || targetIdx >= baseOrder.length) return;
    [baseOrder[idx], baseOrder[targetIdx]] = [baseOrder[targetIdx], baseOrder[idx]];
    void dispatch({ type: "SetLyricsProviderOrder", order: baseOrder });
  };

  const targetLangLabel = getLanguageLabel(language);
  const formattedOffset = formatLyricsOffset(lyricsOffsetMs, t.lyricsOffsetSecondsUnit);
  const syncedLyricsActive = tab === "lyrics" && lyrics.kind === "Synced";
  const currentTrack = currentIndex != null ? queue[currentIndex] : undefined;

  // Clean single-tone cover-extracted backdrop (Deezer 10-lyrics-fullscreen calm aesthetic, zero GPU blur)
  const [ar, ag, ab] = sanitizeAmbientBgRgb(ambientRgb);
  const toneR = Math.round(ar * 0.42 + 16);
  const toneG = Math.round(ag * 0.42 + 14);
  const toneB = Math.round(ab * 0.42 + 20);

  const lines = useMemo(
    () => (lyrics.kind === "Synced" ? lyrics.lines : []),
    [lyrics],
  );

  const closeFullscreen = async () => {
    if (osFullscreenRef.current) {
      osFullscreenRef.current = false;
      await windowToggleFullscreen(false).catch(() => {});
    }
    setImmersiveOpen(false);
  };

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const st = useSonataStore.getState();
      if (e.key === "Escape" && !st.activeModal && !st.snapshot.connect_pending_pair) {
        void closeFullscreen();
      } else if (e.key === "F11") {
        e.preventDefault();
        void windowToggleFullscreen()
          .then((next) => {
            osFullscreenRef.current = next;
          })
          .catch(() => {});
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  const showSidePanel = tab !== "cover";

  return (
    <div
      onDoubleClick={() => {
        void windowToggleFullscreen()
          .then((next) => {
            osFullscreenRef.current = next;
          })
          .catch(() => {});
      }}
      style={{
        background: `linear-gradient(160deg, rgb(${toneR}, ${toneG}, ${toneB}) 0%, rgb(${Math.max(14, Math.round(toneR * 0.62))}, ${Math.max(12, Math.round(toneG * 0.62))}, ${Math.max(18, Math.round(toneB * 0.62))}) 100%)`,
      }}
      className="absolute inset-0 z-35 flex flex-col overflow-hidden select-none"
    >
      {/* Minimal Top Chrome: Close X top-left (Deezer 10) + Sonata Lyrics Controls top-right */}
      <div
        className="relative z-20 flex h-16 shrink-0 items-center justify-between px-6"
        onDoubleClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => void closeFullscreen()}
            aria-label={t.exitFullscreen}
            className="flex size-9 items-center justify-center rounded-full bg-black/25 text-white/85 transition-colors hover:bg-black/45 hover:text-white"
          >
            <X className="size-4" />
          </button>

          <div className="flex items-center gap-0.5 rounded-full bg-black/25 p-1">
            <button
              type="button"
              onClick={() => setTab("cover")}
              title={t.cover}
              aria-label={t.coverMode}
              className={cn(
                "flex size-7 items-center justify-center rounded-full transition-colors",
                tab === "cover"
                  ? "bg-white/20 text-white"
                  : "text-white/60 hover:bg-white/10 hover:text-white",
              )}
            >
              <Disc3 className="size-3.5" />
            </button>
            <button
              type="button"
              onClick={() => setTab("lyrics")}
              title={t.lyrics}
              aria-label={t.lyricsMode}
              className={cn(
                "flex size-7 items-center justify-center rounded-full transition-colors",
                tab === "lyrics"
                  ? "bg-white/20 text-white"
                  : "text-white/60 hover:bg-white/10 hover:text-white",
              )}
            >
              <MessageSquareQuote className="size-3.5" />
            </button>
            <button
              type="button"
              onClick={() => setTab("queue")}
              title={t.playingNext}
              aria-label={t.queueMode}
              className={cn(
                "flex size-7 items-center justify-center rounded-full transition-colors",
                tab === "queue"
                  ? "bg-white/20 text-white"
                  : "text-white/60 hover:bg-white/10 hover:text-white",
              )}
            >
              <ListMusic className="size-3.5" />
            </button>
          </div>
        </div>

        <div className="flex items-center gap-2">
          {tab === "lyrics" && (lyricsProviders?.length ?? 0) > 0 && (
            <div ref={providerPopoverRef} className="relative">
              <button
                type="button"
                data-testid="lyrics-provider-trigger"
                onClick={() => setProviderMenuOpen((prev) => !prev)}
                aria-expanded={providerMenuOpen}
                aria-label={t.lyricsSource}
                className="flex h-9 items-center gap-1.5 rounded-full bg-black/30 px-3.5 text-xs font-semibold text-white/90 transition-colors hover:bg-black/50 hover:text-white"
              >
                <Layers className="size-3.5 text-white/75" />
                <span className="max-w-[120px] truncate">
                  {activeLyricsProvider?.provider_name || t.lyricsSource}
                </span>
              </button>
              {providerMenuOpen && (
                <div
                  data-testid="lyrics-provider-popover"
                  className="absolute right-0 mt-2 w-72 max-w-[calc(100vw-2rem)] rounded-2xl border border-white/15 bg-[#18161d] p-3 shadow-2xl space-y-2"
                >
                  <div className="flex items-center justify-between">
                    <span className="text-xs font-semibold text-white">{t.lyricsSource}</span>
                    <span className="text-[10px] text-white/50">{lyricsProviders.length}</span>
                  </div>
                  <p className="text-[11px] leading-snug text-white/60">
                    {t.lyricsSourcePriorityHint}
                  </p>
                  <div className="space-y-1 max-h-60 overflow-y-auto sonata-scroll">
                    {lyricsProviders.map((prov, idx) => {
                      const isSelected = prov.provider_id === activeLyricsProviderId;
                      const syncLabel =
                        prov.sync_kind === "word_synced"
                          ? t.lyricsSyncWord
                          : prov.sync_kind === "line_synced"
                            ? t.lyricsSyncLine
                            : t.lyricsSyncPlain;
                      return (
                        <div
                          key={prov.provider_id}
                          className={cn(
                            "flex items-center justify-between gap-2 rounded-xl border px-2.5 py-1.5 text-xs transition-colors",
                            isSelected
                              ? "border-[var(--md-primary)]/60 bg-white/12 text-white"
                              : "border-white/10 bg-white/[0.04] text-white/80 hover:bg-white/10",
                          )}
                        >
                          <button
                            type="button"
                            onClick={() => {
                              void dispatch({
                                type: "SelectLyricsProvider",
                                provider_id: prov.provider_id,
                              });
                              setProviderMenuOpen(false);
                            }}
                            className="flex min-w-0 flex-1 items-center gap-2 text-left"
                          >
                            <span className="truncate font-medium">{prov.provider_name}</span>
                            <span className="shrink-0 rounded-full bg-white/10 px-1.5 py-0.5 text-[10px] text-white/75">
                              {syncLabel}
                            </span>
                          </button>
                          <div className="flex items-center gap-0.5 shrink-0">
                            <button
                              type="button"
                              disabled={idx === 0}
                              aria-label={`${t.movePriorityUp} ${prov.provider_name}`}
                              onClick={() => moveLyricsProviderPriority(prov.provider_id, -1)}
                              className="flex size-6 items-center justify-center rounded-md text-white/65 hover:bg-white/10 hover:text-white disabled:opacity-30"
                            >
                              <ChevronUp className="size-3.5" />
                            </button>
                            <button
                              type="button"
                              disabled={idx + 1 >= lyricsProviders.length}
                              aria-label={`${t.movePriorityDown} ${prov.provider_name}`}
                              onClick={() => moveLyricsProviderPriority(prov.provider_id, 1)}
                              className="flex size-6 items-center justify-center rounded-md text-white/65 hover:bg-white/10 hover:text-white disabled:opacity-30"
                            >
                              <ChevronDown className="size-3.5" />
                            </button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}
            </div>
          )}

          {syncedLyricsActive && (
            <div
              role="group"
              aria-label={t.lyricsSyncOffset}
              data-testid="lyrics-offset-pill"
              className="flex items-center gap-0.5 rounded-full bg-black/30 p-1"
            >
              <button
                type="button"
                disabled={lyricsOffsetMs <= MIN_LYRIC_OFFSET_MS}
                onClick={() =>
                  void dispatch({
                    type: "StepLyricsOffset",
                    delta_ms: -LYRIC_OFFSET_STEP_MS,
                  })
                }
                title={t.lyricsOffsetEarlier}
                aria-label={t.lyricsOffsetEarlier}
                className="flex h-7 items-center justify-center rounded-full px-2 text-xs font-medium tabular-nums text-white/80 transition-colors hover:bg-white/12 hover:text-white disabled:pointer-events-none disabled:opacity-35"
              >
                {t.lyricsOffsetMinusLabel}
              </button>
              <button
                type="button"
                onClick={() => void dispatch({ type: "SetLyricsOffset", offset_ms: 0 })}
                title={t.lyricsOffsetReset}
                aria-label={`${t.lyricsOffsetReset}: ${formattedOffset}`}
                className={cn(
                  "flex h-7 min-w-[3.25rem] items-center justify-center rounded-full px-2 text-xs font-semibold tabular-nums transition-colors hover:bg-white/12",
                  lyricsOffsetMs !== 0
                    ? "bg-white/18 text-white"
                    : "text-white/80 hover:text-white",
                )}
              >
                {formattedOffset}
              </button>
              <button
                type="button"
                disabled={lyricsOffsetMs >= MAX_LYRIC_OFFSET_MS}
                onClick={() =>
                  void dispatch({
                    type: "StepLyricsOffset",
                    delta_ms: LYRIC_OFFSET_STEP_MS,
                  })
                }
                title={t.lyricsOffsetLater}
                aria-label={t.lyricsOffsetLater}
                className="flex h-7 items-center justify-center rounded-full px-2 text-xs font-medium tabular-nums text-white/80 transition-colors hover:bg-white/12 hover:text-white disabled:pointer-events-none disabled:opacity-35"
              >
                {t.lyricsOffsetPlusLabel}
              </button>
            </div>
          )}

          <div className="flex items-center gap-0.5 rounded-full bg-black/30 p-1">
            <button
              type="button"
              onClick={() => void dispatch({ type: "ToggleLyricsRomanize" })}
              title={t.romanize}
              aria-label={t.romanize}
              aria-pressed={lyricsRomanize}
              className={cn(
                "flex size-7 items-center justify-center rounded-full transition-colors",
                lyricsRomanize
                  ? "bg-white/22 text-white"
                  : "text-white/60 hover:bg-white/10 hover:text-white",
              )}
            >
              <Globe className="size-3.5" />
            </button>
            <button
              type="button"
              onClick={() => void dispatch({ type: "ToggleLyricsTranslate" })}
              title={`${t.translate} (${targetLangLabel})`}
              aria-label={`${t.translate} (${targetLangLabel})`}
              aria-pressed={lyricsTranslate}
              className={cn(
                "flex size-7 items-center justify-center rounded-full transition-colors",
                lyricsTranslate
                  ? "bg-white/22 text-white"
                  : "text-white/60 hover:bg-white/10 hover:text-white",
              )}
            >
              <Languages className="size-3.5" />
            </button>
          </div>

          <button
            type="button"
            onClick={() => setModal({ type: "audioPipeline" })}
            title={t.statsForNerds}
            aria-label={t.statsForNerds}
            className="flex size-9 items-center justify-center rounded-full bg-black/30 text-white/80 transition-colors hover:bg-black/50 hover:text-white"
          >
            <Activity className="size-4" />
          </button>
        </div>
      </div>

      {/* Main Deezer-10 40%/60% Stage — pure artwork left, silky lyrics right */}
      <div
        className="relative z-10 flex min-h-0 flex-1 flex-col items-center justify-center gap-6 overflow-hidden px-6 pb-6 md:flex-row md:gap-10 md:px-12"
        onDoubleClick={(e) => e.stopPropagation()}
      >
        {/* Left 40%: Floating square cover art (clean, zero redundant transport since PlayerDock is persistent below) */}
        <div
          className={cn(
            "flex min-w-0 flex-col items-center justify-center",
            showSidePanel ? "w-full md:w-[40%]" : "w-full max-w-[520px]",
          )}
        >
          <ArtworkImage
            src={artPath || currentTrack?.thumbnail_url}
            motionSrc={motionCovers && !reduceMotion ? motionCoverPath : null}
            motionPaused={paused}
            alt={currentTrack?.title || "Sonata"}
            className={cn(
              "shrink-0 shadow-2xl",
              showSidePanel
                ? "size-[clamp(200px,min(46vh,30vw),360px)]"
                : "size-[clamp(240px,min(56vh,42vw),460px)]",
            )}
            rounded="rounded-2xl"
          />
          {!showSidePanel && currentTrack && (
            <div className="mt-5 max-w-[420px] text-center">
              <h1 className="truncate text-2xl font-extrabold text-white">
                {currentTrack.title}
              </h1>
              <button
                type="button"
                onClick={() => {
                  void closeFullscreen();
                  void dispatch({ type: "OpenArtistByName", name: currentTrack.artist });
                }}
                className="mt-1 truncate text-sm font-medium text-white/70 hover:text-white"
              >
                {currentTrack.artist}
              </button>
            </div>
          )}
        </div>

        {/* Right 60%: Silky-Smooth Lyrics / Animated Loading / Queue */}
        {showSidePanel && (
          <div className="flex h-full min-h-0 w-full flex-1 flex-col md:w-[60%]">
            {tab === "lyrics" ? (
              lyrics.kind === "Synced" ? (
                <ImmersiveSyncedLyricsPanel
                  lines={lines}
                  lyricsOffsetMs={lyricsOffsetMs}
                  translatedLyrics={translatedLyrics}
                  romanizedLyrics={romanizedLyrics}
                  reduceMotion={reduceMotion}
                  trackId={currentTrack?.id}
                  syncLyricsLabel={t.syncLyrics}
                  onSeek={(secs) => {
                    void dispatch({ type: "SeekAbsolute", secs });
                  }}
                />
              ) : lyrics.kind === "Loading" ? (
                <AnimatedLyricsLoading label={t.loadingLyrics} />
              ) : lyrics.kind === "Plain" ? (
                <div className="no-scrollbar h-full overflow-y-auto px-4 sm:px-8">
                  <div className="mx-auto max-w-[620px] space-y-5 py-14 text-center">
                    {lyrics.text.split("\n").map((line, idx) => {
                      const translated = translatedLyrics?.[idx];
                      const romanized = romanizedLyrics?.[idx];
                      if (!line.trim()) {
                        return <div key={`plain-spacer-${idx}`} className="h-3" />;
                      }
                      return (
                        <div key={`plain-${idx}`} className="space-y-1">
                          <p className="text-2xl font-bold leading-snug text-white/90">{line}</p>
                          {romanized && <p className="text-sm text-white/50">{romanized}</p>}
                          {translated && (
                            <p className="text-base font-medium text-white/70">{translated}</p>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ) : (
                <div className="flex h-full items-center justify-center text-lg font-medium text-white/55">
                  {t.noLyrics}
                </div>
              )
            ) : (
              <div className="no-scrollbar h-full overflow-y-auto px-2 py-4 sm:px-4">
                <div className="mb-3 text-xs font-semibold uppercase tracking-wider text-white/60">
                  {t.playingNext}
                </div>
                {queue.length === 0 ? (
                  <p className="py-10 text-sm text-white/50">{t.emptyQueue}</p>
                ) : (
                  <div className="flex flex-col gap-1">
                    {queue.map((track, qIdx) => {
                      const isCur = qIdx === currentIndex;
                      const isUpcoming = currentIndex == null || qIdx > currentIndex;
                      const canMoveUp =
                        isUpcoming && (currentIndex == null ? qIdx > 0 : qIdx > currentIndex + 1);
                      const canMoveDown = isUpcoming && qIdx + 1 < queue.length;
                      const playRow = () =>
                        void dispatch({ type: "PlayQueueIndex", index: qIdx });
                      return (
                        <TrackContextMenu
                          key={`${track.id}-${qIdx}`}
                          track={track}
                          onPlay={playRow}
                          canMoveUp={canMoveUp}
                          canMoveDown={canMoveDown}
                          onMoveUp={() =>
                            void dispatch({ type: "MoveQueueItem", from: qIdx, to: qIdx - 1 })
                          }
                          onMoveDown={() =>
                            void dispatch({ type: "MoveQueueItem", from: qIdx, to: qIdx + 1 })
                          }
                          onRemoveFromQueue={
                            isUpcoming
                              ? () => void dispatch({ type: "RemoveFromQueue", index: qIdx })
                              : undefined
                          }
                        >
                          <button
                            type="button"
                            onClick={playRow}
                            className={cn(
                              "flex min-w-0 items-center gap-3 rounded-xl px-3 py-2 text-left transition-colors",
                              isCur ? "bg-white/14" : "hover:bg-white/8",
                            )}
                          >
                            <span
                              className={cn(
                                "w-5 shrink-0 text-center text-xs tabular-nums",
                                isCur ? "text-white font-bold" : "text-white/45",
                              )}
                            >
                              {qIdx + 1}
                            </span>
                            <ArtworkImage
                              src={track.thumbnail_url}
                              alt={track.title}
                              className="size-9 shrink-0"
                              rounded="rounded-md"
                            />
                            <div className="min-w-0 flex-1">
                              <div
                                className={cn(
                                  "truncate text-sm font-semibold",
                                  isCur ? "text-white" : "text-white/90",
                                )}
                              >
                                {track.title}
                              </div>
                              <div className="truncate text-xs text-white/60">{track.artist}</div>
                            </div>
                            <span className="shrink-0 text-xs text-white/50 tabular-nums">
                              {formatDuration(track.duration_secs)}
                            </span>
                          </button>
                        </TrackContextMenu>
                      );
                    })}
                  </div>
                )}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}
