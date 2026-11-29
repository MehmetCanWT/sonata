import {
  Activity,
  Clock,
  Compass,
  CopyMinus,
  HardDrive,
  Home,
  LayoutGrid,
  ListMusic,
  ListPlus,
  MessageSquareQuote,
  Monitor,
  Moon,
  Music2,
  Pause,
  PictureInPicture2,
  Play,
  Radio,
  Repeat,
  Search,
  Settings,
  ShieldCheck,
  Shuffle,
  SkipBack,
  SkipForward,
  SlidersHorizontal,
  Speaker,
  Sun,
  Timer,
  TrendingUp,
  Upload,
  Volume2,
  VolumeX,
} from "lucide-react";
import { type ChangeEvent, useEffect, useMemo, useRef, useState } from "react";
import { Badge } from "@/components/ui/badge";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
} from "@/components/ui/dialog";
import {
  bandsMatch,
  detectEqPreset,
  EQ_PRESETS,
  NORMALIZATION_MODES,
  normalizeEqBands,
} from "@/lib/audioPipeline";
import { getStrings, type UiStrings } from "@/lib/i18n";
import { readPlaylistImportFile } from "@/lib/ipc";
import { cn } from "@/lib/utils";
import { type ActiveModal, useSonataStore } from "@/store/useSonataStore";
import type {
  AudioOutputDeviceDto,
  BackendCmdDto,
  DesktopSettingsDto,
  NavTargetDto,
  ThemeModePref,
  Track,
  UiSnapshotDto,
} from "@/types/sonata";

export type CommandPaletteSectionId =
  | "search"
  | "playlists"
  | "songs"
  | "audioEq"
  | "themeNav"
  | "playback";

export type CommandPaletteIconKind =
  | "search"
  | "playlist"
  | "song"
  | "pipeline"
  | "eq"
  | "device"
  | "exclusive"
  | "normalization"
  | "themeSystem"
  | "themeDark"
  | "themeLight"
  | "home"
  | "explore"
  | "radio"
  | "library"
  | "history"
  | "stats"
  | "settings"
  | "queue"
  | "lyrics"
  | "miniPlayer"
  | "saveQueue"
  | "importPlaylist"
  | "deduplicate"
  | "timer"
  | "playPause"
  | "next"
  | "prev"
  | "shuffle"
  | "repeat"
  | "mute";

export type CommandPaletteAction =
  | { type: "search"; query: string }
  | { type: "dispatch"; cmd: BackendCmdDto }
  | { type: "navigate"; target: NavTargetDto }
  | { type: "modal"; modal: Exclude<ActiveModal, null> }
  | { type: "theme"; mode: ThemeModePref }
  | { type: "toggleQueue" }
  | { type: "toggleImmersive" }
  | { type: "toggleMiniMode" }
  | { type: "importPlaylist" };

export interface CommandPaletteItem {
  id: string;
  section: CommandPaletteSectionId;
  label: string;
  subtitle?: string;
  badge?: string;
  isActive?: boolean;
  icon: CommandPaletteIconKind;
  keywords: string[];
  action: CommandPaletteAction;
}

export interface CommandPaletteSection {
  id: CommandPaletteSectionId;
  title: string;
  items: CommandPaletteItem[];
}

export interface BuildCommandPaletteParams {
  snapshot: UiSnapshotDto;
  settings: DesktopSettingsDto;
  query: string;
  t: UiStrings;
  queueOpen: boolean;
  immersiveOpen: boolean;
  miniMode?: boolean;
}

const MAX_PLAYLIST_RESULTS = 6;
const MAX_SONG_RESULTS = 6;

function tokenizeQuery(query: string): string[] {
  return query
    .trim()
    .toLowerCase()
    .split(/\s+/)
    .filter(Boolean);
}

function matchesTokens(tokens: readonly string[], fields: ReadonlyArray<string | null | undefined>): boolean {
  if (tokens.length === 0) return true;
  const haystack = fields
    .filter((f): f is string => Boolean(f && f.trim()))
    .join(" ")
    .toLowerCase();
  return tokens.every((token) => haystack.includes(token));
}

function collectDeduplicatedTracks(snapshot: UiSnapshotDto): {
  tracks: Track[];
  queueIndexById: Map<string, number>;
} {
  const queueIndexById = new Map<string, number>();
  const tracksById = new Map<string, Track>();

  snapshot.queue.forEach((track, idx) => {
    if (!track.id) return;
    if (!queueIndexById.has(track.id)) {
      queueIndexById.set(track.id, idx);
    }
    if (!tracksById.has(track.id)) {
      tracksById.set(track.id, track);
    }
  });

  const extraPools: ReadonlyArray<readonly Track[]> = [
    snapshot.last_played_tracks,
    snapshot.history_tracks,
    snapshot.local_tracks,
    snapshot.playlist_tracks,
    snapshot.search_rich.songs,
    snapshot.search_results,
    snapshot.server_tracks,
  ];
  for (const pool of extraPools) {
    for (const track of pool) {
      if (!track.id || tracksById.has(track.id)) continue;
      tracksById.set(track.id, track);
    }
  }

  for (const dt of snapshot.downloaded_tracks) {
    if (!dt.track_id || tracksById.has(dt.track_id)) continue;
    tracksById.set(dt.track_id, {
      id: dt.track_id,
      title: dt.title,
      artist: dt.artist,
      album: dt.album,
      duration_secs: dt.duration_secs,
      thumbnail_url: dt.artwork_path || null,
      liked: snapshot.liked_track_ids.includes(dt.track_id),
      audio_badge: dt.badge,
      is_explicit: false,
      source: "YouTubeMusic",
    });
  }

  return {
    tracks: Array.from(tracksById.values()),
    queueIndexById,
  };
}

function buildOutputDevices(snapshot: UiSnapshotDto, t: UiStrings): AudioOutputDeviceDto[] {
  const configuredDevice = (snapshot.config.audio_device || "auto").trim() || "auto";
  const outputDevices: AudioOutputDeviceDto[] = [];
  const seen = new Set<string>();

  const pushDevice = (name: string, description: string) => {
    const trimmed = name.trim();
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    outputDevices.push({ name: trimmed, description: description.trim() || trimmed });
  };

  pushDevice("auto", t.audioOutputAuto);
  for (const dev of snapshot.audio_devices) {
    if (dev.name === "auto") continue;
    pushDevice(dev.name, dev.description || dev.name);
  }
  if (configuredDevice !== "auto" && !seen.has(configuredDevice)) {
    pushDevice(configuredDevice, configuredDevice);
  }
  return outputDevices;
}

export function buildCommandPaletteSections({
  snapshot,
  settings,
  query,
  t,
  queueOpen,
  immersiveOpen,
  miniMode = false,
}: BuildCommandPaletteParams): CommandPaletteSection[] {
  const trimmedQuery = query.trim();
  const tokens = tokenizeQuery(trimmedQuery);
  const sections: CommandPaletteSection[] = [];

  // 1. Live Search
  if (trimmedQuery.length > 0) {
    sections.push({
      id: "search",
      title: t.cmdSectionSearch,
      items: [
        {
          id: "live-search",
          section: "search",
          label: `${t.cmdSearchFor} "${trimmedQuery}"`,
          subtitle: t.search,
          icon: "search",
          keywords: [trimmedQuery, t.search],
          action: { type: "search", query: trimmedQuery },
        },
      ],
    });
  }

  // 2. Playlists (personal + YouTube Music, deduplicated, top 6 matches)
  const playlistItems: CommandPaletteItem[] = [];
  const seenPlaylists = new Set<string>();
  for (const pl of snapshot.personal_playlists) {
    if (!pl.id || seenPlaylists.has(pl.id)) continue;
    seenPlaylists.add(pl.id);
    const subtitle = `${pl.tracks.length} ${t.tracks} • ${t.localTag}`;
    if (!matchesTokens(tokens, [pl.name, subtitle, t.playlists])) continue;
    playlistItems.push({
      id: `playlist-${pl.id}`,
      section: "playlists",
      label: pl.name,
      subtitle,
      isActive: snapshot.active_nav.kind === "Playlist" && snapshot.playlist_id === pl.id,
      badge:
        snapshot.active_nav.kind === "Playlist" && snapshot.playlist_id === pl.id
          ? t.cmdBadgeActive
          : undefined,
      icon: "playlist",
      keywords: [pl.name, t.playlists, t.localTag],
      action: {
        type: "dispatch",
        cmd: {
          type: "OpenCollection",
          id: pl.id,
          title: pl.name,
          subtitle,
          thumbnail_url: pl.tracks[0]?.thumbnail_url ?? null,
          editable: true,
        },
      },
    });
  }
  for (const pl of snapshot.ytm_playlists) {
    if (!pl.id || seenPlaylists.has(pl.id)) continue;
    seenPlaylists.add(pl.id);
    const subtitle =
      pl.track_count != null ? `${pl.track_count} ${t.tracks} • ${t.ytmTag}` : t.playlistLabel;
    if (!matchesTokens(tokens, [pl.name, subtitle, t.playlists])) continue;
    playlistItems.push({
      id: `playlist-${pl.id}`,
      section: "playlists",
      label: pl.name,
      subtitle,
      isActive: snapshot.active_nav.kind === "Playlist" && snapshot.playlist_id === pl.id,
      badge:
        snapshot.active_nav.kind === "Playlist" && snapshot.playlist_id === pl.id
          ? t.cmdBadgeActive
          : undefined,
      icon: "playlist",
      keywords: [pl.name, t.playlists, t.ytmTag],
      action: {
        type: "dispatch",
        cmd: {
          type: "OpenCollection",
          id: pl.id,
          title: pl.name,
          subtitle: "YouTube Music",
          thumbnail_url: pl.thumbnail_url ?? null,
          editable: pl.is_owned || pl.id === "VLLM" || pl.id === "LM",
        },
      },
    });
  }
  if (playlistItems.length > 0) {
    sections.push({
      id: "playlists",
      title: t.cmdSectionPlaylists,
      items: playlistItems.slice(0, MAX_PLAYLIST_RESULTS),
    });
  }

  // 3. Songs (deduplicated from snapshot track lists, top 6 matches, zero sample tracks)
  const currentTrack =
    snapshot.current_index != null ? snapshot.queue[snapshot.current_index] : undefined;
  const { tracks, queueIndexById } = collectDeduplicatedTracks(snapshot);
  const songItems: CommandPaletteItem[] = [];
  for (const track of tracks) {
    if (!matchesTokens(tokens, [track.title, track.artist, track.album, t.songs])) continue;
    const queueIndex = queueIndexById.get(track.id);
    const isPlaying = currentTrack?.id === track.id;
    songItems.push({
      id: `song-${track.id}`,
      section: "songs",
      label: track.title,
      subtitle: track.album ? `${track.artist} — ${track.album}` : track.artist,
      isActive: isPlaying,
      badge: isPlaying ? t.cmdBadgeActive : undefined,
      icon: "song",
      keywords: [track.title, track.artist, track.album],
      action: {
        type: "dispatch",
        cmd:
          queueIndex !== undefined
            ? { type: "PlayQueueIndex", index: queueIndex }
            : { type: "PlayTracks", tracks: [track], start_index: 0, shuffle: false },
      },
    });
    if (songItems.length >= MAX_SONG_RESULTS) break;
  }
  if (songItems.length > 0) {
    sections.push({
      id: "songs",
      title: t.cmdSectionSongs,
      items: songItems,
    });
  }

  // 4. Audio & EQ
  const eqBands = normalizeEqBands(snapshot.config.eq_bands_db);
  const detectedBuiltin = detectEqPreset(eqBands);
  const customPresets = snapshot.config.custom_eq_presets ?? [];
  const configuredDevice = (snapshot.config.audio_device || "auto").trim() || "auto";
  const outputDevices = buildOutputDevices(snapshot, t);

  const audioItems: CommandPaletteItem[] = [
    {
      id: "audio-pipeline",
      section: "audioEq",
      label: t.cmdOpenAudioPipeline,
      subtitle: t.audioPipelineSubtitle,
      icon: "pipeline",
      keywords: [t.statsForNerds, t.audioPipelineTitle, t.signalPath, t.cmdSectionAudioEq],
      action: { type: "modal", modal: { type: "audioPipeline" } },
    },
    {
      id: "eq-toggle",
      section: "audioEq",
      label: t.cmdToggleEqualizer,
      subtitle: t.equalizer,
      isActive: snapshot.config.eq_enabled,
      badge: snapshot.config.eq_enabled ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "eq",
      keywords: [t.equalizer, t.cmdToggleEqualizer, t.cmdSectionAudioEq],
      action: {
        type: "dispatch",
        cmd: {
          type: "SetEqualizer",
          enabled: !snapshot.config.eq_enabled,
          bands_db: eqBands,
          persist: true,
        },
      },
    },
  ];

  for (const preset of EQ_PRESETS) {
    const presetLabel = t[preset.labelKey];
    const isActive = snapshot.config.eq_enabled && detectedBuiltin === preset.key;
    audioItems.push({
      id: `eq-preset-${preset.key}`,
      section: "audioEq",
      label: `${t.cmdEqPresetPrefix}: ${presetLabel}`,
      subtitle: t.equalizer,
      isActive,
      badge: isActive ? t.cmdBadgeActive : undefined,
      icon: "eq",
      keywords: [t.equalizer, t.cmdEqPresetPrefix, presetLabel, preset.canonicalName],
      action: {
        type: "dispatch",
        cmd: {
          type: "SetEqualizer",
          enabled: true,
          bands_db: [...preset.bands],
          persist: true,
        },
      },
    });
  }

  for (const custom of customPresets) {
    const customBands = normalizeEqBands(custom.bands_db);
    const isActive =
      snapshot.config.eq_enabled &&
      detectedBuiltin === "custom" &&
      bandsMatch(customBands, eqBands);
    audioItems.push({
      id: `eq-custom-${custom.name}`,
      section: "audioEq",
      label: `${t.cmdEqPresetPrefix}: ${custom.name}`,
      subtitle: t.eqCustomPresetsLabel,
      isActive,
      badge: isActive ? t.cmdBadgeActive : undefined,
      icon: "eq",
      keywords: [t.equalizer, t.cmdEqPresetPrefix, t.eqCustomPresetsLabel, custom.name],
      action: {
        type: "dispatch",
        cmd: {
          type: "SetEqualizer",
          enabled: true,
          bands_db: customBands,
          persist: true,
        },
      },
    });
  }

  for (const dev of outputDevices) {
    const isActive = configuredDevice === dev.name;
    audioItems.push({
      id: `audio-device-${dev.name}`,
      section: "audioEq",
      label: `${t.cmdOutputDevicePrefix}: ${dev.description}`,
      subtitle: dev.name !== "auto" ? dev.name : t.audioOutputDevice,
      isActive,
      badge: isActive ? t.cmdBadgeActive : undefined,
      icon: "device",
      keywords: [t.audioOutputDevice, t.cmdOutputDevicePrefix, dev.name, dev.description],
      action: {
        type: "dispatch",
        cmd: { type: "SetAudioDevice", device: dev.name },
      },
    });
  }

  audioItems.push({
    id: "audio-exclusive-toggle",
    section: "audioEq",
    label: t.cmdToggleExclusiveMode,
    subtitle: t.exclusiveMode,
    isActive: snapshot.config.audio_exclusive,
    badge: snapshot.config.audio_exclusive ? t.cmdBadgeOn : t.cmdBadgeOff,
    icon: "exclusive",
    keywords: [t.exclusiveMode, t.cmdToggleExclusiveMode],
    action: {
      type: "dispatch",
      cmd: { type: "SetAudioExclusive", enabled: !snapshot.config.audio_exclusive },
    },
  });

  for (const norm of NORMALIZATION_MODES) {
    const normLabel = t[norm.labelKey];
    const isActive = snapshot.config.normalization_mode === norm.mode;
    audioItems.push({
      id: `norm-${norm.mode}`,
      section: "audioEq",
      label: `${t.cmdNormalizationPrefix}: ${normLabel}`,
      subtitle: t.audioNormalization,
      isActive,
      badge: isActive ? t.cmdBadgeActive : undefined,
      icon: "normalization",
      keywords: [t.audioNormalization, t.cmdNormalizationPrefix, normLabel, norm.mode],
      action: {
        type: "dispatch",
        cmd: { type: "SetNormalizationMode", mode: norm.mode },
      },
    });
  }

  const filteredAudio = audioItems.filter((item) =>
    matchesTokens(tokens, [item.label, item.subtitle, ...item.keywords]),
  );
  if (filteredAudio.length > 0) {
    sections.push({
      id: "audioEq",
      title: t.cmdSectionAudioEq,
      items: filteredAudio,
    });
  }

  // 5. Theme & Navigation
  const themeOptions: ReadonlyArray<{
    mode: ThemeModePref;
    label: string;
    icon: CommandPaletteIconKind;
  }> = [
    { mode: "system", label: t.systemMode, icon: "themeSystem" },
    { mode: "dark", label: t.darkMode, icon: "themeDark" },
    { mode: "light", label: t.lightMode, icon: "themeLight" },
  ];

  const navViews: ReadonlyArray<{
    kind: Extract<
      NavTargetDto["kind"],
      "Home" | "Explore" | "Radio" | "Library" | "History" | "Stats" | "Search" | "Settings"
    >;
    label: string;
    icon: CommandPaletteIconKind;
  }> = [
    { kind: "Home", label: t.home, icon: "home" },
    { kind: "Explore", label: t.explore, icon: "explore" },
    { kind: "Radio", label: t.radio, icon: "radio" },
    { kind: "Library", label: t.library, icon: "library" },
    { kind: "History", label: t.history, icon: "history" },
    { kind: "Stats", label: t.stats, icon: "stats" },
    { kind: "Search", label: t.search, icon: "search" },
    { kind: "Settings", label: t.settings, icon: "settings" },
  ];

  const sleepMins =
    snapshot.sleep_timer_remaining_secs != null && snapshot.sleep_timer_remaining_secs > 0
      ? Math.max(1, Math.ceil(snapshot.sleep_timer_remaining_secs / 60))
      : null;

  const themeNavItems: CommandPaletteItem[] = [
    ...themeOptions.map((opt) => {
      const isActive = settings.theme_mode === opt.mode;
      return {
        id: `theme-${opt.mode}`,
        section: "themeNav" as const,
        label: `${t.cmdThemePrefix}: ${opt.label}`,
        subtitle: t.themeMode,
        isActive,
        badge: isActive ? t.cmdBadgeActive : undefined,
        icon: opt.icon,
        keywords: [t.themeMode, t.appearance, t.cmdThemePrefix, opt.label, opt.mode],
        action: { type: "theme" as const, mode: opt.mode },
      };
    }),
    ...navViews.map((view) => {
      const isActive = snapshot.active_nav.kind === view.kind;
      return {
        id: `nav-${view.kind}`,
        section: "themeNav" as const,
        label: `${t.cmdGoToPrefix} ${view.label}`,
        isActive,
        badge: isActive ? t.cmdBadgeActive : undefined,
        icon: view.icon,
        keywords: [t.cmdGoToPrefix, view.label, view.kind],
        action: { type: "navigate" as const, target: { kind: view.kind } as NavTargetDto },
      };
    }),
    {
      id: "toggle-queue",
      section: "themeNav",
      label: t.toggleQueue,
      isActive: queueOpen,
      badge: queueOpen ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "queue",
      keywords: [t.toggleQueue, t.playbackQueue],
      action: { type: "toggleQueue" },
    },
    {
      id: "toggle-immersive-lyrics",
      section: "themeNav",
      label: t.cmdToggleImmersiveLyrics,
      isActive: immersiveOpen,
      badge: immersiveOpen ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "lyrics",
      keywords: [t.cmdToggleImmersiveLyrics, t.lyrics],
      action: { type: "toggleImmersive" },
    },
    {
      id: "toggle-mini-player",
      section: "themeNav",
      label: t.cmdToggleMiniPlayer,
      subtitle: t.miniPlayer,
      isActive: miniMode,
      badge: miniMode ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "miniPlayer",
      keywords: [t.cmdToggleMiniPlayer, t.miniPlayer],
      action: { type: "toggleMiniMode" },
    },
    {
      id: "sleep-timer",
      section: "themeNav",
      label: t.sleepTimer,
      subtitle: t.sleepTimerDesc,
      isActive: sleepMins !== null,
      badge: sleepMins !== null ? `${sleepMins}${t.minutesShortSuffix}` : undefined,
      icon: "timer",
      keywords: [t.sleepTimer],
      action: { type: "modal", modal: { type: "sleepTimer" } },
    },
    {
      id: "import-playlist",
      section: "themeNav",
      label: t.cmdImportPlaylist,
      subtitle: t.playlists,
      icon: "importPlaylist",
      keywords: [t.cmdImportPlaylist, t.importPlaylist, t.playlists, "m3u8", "json"],
      action: { type: "importPlaylist" },
    },
    ...(snapshot.active_nav.kind === "Playlist" &&
    (snapshot.playlist_id || snapshot.active_nav.id).startsWith("personal:")
      ? [
          {
            id: "deduplicate-personal-playlist",
            section: "themeNav" as const,
            label: t.cmdRemoveDuplicates,
            subtitle: snapshot.playlist_heading || t.playlistLabel,
            icon: "deduplicate" as const,
            keywords: [t.cmdRemoveDuplicates, t.removeDuplicates, t.playlists],
            action: {
              type: "dispatch" as const,
              cmd: {
                type: "DeduplicatePersonalPlaylist" as const,
                id: snapshot.playlist_id || snapshot.active_nav.id,
              },
            },
          },
        ]
      : []),
  ];

  const filteredThemeNav = themeNavItems.filter((item) =>
    matchesTokens(tokens, [item.label, item.subtitle, ...item.keywords]),
  );
  if (filteredThemeNav.length > 0) {
    sections.push({
      id: "themeNav",
      title: t.cmdSectionThemeNav,
      items: filteredThemeNav,
    });
  }

  // 6. Playback
  const repeatBadge =
    snapshot.repeat === "All"
      ? t.cmdRepeatAll
      : snapshot.repeat === "One"
        ? t.cmdRepeatOne
        : t.offLabel;

  const playbackItems: CommandPaletteItem[] = [
    {
      id: "playback-toggle-pause",
      section: "playback",
      label: t.cmdPlayPause,
      badge: snapshot.paused ? t.pause : t.play,
      icon: "playPause",
      keywords: [t.cmdPlayPause, t.play, t.pause],
      action: { type: "dispatch", cmd: { type: "TogglePause" } },
    },
    {
      id: "playback-next",
      section: "playback",
      label: t.nextTrack,
      icon: "next",
      keywords: [t.nextTrack],
      action: { type: "dispatch", cmd: { type: "NextTrack" } },
    },
    {
      id: "playback-prev",
      section: "playback",
      label: t.previousTrack,
      icon: "prev",
      keywords: [t.previousTrack],
      action: { type: "dispatch", cmd: { type: "PrevTrack" } },
    },
    {
      id: "playback-shuffle",
      section: "playback",
      label: t.toggleShuffle,
      isActive: snapshot.shuffle,
      badge: snapshot.shuffle ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "shuffle",
      keywords: [t.toggleShuffle, t.shuffle],
      action: { type: "dispatch", cmd: { type: "ToggleShuffle" } },
    },
    {
      id: "playback-repeat",
      section: "playback",
      label: t.cycleRepeat,
      isActive: snapshot.repeat !== "Off",
      badge: repeatBadge,
      icon: "repeat",
      keywords: [t.cycleRepeat, t.repeat],
      action: { type: "dispatch", cmd: { type: "CycleRepeat" } },
    },
    {
      id: "playback-mute",
      section: "playback",
      label: t.toggleMute,
      isActive: snapshot.muted,
      badge: snapshot.muted ? t.cmdBadgeOn : t.cmdBadgeOff,
      icon: "mute",
      keywords: [t.toggleMute, t.volume],
      action: { type: "dispatch", cmd: { type: "ToggleMute" } },
    },
    {
      id: "save-queue-as-playlist",
      section: "playback",
      label: t.cmdSaveQueueAsPlaylist,
      subtitle: t.saveQueueAsPlaylistDesc,
      icon: "saveQueue",
      keywords: [t.cmdSaveQueueAsPlaylist, t.saveQueueAsPlaylist, t.playbackQueue, t.playlists],
      action: { type: "modal", modal: { type: "saveQueueAsPlaylist" } },
    },
  ];

  const filteredPlayback = playbackItems.filter((item) =>
    matchesTokens(tokens, [item.label, item.subtitle, ...item.keywords]),
  );
  if (filteredPlayback.length > 0) {
    sections.push({
      id: "playback",
      title: t.cmdSectionPlayback,
      items: filteredPlayback,
    });
  }

  return sections;
}

export function flattenCommandPaletteItems(
  sections: readonly CommandPaletteSection[],
): CommandPaletteItem[] {
  return sections.flatMap((sec) => sec.items);
}

function CommandItemIcon({
  icon,
  paused,
  muted,
}: {
  icon: CommandPaletteIconKind;
  paused: boolean;
  muted: boolean;
}) {
  const cls = "h-4 w-4 shrink-0 text-[var(--ink-secondary)]";
  switch (icon) {
    case "search":
      return <Search className={cls} />;
    case "playlist":
      return <ListMusic className={cls} />;
    case "song":
      return <Music2 className={cls} />;
    case "pipeline":
      return <Activity className={cls} />;
    case "eq":
      return <SlidersHorizontal className={cls} />;
    case "device":
      return <Speaker className={cls} />;
    case "exclusive":
      return <ShieldCheck className={cls} />;
    case "normalization":
      return <Volume2 className={cls} />;
    case "themeSystem":
      return <Monitor className={cls} />;
    case "themeDark":
      return <Moon className={cls} />;
    case "themeLight":
      return <Sun className={cls} />;
    case "home":
      return <Home className={cls} />;
    case "explore":
      return <LayoutGrid className={cls} />;
    case "radio":
      return <Radio className={cls} />;
    case "library":
      return <HardDrive className={cls} />;
    case "history":
      return <Clock className={cls} />;
    case "stats":
      return <TrendingUp className={cls} />;
    case "settings":
      return <Settings className={cls} />;
    case "queue":
      return <Compass className={cls} />;
    case "lyrics":
      return <MessageSquareQuote className={cls} />;
    case "miniPlayer":
      return <PictureInPicture2 className={cls} />;
    case "saveQueue":
      return <ListPlus className={cls} />;
    case "importPlaylist":
      return <Upload className={cls} />;
    case "deduplicate":
      return <CopyMinus className={cls} />;
    case "timer":
      return <Timer className={cls} />;
    case "playPause":
      return paused ? <Play className={cls} /> : <Pause className={cls} />;
    case "next":
      return <SkipForward className={cls} />;
    case "prev":
      return <SkipBack className={cls} />;
    case "shuffle":
      return <Shuffle className={cls} />;
    case "repeat":
      return <Repeat className={cls} />;
    case "mute":
      return muted ? <VolumeX className={cls} /> : <Volume2 className={cls} />;
  }
}

export function CommandPalette() {
  const snapshot = useSonataStore((s) => s.snapshot);
  const settings = useSonataStore((s) => s.settings);
  const activeModal = useSonataStore((s) => s.activeModal);
  const queueOpen = useSonataStore((s) => s.queueOpen);
  const miniMode = useSonataStore((s) => s.miniMode);
  const immersiveOpen = useSonataStore((s) => s.immersiveOpen);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);
  const navigate = useSonataStore((s) => s.navigate);
  const setThemeMode = useSonataStore((s) => s.setThemeMode);
  const toggleQueue = useSonataStore((s) => s.toggleQueue);
  const toggleMiniMode = useSonataStore((s) => s.toggleMiniMode);
  const setImmersiveOpen = useSonataStore((s) => s.setImmersiveOpen);

  const [query, setQuery] = useState("");
  const [activeIndex, setActiveIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const importInputRef = useRef<HTMLInputElement | null>(null);
  const itemRefs = useRef(new Map<string, HTMLButtonElement>());

  const isOpen = activeModal?.type === "commandPalette";
  const t = getStrings(snapshot.config.language);

  useEffect(() => {
    if (!isOpen) return;
    setQuery("");
    setActiveIndex(0);
    void dispatch({ type: "RefreshAudioDevices" });
    inputRef.current?.focus();
  }, [dispatch, isOpen]);

  const sections = useMemo(
    () =>
      buildCommandPaletteSections({
        snapshot,
        settings,
        query,
        t,
        queueOpen,
        immersiveOpen,
        miniMode,
      }),
    [immersiveOpen, miniMode, query, queueOpen, settings, snapshot, t],
  );

  const flatItems = useMemo(() => flattenCommandPaletteItems(sections), [sections]);
  const safeActiveIndex =
    flatItems.length === 0 ? 0 : Math.min(activeIndex, flatItems.length - 1);
  const selectedItem = flatItems[safeActiveIndex];

  useEffect(() => {
    if (!isOpen || !selectedItem) return;
    const node = itemRefs.current.get(selectedItem.id);
    node?.scrollIntoView?.({ block: "nearest" });
  }, [isOpen, selectedItem]);

  const executeItem = (item: CommandPaletteItem) => {
    setModal(null);
    switch (item.action.type) {
      case "search":
        void dispatch({ type: "Search", query: item.action.query });
        void navigate({ kind: "Search" });
        break;
      case "dispatch":
        void dispatch(item.action.cmd);
        break;
      case "navigate":
        void navigate(item.action.target);
        break;
      case "modal":
        setModal(item.action.modal);
        break;
      case "theme":
        void setThemeMode(item.action.mode);
        break;
      case "toggleQueue":
        toggleQueue();
        break;
      case "toggleImmersive":
        setImmersiveOpen(!immersiveOpen);
        break;
      case "toggleMiniMode":
        void toggleMiniMode();
        break;
      case "importPlaylist":
        void navigate({ kind: "Library" }, "all_playlists");
        importInputRef.current?.click();
        break;
    }
  };

  const handleImportFileChange = async (e: ChangeEvent<HTMLInputElement>) => {
    const input = e.target;
    const file = input.files?.[0];
    if (!file) return;
    try {
      const result = await readPlaylistImportFile(file, t.importedPlaylistDefault);
      if (result.ok) {
        await dispatch({
          type: "ImportPersonalPlaylist",
          content: result.content,
          fallback_name: result.fallback_name,
        });
      }
    } finally {
      input.value = "";
    }
  };

  const handleInputKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      if (flatItems.length === 0) return;
      setActiveIndex((prev) => (prev + 1) % flatItems.length);
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      if (flatItems.length === 0) return;
      setActiveIndex((prev) => (prev - 1 + flatItems.length) % flatItems.length);
    } else if (e.key === "Enter") {
      e.preventDefault();
      if (selectedItem) {
        executeItem(selectedItem);
      }
    } else if (e.key === "Escape") {
      e.preventDefault();
      setModal(null);
    }
  };

  let runningIndex = 0;

  return (
    <>
      <input
        ref={importInputRef}
        type="file"
        accept=".m3u8,.m3u,.json"
        aria-label={t.importPlaylist}
        data-testid="command-palette-import-input"
        className="hidden"
        onChange={(e) => void handleImportFileChange(e)}
      />
      <Dialog open={isOpen} onOpenChange={(open) => !open && setModal(null)}>
      <DialogContent
        aria-label={t.cmdPaletteTitle}
        className="max-w-xl gap-0 overflow-hidden border-[var(--border-strong)] bg-[var(--bg-surface)] p-0 shadow-2xl"
      >
        <DialogTitle className="sr-only">{t.cmdPaletteTitle}</DialogTitle>
        <DialogDescription className="sr-only">{t.cmdPaletteDescription}</DialogDescription>

        {/* Search input header */}
        <div className="flex items-center gap-2.5 border-b border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-4 pr-12 py-3">
          <Search className="h-4 w-4 shrink-0 text-[var(--ink-muted)]" />
          <input
            ref={inputRef}
            type="text"
            autoFocus
            role="combobox"
            aria-expanded={isOpen}
            aria-controls="command-palette-list"
            aria-activedescendant={selectedItem ? `cmd-item-${selectedItem.id}` : undefined}
            aria-label={t.cmdPaletteTitle}
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              setActiveIndex(0);
            }}
            onKeyDown={handleInputKeyDown}
            placeholder={t.cmdPalettePlaceholder}
            className="w-full bg-transparent text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] focus:outline-none"
          />
        </div>

        {/* Grouped results list */}
        <div
          id="command-palette-list"
          role="listbox"
          aria-label={t.cmdPaletteTitle}
          className="sonata-scroll max-h-[60vh] overflow-y-auto p-2 space-y-3"
        >
          {sections.length === 0 ? (
            <div className="px-3 py-8 text-center text-xs text-[var(--ink-muted)]">
              {t.cmdPaletteEmpty}
            </div>
          ) : (
            sections.map((section) => (
              <div key={section.id} role="group" aria-label={section.title} className="space-y-1">
                <div className="px-2.5 pt-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
                  {section.title}
                </div>
                <div className="space-y-0.5">
                  {section.items.map((item) => {
                    const itemIndex = runningIndex++;
                    const isSelected = itemIndex === safeActiveIndex;
                    return (
                      <button
                        key={item.id}
                        id={`cmd-item-${item.id}`}
                        ref={(el) => {
                          if (el) {
                            itemRefs.current.set(item.id, el);
                          } else {
                            itemRefs.current.delete(item.id);
                          }
                        }}
                        type="button"
                        role="option"
                        aria-selected={isSelected}
                        onMouseEnter={() => setActiveIndex(itemIndex)}
                        onClick={() => executeItem(item)}
                        className={cn(
                          "flex w-full items-center justify-between gap-3 rounded-xl px-2.5 py-2 text-left transition-colors",
                          isSelected
                            ? "bg-[var(--bg-elevated)] text-[var(--ink-primary)] ring-1 ring-[var(--border-strong)]"
                            : "text-[var(--ink-secondary)] hover:bg-[var(--bg-elevated)]/70 hover:text-[var(--ink-primary)]",
                        )}
                      >
                        <div className="flex min-w-0 items-center gap-2.5">
                          <CommandItemIcon
                            icon={item.icon}
                            paused={snapshot.paused}
                            muted={snapshot.muted}
                          />
                          <div className="min-w-0">
                            <div className="truncate text-sm font-medium text-[var(--ink-primary)]">
                              {item.label}
                            </div>
                            {item.subtitle && (
                              <div className="truncate text-[11px] text-[var(--ink-muted)]">
                                {item.subtitle}
                              </div>
                            )}
                          </div>
                        </div>
                        {item.badge && (
                          <Badge
                            className={cn(
                              "shrink-0 normal-case tracking-normal",
                              item.isActive
                                ? "border-[var(--accent)]/40 bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                                : "text-[var(--ink-muted)]",
                            )}
                          >
                            {item.badge}
                          </Badge>
                        )}
                      </button>
                    );
                  })}
                </div>
              </div>
            ))
          )}
        </div>

        {/* Footer keyboard hints */}
        <div className="flex items-center justify-between gap-3 border-t border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-4 py-2 text-[11px] text-[var(--ink-muted)]">
          <div className="flex items-center gap-3">
            <span className="inline-flex items-center gap-1">
              <kbd className="rounded border border-[var(--border-strong)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--ink-secondary)]">
                ↑↓
              </kbd>
              <span>{t.cmdHintNavigate}</span>
            </span>
            <span className="inline-flex items-center gap-1">
              <kbd className="rounded border border-[var(--border-strong)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--ink-secondary)]">
                ↵
              </kbd>
              <span>{t.cmdHintRun}</span>
            </span>
            <span className="inline-flex items-center gap-1">
              <kbd className="rounded border border-[var(--border-strong)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--ink-secondary)]">
                Esc
              </kbd>
              <span>{t.cmdHintClose}</span>
            </span>
          </div>
        </div>
      </DialogContent>
    </Dialog>
    </>
  );
}
