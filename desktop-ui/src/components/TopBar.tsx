import {
  Activity,
  ChevronLeft,
  ChevronRight,
  ListMusic,
  MessageSquareQuote,
  MoreHorizontal,
  PanelLeft,
  PictureInPicture2,
  Plus,
  RefreshCw,
  Search,
  Settings,
  X,
} from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { WindowControls } from "@/components/WindowControls";
import { getStrings } from "@/i18n";
import { formatBitPerfectStateLabel, resolveBitPerfectState } from "@/lib/audioPipeline";
import { createDebouncedCallback } from "@/lib/timing";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

interface TopBarProps {
  heroOverlay?: boolean;
  isCompactQueue?: boolean;
}

export function TopBar({ heroOverlay = false, isCompactQueue = false }: TopBarProps) {
  const language = useSonataStore((s) => s.snapshot.config.language);
  const activeNavKind = useSonataStore((s) => s.snapshot.active_nav.kind);
  const queueLen = useSonataStore((s) => s.snapshot.queue.length);
  const currentTrack = useSonataStore((s) =>
    s.snapshot.current_index != null ? s.snapshot.queue[s.snapshot.current_index] : undefined,
  );
  const audioPipeline = useSonataStore((s) => s.snapshot.audio_pipeline);
  const bitTransparentDsp = useSonataStore((s) => s.snapshot.bit_transparent_dsp);
  const showWindowControls = useSonataStore((s) => s.showWindowControls);
  const platform = useSonataStore((s) => s.platform);
  const queueOpen = useSonataStore((s) => s.queueOpen);
  const sidebarOpen = useSonataStore((s) => s.sidebarOpen);
  const immersiveOpen = useSonataStore((s) => s.immersiveOpen);
  const canGoBack = useSonataStore((s) => s.navBack.length > 0);
  const canGoForward = useSonataStore((s) => s.navForward.length > 0);
  const goBack = useSonataStore((s) => s.goBack);
  const goForward = useSonataStore((s) => s.goForward);
  const toggleSidebar = useSonataStore((s) => s.toggleSidebar);
  const toggleQueue = useSonataStore((s) => s.toggleQueue);
  const miniMode = useSonataStore((s) => s.miniMode);
  const toggleMiniMode = useSonataStore((s) => s.toggleMiniMode);
  const setImmersiveOpen = useSonataStore((s) => s.setImmersiveOpen);
  const setModal = useSonataStore((s) => s.setModal);
  const navigate = useSonataStore((s) => s.navigate);
  const dispatch = useSonataStore((s) => s.dispatch);

  const [searchDraft, setSearchDraft] = useState("");
  const debouncedSuggest = useMemo(
    () =>
      createDebouncedCallback((q: string) => {
        void dispatch({ type: "FetchSearchSuggestions", query: q });
      }, 200),
    [dispatch],
  );
  useEffect(() => () => debouncedSuggest.cancel(), [debouncedSuggest]);

  const t = getStrings(language);
  const hasQueue = queueLen > 0;
  const shortcutHint = platform === "macos" ? "⌘K" : "Ctrl+K";
  const bpState = resolveBitPerfectState(audioPipeline, bitTransparentDsp);
  const bpLabel = formatBitPerfectStateLabel(bpState, t);

  const submitSearch = (e: React.FormEvent) => {
    e.preventDefault();
    const q = searchDraft.trim();
    debouncedSuggest.cancel();
    if (!q) {
      void navigate({ kind: "Search" });
      return;
    }
    void dispatch({ type: "Search", query: q });
    void navigate({ kind: "Search" });
  };

  const pillBtn = cn(
    "matte-btn flex size-9 items-center justify-center rounded-full transition-colors",
    "disabled:pointer-events-none disabled:opacity-30",
    "text-[var(--md-on-surface-variant)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]",
  );

  const bpChipClass =
    bpState === "active"
      ? "bg-[var(--md-success-container)] text-[var(--md-on-success-container)]"
      : bpState === "rate_matched_shared"
        ? "bg-[var(--md-primary-container)] text-[var(--md-on-primary-container)]"
        : bpState === "resampled" || bpState === "unsupported_by_device_or_os"
          ? "bg-[var(--md-warning-container)] text-[var(--md-warning)]"
          : "bg-[var(--md-surface-container-high)] text-[var(--md-on-surface-variant)]";

  return (
    <header
      className={cn(
        "relative z-20 flex h-[68px] shrink-0 min-w-0 items-center justify-between gap-3 border-b border-[var(--border-hairline)] bg-[var(--md-surface)] px-5 select-none",
        heroOverlay && "border-b-transparent",
      )}
      data-tauri-drag-region
    >
      {/* Left: Nav arrows, Sidebar toggle + Deezer-inspired embedded Search input */}
      <div className="flex min-w-0 flex-1 items-center gap-2.5" data-no-drag>
        <button
          type="button"
          onClick={toggleSidebar}
          aria-label={t.toggleSidebar}
          className={cn(
            pillBtn,
            sidebarOpen && "text-[var(--md-primary)]",
          )}
        >
          <PanelLeft className="size-4" />
        </button>

        <div className="flex items-center gap-0.5">
          <button
            type="button"
            onClick={() => void goBack()}
            disabled={!canGoBack}
            aria-label={t.back}
            title={`${t.back} (Alt+←)`}
            className={pillBtn}
          >
            <ChevronLeft className="size-4" />
          </button>
          <button
            type="button"
            onClick={() => void goForward()}
            disabled={!canGoForward}
            aria-label={t.forward}
            title={`${t.forward} (Alt+→)`}
            className={pillBtn}
          >
            <ChevronRight className="size-4" />
          </button>
        </div>

        {/* Clean 360px rounded-xl Search Input (matching Deezer 01-07 TopBar) */}
        <form onSubmit={submitSearch} className="relative ml-1 min-w-0 flex-1 max-w-[380px]">
          <Search className="pointer-events-none absolute left-3.5 top-1/2 size-4 -translate-y-1/2 text-[var(--md-outline)]" />
          <input
            type="text"
            value={searchDraft}
            onChange={(e) => {
              const next = e.target.value;
              setSearchDraft(next);
              if (next.trim().length > 1) {
                debouncedSuggest.call(next);
              } else {
                debouncedSuggest.cancel();
              }
            }}
            onFocus={() => {
              if (activeNavKind !== "Search") {
                void navigate({ kind: "Search" });
              }
            }}
            placeholder={t.search}
            className="h-10 w-full rounded-xl bg-[var(--md-surface-container-high)] pl-10 pr-16 text-[13px] font-medium text-[var(--md-on-surface)] placeholder:text-[var(--md-outline)] transition-colors focus:bg-[var(--md-surface-container-highest)] focus:outline-none focus:ring-1 focus:ring-[var(--md-primary)]"
          />
          {searchDraft ? (
            <button
              type="button"
              onClick={() => {
                setSearchDraft("");
                debouncedSuggest.cancel();
              }}
              aria-label={t.closeDialog}
              className="absolute right-2.5 top-1/2 flex size-6 -translate-y-1/2 items-center justify-center rounded-full text-[var(--md-outline)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
            >
              <X className="size-3.5" />
            </button>
          ) : (
            <button
              type="button"
              onClick={() => setModal({ type: "commandPalette" })}
              aria-label={t.cmdPaletteTitle}
              title={`${t.cmdPaletteTitle} (${shortcutHint})`}
              className="absolute right-2.5 top-1/2 hidden -translate-y-1/2 rounded-md border border-[var(--border-hairline)] bg-[var(--md-surface-container)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--md-outline)] hover:text-[var(--md-on-surface)] @md:inline-block"
            >
              {shortcutHint}
            </button>
          )}
        </form>
      </div>

      {/* Right: Calm utility cluster + Bit-Perfect DAC badge + WindowControls */}
      <div className="flex shrink-0 items-center gap-1" data-no-drag>
        <button
          type="button"
          onClick={() => setModal({ type: "audioPipeline" })}
          data-testid="topbar-bitperfect-pill"
          title={`${t.bitPerfectMode} — ${t.statsForNerds}`}
          className={cn(
            "matte-btn mr-1 hidden h-8 max-w-[168px] items-center gap-1.5 rounded-full px-3 text-xs font-semibold transition-colors @md:inline-flex",
            bpChipClass,
          )}
        >
          <Activity className="size-3.5 shrink-0" />
          <span className="truncate">{bpLabel}</span>
        </button>

        <button
          type="button"
          onClick={() =>
            currentTrack
              ? setModal({ type: "addToPlaylist", track: currentTrack })
              : setModal({ type: "createPlaylist", kind: "personal" })
          }
          aria-label={t.quickAdd}
          className={pillBtn}
        >
          <Plus className="size-4" />
        </button>

        <button
          type="button"
          onClick={() => setImmersiveOpen(!immersiveOpen)}
          aria-label={t.lyrics}
          className={cn(pillBtn, immersiveOpen && "text-[var(--md-primary)]")}
        >
          <MessageSquareQuote className="size-4" />
        </button>

        <button
          type="button"
          onClick={toggleQueue}
          aria-label={t.toggleQueue}
          className={cn(pillBtn, "relative", queueOpen && "text-[var(--md-primary)]")}
        >
          <ListMusic className="size-4" />
          {hasQueue && (
            <span className="absolute right-1.5 top-1.5 size-1.5 rounded-full bg-[var(--md-primary)]" />
          )}
        </button>

        <button
          type="button"
          onClick={() => void toggleMiniMode()}
          aria-label={t.miniPlayer}
          title={`${t.miniPlayer} (Shift+M)`}
          className={cn(pillBtn, miniMode && "text-[var(--md-primary)]")}
        >
          <PictureInPicture2 className="size-4" />
        </button>

        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <button type="button" aria-label={t.menu} className={pillBtn}>
              <MoreHorizontal className="size-4" />
            </button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem onSelect={() => void dispatch({ type: "RefreshHome" })}>
              <RefreshCw className="size-3.5" />
              {t.refreshHome}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => void dispatch({ type: "StartQuickRadio" })}>
              {t.startQuickRadio}
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            <DropdownMenuItem onSelect={() => setModal({ type: "audioPipeline" })}>
              <Activity className="size-3.5" />
              {t.audioPipelineTitle}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => setModal({ type: "sleepTimer" })}>
              {t.sleepTimer}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => void navigate({ kind: "Settings" })}>
              <Settings className="size-3.5" />
              {t.settings}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>

        {showWindowControls && (!queueOpen || isCompactQueue) && (
          <>
            <div className="mx-1 h-4 w-px bg-[var(--border-hairline)]" />
            <WindowControls />
          </>
        )}
      </div>
    </header>
  );
}
