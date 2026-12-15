import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { App } from "@/App";
import { buildCommandPaletteSections, CommandPalette } from "@/components/CommandPalette";
import { Modals } from "@/components/Modals";
import { PlayerDock } from "@/components/PlayerDock";
import { QueuePanel } from "@/components/QueuePanel";
import { Sidebar } from "@/components/Sidebar";
import { TopBar } from "@/components/TopBar";
import { TrackRow } from "@/components/TrackRow";
import { AlbumView } from "@/views/AlbumView";
import { ArtistView } from "@/views/ArtistView";
import { ImmersiveLyricsView } from "@/views/ImmersiveLyricsView";
import { LibraryView } from "@/views/LibraryView";
import { SearchView } from "@/views/SearchView";
import { isSafeReleaseUrl, SettingsView } from "@/views/SettingsView";
import { getStrings } from "@/i18n";
import {
  createEmptySnapshot,
  fileUrlToLocalPath,
  formatPlaylistExport,
  MAX_PLAYLIST_IMPORT_BYTES,
  resolveArtworkSrc,
} from "@/lib/ipc";
import {
  buildKaraokeTokens,
  computeInstrumentalDotState,
  computeTokenLiftPx,
  computeTokenProgress,
  isLyricLineActive,
  resolveActiveLineIndex,
} from "@/lib/lyricsSync";
import { createDebouncedCallback, createLeadingTrailingThrottle } from "@/lib/timing";
import { sanitizeAccentRgb } from "@/lib/utils";
import {
  applySnapshotDelta,
  applySnapshotNavTransition,
  HOME_HISTORY_ENTRY,
  useInterpolatedPosition,
  useSonataStore,
} from "@/store/useSonataStore";
import { MAX_LYRIC_OFFSET_MS, MIN_LYRIC_OFFSET_MS } from "@/types/sonata";

beforeAll(() => {
  if (typeof globalThis.ResizeObserver === "undefined") {
    globalThis.ResizeObserver = class ResizeObserver {
      observe() {}
      unobserve() {}
      disconnect() {}
    };
  }
  if (typeof globalThis.Element !== "undefined" && !Element.prototype.scrollIntoView) {
    Element.prototype.scrollIntoView = () => {};
  }
  if (typeof globalThis.Element !== "undefined" && !Element.prototype.hasPointerCapture) {
    Element.prototype.hasPointerCapture = () => false;
  }
  if (typeof globalThis.Element !== "undefined" && !Element.prototype.releasePointerCapture) {
    Element.prototype.releasePointerCapture = () => {};
  }
});

afterEach(() => {
  cleanup();
});

describe("Sonata Desktop UI", () => {
  it("renders 3-pane matte shell with sidebar, center viewport, player dock, and queue panel", async () => {
    render(<App />);
    expect(await screen.findByLabelText("Sidebar navigation")).toBeTruthy();
    expect(screen.getByLabelText("Playback Queue")).toBeTruthy();
    expect(screen.getByLabelText("Playback position")).toBeTruthy();
    expect(screen.getByText("Playing Next")).toBeTruthy();
  });

  it("filters violet/lavender hues out of extracted artwork accents", () => {
    const safe = sanitizeAccentRgb([180, 120, 235]);
    expect(safe).not.toEqual([180, 120, 235]);
  });

  it("handles Back and Forward navigation without re-pushing stale snapshots", async () => {
    useSonataStore.setState({
      currentEntry: HOME_HISTORY_ENTRY,
      navBack: [],
      navForward: [],
      pendingNavKey: null,
      librarySection: "albums",
    });

    const baseSnap = createEmptySnapshot();
    const albumSnap = {
      ...baseSnap,
      active_nav: { kind: "Album" as const, id: "album-1" },
      album_detail: {
        id: "album-1",
        title: "Test Album",
        artist: "Test Artist",
        tracks: [],
        is_saved: false,
      },
    };
    const artistSnap = {
      ...baseSnap,
      active_nav: { kind: "Artist" as const, id: "artist-1" },
      artist_page: {
        id: "artist-1",
        name: "Test Artist",
        top_tracks: [],
        albums: [],
        singles: [],
        playlists: [],
        related_artists: [],
      },
    };

    // Simulate backend opening Album from Home, then Artist from Album
    useSonataStore.setState((s) => ({
      snapshot: albumSnap,
      ...applySnapshotNavTransition(s, albumSnap),
    }));
    useSonataStore.setState((s) => ({
      snapshot: artistSnap,
      ...applySnapshotNavTransition(s, artistSnap),
    }));

    expect(useSonataStore.getState().navBack.map((e) => e.key)).toEqual(["Home", "Album:album-1"]);
    expect(useSonataStore.getState().currentEntry.key).toBe("Artist:artist-1");

    // Trigger goBack -> moves current Artist onto navForward and expects Album:album-1
    await useSonataStore.getState().goBack();
    expect(useSonataStore.getState().pendingNavKey).toBe("Album:album-1");

    // Stale Artist snapshot arriving before Album settles must NOT corrupt navBack/navForward
    useSonataStore.setState((s) => applySnapshotNavTransition(s, artistSnap));
    expect(useSonataStore.getState().navBack.map((e) => e.key)).toEqual(["Home"]);
    expect(useSonataStore.getState().navForward.map((e) => e.key)).toEqual(["Artist:artist-1"]);

    // Settled Album snapshot arrives -> clears pendingNavKey and keeps stacks clean
    useSonataStore.setState((s) => ({
      snapshot: albumSnap,
      ...applySnapshotNavTransition(s, albumSnap),
    }));
    expect(useSonataStore.getState().pendingNavKey).toBeNull();
    expect(useSonataStore.getState().navBack.map((e) => e.key)).toEqual(["Home"]);
    expect(useSonataStore.getState().navForward.map((e) => e.key)).toEqual(["Artist:artist-1"]);

    // goForward restores Artist cleanly
    await useSonataStore.getState().goForward();
    useSonataStore.setState((s) => ({
      snapshot: artistSnap,
      ...applySnapshotNavTransition(s, artistSnap),
    }));
    expect(useSonataStore.getState().currentEntry.key).toBe("Artist:artist-1");
    expect(useSonataStore.getState().navBack.map((e) => e.key)).toEqual(["Home", "Album:album-1"]);
    expect(useSonataStore.getState().navForward).toEqual([]);
  });

  it("resolves lyric lines and token sweep progress accurately for word- and line-synced verses", () => {
    const lines = [
      {
        text: "first line here",
        start_ms: 1000,
        end_ms: 2800,
        words: [
          { text: "first", start_ms: 1000, end_ms: 1400 },
          { text: "line", start_ms: 1500, end_ms: 2000 },
          { text: "here", start_ms: 2100, end_ms: 2800 },
        ],
        background: false,
      },
      {
        text: "plain second verse",
        start_ms: 3500,
        end_ms: 6000,
        words: [],
        background: false,
      },
    ];

    expect(resolveActiveLineIndex(lines, 500)).toBe(-1);
    expect(resolveActiveLineIndex(lines, 970)).toBe(0);
    expect(resolveActiveLineIndex(lines, 3480)).toBe(1);

    const wordTokens = buildKaraokeTokens(lines[0], lines[1].start_ms);
    expect(wordTokens).toHaveLength(3);
    expect(computeTokenProgress(900, wordTokens[0].startMs, wordTokens[0].endMs)).toBe(0);
    const mid = computeTokenProgress(1165, wordTokens[0].startMs, wordTokens[0].endMs);
    expect(mid).toBeGreaterThan(0.45);
    expect(mid).toBeLessThan(0.55);
    expect(computeTokenProgress(1450, wordTokens[0].startMs, wordTokens[0].endMs)).toBe(1);

    // Line-synced verse distributes smooth monotonic tokens across its words.
    const synthTokens = buildKaraokeTokens(lines[1], 6500);
    expect(synthTokens.map((t) => t.text)).toEqual(["plain", "second", "verse"]);
    expect(synthTokens[0].startMs).toBe(3500);
    expect(synthTokens[1].startMs).toBeGreaterThan(synthTokens[0].startMs);
    expect(synthTokens[2].endMs).toBeGreaterThan(synthTokens[1].endMs);

    expect(computeTokenLiftPx(0)).toBe(0);
    expect(computeTokenLiftPx(0.5)).toBeLessThan(-1.4);
    expect(computeTokenLiftPx(1)).toBe(-0.4);

    expect(computeInstrumentalDotState(900, 1000, 7000)).toEqual([0, 0, 0]);
    expect(computeInstrumentalDotState(7000, 1000, 7000)).toEqual([0, 0, 0]);
    const earlyDots = computeInstrumentalDotState(2200, 1000, 7000);
    const lateDots = computeInstrumentalDotState(5800, 1000, 7000);
    expect(earlyDots[0]).toBeGreaterThan(0);
    expect(earlyDots[2]).toBe(0);
    expect(lateDots[0]).toBe(1);
    expect(lateDots[2]).toBeGreaterThan(0);
  });

  it("renders a single Lyrics toggle in PlayerDock without a duplicate Fullscreen button", () => {
    useSonataStore.setState({ snapshot: createEmptySnapshot() });
    render(<PlayerDock />);
    expect(screen.getByRole("button", { name: "Lyrics" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Fullscreen" })).toBeNull();
  });

  it("pauses lyrics auto-alignment on manual scroll and re-syncs via the top Sync button", () => {
    const scrollIntoViewMock = vi.fn();
    Element.prototype.scrollIntoView = scrollIntoViewMock;

    const baseSnap = createEmptySnapshot();
    const syncedSnap = {
      ...baseSnap,
      paused: true,
      position_secs: 1.5,
      duration_secs: 180,
      queue: [
        {
          id: "test-track-1",
          title: "Test Track",
          artist: "Test Artist",
          album: "Test Album",
          duration_secs: 180,
          source: "YouTubeMusic" as const,
          liked: false,
          is_explicit: false,
        },
      ],
      current_index: 0,
      lyrics: {
        kind: "Synced" as const,
        lines: [
          {
            text: "first test verse",
            start_ms: 1000,
            end_ms: 3000,
            words: [],
            background: false,
          },
          {
            text: "second test verse",
            start_ms: 4000,
            end_ms: 6000,
            words: [],
            background: false,
          },
        ],
      },
    };
    useSonataStore.setState({
      snapshot: syncedSnap,
      progress: {
        position_secs: 1.5,
        duration_secs: 180,
        paused: true,
        playback_speed: 1,
        loading_track: false,
        syncedAtMs: performance.now(),
      },
      immersiveOpen: true,
      immersiveTab: "lyrics",
    });

    const { container } = render(<ImmersiveLyricsView />);
    expect(screen.queryByRole("button", { name: "Sync" })).toBeNull();
    const initialCalls = scrollIntoViewMock.mock.calls.length;

    const scroller = container.querySelector(".overflow-y-auto");
    expect(scroller).toBeTruthy();
    if (scroller) {
      // Passive layout scroll, clicks, horizontal wheel, and tiny touch jitter must NOT break sync.
      fireEvent.scroll(scroller);
      fireEvent.click(scroller);
      fireEvent.wheel(scroller, { deltaY: 0, deltaX: 50 });
      fireEvent.touchStart(scroller, { touches: [{ clientY: 200 }] });
      fireEvent.touchMove(scroller, { touches: [{ clientY: 204 }] });
      fireEvent.touchEnd(scroller);
      expect(screen.queryByRole("button", { name: "Sync" })).toBeNull();

      // Genuine vertical scroll pauses autoFollow and shows Sync.
      fireEvent.wheel(scroller, { deltaY: 120 });
    }

    const syncBtn = screen.getByRole("button", { name: "Sync" });
    expect(syncBtn).toBeTruthy();

    fireEvent.click(syncBtn);
    expect(screen.queryByRole("button", { name: "Sync" })).toBeNull();
    expect(scrollIntoViewMock.mock.calls.length).toBeGreaterThan(initialCalls);

    if (scroller) {
      // Genuine vertical touch drag (>= 12px) also pauses autoFollow and shows Sync.
      fireEvent.touchStart(scroller, { touches: [{ clientY: 200 }] });
      fireEvent.touchMove(scroller, { touches: [{ clientY: 240 }] });
      fireEvent.touchEnd(scroller);
      expect(screen.getByRole("button", { name: "Sync" })).toBeTruthy();
    }
  });

  it("keeps lead verse, overlapping parenthesized background vocal, and counter duet lines active simultaneously", () => {
    const duetAndBgLines = [
      {
        text: "Main lead verse still playing",
        start_ms: 1000,
        end_ms: 5200,
        words: [],
        speaker: "Lead",
        background: false,
      },
      {
        text: "(backing ad-lib)",
        start_ms: 2400,
        end_ms: 3900,
        words: [],
        speaker: "Lead",
        background: true,
      },
      {
        text: "Counter duet overlap line",
        start_ms: 2600,
        end_ms: 4800,
        words: [],
        speaker: "Counter",
        background: false,
      },
      {
        text: "Following verse",
        start_ms: 5500,
        end_ms: 8000,
        words: [],
        speaker: "Lead",
        background: false,
      },
    ];

    const anchor = resolveActiveLineIndex(duetAndBgLines, 2700);
    // Anchor stays on lead or counter without losing simultaneous lead/bg activity
    expect(anchor).toBeGreaterThanOrEqual(0);
    expect(isLyricLineActive(duetAndBgLines, 0, anchor, 2700)).toBe(true);
    expect(isLyricLineActive(duetAndBgLines, 1, anchor, 2700)).toBe(true);
    expect(isLyricLineActive(duetAndBgLines, 2, anchor, 2700)).toBe(true);
    expect(isLyricLineActive(duetAndBgLines, 3, anchor, 2700)).toBe(false);

    const overlapAnchor = resolveActiveLineIndex(duetAndBgLines.slice(0, 2), 2600);
    expect(overlapAnchor).toBe(0);
  });

  it("provides complete non-empty i18n dictionaries for English, Turkish, and Russian", () => {
    const en = getStrings("en");
    const tr = getStrings("tr");
    const ru = getStrings("ru");
    const enKeys = Object.keys(en).sort();
    expect(Object.keys(tr).sort()).toEqual(enKeys);
    expect(Object.keys(ru).sort()).toEqual(enKeys);
    for (const key of enKeys) {
      const k = key as keyof typeof en;
      expect(en[k].trim().length).toBeGreaterThan(0);
      expect(tr[k].trim().length).toBeGreaterThan(0);
      expect(ru[k].trim().length).toBeGreaterThan(0);
    }
    expect(tr.home).not.toBe(en.home);
    expect(ru.home).not.toBe(en.home);
  });

  it("renders library artist hero photo, full-width TrackRow list, and download action", () => {
    const baseSnap = createEmptySnapshot();
    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        artist_page: {
          id: "MPLAUC_test_artist",
          name: "Test Artist",
          thumbnail_url: "https://img.example/artist.jpg",
          banner_url: null,
          top_tracks: [
            {
              id: "test-track-1",
              title: "Full Width Library Song Title",
              artist: "Test Artist",
              album: "Test Album",
              duration_secs: 210,
              thumbnail_url: "https://img.example/song.jpg",
              source: "YouTubeMusic",
              liked: false,
              is_explicit: false,
            },
          ],
          albums: [],
          singles: [],
          playlists: [],
          related_artists: [],
        },
      },
    });

    const { container } = render(<ArtistView />);
    const heroImg = screen.getByRole("img", { name: "Test Artist" }) as HTMLImageElement;
    expect(heroImg.src).toContain("https://img.example/artist.jpg");
    expect(screen.getByText("Full Width Library Song Title")).toBeTruthy();
    expect(screen.getByText("Test Album")).toBeTruthy();
    expect(screen.getByRole("button", { name: "Download All" })).toBeTruthy();
    expect(container.innerHTML).not.toContain("grid-cols-[248px_1fr]");
  });

  it("blocks unsafe release_url schemes in SettingsView update links", () => {
    expect(isSafeReleaseUrl("javascript:alert(1)")).toBe(false);
    expect(isSafeReleaseUrl("http://github.com/MehmetCanWT/sonata/releases")).toBe(false);
    expect(isSafeReleaseUrl("https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.10")).toBe(true);

    const baseSnap = createEmptySnapshot();
    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        update_info: {
          current_version: "1.0.10",
          latest_version: "9.9.9",
          update_available: true,
          release_url: "javascript:alert(1)",
        },
      },
    });
    const { container } = render(<SettingsView />);
    expect(container.querySelector("a")).toBeNull();

    cleanup();
    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        update_info: {
          current_version: "1.0.10",
          latest_version: "1.0.11",
          update_available: true,
          release_url: "https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.11",
        },
      },
    });
    const { container: validContainer } = render(<SettingsView />);
    const link = validContainer.querySelector("a");
    expect(link?.getAttribute("href")).toBe("https://github.com/MehmetCanWT/sonata/releases/tag/v1.0.11");
  });

  it("renders QueuePanel ETA pill and PlayerDock scrub bar while respecting disabled position polling", () => {
    const baseSnap = createEmptySnapshot();
    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        paused: false,
        position_secs: 45,
        duration_secs: 180,
        queue: [
          {
            id: "test-track-1",
            title: "Test Track One",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
          {
            id: "test-track-2",
            title: "Test Track Two",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 120,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
        ],
        current_index: 0,
      },
      progress: {
        position_secs: 45,
        duration_secs: 180,
        paused: false,
        loading_track: false,
        playback_speed: 1,
        syncedAtMs: performance.now(),
      },
    });

    function Probe({ enabled }: { enabled: boolean }) {
      const pos = useInterpolatedPosition({ enabled, intervalMs: 250 });
      return <span data-testid="probe-pos">{pos.toFixed(1)}</span>;
    }

    const rafSpy = vi.spyOn(window, "requestAnimationFrame");
    const intervalSpy = vi.spyOn(window, "setInterval");
    render(
      <>
        <PlayerDock />
        <QueuePanel />
        <Probe enabled={false} />
      </>,
    );

    expect(screen.getByLabelText("Playback position")).toBeTruthy();
    expect(screen.getByLabelText("Playback Queue")).toBeTruthy();
    expect(screen.getByTestId("probe-pos").textContent).toBe("45.0");
    // PlayerDock + QueuePanel use throttled intervals rather than 60fps requestAnimationFrame.
    expect(rafSpy).not.toHaveBeenCalled();
    expect(intervalSpy).toHaveBeenCalled();
    rafSpy.mockRestore();
    intervalSpy.mockRestore();
  });

  it("renders Signal Path Bit-Transparent vs active DSP stages and dispatches Normalization & EQ commands", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        bit_transparent_dsp: true,
      },
      dispatch: dispatchSpy,
    });

    try {
      const { rerender } = render(<SettingsView />);

      // Bit-Transparent pill is shown when bit_transparent_dsp is true
      const pill = screen.getByTestId("signal-path-pill");
      expect(pill.textContent).toContain("Bit-Transparent");

      // Normalization mode dispatch
      fireEvent.click(screen.getByRole("button", { name: "ReplayGain (Track)" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetNormalizationMode",
        mode: "replaygain_track",
      });

      fireEvent.click(screen.getByRole("button", { name: "Dynamic (EBU R128)" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetNormalizationMode",
        mode: "dynamic",
      });

      // EQ toggle dispatch (persist: true)
      const eqSwitch = screen.getByRole("switch", { name: "10-Band Equalizer" });
      fireEvent.click(eqSwitch);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
        persist: true,
      });

      // Preset selection ("Bass Boost")
      fireEvent.click(screen.getByRole("button", { name: "Bass Boost" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
        persist: true,
      });
      expect(screen.getByText("Headroom trim: -5.0 dB")).toBeTruthy();

      // Slider drag/commit dispatches persist: false on change and persist: true on commit
      dispatchSpy.mockClear();
      const firstBandSliderRoot = screen.getByLabelText("31 Hz");
      const firstBandThumb = firstBandSliderRoot.querySelector(
        '[role="slider"]',
      ) as HTMLElement | null;
      expect(firstBandThumb).toBeTruthy();
      if (firstBandThumb) {
        fireEvent.keyDown(firstBandThumb, { key: "ArrowRight" });
      }
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [5.5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
        persist: false,
      });
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [5.5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
        persist: true,
      });
      expect(screen.getByText("Custom")).toBeTruthy();

      // Preamp slider dispatches SetEqualizerPreamp
      dispatchSpy.mockClear();
      const preampRoot = screen.getByLabelText("Preamp");
      const preampThumb = preampRoot.querySelector('[role="slider"]') as HTMLElement | null;
      expect(preampThumb).toBeTruthy();
      if (preampThumb) {
        fireEvent.keyDown(preampThumb, { key: "ArrowLeft" });
      }
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizerPreamp",
        preamp_db: -0.5,
        persist: true,
      });

      // Reset returns bands to Flat
      fireEvent.click(screen.getByRole("button", { name: "Reset" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
        persist: true,
      });

      // Active DSP pill lists active stages when bit_transparent_dsp is false
      useSonataStore.setState({
        snapshot: {
          ...baseSnap,
          bit_transparent_dsp: false,
          skip_silence: true,
          video_mode: false,
          playback_speed: 1.25,
          config: {
            ...baseSnap.config,
            eq_enabled: true,
            eq_bands_db: [5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
            normalization_mode: "replaygain_album",
            crossfade_secs: 4,
          },
        },
      });
      rerender(<SettingsView />);
      const activePill = screen.getByTestId("signal-path-pill");
      expect(activePill.textContent).not.toContain("Bit-Transparent");
      expect(activePill.textContent).toContain("EQ");
      expect(activePill.textContent).toContain("ReplayGain");
      expect(activePill.textContent).toContain("Skip Silence");
      expect(activePill.textContent).toContain("Crossfade");
      expect(activePill.textContent).toContain("Speed");

      // Exclusive Mode and Video Mode automatically bypass Crossfade in Signal Path stages
      useSonataStore.setState({
        snapshot: {
          ...baseSnap,
          bit_transparent_dsp: true,
          skip_silence: false,
          video_mode: false,
          playback_speed: 1.0,
          config: {
            ...baseSnap.config,
            eq_enabled: false,
            normalization_mode: "off",
            crossfade_secs: 6,
            audio_exclusive: true,
          },
        },
      });
      rerender(<SettingsView />);
      expect(screen.getByTestId("signal-path-pill").textContent).toContain("Bit-Transparent");

      useSonataStore.setState({
        snapshot: {
          ...baseSnap,
          bit_transparent_dsp: true,
          skip_silence: false,
          video_mode: true,
          playback_speed: 1.0,
          config: {
            ...baseSnap.config,
            eq_enabled: false,
            normalization_mode: "off",
            crossfade_secs: 6,
            audio_exclusive: false,
          },
        },
      });
      rerender(<SettingsView />);
      expect(screen.getByTestId("signal-path-pill").textContent).toContain("Bit-Transparent");
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("dispatches audio output device selection, refresh, exclusive toggle, and renders fallback/unsupported warnings", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        audio_devices: [
          { name: "auto", description: "Auto" },
          { name: "alsa/hw:1,0", description: "USB DAC (ALSA Direct)" },
          { name: "pipewire/default", description: "Built-in Audio" },
        ],
        config: {
          ...baseSnap.config,
          audio_device: "alsa/hw:1,0",
          audio_exclusive: true,
        },
        audio_pipeline: {
          ...baseSnap.audio_pipeline,
          configured_device: "alsa/hw:1,0",
          active_device: "pipewire/default",
          device_fallback_active: true,
          audio_exclusive: true,
          exclusive_supported: false,
        },
      },
      dispatch: dispatchSpy,
    });

    try {
      render(<SettingsView />);

      // Unplugged device fallback notice & PipeWire/Pulse unsupported notice
      const fallbackBanner = screen.getByTestId("audio-device-fallback-warning");
      expect(fallbackBanner.textContent).toContain("Built-in Audio");
      const unsupportedBanner = screen.getByTestId("exclusive-unsupported-warning");
      expect(unsupportedBanner.textContent).toContain(
        "Exclusive mode requires a direct ALSA, WASAPI, or CoreAudio output device",
      );

      // Refresh audio devices button
      fireEvent.click(screen.getByRole("button", { name: "Refresh" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "RefreshAudioDevices" });

      // Exclusive mode switch toggle
      const exclusiveSwitch = screen.getByRole("switch", { name: "Exclusive audio mode" });
      fireEvent.click(exclusiveSwitch);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetAudioExclusive",
        enabled: false,
      });

      // Audio output device selection
      const deviceTrigger = screen.getByRole("combobox", { name: "Audio output device" });
      fireEvent.click(deviceTrigger);
      fireEvent.click(screen.getByRole("option", { name: "Built-in Audio" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetAudioDevice",
        device: "pipewire/default",
      });
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("opens AudioPipelineModal from Settings and ImmersiveLyricsView and renders all 4 stages with Native Rate vs Resampled", () => {
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      activeModal: null,
      snapshot: {
        ...baseSnap,
        bit_transparent_dsp: true,
        audio_devices: [
          { name: "auto", description: "Auto" },
          { name: "alsa/hw:1,0", description: "External USB DAC" },
        ],
        config: {
          ...baseSnap.config,
          audio_device: "alsa/hw:1,0",
          audio_exclusive: true,
        },
        audio_pipeline: {
          source_label: "Local FLAC Library",
          delivery: "offline",
          codec: "FLAC",
          bitrate_kbps: null,
          input_sample_rate_hz: 96000,
          input_bit_depth: 24,
          input_channels: 2,
          output_sample_rate_hz: 96000,
          output_bit_depth: 24,
          output_channels: 2,
          resampled: false,
          current_ao: "alsa",
          configured_device: "alsa/hw:1,0",
          active_device: "alsa/hw:1,0",
          device_fallback_active: false,
          audio_exclusive: true,
          exclusive_supported: true,
        },
      },
    });

    const { rerender } = render(
      <>
        <SettingsView />
        <Modals />
      </>,
    );

    // Open via Stats for Nerds button in SettingsView
    fireEvent.click(screen.getByRole("button", { name: "Stats for Nerds" }));
    expect(useSonataStore.getState().activeModal).toEqual({ type: "audioPipeline" });

    const sourceStage = screen.getByTestId("pipeline-stage-source");
    const decoderStage = screen.getByTestId("pipeline-stage-decoder");
    const processingStage = screen.getByTestId("pipeline-stage-processing");
    const outputStage = screen.getByTestId("pipeline-stage-output");

    expect(sourceStage.textContent).toContain("1. Source");
    expect(sourceStage.textContent).toContain("Local FLAC Library");
    expect(sourceStage.textContent).toContain("Offline");

    expect(decoderStage.textContent).toContain("2. Decoder");
    expect(decoderStage.textContent).toContain("FLAC");
    expect(decoderStage.textContent).toContain("VBR");
    expect(decoderStage.textContent).toContain("96 kHz · 24-bit · Stereo");

    expect(processingStage.textContent).toContain("3. Processing");
    expect(processingStage.textContent).toContain("Bit-Transparent");

    expect(outputStage.textContent).toContain("4. Output");
    expect(outputStage.textContent).toContain("External USB DAC");
    expect(outputStage.textContent).toContain("alsa");
    expect(outputStage.textContent).toContain("Exclusive");
    expect(screen.getByTestId("pipeline-rate-badge").textContent).toBe("Native Rate");

    // Close modal, then verify opening from ImmersiveLyricsView with Resampled + Active DSP state
    useSonataStore.setState({
      activeModal: null,
      immersiveOpen: true,
      immersiveTab: "lyrics",
      snapshot: {
        ...baseSnap,
        bit_transparent_dsp: false,
        playback_speed: 1.0,
        skip_silence: false,
        config: {
          ...baseSnap.config,
          eq_enabled: true,
          eq_bands_db: [5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
          normalization_mode: "dynamic",
          audio_device: "auto",
          audio_exclusive: true,
        },
        audio_pipeline: {
          source_label: "YouTube Music Stream",
          delivery: "stream",
          codec: "Opus",
          bitrate_kbps: 160,
          input_sample_rate_hz: 44100,
          input_bit_depth: 16,
          input_channels: 2,
          output_sample_rate_hz: 48000,
          output_bit_depth: 32,
          output_channels: 2,
          resampled: true,
          current_ao: "pipewire",
          configured_device: "auto",
          active_device: "auto",
          device_fallback_active: false,
          audio_exclusive: true,
          exclusive_supported: false,
        },
      },
    });

    rerender(
      <>
        <ImmersiveLyricsView />
        <Modals />
      </>,
    );

    fireEvent.click(screen.getByRole("button", { name: "Stats for Nerds" }));
    expect(useSonataStore.getState().activeModal).toEqual({ type: "audioPipeline" });

    expect(screen.getByTestId("pipeline-stage-source").textContent).toContain("Live Stream");
    expect(screen.getByTestId("pipeline-stage-decoder").textContent).toContain("160 kbps");
    expect(screen.getByTestId("pipeline-stage-processing").textContent).toContain("EQ");
    expect(screen.getByTestId("pipeline-stage-processing").textContent).toContain("Dynamic");
    expect(screen.getByTestId("pipeline-stage-output").textContent).toContain("Shared");
    expect(screen.getByTestId("pipeline-stage-output").textContent).toContain(
      "Exclusive mode requires a direct ALSA, WASAPI, or CoreAudio output device",
    );
    expect(screen.getByTestId("pipeline-rate-badge").textContent).toBe(
      "Resampled (44.1 -> 48 kHz)",
    );
  });

  it("manages custom EQ presets and per-device Auto EQ bindings in SettingsView", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    expect(baseSnap.config.custom_eq_presets).toEqual([]);
    expect(baseSnap.config.device_auto_eq_enabled).toBe(true);
    expect(baseSnap.config.device_eq_profiles).toEqual({});

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        audio_devices: [
          { name: "auto", description: "Auto" },
          { name: "alsa/hw:1,0", description: "USB DAC (ALSA Direct)" },
          { name: "pipewire/default", description: "Built-in Speakers" },
        ],
        audio_pipeline: {
          ...baseSnap.audio_pipeline,
          configured_device: "alsa/hw:1,0",
          active_device: "alsa/hw:1,0",
        },
        config: {
          ...baseSnap.config,
          eq_enabled: true,
          eq_bands_db: [1.5, 0, -1, 2, 3, 0, 0, 0, 0, 0],
          audio_device: "alsa/hw:1,0",
          custom_eq_presets: [
            { name: "Warm Studio", bands_db: [2.5, 1.5, 0.5, -0.5, -1.0, 0, 0, 0, 0, 0] },
          ],
          device_auto_eq_enabled: true,
          device_eq_profiles: {
            "alsa/hw:1,0": "Warm Studio",
            "pipewire/default": "Bass Boost",
          },
        },
      },
      dispatch: dispatchSpy,
    });

    try {
      render(<SettingsView />);

      // Save button is disabled when blank or matching reserved built-in names case-insensitively
      const nameInput = screen.getByPlaceholderText("Custom preset name...");
      const saveButton = screen.getByRole("button", { name: "Save Custom Preset" }) as HTMLButtonElement;
      expect(saveButton.disabled).toBe(true);

      fireEvent.change(nameInput, { target: { value: "  bass boost " } });
      expect(saveButton.disabled).toBe(true);
      expect(screen.getByTestId("reserved-preset-name-hint")).toBeTruthy();

      fireEvent.change(nameInput, { target: { value: "CUSTOM" } });
      expect(saveButton.disabled).toBe(true);

      // Valid custom preset name saves current 5-band sliders and clears input
      fireEvent.change(nameInput, { target: { value: "  Bright Vocal  " } });
      expect(saveButton.disabled).toBe(false);
      fireEvent.click(saveButton);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SaveCustomEqPreset",
        name: "Bright Vocal",
        bands_db: [1.5, 0, -1, 2, 3, 0, 0, 0, 0, 0],
      });
      expect((nameInput as HTMLInputElement).value).toBe("");

      // Deleting a custom preset via its x button dispatches DeleteCustomEqPreset without hijacking selection
      dispatchSpy.mockClear();
      fireEvent.click(screen.getByRole("button", { name: "Delete custom preset Warm Studio" }));
      expect(dispatchSpy).toHaveBeenCalledTimes(1);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DeleteCustomEqPreset",
        name: "Warm Studio",
      });

      // Clicking a custom preset pill applies its 5-band curve immediately
      dispatchSpy.mockClear();
      fireEvent.click(screen.getByRole("button", { name: "Warm Studio" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [2.5, 1.5, 0.5, -0.5, -1.0, 0, 0, 0, 0, 0],
        persist: true,
      });

      // Auto EQ per Output Device toggle switch
      dispatchSpy.mockClear();
      fireEvent.click(screen.getByRole("switch", { name: "Auto EQ per Output Device" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetDeviceAutoEqEnabled",
        enabled: false,
      });

      // Active device binding dropdown binds & unbinds active output device
      dispatchSpy.mockClear();
      const deviceBindingTrigger = screen.getByRole("combobox", {
        name: "Preset for active device",
      });
      fireEvent.click(deviceBindingTrigger);
      fireEvent.click(screen.getByRole("option", { name: "Electronic" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetDeviceEqProfile",
        device: "alsa/hw:1,0",
        preset: "Electronic",
      });

      dispatchSpy.mockClear();
      fireEvent.click(deviceBindingTrigger);
      fireEvent.click(screen.getByRole("option", { name: "No preset (keep current)" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetDeviceEqProfile",
        device: "alsa/hw:1,0",
        preset: null,
      });

      // Saved device bindings list renders entries and one-click unbind dispatches SetDeviceEqProfile(null)
      const bindingsList = screen.getByTestId("saved-device-eq-bindings");
      expect(bindingsList.textContent).toContain("USB DAC (ALSA Direct)");
      expect(bindingsList.textContent).toContain("Warm Studio");
      expect(bindingsList.textContent).toContain("Built-in Speakers");
      expect(bindingsList.textContent).toContain("Bass Boost");

      dispatchSpy.mockClear();
      fireEvent.click(screen.getByRole("button", { name: "Unbind Built-in Speakers" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetDeviceEqProfile",
        device: "pipewire/default",
        preset: null,
      });
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("adjusts synced lyrics active line, karaoke timing, and seek target with ±100ms lyrics offset controls", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    expect(baseSnap.lyrics_offset_ms).toBe(0);

    const syncedLines = [
      {
        text: "first test line",
        start_ms: 1000,
        end_ms: 3000,
        words: [
          { text: "first", start_ms: 1000, end_ms: 1600 },
          { text: "test", start_ms: 1700, end_ms: 2300 },
          { text: "line", start_ms: 2400, end_ms: 3000 },
        ],
        background: false,
      },
      {
        text: "second test line",
        start_ms: 4000,
        end_ms: 6000,
        words: [
          { text: "second", start_ms: 4000, end_ms: 4600 },
          { text: "test", start_ms: 4700, end_ms: 5300 },
          { text: "line", start_ms: 5400, end_ms: 6000 },
        ],
        background: false,
      },
    ];

    const makeSnap = (positionSecs: number, lyricsOffsetMs: number) => ({
      ...baseSnap,
      paused: true,
      position_secs: positionSecs,
      duration_secs: 180,
      lyrics_offset_ms: lyricsOffsetMs,
      queue: [
        {
          id: "test-track-1",
          title: "Test Track",
          artist: "Test Artist",
          album: "Test Album",
          duration_secs: 180,
          source: "YouTubeMusic" as const,
          liked: false,
          is_explicit: false,
        },
      ],
      current_index: 0,
      lyrics: {
        kind: "Synced" as const,
        lines: syncedLines,
      },
    });

    const setImmersiveState = (positionSecs: number, lyricsOffsetMs: number) => {
      useSonataStore.setState({
        snapshot: makeSnap(positionSecs, lyricsOffsetMs),
        progress: {
          position_secs: positionSecs,
          duration_secs: 180,
          paused: true,
          playback_speed: 1,
          loading_track: false,
          syncedAtMs: performance.now(),
        },
        immersiveOpen: true,
        immersiveTab: "lyrics",
        dispatch: dispatchSpy,
      });
    };

    try {
      // With +500ms offset at 4.2s playback, effective lyrics clock is 3.7s (< 4.0s),
      // so line 1 stays inactive (plain <p> without word spans) and clicking it seeks to 4.5s.
      setImmersiveState(4.2, 500);
      const { rerender } = render(<ImmersiveLyricsView />);

      const earlierBtn = screen.getByRole("button", {
        name: "Shift lyrics earlier (-100ms)",
      }) as HTMLButtonElement;
      const laterBtn = screen.getByRole("button", {
        name: "Shift lyrics later (+100ms)",
      }) as HTMLButtonElement;
      const resetBtn = screen.getByRole("button", {
        name: "Reset lyrics sync offset: +0.5s",
      }) as HTMLButtonElement;

      expect(resetBtn.textContent).toBe("+0.5s");
      expect(earlierBtn.disabled).toBe(false);
      expect(laterBtn.disabled).toBe(false);

      fireEvent.click(earlierBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "StepLyricsOffset",
        delta_ms: -100,
      });

      dispatchSpy.mockClear();
      fireEvent.click(laterBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "StepLyricsOffset",
        delta_ms: 100,
      });

      dispatchSpy.mockClear();
      fireEvent.click(resetBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetLyricsOffset",
        offset_ms: 0,
      });

      const secondVerseBtn = screen.getByRole("button", { name: /second\s*test\s*line/i });
      expect(secondVerseBtn.querySelectorAll("span")).toHaveLength(0);

      dispatchSpy.mockClear();
      fireEvent.click(secondVerseBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SeekAbsolute",
        secs: 4.5,
      });

      // With -500ms offset at 3.6s playback, effective lyrics clock is 4.1s (>= 4.0s),
      // so line 1 is active (rendered via GlowingKaraokeVerse word spans) and clicking seeks to 3.5s.
      setImmersiveState(3.6, -500);
      rerender(<ImmersiveLyricsView />);

      expect(
        screen.getByRole("button", { name: "Reset lyrics sync offset: -0.5s" }).textContent,
      ).toBe("-0.5s");
      const activeSecondVerseBtn = screen.getByRole("button", { name: /second\s*test\s*line/i });
      expect(activeSecondVerseBtn.querySelectorAll("span").length).toBeGreaterThan(0);

      dispatchSpy.mockClear();
      fireEvent.click(activeSecondVerseBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SeekAbsolute",
        secs: 3.5,
      });

      // Boundary checks: -100ms disabled at MIN_LYRIC_OFFSET_MS, +100ms disabled at MAX_LYRIC_OFFSET_MS.
      setImmersiveState(2.0, MIN_LYRIC_OFFSET_MS);
      rerender(<ImmersiveLyricsView />);
      expect(
        (screen.getByRole("button", { name: "Shift lyrics earlier (-100ms)" }) as HTMLButtonElement)
          .disabled,
      ).toBe(true);
      expect(
        (screen.getByRole("button", { name: "Shift lyrics later (+100ms)" }) as HTMLButtonElement)
          .disabled,
      ).toBe(false);

      setImmersiveState(2.0, MAX_LYRIC_OFFSET_MS);
      rerender(<ImmersiveLyricsView />);
      expect(
        (screen.getByRole("button", { name: "Shift lyrics earlier (-100ms)" }) as HTMLButtonElement)
          .disabled,
      ).toBe(false);
      expect(
        (screen.getByRole("button", { name: "Shift lyrics later (+100ms)" }) as HTMLButtonElement)
          .disabled,
      ).toBe(true);

      // Hidden when lyrics are not Synced.
      useSonataStore.setState({
        snapshot: {
          ...makeSnap(2.0, 0),
          lyrics: { kind: "Plain", text: "plain test lyrics" },
        },
      });
      rerender(<ImmersiveLyricsView />);
      expect(screen.queryByTestId("lyrics-offset-pill")).toBeNull();
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("builds grouped Command Palette sections without hardcoded songs and caps playlists/songs at 6", () => {
    const en = getStrings("en");
    const baseSnap = createEmptySnapshot();
    const baseSettings = useSonataStore.getState().settings;

    // Empty snapshot omits Playlists, Songs, and Live Search when query is blank.
    const emptySections = buildCommandPaletteSections({
      snapshot: baseSnap,
      settings: baseSettings,
      query: "",
      t: en,
      queueOpen: true,
      immersiveOpen: false,
    });
    expect(emptySections.map((s) => s.id)).toEqual(["audioEq", "themeNav", "playback"]);

    // Populated snapshot caps playlists and songs at 6 and deduplicates tracks.
    const manyPlaylists = Array.from({ length: 8 }, (_, idx) => ({
      id: `test-pl-${idx + 1}`,
      name: `Test Playlist ${idx + 1}`,
      track_count: 5,
      is_owned: true,
      source: "YouTubeMusic" as const,
    }));
    const manyTracks = Array.from({ length: 8 }, (_, idx) => ({
      id: `test-track-${idx + 1}`,
      title: `Test Song ${idx + 1}`,
      artist: "Test Artist",
      album: "Test Album",
      duration_secs: 180,
      source: "YouTubeMusic" as const,
      liked: false,
      is_explicit: false,
    }));

    const populatedSections = buildCommandPaletteSections({
      snapshot: {
        ...baseSnap,
        ytm_playlists: manyPlaylists,
        queue: manyTracks.slice(0, 2),
        history_tracks: manyTracks,
      },
      settings: baseSettings,
      query: "test",
      t: en,
      queueOpen: true,
      immersiveOpen: false,
    });
    expect(populatedSections.find((s) => s.id === "search")?.items).toHaveLength(1);
    expect(populatedSections.find((s) => s.id === "playlists")?.items).toHaveLength(6);
    expect(populatedSections.find((s) => s.id === "songs")?.items).toHaveLength(6);
  });

  it("opens and toggles Command Palette via Ctrl+K / Cmd+K and executes EQ, audio device, theme, pipeline stats, search, and keyboard nav", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalState = useSonataStore.getState();
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      activeModal: null,
      immersiveOpen: false,
      queueOpen: true,
      init: vi.fn().mockResolvedValue(() => {}),
      settings: {
        ...originalState.settings,
        theme_mode: "dark",
      },
      snapshot: {
        ...baseSnap,
        audio_devices: [
          { name: "auto", description: "Auto" },
          { name: "alsa/hw:1,0", description: "USB DAC (ALSA Direct)" },
        ],
        config: {
          ...baseSnap.config,
          eq_enabled: true,
          eq_bands_db: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
          audio_device: "auto",
          custom_eq_presets: [
            { name: "Warm Studio", bands_db: [2.5, 1.5, 0.5, -0.5, -1.0, 0, 0, 0, 0, 0] },
          ],
        },
        personal_playlists: [
          {
            id: "test-local-pl-1",
            name: "Test Mix",
            tracks: [],
            created_at_epoch_secs: 1,
            updated_at_epoch_secs: 1,
          },
        ],
        queue: [
          {
            id: "test-track-1",
            title: "Test Track Alpha",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 200,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
        ],
        current_index: 0,
      },
      dispatch: dispatchSpy,
    });

    try {
      render(<App />);

      // Ctrl+K opens palette, focuses input, and refreshes audio devices.
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const input = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      expect(document.activeElement).toBe(input);
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "RefreshAudioDevices" });

      // Ctrl+K while focus is inside the palette input toggles it closed.
      fireEvent.keyDown(input, { key: "k", ctrlKey: true });
      expect(screen.queryByRole("combobox", { name: "Command Palette" })).toBeNull();

      // Cmd+K re-opens palette.
      fireEvent.keyDown(window, { key: "k", metaKey: true });
      const reopenedInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;

      // Filter and execute EQ Preset ("Bass Boost") via click.
      dispatchSpy.mockClear();
      fireEvent.change(reopenedInput, { target: { value: "Bass Boost" } });
      fireEvent.click(screen.getByRole("option", { name: /^EQ Preset: Bass Boost/i }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [5, 4.5, 3, 1.5, 0, 0, 0.5, 0.5, 1, 1],
        persist: true,
      });
      expect(screen.queryByRole("combobox", { name: "Command Palette" })).toBeNull();

      // Re-open, filter Output Device, and execute via ArrowDown + Enter (skipping Live Search at index 0).
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const deviceInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      dispatchSpy.mockClear();
      fireEvent.change(deviceInput, { target: { value: "USB DAC" } });
      fireEvent.keyDown(deviceInput, { key: "ArrowDown" });
      fireEvent.keyDown(deviceInput, { key: "Enter" });
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetAudioDevice",
        device: "alsa/hw:1,0",
      });
      expect(screen.queryByRole("combobox", { name: "Command Palette" })).toBeNull();

      // Re-open, switch Theme to Light.
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const themeInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      fireEvent.change(themeInput, { target: { value: "Theme: Light" } });
      fireEvent.click(screen.getByRole("option", { name: /^Theme: Light/i }));
      expect(useSonataStore.getState().settings.theme_mode).toBe("light");
      expect(document.documentElement.classList.contains("light")).toBe(true);

      // Re-open, open Audio Pipeline (Stats for Nerds).
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const statsInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      fireEvent.change(statsInput, { target: { value: "Stats for Nerds" } });
      fireEvent.click(
        screen.getByRole("option", { name: /^Audio Pipeline \(Stats for Nerds\)/i }),
      );
      expect(useSonataStore.getState().activeModal).toEqual({ type: "audioPipeline" });
      expect(screen.getByTestId("pipeline-stage-source")).toBeTruthy();

      // Escape closes Audio Pipeline, then test Live Search from Command Palette.
      useSonataStore.setState({ activeModal: null });
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const searchInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      dispatchSpy.mockClear();
      fireEvent.change(searchInput, { target: { value: "test query" } });
      const listBox = screen.getByRole("listbox", { name: "Command Palette" });
      const liveSearchOption = within(listBox).getByRole("option", {
        name: /^Search for "test query"/i,
      });
      expect(liveSearchOption.getAttribute("aria-selected")).toBe("true");
      fireEvent.keyDown(searchInput, { key: "Enter" });
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "Search",
        query: "test query",
      });
      expect(useSonataStore.getState().currentEntry.key).toBe("Search");

      // Filter and execute custom EQ Preset ("Warm Studio").
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const customEqInput = (await screen.findByRole("combobox", {
        name: "Command Palette",
      })) as HTMLInputElement;
      dispatchSpy.mockClear();
      fireEvent.change(customEqInput, { target: { value: "Warm Studio" } });
      fireEvent.click(screen.getByRole("option", { name: /^EQ Preset: Warm Studio/i }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetEqualizer",
        enabled: true,
        bands_db: [2.5, 1.5, 0.5, -0.5, -1.0, 0, 0, 0, 0, 0],
        persist: true,
      });

      // Re-open and verify Escape closes cleanly.
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const escInput = await screen.findByRole("combobox", { name: "Command Palette" });
      fireEvent.keyDown(escInput, { key: "Escape" });
      expect(screen.queryByRole("combobox", { name: "Command Palette" })).toBeNull();
    } finally {
      useSonataStore.setState({
        init: originalState.init,
        dispatch: originalState.dispatch,
        settings: originalState.settings,
        activeModal: null,
      });
    }
  });

  it("toggles Mini-Player via TopBar, Shift+M, and Command Palette, invokes window_set_mini_mode, and preserves navigation state", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const invokeSpy = vi.fn(async (cmd: string, args?: Record<string, unknown>) => {
      if (cmd === "window_set_mini_mode") {
        return Boolean(args?.enabled);
      }
      return undefined;
    });
    const originalState = useSonataStore.getState();
    const originalTauriInternals = window.__TAURI_INTERNALS__;
    const baseSnap = createEmptySnapshot();

    window.__TAURI_INTERNALS__ = { invoke: invokeSpy };
    useSonataStore.setState({
      miniMode: false,
      activeModal: null,
      init: vi.fn().mockResolvedValue(() => {}),
      dispatch: dispatchSpy,
      currentEntry: {
        key: "Album:test-album-1",
        cmd: {
          type: "OpenAlbum",
          album_id: "test-album-1",
          title: "Test Album",
          artist: "Test Artist",
          thumbnail_url: null,
        },
      },
      navBack: [HOME_HISTORY_ENTRY],
      snapshot: {
        ...baseSnap,
        active_nav: { kind: "Album", id: "test-album-1" },
        album_detail: {
          id: "test-album-1",
          title: "Test Album",
          artist: "Test Artist",
          tracks: [],
          is_saved: false,
        },
        paused: true,
        position_secs: 30,
        duration_secs: 180,
        queue: [
          {
            id: "test-track-1",
            title: "Mini Track One",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
        ],
        current_index: 0,
      },
      progress: {
        position_secs: 30,
        duration_secs: 180,
        paused: true,
        loading_track: false,
        playback_speed: 1,
        syncedAtMs: performance.now(),
      },
    });

    try {
      render(<App />);

      // TopBar Mini-Player button enables miniMode and invokes window_set_mini_mode(true)
      const miniBtn = screen.getByRole("button", { name: "Mini-Player" });
      fireEvent.click(miniBtn);

      expect(await screen.findByTestId("mini-player-view")).toBeTruthy();
      expect(invokeSpy).toHaveBeenCalledWith("window_set_mini_mode", { enabled: true }, undefined);
      expect(screen.queryByLabelText("Sidebar navigation")).toBeNull();
      expect(screen.getByText("Mini Track One")).toBeTruthy();
      expect(screen.getByText("0:30 / 3:00")).toBeTruthy();

      // MiniPlayer controls dispatch Prev, Play/Pause, Next, Like, and SeekAbsolute
      fireEvent.click(screen.getByRole("button", { name: "Play" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "TogglePause" });

      fireEvent.click(screen.getByRole("button", { name: "Next track" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "NextTrack" });

      fireEvent.click(screen.getByRole("button", { name: "Previous track" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "PrevTrack" });

      fireEvent.click(screen.getByRole("button", { name: "Like track" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "ToggleLike",
        track: expect.objectContaining({ id: "test-track-1" }),
      });

      const miniSeek = screen.getByRole("slider", { name: "Playback position" });
      vi.spyOn(miniSeek, "getBoundingClientRect").mockReturnValue({
        left: 0,
        top: 0,
        width: 200,
        height: 12,
        right: 200,
        bottom: 12,
        x: 0,
        y: 0,
        toJSON: () => ({}),
      });
      fireEvent.click(miniSeek, { clientX: 100 });
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "SeekAbsolute", secs: 90 });

      // Expand button restores full view & preserves Album navigation state
      invokeSpy.mockClear();
      fireEvent.click(screen.getByRole("button", { name: "Expand window" }));
      expect(await screen.findByLabelText("Sidebar navigation")).toBeTruthy();
      expect(invokeSpy).toHaveBeenCalledWith("window_set_mini_mode", { enabled: false }, undefined);
      expect(useSonataStore.getState().currentEntry.key).toBe("Album:test-album-1");
      expect(useSonataStore.getState().navBack.map((e) => e.key)).toEqual(["Home"]);
      expect(screen.getByText("Test Album")).toBeTruthy();

      // Shift+M toggles Mini-Player without triggering ToggleMute
      dispatchSpy.mockClear();
      invokeSpy.mockClear();
      fireEvent.keyDown(window, { key: "M", shiftKey: true });
      expect(await screen.findByTestId("mini-player-view")).toBeTruthy();
      expect(invokeSpy).toHaveBeenCalledWith("window_set_mini_mode", { enabled: true }, undefined);
      expect(dispatchSpy).not.toHaveBeenCalledWith({ type: "ToggleMute" });

      // Shift+M while typing in an input does NOT toggle Mini-Player
      fireEvent.keyDown(window, { key: "k", ctrlKey: true });
      const paletteInput = await screen.findByRole("combobox", { name: "Command Palette" });
      invokeSpy.mockClear();
      fireEvent.keyDown(paletteInput, { key: "M", shiftKey: true });
      expect(invokeSpy.mock.calls.filter(([cmd]) => cmd === "window_set_mini_mode")).toEqual([]);

      // Command Palette "Toggle Mini-Player" exits mini mode back to full view
      fireEvent.change(paletteInput, { target: { value: "Toggle Mini-Player" } });
      fireEvent.click(screen.getByRole("option", { name: /^Toggle Mini-Player/i }));
      expect(await screen.findByLabelText("Sidebar navigation")).toBeTruthy();
      expect(invokeSpy).toHaveBeenCalledWith("window_set_mini_mode", { enabled: false }, undefined);
    } finally {
      window.__TAURI_INTERNALS__ = originalTauriInternals;
      useSonataStore.setState({
        init: originalState.init,
        dispatch: originalState.dispatch,
        snapshot: originalState.snapshot,
        progress: originalState.progress,
        miniMode: false,
        activeModal: null,
        currentEntry: originalState.currentEntry,
        navBack: originalState.navBack,
        navForward: originalState.navForward,
      });
    }
  });

  it("reorders QueuePanel items via drag-and-drop and dispatches SaveQueueAsPersonalPlaylist from toolbar & modal", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalState = useSonataStore.getState();
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      activeModal: null,
      dispatch: dispatchSpy,
      snapshot: {
        ...baseSnap,
        current_index: 0,
        queue: [
          {
            id: "test-track-0",
            title: "Current Song",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
          {
            id: "test-track-1",
            title: "Upcoming One",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
          {
            id: "test-track-2",
            title: "Upcoming Two",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
          {
            id: "test-track-3",
            title: "Upcoming Three",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            source: "YouTubeMusic",
            liked: false,
            is_explicit: false,
          },
        ],
      },
    });

    try {
      render(
        <>
          <QueuePanel />
          <Modals />
        </>,
      );

      // Drag handle is present on upcoming rows and drag-and-drop dispatches MoveQueueItem
      expect(screen.getAllByLabelText("Drag to reorder")).toHaveLength(3);
      const row1 = screen.getByTestId("queue-upcoming-row-1");
      const row3 = screen.getByTestId("queue-upcoming-row-3");

      fireEvent.dragStart(row1);
      fireEvent.dragOver(row3);
      expect(row3.getAttribute("data-drop-target")).toBe("true");
      fireEvent.drop(row3);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "MoveQueueItem",
        from: 1,
        to: 3,
      });

      // Save Queue as Playlist button opens modal and dispatches SaveQueueAsPersonalPlaylist
      fireEvent.click(screen.getByRole("button", { name: "Save Queue as Playlist" }));
      expect(useSonataStore.getState().activeModal).toEqual({ type: "saveQueueAsPlaylist" });

      const nameInput = await screen.findByPlaceholderText("Playlist name...");
      fireEvent.change(nameInput, { target: { value: "  Test Queue Mix  " } });
      fireEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SaveQueueAsPersonalPlaylist",
        name: "Test Queue Mix",
      });
      expect(useSonataStore.getState().activeModal).toBeNull();
    } finally {
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        snapshot: originalState.snapshot,
        activeModal: null,
      });
    }
  });

  it("exports playlists as M3U8/JSON with Blob download and dispatches DeduplicatePersonalPlaylist on personal playlists", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalState = useSonataStore.getState();
    const originalTauriInternals = window.__TAURI_INTERNALS__;
    const originalCreateObjectUrl = URL.createObjectURL;
    const originalRevokeObjectUrl = URL.revokeObjectURL;

    const createObjectUrlSpy = vi.fn(() => "blob:test-playlist");
    const revokeObjectUrlSpy = vi.fn();
    const anchorClickSpy = vi
      .spyOn(HTMLAnchorElement.prototype, "click")
      .mockImplementation(() => {});
    URL.createObjectURL = createObjectUrlSpy;
    URL.revokeObjectURL = revokeObjectUrlSpy;
    window.__TAURI_INTERNALS__ = undefined;

    const baseSnap = createEmptySnapshot();
    const sampleTracks = [
      {
        id: "test-track-1",
        title: "Test Track One",
        artist: "Test Artist",
        album: "Test Album",
        duration_secs: 185,
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
      },
      {
        id: "local:%2Fmusic%2Ftest-track-2.flac",
        title: "Test Track One",
        artist: "Test Artist",
        album: "Test Album",
        duration_secs: 185,
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
      },
    ];

    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...baseSnap,
        active_nav: { kind: "Playlist", id: "personal:test-pl-1" },
        playlist_id: "personal:test-pl-1",
        playlist_heading: "Test Personal Mix",
        playlist_subtitle: "2 songs",
        playlist_editable: true,
        playlist_tracks: sampleTracks,
      },
    });

    try {
      const m3u8Text = await formatPlaylistExport("Test Personal Mix", sampleTracks, "m3u8");
      expect(m3u8Text).toContain("#EXTM3U");
      expect(m3u8Text).toContain("#PLAYLIST:Test Personal Mix");
      expect(m3u8Text).toContain("#EXT-SONATA-ID:test-track-1");
      expect(m3u8Text).toContain("https://music.youtube.com/watch?v=test-track-1");
      expect(m3u8Text).toContain("/music/test-track-2.flac");

      const jsonText = await formatPlaylistExport("Test Personal Mix", sampleTracks, "json");
      const parsed = JSON.parse(jsonText) as { version: number; name: string; tracks: unknown[] };
      expect(parsed.version).toBe(1);
      expect(parsed.name).toBe("Test Personal Mix");
      expect(parsed.tracks).toHaveLength(2);

      render(<AlbumView mode="playlist" />);

      fireEvent.click(screen.getByRole("button", { name: "Export M3U8" }));
      await waitFor(() => {
        expect(dispatchSpy).toHaveBeenCalledWith({
          type: "ExportPlaylist",
          name: "Test Personal Mix",
          tracks: sampleTracks,
          format: "m3u8",
        });
      });
      expect(createObjectUrlSpy).toHaveBeenCalledTimes(1);
      expect(revokeObjectUrlSpy).toHaveBeenCalledWith("blob:test-playlist");
      expect(screen.getByRole("status").textContent).toContain("Playlist exported");

      fireEvent.click(screen.getByRole("button", { name: "Export JSON" }));
      await waitFor(() => {
        expect(dispatchSpy).toHaveBeenCalledWith({
          type: "ExportPlaylist",
          name: "Test Personal Mix",
          tracks: sampleTracks,
          format: "json",
        });
      });
      expect(createObjectUrlSpy).toHaveBeenCalledTimes(2);
      expect(revokeObjectUrlSpy).toHaveBeenCalledTimes(2);
      expect(anchorClickSpy).toHaveBeenCalledTimes(2);

      fireEvent.click(screen.getByRole("button", { name: "Remove Duplicates" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DeduplicatePersonalPlaylist",
        id: "personal:test-pl-1",
      });

      // Remote playlist keeps export actions and hides personal-only Remove Duplicates
      cleanup();
      useSonataStore.setState({
        snapshot: {
          ...baseSnap,
          active_nav: { kind: "Playlist", id: "PL_remote_test" },
          playlist_id: "PL_remote_test",
          playlist_heading: "Test Remote Playlist",
          playlist_tracks: sampleTracks,
        },
      });
      render(<AlbumView mode="playlist" />);
      expect(screen.getByRole("button", { name: "Export M3U8" })).toBeTruthy();
      expect(screen.getByRole("button", { name: "Export JSON" })).toBeTruthy();
      expect(screen.queryByRole("button", { name: "Remove Duplicates" })).toBeNull();
    } finally {
      anchorClickSpy.mockRestore();
      URL.createObjectURL = originalCreateObjectUrl;
      URL.revokeObjectURL = originalRevokeObjectUrl;
      window.__TAURI_INTERNALS__ = originalTauriInternals;
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        snapshot: originalState.snapshot,
      });
    }
  });

  it("imports M3U8/JSON playlist files in LibraryView and dispatches ImportPersonalPlaylist & Command Palette actions", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalState = useSonataStore.getState();
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      dispatch: dispatchSpy,
      librarySection: "all_playlists",
      activeModal: null,
      snapshot: {
        ...baseSnap,
        active_nav: { kind: "Playlist", id: "personal:test-pl-2" },
        playlist_id: "personal:test-pl-2",
        playlist_heading: "Test Personal Playlist",
      },
    });

    try {
      const { unmount } = render(<LibraryView />);
      const fileInput = screen.getByTestId("library-import-playlist-input") as HTMLInputElement;
      expect(fileInput.accept).toBe(".m3u8,.m3u,.json");

      const m3uContent = "#EXTM3U\n#EXTINF:180,Test Artist - Test Song\nhttps://music.youtube.com/watch?v=test-track-1\n";
      const validFile = new File([m3uContent], "Test Imported Mix.m3u8", {
        type: "application/vnd.apple.mpegurl",
      });
      fireEvent.change(fileInput, { target: { files: [validFile] } });

      await waitFor(() => {
        expect(dispatchSpy).toHaveBeenCalledWith({
          type: "ImportPersonalPlaylist",
          content: m3uContent,
          fallback_name: "Test Imported Mix",
        });
      });

      // Oversized file (> 16 MiB) is rejected with localized alert without dispatching
      dispatchSpy.mockClear();
      const oversizedFile = new File(["x"], "too-big.json", { type: "application/json" });
      Object.defineProperty(oversizedFile, "size", { value: MAX_PLAYLIST_IMPORT_BYTES + 1 });
      fireEvent.change(fileInput, { target: { files: [oversizedFile] } });
      expect(await screen.findByRole("alert")).toBeTruthy();
      expect(dispatchSpy).not.toHaveBeenCalled();

      unmount();

      // Command Palette includes Import Playlist and personal-only Remove Duplicates
      const en = getStrings("en");
      const sectionsPersonal = buildCommandPaletteSections({
        snapshot: useSonataStore.getState().snapshot,
        settings: originalState.settings,
        query: "",
        t: en,
        queueOpen: true,
        immersiveOpen: false,
      });
      const playlistActionIds =
        sectionsPersonal.find((s) => s.id === "themeNav")?.items.map((i) => i.id) ?? [];
      expect(playlistActionIds).toContain("import-playlist");
      expect(playlistActionIds).toContain("deduplicate-personal-playlist");

      const sectionsHome = buildCommandPaletteSections({
        snapshot: baseSnap,
        settings: originalState.settings,
        query: "",
        t: en,
        queueOpen: true,
        immersiveOpen: false,
      });
      const homePlaylistIds =
        sectionsHome.find((s) => s.id === "themeNav")?.items.map((i) => i.id) ?? [];
      expect(homePlaylistIds).toContain("import-playlist");
      expect(homePlaylistIds).not.toContain("deduplicate-personal-playlist");

      // Executing Remove Duplicates from Command Palette dispatches DeduplicatePersonalPlaylist
      useSonataStore.setState({ activeModal: { type: "commandPalette" } });
      render(<CommandPalette />);
      const paletteInput = await screen.findByRole("combobox", { name: "Command Palette" });
      fireEvent.change(paletteInput, { target: { value: "Remove Duplicates" } });
      fireEvent.click(screen.getByRole("option", { name: /^Remove Duplicates/i }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DeduplicatePersonalPlaylist",
        id: "personal:test-pl-2",
      });

      // Executing Import Playlist from Command Palette navigates to Library Playlists
      useSonataStore.setState({ activeModal: { type: "commandPalette" }, librarySection: "albums" });
      render(<CommandPalette />);
      const importQueryInput = await screen.findByRole("combobox", { name: "Command Palette" });
      fireEvent.change(importQueryInput, { target: { value: "Import Playlist" } });
      fireEvent.click(screen.getByRole("option", { name: /^Import Playlist/i }));
      expect(useSonataStore.getState().currentEntry.key).toBe("Library:all_playlists");
      expect(useSonataStore.getState().librarySection).toBe("all_playlists");
    } finally {
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        snapshot: originalState.snapshot,
        librarySection: originalState.librarySection,
        activeModal: null,
        currentEntry: originalState.currentEntry,
        navBack: originalState.navBack,
        navForward: originalState.navForward,
      });
    }
  });

  it("defaults automix_enabled to false and dispatches ToggleAutomix, DownloadAutomixModels, and DeleteAutomixModels", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    expect(baseSnap.config.automix_enabled).toBe(false);
    expect(baseSnap.automix_models_ready).toBe(false);
    expect(baseSnap.automix_models_downloading).toBe(false);

    useSonataStore.setState({
      snapshot: baseSnap,
      dispatch: dispatchSpy,
    });

    try {
      const { rerender } = render(<SettingsView />);

      const automixSwitch = screen.getByRole("switch", { name: "Automix (Beat-Aligned)" });
      expect(automixSwitch.getAttribute("aria-checked")).toBe("false");
      fireEvent.click(automixSwitch);
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "ToggleAutomix" });

      expect(screen.getByTestId("automix-models-status").textContent).toContain("Not downloaded");
      fireEvent.click(screen.getByRole("button", { name: "Download models" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "DownloadAutomixModels" });

      useSonataStore.setState({
        snapshot: {
          ...baseSnap,
          automix_models_ready: true,
          automix_models_total_bytes: 25 * 1024 * 1024,
          config: { ...baseSnap.config, automix_enabled: true },
        },
      });
      rerender(<SettingsView />);

      expect(screen.getByTestId("automix-models-status").textContent).toContain("Ready");
      fireEvent.click(screen.getByRole("button", { name: "Delete models" }));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "DeleteAutomixModels" });
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("renders Mixing indicator pill with BPM glide and LoopMix badge when active and hides when null", () => {
    const baseSnap = createEmptySnapshot();
    useSonataStore.setState({ snapshot: { ...baseSnap, mixing_state: null } });

    const { rerender } = render(<PlayerDock />);
    expect(screen.queryByTestId("mixing-indicator-pill")).toBeNull();

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        mixing_state: {
          active: true,
          kind: "loop_mix",
          outgoing_title: "Test Track A",
          incoming_title: "Test Track B",
          progress: 0.5,
          duration_secs: 8,
          out_bpm: 124,
          in_bpm: 126,
          current_tempo_ratio: 0.99,
          loop_bars: 4,
        },
      },
    });
    rerender(<PlayerDock />);

    const pill = screen.getByTestId("mixing-indicator-pill");
    expect(pill.textContent).toContain("Mixing");
    expect(pill.textContent).toContain("4-bar LoopMix");
    expect(pill.textContent).toContain("124 → 126 BPM");

    useSonataStore.setState({ snapshot: { ...baseSnap, mixing_state: null } });
    rerender(<PlayerDock />);
    expect(screen.queryByTestId("mixing-indicator-pill")).toBeNull();
  });

  it("uses original playlist index when removing a filtered track in AlbumView", async () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const originalDispatch = useSonataStore.getState().dispatch;
    const baseSnap = createEmptySnapshot();

    const tracks = [
      {
        id: "test-track-1",
        title: "Alpha Song",
        artist: "Test Artist",
        album: "Test Album",
        album_id: null,
        duration_secs: 200,
        thumbnail_url: null,
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
        set_video_id: "sv-1",
        audio_badge: null,
      },
      {
        id: "test-track-2",
        title: "Beta Song",
        artist: "Test Artist",
        album: "Test Album",
        album_id: null,
        duration_secs: 180,
        thumbnail_url: null,
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
        set_video_id: "sv-2",
        audio_badge: null,
      },
      {
        id: "test-track-3",
        title: "Gamma Song",
        artist: "Test Artist",
        album: "Test Album",
        album_id: null,
        duration_secs: 150,
        thumbnail_url: null,
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
        set_video_id: "sv-3",
        audio_badge: null,
      },
    ];

    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...baseSnap,
        playlist_id: "PL_TEST",
        playlist_heading: "Test Playlist",
        playlist_editable: true,
        playlist_tracks: tracks,
      },
    });

    try {
      render(<AlbumView mode="playlist" />);

      const filterInput = screen.getByPlaceholderText("Filter tracks...");
      fireEvent.change(filterInput, { target: { value: "Gamma" } });

      expect(screen.queryByText("Alpha Song")).toBeNull();
      const gammaTitle = screen.getByText("Gamma Song");

      // Playing the filtered row still uses filtered index 0 with the filtered track list.
      fireEvent.click(gammaTitle);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "PlayTracks",
        tracks: [tracks[2]],
        start_index: 0,
        shuffle: false,
      });

      dispatchSpy.mockClear();
      fireEvent.contextMenu(gammaTitle);
      const removeItem = await screen.findByText("Remove from Playlist");
      fireEvent.click(removeItem);

      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "RemoveTrackFromPlaylist",
        index: 2,
      });
    } finally {
      useSonataStore.setState({ dispatch: originalDispatch });
    }
  });

  it("treats snapshot.liked_track_ids as source of truth in PlayerDock even when track.liked is stale", () => {
    const baseSnap = createEmptySnapshot();
    const staleLikedTrack = {
      id: "test-track-stale",
      title: "Test Song",
      artist: "Test Artist",
      album: "Test Album",
      album_id: null,
      duration_secs: 200,
      thumbnail_url: null,
      source: "YouTubeMusic" as const,
      liked: true,
      is_explicit: false,
      set_video_id: null,
      audio_badge: null,
    };

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        queue: [staleLikedTrack],
        current_index: 0,
        liked_track_ids: [],
      },
    });

    const { rerender } = render(<PlayerDock />);
    const unlikedBtn = screen.getByRole("button", { name: "Like track" });
    expect(unlikedBtn.className).not.toContain("text-[var(--accent)]");

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        queue: [staleLikedTrack],
        current_index: 0,
        liked_track_ids: ["test-track-stale"],
      },
    });
    rerender(<PlayerDock />);
    const likedBtn = screen.getByRole("button", { name: "Like track" });
    expect(likedBtn.className).toContain("text-[var(--accent)]");
  });

  it("keeps WindowControls visible in TopBar when Queue is open in compact overlay mode", () => {
    const originalState = useSonataStore.getState();
    useSonataStore.setState({
      showWindowControls: true,
      queueOpen: true,
    });

    try {
      const { rerender } = render(<TopBar isCompactQueue={true} />);
      expect(screen.getByRole("button", { name: "Close window" })).toBeTruthy();

      rerender(<TopBar isCompactQueue={false} />);
      expect(screen.queryByRole("button", { name: "Close window" })).toBeNull();
    } finally {
      useSonataStore.setState({
        showWindowControls: originalState.showWindowControls,
        queueOpen: originalState.queueOpen,
      });
    }
  });

  it("strips and decodes file:// URLs in resolveArtworkSrc before calling convertFileSrc", () => {
    expect(fileUrlToLocalPath("file:///home/user/.cache/sonata/art/webdav/a%20b.jpg")).toBe(
      "/home/user/.cache/sonata/art/webdav/a b.jpg",
    );
    expect(fileUrlToLocalPath("file:///C:/Users/test/a%20b.jpg")).toBe("C:/Users/test/a b.jpg");

    const originalTauriInternals = window.__TAURI_INTERNALS__;
    const convertSpy = vi.fn(
      (filePath: string) => `http://asset.localhost/${encodeURIComponent(filePath)}`,
    );
    window.__TAURI_INTERNALS__ = { invoke: vi.fn(), convertFileSrc: convertSpy };
    try {
      const converted = resolveArtworkSrc("file:///home/user/.cache/sonata/art/webdav/a%20b.jpg");
      expect(convertSpy).toHaveBeenCalledWith(
        "/home/user/.cache/sonata/art/webdav/a b.jpg",
        "asset",
      );
      expect(converted).toBe(
        "http://asset.localhost/%2Fhome%2Fuser%2F.cache%2Fsonata%2Fart%2Fwebdav%2Fa%20b.jpg",
      );
      expect(converted).not.toContain("file%3A");
      expect(converted).not.toContain("file://");
    } finally {
      window.__TAURI_INTERNALS__ = originalTauriInternals;
    }
  });

  it("opens pinned artists as Artist in non-English locales and via UC fallback", () => {
    const originalState = useSonataStore.getState();
    const dispatchSpy = vi.fn(async () => {});
    const baseSnap = createEmptySnapshot();
    useSonataStore.setState({
      dispatch: dispatchSpy,
      librarySection: "pins",
      snapshot: {
        ...baseSnap,
        config: { ...baseSnap.config, language: "tr" },
      },
      settings: {
        ...originalState.settings,
        pinned_collections: [
          {
            id: "artist-custom-1",
            title: "Test Artist Explicit",
            subtitle: "Sanatçı",
            thumbnail_url: null,
            is_album: false,
            is_artist: true,
          },
          {
            id: "UClegacy123456",
            title: "Test Artist Legacy",
            subtitle: "Исполнитель",
            thumbnail_url: null,
            is_album: false,
          },
        ],
      },
    });

    try {
      render(<LibraryView />);
      fireEvent.click(screen.getByText("Test Artist Explicit"));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "OpenArtist",
        id: "artist-custom-1",
      });

      dispatchSpy.mockClear();
      fireEvent.click(screen.getByText("Test Artist Legacy"));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "OpenArtist",
        id: "UClegacy123456",
      });
    } finally {
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        librarySection: originalState.librarySection,
        snapshot: originalState.snapshot,
        settings: originalState.settings,
      });
    }
  });

  it("submits Jellyfin api_key and WebDAV bearer_token when username is blank in serverEditor", async () => {
    const originalState = useSonataStore.getState();
    const dispatchSpy = vi.fn(async () => {});
    useSonataStore.setState({
      dispatch: dispatchSpy,
      activeModal: { type: "serverEditor" },
    });

    try {
      render(<Modals />);
      // Default serverKind is Jellyfin; fill name, url, secret with blank username.
      fireEvent.change(screen.getByPlaceholderText("Display Name (e.g. Home Navidrome)"), {
        target: { value: "My Jellyfin" },
      });
      fireEvent.change(screen.getByPlaceholderText("https://music.example.com"), {
        target: { value: "https://jf.example.com" },
      });
      fireEvent.change(screen.getByPlaceholderText("Password / API token"), {
        target: { value: "jf-api-token-1" },
      });
      fireEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SaveServerProfile",
        name: "My Jellyfin",
        kind: "Jellyfin",
        base_url: "https://jf.example.com",
        username: null,
        password: null,
        api_key: "jf-api-token-1",
        bearer_token: null,
        allow_insecure_lan_http: false,
      });

      // Re-open for WebDAV bearer token and also verify username+password stays password.
      dispatchSpy.mockClear();
      useSonataStore.setState({ activeModal: { type: "serverEditor" } });
      const combo = await screen.findByRole("combobox");
      fireEvent.click(combo);
      fireEvent.click(await screen.findByRole("option", { name: "WebDAV" }));
      fireEvent.change(screen.getByPlaceholderText("Display Name (e.g. Home Navidrome)"), {
        target: { value: "My WebDAV" },
      });
      fireEvent.change(screen.getByPlaceholderText("https://music.example.com"), {
        target: { value: "https://dav.example.com" },
      });
      fireEvent.change(screen.getByPlaceholderText("Username (optional)"), {
        target: { value: "" },
      });
      fireEvent.change(screen.getByPlaceholderText("Password / API token"), {
        target: { value: "dav-bearer-1" },
      });
      fireEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SaveServerProfile",
        name: "My WebDAV",
        kind: "WebDav",
        base_url: "https://dav.example.com",
        username: null,
        password: null,
        api_key: null,
        bearer_token: "dav-bearer-1",
        allow_insecure_lan_http: false,
      });
    } finally {
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        activeModal: originalState.activeModal,
      });
    }
  });

  it("dispatches a single DownloadCollection command for Download All in AlbumView and ArtistView", () => {
    const originalState = useSonataStore.getState();
    const dispatchSpy = vi.fn(async () => {});
    const baseSnap = createEmptySnapshot();
    const tracks = [
      {
        id: "test-track-1",
        title: "Track One",
        artist: "Test Artist",
        album: "Test Album",
        album_id: "alb-1",
        duration_secs: 180,
        thumbnail_url: "https://example.com/1.jpg",
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
        set_video_id: null,
        audio_badge: null,
      },
      {
        id: "test-track-2",
        title: "Track Two",
        artist: "Test Artist",
        album: "Test Album",
        album_id: "alb-1",
        duration_secs: 200,
        thumbnail_url: "https://example.com/2.jpg",
        source: "YouTubeMusic" as const,
        liked: false,
        is_explicit: false,
        set_video_id: null,
        audio_badge: null,
      },
    ];

    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...baseSnap,
        artist_page: {
          id: "art-1",
          name: "Test Artist",
          thumbnail_url: "https://example.com/art.jpg",
          top_tracks: tracks,
          albums: [],
          singles: [],
          playlists: [],
          related_artists: [],
        },
        album_detail: {
          id: "alb-1",
          title: "Test Album",
          artist: "Test Artist",
          thumbnail_url: "https://example.com/alb.jpg",
          tracks,
          is_saved: false,
        },
      },
    });

    try {
      const { unmount } = render(<ArtistView />);
      fireEvent.click(screen.getByRole("button", { name: "Download All" }));
      expect(dispatchSpy).toHaveBeenCalledTimes(1);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DownloadCollection",
        collection_id: "art-1",
        title: "Test Artist",
        source: "YouTubeMusic",
        artwork_url: "https://example.com/art.jpg",
        tracks,
      });
      unmount();

      dispatchSpy.mockClear();
      render(<AlbumView mode="album" />);
      // Open album options menu and click Download All
      const allButtons = screen.getAllByRole("button");
      const menuTrigger = allButtons.find((btn) => btn.getAttribute("aria-haspopup") === "menu");
      expect(menuTrigger).toBeTruthy();
      fireEvent.pointerDown(menuTrigger!);
      fireEvent.click(screen.getByText("Download All"));
      expect(dispatchSpy).toHaveBeenCalledTimes(1);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DownloadCollection",
        collection_id: "alb-1",
        title: "Test Album",
        source: "YouTubeMusic",
        artwork_url: "https://example.com/alb.jpg",
        tracks,
      });
    } finally {
      useSonataStore.setState({
        dispatch: originalState.dispatch,
        snapshot: originalState.snapshot,
      });
    }
  });

  it("recovers pendingNavKey after stale timeout and keeps O(1) track set helpers consistent", () => {
    const baseSnap = createEmptySnapshot();
    const pendingSince = 10_000;
    const settled = useSonataStore.getState();

    // Pending transition holds against quick stale snapshots within PENDING_NAV_STALE_MS.
    const hold = applySnapshotNavTransition(
      {
        currentEntry: { key: "home", librarySection: "albums", cmd: { type: "Navigate", target: { kind: "Home" } } },
        navBack: [],
        navForward: [],
        pendingNavKey: "search",
        pendingNavSetAtMs: pendingSince,
        librarySection: "albums",
      },
      { ...baseSnap, active_nav: { kind: "Explore" } },
      pendingSince + 500,
    );
    expect(hold.pendingNavKey).toBe("search");
    expect(hold.currentEntry.key).toBe("home");

    // Once PENDING_NAV_STALE_MS expires, incoming navigation settles cleanly instead of deadlocking.
    const expired = applySnapshotNavTransition(
      {
        currentEntry: { key: "home", librarySection: "albums", cmd: { type: "Navigate", target: { kind: "Home" } } },
        navBack: [],
        navForward: [],
        pendingNavKey: "search",
        pendingNavSetAtMs: pendingSince,
        librarySection: "albums",
      },
      { ...baseSnap, active_nav: { kind: "Explore" } },
      pendingSince + 4000,
    );
    expect(expired.pendingNavKey).toBeNull();
    expect(expired.currentEntry.key).toBe("Explore");

    // Direct setState snapshot fallback stays consistent with derived Set helpers.
    const nextLiked = ["test-track-1"];
    const nextDownloaded = ["test-track-2"];
    useSonataStore.setState({
      snapshot: { ...baseSnap, liked_track_ids: nextLiked, downloaded_track_ids: nextDownloaded },
      likedTrackIdsRef: nextLiked,
      likedTrackIdsSet: new Set(nextLiked),
      downloadedTrackIdsRef: nextDownloaded,
      downloadedTrackIdsSet: new Set(nextDownloaded),
    });
    const afterSet = useSonataStore.getState();
    expect(afterSet.likedTrackIdsSet.has("test-track-1")).toBe(true);
    expect(afterSet.downloadedTrackIdsSet.has("test-track-2")).toBe(true);
    useSonataStore.setState({
      snapshot: settled.snapshot,
      likedTrackIdsRef: settled.likedTrackIdsRef,
      likedTrackIdsSet: settled.likedTrackIdsSet,
      downloadedTrackIdsRef: settled.downloadedTrackIdsRef,
      downloadedTrackIdsSet: settled.downloadedTrackIdsSet,
    });
  });

  it("short-circuits CommandPalette section generation while closed", () => {
    const prevModal = useSonataStore.getState().activeModal;
    useSonataStore.setState({ activeModal: null });
    try {
      render(<CommandPalette />);
      expect(screen.queryByRole("listbox")).toBeNull();
    } finally {
      useSonataStore.setState({ activeModal: prevModal });
    }
  });

  it("syncs SearchView input on external search_query changes and resets AlbumView filters between collections", () => {
    const original = useSonataStore.getState().snapshot;
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      snapshot: { ...baseSnap, search_query: "first query" },
    });
    const { rerender, unmount } = render(<SearchView />);
    const input = screen.getByPlaceholderText("Search songs, albums, artists...") as HTMLInputElement;
    expect(input.value).toBe("first query");

    useSonataStore.setState({
      snapshot: { ...baseSnap, search_query: "updated query" },
    });
    rerender(<SearchView />);
    expect(input.value).toBe("updated query");
    unmount();

    const makeTrack = (id: string, title: string) => ({
      id,
      title,
      artist: "Test Artist",
      album: "Test Album",
      duration_secs: 180,
      liked: false,
      is_explicit: false,
      source: "YouTubeMusic" as const,
    });

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        active_nav: { kind: "Playlist", id: "pl-1" },
        playlist_id: "pl-1",
        playlist_heading: "Playlist One",
        playlist_subtitle: "YouTube Music",
        playlist_tracks: [makeTrack("test-track-1", "Alpha")],
      },
    });
    const albumRender = render(<AlbumView mode="playlist" />);
    const filterInput = screen.getByPlaceholderText("Filter tracks...") as HTMLInputElement;
    fireEvent.change(filterInput, { target: { value: "Alpha" } });
    expect(filterInput.value).toBe("Alpha");
    // Playlist subtitle must not render as a dead interactive button.
    expect(screen.queryByRole("button", { name: "YouTube Music" })).toBeNull();

    useSonataStore.setState({
      snapshot: {
        ...baseSnap,
        active_nav: { kind: "Playlist", id: "pl-2" },
        playlist_id: "pl-2",
        playlist_heading: "Playlist Two",
        playlist_subtitle: "YouTube Music",
        playlist_tracks: [makeTrack("test-track-2", "Beta")],
      },
    });
    albumRender.rerender(<AlbumView mode="playlist" />);
    expect(filterInput.value).toBe("");
    expect(screen.getByText("Beta")).toBeTruthy();

    useSonataStore.setState({ snapshot: original });
  });

  it("ignores global Space and arrow shortcuts when focus is inside interactive controls or sliders", () => {
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const original = useSonataStore.getState();
    const baseSnap = createEmptySnapshot();

    useSonataStore.setState({
      dispatch: dispatchSpy,
      init: vi.fn().mockResolvedValue(() => {}),
      snapshot: {
        ...baseSnap,
        queue: [
          {
            id: "test-track-1",
            title: "Test Track",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 200,
            liked: false,
            is_explicit: false,
            source: "YouTubeMusic",
          },
        ],
        current_index: 0,
      },
    });

    try {
      render(<App />);
      dispatchSpy.mockClear();

      const sliderThumb = screen.getByLabelText("Playback position").querySelector('[role="slider"]') as HTMLElement;
      expect(sliderThumb).toBeTruthy();
      fireEvent.keyDown(sliderThumb, { key: "ArrowRight" });
      expect(dispatchSpy).not.toHaveBeenCalledWith({ type: "SeekRelative", secs: 5 });

      const playBtn = screen.getByRole("button", { name: "Play" });
      fireEvent.keyDown(playBtn, { code: "Space", key: " " });
      expect(dispatchSpy).not.toHaveBeenCalledWith({ type: "TogglePause" });
    } finally {
      useSonataStore.setState({
        dispatch: original.dispatch,
        init: original.init,
        snapshot: original.snapshot,
      });
    }
  });

  it("renders editPlaylist and prefilled serverEditor modals with existing profile id", () => {
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn(async () => {});
    useSonataStore.setState({
      dispatch: dispatchSpy,
      activeModal: {
        type: "editPlaylist",
        playlistId: "personal:test-pl-1",
        currentTitle: "Original Mix",
      },
    });

    try {
      const { rerender } = render(<Modals />);
      const titleInput = screen.getByDisplayValue("Original Mix") as HTMLInputElement;
      fireEvent.change(titleInput, { target: { value: "Renamed Mix" } });
      fireEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "EditPlaylist",
        playlist_id: "personal:test-pl-1",
        title: "Renamed Mix",
      });

      dispatchSpy.mockClear();
      useSonataStore.setState({
        activeModal: {
          type: "serverEditor",
          profile: {
            id: "srv-test-1",
            name: "Home Navidrome",
            kind: "Subsonic",
            base_url: "https://navidrome.example.com",
            username: "tester",
            library_ids: [],
            enabled: true,
          },
        },
      });
      rerender(<Modals />);
      expect(screen.getByDisplayValue("Home Navidrome")).toBeTruthy();
      expect(screen.getByDisplayValue("https://navidrome.example.com")).toBeTruthy();
      fireEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        id: "srv-test-1",
        type: "SaveServerProfile",
        name: "Home Navidrome",
        kind: "Subsonic",
        base_url: "https://navidrome.example.com",
        username: "tester",
        password: null,
        api_key: null,
        bearer_token: null,
        allow_insecure_lan_http: false,
      });
    } finally {
      useSonataStore.setState({
        dispatch: original.dispatch,
        activeModal: original.activeModal,
      });
    }
  });
});

describe("Delta snapshots and debounced/throttled IPC controls", () => {
  it("applySnapshotDelta preserves untouched collection references across unrelated playback updates", () => {
    const base = createEmptySnapshot();
    base.liked_track_ids = ["test-track-1", "test-track-2"];
    base.queue = [
      {
        id: "test-track-1",
        title: "Test Track",
        artist: "Test Artist",
        album: "Test Album",
        duration_secs: 200,
        liked: true,
        is_explicit: false,
        source: "YouTubeMusic",
      },
    ];

    const updated = applySnapshotDelta(base, {
      snapshot_revision: 2,
      revisions: {
        config: 0,
        status: 0,
        auth: 0,
        playlists: 0,
        home: 0,
        explore: 0,
        radio: 0,
        history: 0,
        search: 0,
        detail: 0,
        liked: 0,
        queue: 0,
        playback: 1,
        audio: 0,
        lyrics: 0,
        downloads: 0,
        servers: 0,
        local: 0,
        stats: 0,
        connect: 0,
      },
      playback: {
        current_index: 0,
        paused: false,
        muted: false,
        position_secs: 15,
        duration_secs: 200,
        volume: 85,
        shuffle: false,
        repeat: "off",
        autoplay: true,
        stream_badge: "Opus 160k",
        upgrading_quality: false,
        loading_track: false,
        playback_speed: 1.0,
        skip_silence: false,
        bit_transparent_dsp: true,
        sleep_timer_remaining_secs: null,
        video_mode: false,
        video_loading: false,
        has_music_video_candidate: false,
        available_video_qualities: [],
        art_path: null,
        ambient_rgb: [28, 28, 34],
        has_motion_cover: false,
        motion_cover_path: null,
        mixing_state: null,
      },
    });

    expect(updated.paused).toBe(false);
    expect(updated.position_secs).toBe(15);
    expect(updated.liked_track_ids).toBe(base.liked_track_ids);
    expect(updated.queue).toBe(base.queue);
    expect(updated.ytm_playlists).toBe(base.ytm_playlists);
  });

  it("debounces FetchSearchSuggestions in SearchView until typing pauses", () => {
    vi.useFakeTimers();
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    useSonataStore.setState({
      snapshot: createEmptySnapshot(),
      dispatch: dispatchSpy,
    });

    try {
      render(<SearchView />);
      const input = screen.getByPlaceholderText(getStrings("en").searchPlaceholder);
      fireEvent.change(input, { target: { value: "te" } });
      fireEvent.change(input, { target: { value: "tes" } });
      fireEvent.change(input, { target: { value: "test" } });

      expect(dispatchSpy).not.toHaveBeenCalled();
      vi.advanceTimersByTime(199);
      expect(dispatchSpy).not.toHaveBeenCalled();

      vi.advanceTimersByTime(1);
      expect(dispatchSpy).toHaveBeenCalledTimes(1);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "FetchSearchSuggestions",
        query: "test",
      });
    } finally {
      vi.useRealTimers();
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
      });
    }
  });

  it("coalesces rapid slider updates while firing leading and trailing commits", () => {
    vi.useFakeTimers();
    try {
      const fn = vi.fn();
      const throttle = createLeadingTrailingThrottle(fn, 60);

      throttle.call(10);
      expect(fn).toHaveBeenCalledTimes(1);
      expect(fn).toHaveBeenLastCalledWith(10);

      throttle.call(20);
      throttle.call(30);
      throttle.call(40);
      expect(fn).toHaveBeenCalledTimes(1);

      vi.advanceTimersByTime(60);
      expect(fn).toHaveBeenCalledTimes(2);
      expect(fn).toHaveBeenLastCalledWith(40);

      throttle.flush(50);
      expect(fn).toHaveBeenCalledTimes(3);
      expect(fn).toHaveBeenLastCalledWith(50);

      const debouncedFn = vi.fn();
      const debounced = createDebouncedCallback(debouncedFn, 150);
      debounced.call("a");
      debounced.call("ab");
      debounced.cancel();
      vi.advanceTimersByTime(200);
      expect(debouncedFn).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it("exposes playlist edit, delete confirmation, track reordering, and auto-download liked toggle", () => {
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const setModalSpy = vi.fn();
    const base = createEmptySnapshot();
    const testTracks = [
      {
        id: "test-track-1",
        title: "First Track",
        artist: "Test Artist",
        album: "Test Album",
        album_id: null,
        duration_secs: 120,
        thumbnail_url: null,
        liked: false,
        is_explicit: false,
        source: "YouTubeMusic" as const,
      },
      {
        id: "test-track-2",
        title: "Second Track",
        artist: "Test Artist",
        album: "Test Album",
        album_id: null,
        duration_secs: 150,
        thumbnail_url: null,
        liked: false,
        is_explicit: false,
        source: "YouTubeMusic" as const,
      },
    ];
    useSonataStore.setState({
      snapshot: {
        ...base,
        active_nav: { kind: "Playlist", id: "personal:test-edit-1" },
        playlist_id: "personal:test-edit-1",
        playlist_heading: "Test Mix",
        playlist_editable: true,
        playlist_tracks: testTracks,
      },
      dispatch: dispatchSpy,
      setModal: setModalSpy,
    });

    try {
      render(<AlbumView mode="playlist" />);
      const en = getStrings("en");
      fireEvent.click(screen.getByRole("button", { name: en.editLabel }));
      expect(setModalSpy).toHaveBeenCalledWith({
        type: "editPlaylist",
        playlistId: "personal:test-edit-1",
        currentTitle: "Test Mix",
        isPersonal: true,
      });

      const grip = screen.getAllByLabelText(en.dragToReorder)[1];
      const targetRow = grip.closest("div");
      const firstGrip = screen.getAllByLabelText(en.dragToReorder)[0];
      const firstRow = firstGrip.closest("div");
      expect(targetRow).toBeTruthy();
      expect(firstRow).toBeTruthy();
      fireEvent.dragStart(targetRow!);
      fireEvent.dragOver(firstRow!);
      fireEvent.drop(firstRow!);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "ReorderPersonalPlaylistTrack",
        playlist_id: "personal:test-edit-1",
        from_index: 1,
        to_index: 0,
      });

      // Reordering handles disappear while filter text is active
      fireEvent.change(screen.getByPlaceholderText(en.filterTracks), {
        target: { value: "First" },
      });
      expect(screen.queryByLabelText(en.dragToReorder)).toBeNull();

      cleanup();
      useSonataStore.setState({
        dispatch: dispatchSpy,
        setModal: original.setModal,
        activeModal: {
          type: "deletePlaylist",
          playlistId: "personal:test-edit-1",
          title: "Test Mix",
        },
      });
      render(<Modals />);
      fireEvent.click(screen.getByRole("button", { name: en.deletePlaylist }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DeletePersonalPlaylist",
        id: "personal:test-edit-1",
      });

      cleanup();
      useSonataStore.setState({
        snapshot: base,
        dispatch: dispatchSpy,
      });
      render(<SettingsView />);
      const likedSwitch = screen.getByRole("switch", { name: en.autoDownloadLiked });
      fireEvent.click(likedSwitch);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SetAutoDownloadLiked",
        enabled: true,
      });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
        setModal: original.setModal,
        activeModal: original.activeModal,
      });
    }
  });

  it("toggles synced playlist action in AlbumView from Download All to Remove downloaded playlist", () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const tracks = [
      {
        id: "test-pl-track-1",
        title: "Test Track 1",
        artist: "Test Artist",
        album: "Test Album",
        duration_secs: 180,
        thumbnail_url: null,
        source: "YouTubeMusic" as const,
        audio_badge: null,
        set_video_id: null,
        liked: false,
        album_id: null,
        is_explicit: false,
      },
    ];
    const base = createEmptySnapshot();
    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...base,
        active_nav: { kind: "Playlist", id: "PL_SYNCED" },
        playlist_id: "PL_SYNCED",
        playlist_heading: "Offline Playlist",
        playlist_tracks: tracks,
        synced_collection_ids: ["PL_SYNCED"],
      },
    });
    try {
      render(<AlbumView mode="playlist" />);
      const allButtons = screen.getAllByRole("button");
      const menuTrigger = allButtons.find((btn) => btn.getAttribute("aria-haspopup") === "menu");
      expect(menuTrigger).toBeTruthy();
      fireEvent.pointerDown(menuTrigger!);
      expect(screen.queryByText(en.downloadAll)).toBeNull();
      fireEvent.click(screen.getByText(en.removePlaylistDownloads));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "RemoveDownloadedCollection",
        collection_id: "PL_SYNCED",
      });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
      });
    }
  });

  it("submits YTM playlist cover image, description, and privacy from redesigned editPlaylist modal", async () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn(async () => {});
    const base = createEmptySnapshot();
    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...base,
        active_nav: { kind: "Playlist", id: "VLPL_YTM_EDIT" },
        playlist_id: "VLPL_YTM_EDIT",
        playlist_heading: "My YTM Mix",
        playlist_editable: true,
        playlist_tracks: [
          {
            id: "test-ytm-1",
            title: "Track One",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            thumbnail_url: null,
            source: "YouTubeMusic" as const,
            audio_badge: null,
            set_video_id: "set-1",
            liked: false,
            album_id: null,
            is_explicit: false,
          },
          {
            id: "test-ytm-2",
            title: "Track Two",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 200,
            thumbnail_url: null,
            source: "YouTubeMusic" as const,
            audio_badge: null,
            set_video_id: "set-2",
            liked: false,
            album_id: null,
            is_explicit: false,
          },
        ],
      },
      activeModal: {
        type: "editPlaylist",
        playlistId: "VLPL_YTM_EDIT",
        currentTitle: "My YTM Mix",
        isPersonal: false,
      },
    });

    try {
      render(<Modals />);

      // Reorder second track up directly inside the editPlaylist modal
      fireEvent.click(screen.getByRole("button", { name: `${en.moveTrackUp} Track Two` }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "ReorderPlaylistTrack",
        playlist_id: "VLPL_YTM_EDIT",
        from_index: 1,
        to_index: 0,
      });

      const fileInput = screen.getByLabelText(en.playlistCoverLabel) as HTMLInputElement;
      const samplePng = new File([new Uint8Array([137, 80, 78, 71])], "cover.png", {
        type: "image/png",
      });
      fireEvent.change(fileInput, { target: { files: [samplePng] } });

      await waitFor(() => {
        expect(screen.getByRole("button", { name: en.clearCoverSelection })).toBeTruthy();
      });

      const titleInput = screen.getByLabelText(en.playlistTitleLabel) as HTMLInputElement;
      fireEvent.change(titleInput, { target: { value: "Updated YTM Mix" } });
      const descInput = screen.getByLabelText(en.playlistDescriptionLabel) as HTMLTextAreaElement;
      fireEvent.change(descInput, { target: { value: "Late night rotation" } });
      fireEvent.click(screen.getByRole("button", { name: en.playlistPrivacyUnlisted }));

      fireEvent.click(screen.getByRole("button", { name: en.save }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "EditPlaylist",
        playlist_id: "VLPL_YTM_EDIT",
        title: "Updated YTM Mix",
        description: "Late night rotation",
        privacy: "UNLISTED",
        cover_base64: "iVBORw==",
        cover_mime: "image/png",
      });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
        activeModal: original.activeModal,
      });
    }
  });

  it("dispatches ReorderPlaylistTrack when reordering an editable YTM playlist in AlbumView", () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const base = createEmptySnapshot();
    useSonataStore.setState({
      dispatch: dispatchSpy,
      snapshot: {
        ...base,
        active_nav: { kind: "Playlist", id: "VLPL_REORDER" },
        playlist_id: "VLPL_REORDER",
        playlist_heading: "Editable YTM Mix",
        playlist_editable: true,
        playlist_tracks: [
          {
            id: "test-ytm-a",
            title: "First YTM",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 180,
            thumbnail_url: null,
            source: "YouTubeMusic" as const,
            audio_badge: null,
            set_video_id: "set-a",
            liked: false,
            album_id: null,
            is_explicit: false,
          },
          {
            id: "test-ytm-b",
            title: "Second YTM",
            artist: "Test Artist",
            album: "Test Album",
            duration_secs: 200,
            thumbnail_url: null,
            source: "YouTubeMusic" as const,
            audio_badge: null,
            set_video_id: "set-b",
            liked: false,
            album_id: null,
            is_explicit: false,
          },
        ],
      },
    });

    try {
      render(<AlbumView mode="playlist" />);
      const grips = screen.getAllByLabelText(en.dragToReorder);
      expect(grips).toHaveLength(2);
      const firstRow = grips[0].closest("div")!;
      const secondRow = grips[1].closest("div")!;
      fireEvent.dragStart(secondRow);
      fireEvent.dragOver(firstRow);
      fireEvent.drop(firstRow);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "ReorderPlaylistTrack",
        playlist_id: "VLPL_REORDER",
        from_index: 1,
        to_index: 0,
      });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
      });
    }
  });

  it("renders repeat mode active state and icon accurately for snake_case RepeatMode values", () => {
    const original = useSonataStore.getState();
    const en = getStrings("en");
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const snapOff = createEmptySnapshot();

    try {
      useSonataStore.setState({ snapshot: snapOff, dispatch: dispatchSpy });
      const { rerender } = render(<PlayerDock />);
      const offBtn = screen.getByRole("button", { name: en.repeatOff });
      expect(offBtn.className).not.toContain("text-[var(--accent)]");
      expect(offBtn.querySelector("svg")?.classList.contains("lucide-repeat")).toBe(true);

      useSonataStore.setState({
        snapshot: { ...snapOff, repeat: "all" },
        dispatch: dispatchSpy,
      });
      rerender(<PlayerDock />);
      const allBtn = screen.getByRole("button", { name: en.repeatPlaylist });
      expect(allBtn.className).toContain("text-[var(--accent)]");
      expect(allBtn.querySelector("svg")?.classList.contains("lucide-repeat")).toBe(true);

      useSonataStore.setState({
        snapshot: { ...snapOff, repeat: "one" },
        dispatch: dispatchSpy,
      });
      rerender(<PlayerDock />);
      const oneBtn = screen.getByRole("button", { name: en.repeatTrack });
      expect(oneBtn.className).toContain("text-[var(--accent)]");
      expect(oneBtn.querySelector("svg")?.classList.contains("lucide-repeat-1")).toBe(true);

      fireEvent.click(oneBtn);
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "CycleRepeat" });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
      });
    }
  });

  it("toggles immersiveOpen from PlayerDock Mic2 button, prevents double-click duplicate PlayTracks, filters addToPlaylist YTM targets, and submits SMB share", async () => {
    const original = useSonataStore.getState();
    const en = getStrings("en");
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const snap = createEmptySnapshot();
    snap.ytm_playlists = [
      {
        id: "VL_OWNED",
        name: "My Cloud List",
        track_count: 1,
        source: "YouTubeMusic",
        thumbnail_url: null,
        is_owned: true,
      },
    ];
    snap.personal_playlists = [
      {
        id: "personal:pl-1",
        name: "Local Mix",
        tracks: [],
        created_at_epoch_secs: 0,
        updated_at_epoch_secs: 0,
      },
    ];

    try {
      // 1. PlayerDock Mic2 toggles immersiveOpen
      useSonataStore.setState({
        snapshot: snap,
        dispatch: dispatchSpy,
        immersiveOpen: false,
      });
      render(<PlayerDock />);
      const lyricsBtn = screen.getByRole("button", { name: en.lyrics });
      fireEvent.click(lyricsBtn);
      expect(useSonataStore.getState().immersiveOpen).toBe(true);
      fireEvent.click(lyricsBtn);
      expect(useSonataStore.getState().immersiveOpen).toBe(false);

      // 2. TrackRow double-click does not fire duplicate PlayTracks
      cleanup();
      dispatchSpy.mockClear();
      const ytmTrack = {
        id: "test-ytm-track-1",
        title: "Test Song",
        artist: "Test Artist",
        album: "Test Album",
        duration_secs: 180,
        thumbnail_url: null,
        source: "YouTubeMusic" as const,
        audio_badge: null,
        set_video_id: null,
        liked: false,
        album_id: null,
        is_explicit: false,
      };
      render(<TrackRow track={ytmTrack} index={0} allTracks={[ytmTrack]} />);
      const rowDiv = screen.getByText("Test Song").closest("div.group")!;
      fireEvent.doubleClick(rowDiv);
      expect(dispatchSpy).not.toHaveBeenCalled();

      // 3. addToPlaylist hides YTM playlists for local:/server:/jiosaavn: and non-YTM tracks
      cleanup();
      useSonataStore.setState({
        snapshot: snap,
        dispatch: dispatchSpy,
        activeModal: {
          type: "addToPlaylist",
          track: { ...ytmTrack, id: "jiosaavn:123" },
        },
      });
      const { rerender } = render(<Modals />);
      expect(screen.getByText("Local Mix")).toBeTruthy();
      expect(screen.queryByText("My Cloud List")).toBeNull();

      useSonataStore.setState({
        activeModal: {
          type: "addToPlaylist",
          track: { ...ytmTrack, source: "Spotify", id: "abc" },
        },
      });
      rerender(<Modals />);
      expect(screen.queryByText("My Cloud List")).toBeNull();

      useSonataStore.setState({
        activeModal: { type: "addToPlaylist", track: ytmTrack },
      });
      rerender(<Modals />);
      expect(screen.getByText("My Cloud List")).toBeTruthy();

      // 4. serverEditor SMB share input
      dispatchSpy.mockClear();
      useSonataStore.setState({ activeModal: { type: "serverEditor" } });
      rerender(<Modals />);
      expect(screen.queryByPlaceholderText(en.serverSharePlaceholder)).toBeNull();
      const combo = await screen.findByRole("combobox");
      fireEvent.click(combo);
      fireEvent.click(await screen.findByRole("option", { name: en.serverTypeSmb }));
      fireEvent.change(screen.getByPlaceholderText(en.serverNamePlaceholder), {
        target: { value: "Home NAS" },
      });
      fireEvent.change(screen.getByPlaceholderText(en.serverUrlPlaceholder), {
        target: { value: "smb://nas.local" },
      });
      fireEvent.change(screen.getByPlaceholderText(en.serverSharePlaceholder), {
        target: { value: "music" },
      });
      fireEvent.click(screen.getByRole("button", { name: en.save }));
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "SaveServerProfile",
        name: "Home NAS",
        kind: "Smb",
        base_url: "smb://nas.local",
        username: null,
        password: null,
        api_key: null,
        bearer_token: null,
        share: "music",
        allow_insecure_lan_http: false,
      });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
        immersiveOpen: original.immersiveOpen,
        activeModal: original.activeModal,
      });
    }
  });

  it("exposes Delete Playlist for owned remote playlists in LibraryView and unpins on delete", async () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const updateSettingsSpy = vi.fn().mockResolvedValue(undefined);
    const base = createEmptySnapshot();
    useSonataStore.setState({
      dispatch: dispatchSpy,
      updateSettings: updateSettingsSpy,
      librarySection: "all_playlists",
      settings: {
        ...original.settings,
        pinned_collections: [
          {
            id: "VLPL_OWNED",
            title: "Owned Remote Mix",
            subtitle: "YouTube Music",
            thumbnail_url: null,
            is_album: false,
            is_artist: false,
          },
        ],
      },
      snapshot: {
        ...base,
        ytm_playlists: [
          {
            id: "VLPL_OWNED",
            name: "Owned Remote Mix",
            source: "YouTubeMusic",
            track_count: 4,
            thumbnail_url: null,
            is_owned: true,
          },
        ],
      },
    });

    try {
      const { rerender } = render(
        <>
          <LibraryView />
          <Modals />
        </>,
      );
      const moreBtn = screen.getByRole("button", { name: `${en.moreOptions} Owned Remote Mix` });
      fireEvent.pointerDown(moreBtn, { button: 0, ctrlKey: false });
      fireEvent.click(moreBtn);
      const deleteItem = await screen.findByRole("menuitem", { name: en.deletePlaylist });
      fireEvent.click(deleteItem);

      rerender(
        <>
          <LibraryView />
          <Modals />
        </>,
      );
      expect(useSonataStore.getState().activeModal).toEqual({
        type: "deletePlaylist",
        playlistId: "VLPL_OWNED",
        title: "Owned Remote Mix",
      });

      const confirmDelete = screen.getByRole("button", { name: en.deletePlaylist });
      fireEvent.click(confirmDelete);
      expect(dispatchSpy).toHaveBeenCalledWith({
        type: "DeleteRemotePlaylist",
        playlist_id: "VLPL_OWNED",
      });
      expect(updateSettingsSpy).toHaveBeenCalledWith({ pinned_collections: [] });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
        updateSettings: original.updateSettings,
        settings: original.settings,
        librarySection: original.librarySection,
        activeModal: original.activeModal,
      });
    }
  });

  it("supports artist/title/duration sorting with direction toggle and guards remote reorder without set_video_id", async () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const base = createEmptySnapshot();
    useSonataStore.setState({
      snapshot: {
        ...base,
        active_nav: { kind: "Playlist", id: "DEEZER:123" },
        playlist_id: "DEEZER:123",
        playlist_heading: "Deezer Mix",
        playlist_editable: true,
        playlist_tracks: [
          {
            id: "dz-1",
            title: "Zebra",
            artist: "Beta Band",
            album: "A",
            duration_secs: 240,
            thumbnail_url: null,
            source: "Deezer",
            audio_badge: null,
            set_video_id: null,
            liked: false,
            album_id: null,
            is_explicit: false,
          },
          {
            id: "dz-2",
            title: "Alpha",
            artist: "Alpha Band",
            album: "B",
            duration_secs: 120,
            thumbnail_url: null,
            source: "Deezer",
            audio_badge: null,
            set_video_id: null,
            liked: false,
            album_id: null,
            is_explicit: false,
          },
        ],
      },
    });

    try {
      render(<AlbumView mode="playlist" />);
      // Remote playlist without set_video_id should not expose broken drag handles
      expect(screen.queryByLabelText(en.dragToReorder)).toBeNull();

      const sortTrigger = screen.getByRole("button", { name: en.sortTracks });
      fireEvent.pointerDown(sortTrigger, { button: 0, ctrlKey: false });
      fireEvent.click(sortTrigger);
      fireEvent.click(await screen.findByRole("menuitem", { name: en.sortArtist }));
      expect(sortTrigger.textContent).toContain(`${en.sortArtist} ↑`);

      // Selecting the same sort flips direction to descending
      fireEvent.pointerDown(sortTrigger, { button: 0, ctrlKey: false });
      fireEvent.click(sortTrigger);
      fireEvent.click(await screen.findByRole("menuitem", { name: en.sortArtist }));
      expect(sortTrigger.textContent).toContain(`${en.sortArtist} ↓`);
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
      });
    }
  });

  it("displays active streaming platform username and avatar in Sidebar instead of Sign In when signed into Deezer", () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const base = createEmptySnapshot();
    useSonataStore.setState({
      snapshot: {
        ...base,
        signed_in_browser: null,
        user_profile: null,
        user_avatar_path: null,
        provider_state: {
          ...base.provider_state,
          active_provider: "deezer",
          accounts: [
            {
              provider: "you_tube_music",
              signed_in: false,
              profile: null,
            },
            {
              provider: "deezer",
              signed_in: true,
              profile: {
                name: "DeezerListener",
                handle: "@deezer",
                avatar_url: "https://cdn-images.dzcdn.net/images/user/avatar.jpg",
              },
            },
          ],
        },
      },
    });

    try {
      render(<Sidebar />);
      expect(screen.getByText("DeezerListener")).toBeTruthy();
      expect(screen.queryByText(en.signIn)).toBeNull();
      const avatarImg = document.querySelector("img[src='https://cdn-images.dzcdn.net/images/user/avatar.jpg']");
      expect(avatarImg).toBeTruthy();
    } finally {
      useSonataStore.setState({ snapshot: original.snapshot });
    }
  });

  it("renders animated loading state in ImmersiveLyricsView and Audio Quality popover in PlayerDock", () => {
    const en = getStrings("en");
    const original = useSonataStore.getState();
    const dispatchSpy = vi.fn().mockResolvedValue(undefined);
    const base = createEmptySnapshot();

    useSonataStore.setState({
      immersiveOpen: true,
      immersiveTab: "lyrics",
      dispatch: dispatchSpy,
      snapshot: {
        ...base,
        lyrics: { kind: "Loading" },
      },
    });

    try {
      render(
        <>
          <ImmersiveLyricsView />
          <PlayerDock />
        </>,
      );

      const animatedLoading = screen.getByTestId("lyrics-loading-animated");
      expect(animatedLoading.textContent).toContain(en.loadingLyrics);
      expect(animatedLoading.querySelectorAll(".sonata-lyric-skeleton-line").length).toBeGreaterThanOrEqual(3);

      fireEvent.click(screen.getByTestId("dock-audio-settings-trigger"));
      const popover = screen.getByTestId("dock-audio-settings-popover");
      expect(popover).toBeTruthy();
      fireEvent.click(within(popover).getByText(en.qualityHigh));
      expect(dispatchSpy).toHaveBeenCalledWith({ type: "SetAudioQuality", tier: "high" });
    } finally {
      useSonataStore.setState({
        snapshot: original.snapshot,
        dispatch: original.dispatch,
        immersiveOpen: original.immersiveOpen,
      });
    }
  });
});
