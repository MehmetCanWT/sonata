import { memo, useDeferredValue, useEffect, useRef, useState } from "react";
import { CommandPalette } from "@/components/CommandPalette";
import { MiniPlayerView } from "@/components/MiniPlayerView";
import { Modals } from "@/components/Modals";
import { PlayerDock } from "@/components/PlayerDock";
import { QueuePanel } from "@/components/QueuePanel";
import { Sidebar } from "@/components/Sidebar";
import { TopBar } from "@/components/TopBar";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { WindowControls } from "@/components/WindowControls";
import { getStrings } from "@/i18n";
import { useSonataStore } from "@/store/useSonataStore";
import { AlbumView } from "@/views/AlbumView";
import { ArtistView } from "@/views/ArtistView";
import { ExploreView } from "@/views/ExploreView";
import { HistoryView } from "@/views/HistoryView";
import { HomeView } from "@/views/HomeView";
import { ImmersiveLyricsView } from "@/views/ImmersiveLyricsView";
import { LibraryView } from "@/views/LibraryView";
import { RadioView } from "@/views/RadioView";
import { SearchView } from "@/views/SearchView";
import { SettingsView } from "@/views/SettingsView";
import { StatsView } from "@/views/StatsView";

function useLayoutBreakpoints(): { isCompactSidebar: boolean; isCompactQueue: boolean } {
  const read = () => {
    const w = typeof window !== "undefined" ? window.innerWidth : 1280;
    return { isCompactSidebar: w < 860, isCompactQueue: w < 1180 };
  };
  const [bp, setBp] = useState(read);
  useEffect(() => {
    let rafId = 0;
    const onResize = () => {
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        const next = read();
        setBp((prev) =>
          prev.isCompactSidebar === next.isCompactSidebar &&
          prev.isCompactQueue === next.isCompactQueue
            ? prev
            : next,
        );
      });
    };
    window.addEventListener("resize", onResize, { passive: true });
    return () => {
      window.removeEventListener("resize", onResize);
      if (rafId) cancelAnimationFrame(rafId);
    };
  }, []);
  return bp;
}

const CenterContent = memo(function CenterContent() {
  const nav = useDeferredValue(useSonataStore((s) => s.snapshot.active_nav));
  switch (nav.kind) {
    case "Home":
      return <HomeView />;
    case "Explore":
      return <ExploreView mode="explore" />;
    case "MoodCategory":
      return <ExploreView mode="moodCategory" />;
    case "ShelfDetail":
      return <ExploreView mode="shelfDetail" />;
    case "Radio":
      return <RadioView />;
    case "Library":
      return <LibraryView />;
    case "History":
      return <HistoryView />;
    case "Stats":
      return <StatsView />;
    case "Search":
      return <SearchView />;
    case "Album":
      return <AlbumView mode="album" />;
    case "Playlist":
      return <AlbumView mode="playlist" />;
    case "Artist":
      return <ArtistView />;
    case "Settings":
      return <SettingsView />;
    case "Queue":
      return <HomeView />;
  }
});

export function App() {
  const init = useSonataStore((s) => s.init);
  const sidebarOpen = useSonataStore((s) => s.sidebarOpen);
  const setSidebarOpen = useSonataStore((s) => s.setSidebarOpen);
  const queueOpen = useSonataStore((s) => s.queueOpen);
  const toggleQueue = useSonataStore((s) => s.toggleQueue);
  const miniMode = useSonataStore((s) => s.miniMode);
  const toggleMiniMode = useSonataStore((s) => s.toggleMiniMode);
  const immersiveOpen = useSonataStore((s) => s.immersiveOpen);
  const showWindowControls = useSonataStore((s) => s.showWindowControls);
  const statusLine = useSonataStore((s) => s.snapshot.status_line);
  const language = useSonataStore((s) => s.snapshot.config.language);
  const pendingPair = useSonataStore((s) => s.snapshot.connect_pending_pair);
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);
  const navigate = useSonataStore((s) => s.navigate);
  const goBack = useSonataStore((s) => s.goBack);
  const goForward = useSonataStore((s) => s.goForward);
  const setImmersiveOpen = useSonataStore((s) => s.setImmersiveOpen);

  const [toastText, setToastText] = useState<string | null>(null);
  const lastStatusRef = useRef(statusLine);

  useEffect(() => {
    const trimmed = statusLine.trim();
    if (!trimmed || trimmed === lastStatusRef.current) {
      lastStatusRef.current = statusLine;
      return;
    }
    lastStatusRef.current = statusLine;
    setToastText(trimmed);
    const timer = window.setTimeout(() => {
      setToastText((curr) => (curr === trimmed ? null : curr));
    }, 3600);
    return () => window.clearTimeout(timer);
  }, [statusLine]);

  useEffect(() => {
    const onContextMenu = (e: MouseEvent) => {
      if (e.defaultPrevented) return;
      const target = e.target instanceof Element ? e.target : null;
      const isEditable =
        (e.target instanceof HTMLElement && e.target.isContentEditable) ||
        Boolean(target?.closest('input, textarea, [contenteditable="true"]'));
      const hasSelection = Boolean(window.getSelection?.()?.toString().trim());
      if (!isEditable && !hasSelection) {
        e.preventDefault();
      }
    };
    window.addEventListener("contextmenu", onContextMenu);
    return () => window.removeEventListener("contextmenu", onContextMenu);
  }, []);

  const { isCompactSidebar, isCompactQueue } = useLayoutBreakpoints();
  const prevCompactSidebarRef = useRef(isCompactSidebar);

  useEffect(() => {
    const prev = prevCompactSidebarRef.current;
    prevCompactSidebarRef.current = isCompactSidebar;
    if (!prev && isCompactSidebar) {
      setSidebarOpen(false);
    } else if (prev && !isCompactSidebar) {
      setSidebarOpen(true);
    }
  }, [isCompactSidebar, setSidebarOpen]);

  useEffect(() => {
    let cleanup: (() => void) | undefined;
    let active = true;
    void init()
      .then((fn) => {
        if (active) {
          cleanup = fn;
        } else {
          fn();
        }
      })
      .catch((err) => {
        console.error("store init failed", err);
      });
    return () => {
      active = false;
      cleanup?.();
    };
  }, [init]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target instanceof Element ? e.target : null;
      const isEditable = e.target instanceof HTMLElement && e.target.isContentEditable;
      const inInput = Boolean(
        isEditable ||
          (target &&
            (target.tagName === "INPUT" ||
              target.tagName === "TEXTAREA" ||
              target.tagName === "SELECT" ||
              target.closest('[role="combobox"], [role="listbox"], [role="menu"]'))),
      );

      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        const state = useSonataStore.getState();
        state.setModal(
          state.activeModal?.type === "commandPalette" ? null : { type: "commandPalette" },
        );
        return;
      }
      if (e.altKey && e.key === "ArrowLeft") {
        e.preventDefault();
        void goBack();
        return;
      }
      if (e.altKey && e.key === "ArrowRight") {
        e.preventDefault();
        void goForward();
        return;
      }
      if (inInput) return;

      const hasModifier = e.ctrlKey || e.metaKey || e.altKey;
      const inInteractive = Boolean(
        target?.closest(
          'button, a[href], [role="button"], [role="switch"], [role="menuitem"], [role="tab"], [role="checkbox"], [role="slider"]',
        ),
      );
      const inSlider = Boolean(target?.closest('[role="slider"]'));

      if (e.code === "Space" && !hasModifier && !inInteractive) {
        e.preventDefault();
        void dispatch({ type: "TogglePause" });
      } else if (e.key === "ArrowRight" && e.shiftKey && !hasModifier && !inSlider) {
        e.preventDefault();
        void dispatch({ type: "NextTrack" });
      } else if (e.key === "ArrowLeft" && e.shiftKey && !hasModifier && !inSlider) {
        e.preventDefault();
        void dispatch({ type: "PrevTrack" });
      } else if (e.key === "ArrowRight" && !hasModifier && !inSlider) {
        void dispatch({ type: "SeekRelative", secs: 5 });
      } else if (e.key === "ArrowLeft" && !hasModifier && !inSlider) {
        void dispatch({ type: "SeekRelative", secs: -5 });
      } else if (e.key.toLowerCase() === "m" && e.shiftKey && !hasModifier) {
        e.preventDefault();
        void toggleMiniMode();
      } else if (e.key.toLowerCase() === "m" && !e.shiftKey && !hasModifier) {
        void dispatch({ type: "ToggleMute" });
      } else if (e.key.toLowerCase() === "q" && !hasModifier) {
        toggleQueue();
      } else if (e.key.toLowerCase() === "l" && !hasModifier) {
        setImmersiveOpen(!useSonataStore.getState().immersiveOpen);
      }
    };
    const onMouseUp = (e: MouseEvent) => {
      if (e.button === 3) {
        e.preventDefault();
        void goBack();
      } else if (e.button === 4) {
        e.preventDefault();
        void goForward();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    window.addEventListener("mouseup", onMouseUp);
    return () => {
      window.removeEventListener("keydown", onKeyDown);
      window.removeEventListener("mouseup", onMouseUp);
    };
  }, [dispatch, goBack, goForward, navigate, setImmersiveOpen, toggleMiniMode, toggleQueue]);

  const connectPairDialog = pendingPair ? (
    <Dialog
      open={true}
      onOpenChange={(open) => {
        if (!open) {
          void dispatch({ type: "RejectConnectPair", request_id: pendingPair.request_id });
        }
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t.connectPairRequestTitle}</DialogTitle>
          <DialogDescription>
            <span className="font-semibold text-[var(--md-on-surface)]">
              {pendingPair.device_name}
            </span>{" "}
            {t.connectPairRequestDesc}
          </DialogDescription>
        </DialogHeader>
        <div className="mb-5 rounded-[18px] bg-[var(--md-surface-container)] px-4 py-3 text-xs text-[var(--md-on-surface-variant)]">
          <div className="font-semibold text-[var(--md-on-surface)]">{pendingPair.device_name}</div>
          <div className="mt-0.5 font-mono text-[11px] text-[var(--md-outline)]">
            {pendingPair.device_id}
          </div>
        </div>
        <div className="flex justify-end gap-2">
          <Button
            type="button"
            variant="tonal"
            onClick={() =>
              void dispatch({ type: "RejectConnectPair", request_id: pendingPair.request_id })
            }
          >
            {t.reject}
          </Button>
          <Button
            type="button"
            variant="default"
            onClick={() =>
              void dispatch({
                type: "ApproveConnectPair",
                request_id: pendingPair.request_id,
              })
            }
          >
            {t.approve}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  ) : null;

  if (miniMode) {
    return (
      <>
        <MiniPlayerView />
        <Modals />
        <CommandPalette />
        {connectPairDialog}
      </>
    );
  }

  return (
    <div className="m3-surface-canvas relative flex h-screen w-screen flex-col overflow-hidden bg-[var(--md-surface)]">
      {/* Upper workspace: flush tonal Sidebar + flat Main Viewport + overlays stopping above persistent 80px PlayerDock */}
      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        {showWindowControls && (queueOpen || immersiveOpen) && (
          <div className="absolute right-4 top-3 z-40">
            <WindowControls />
          </div>
        )}

        {sidebarOpen && !isCompactSidebar && <Sidebar />}
        {sidebarOpen && isCompactSidebar && (
          <>
            <button
              type="button"
              aria-label={t.closeSidebar}
              onClick={() => setSidebarOpen(false)}
              className="fixed inset-0 z-25 bg-black/65"
            />
            <div className="fixed inset-y-0 left-0 z-30 h-[calc(100vh-80px)] overflow-hidden shadow-2xl">
              <Sidebar />
            </div>
          </>
        )}

        {/* Main Surface — flat tonal canvas, zero box-in-box border clutter */}
        <main className="isolate @container relative flex min-w-0 flex-1 flex-col overflow-hidden bg-[var(--md-surface)]">
          <TopBar heroOverlay={false} isCompactQueue={isCompactQueue} />
          <div className="min-h-0 min-w-0 flex-1 overflow-hidden">
            <CenterContent />
          </div>
        </main>

        {/* Full-viewport Queue Overlay stopping cleanly above the persistent 80px PlayerDock */}
        {queueOpen && !immersiveOpen && (
          <div className="absolute inset-0 z-30 flex overflow-hidden bg-[var(--md-surface)]">
            <QueuePanel />
          </div>
        )}

        {/* Full-viewport Synced Lyrics Overlay stopping cleanly above the persistent 80px PlayerDock */}
        {immersiveOpen && <ImmersiveLyricsView />}
      </div>

      {/* Centered floating status toast aligned over the persistent 80px PlayerDock */}
      {toastText && (
        <div className="pointer-events-none fixed inset-x-4 bottom-[92px] z-50 flex justify-center">
          <button
            type="button"
            role="status"
            onClick={() => setToastText(null)}
            className="pointer-events-auto max-w-[min(460px,calc(100%-2rem))] truncate rounded-full border border-[var(--border-strong)] bg-[var(--md-surface-container-highest)] px-4 py-1.5 text-xs font-medium text-[var(--md-on-surface)] shadow-lg"
          >
            {toastText}
          </button>
        </div>
      )}

      {/* Persistent full-width 80px Bottom Player Bar across Browse, Queue, and Lyrics */}
      <div className="relative z-40 shrink-0">
        <PlayerDock />
      </div>

      <Modals />
      <CommandPalette />
      {connectPairDialog}
    </div>
  );
}
