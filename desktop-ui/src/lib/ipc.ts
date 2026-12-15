import { Channel, convertFileSrc, invoke } from "@tauri-apps/api/core";
import type {
  BackendCmdDto,
  BackendStreamEvent,
  DesktopSettingsDto,
  PlatformKind,
  Track,
  UiSnapshotDto,
} from "@/types/sonata";

declare global {
  interface Window {
    __TAURI_INTERNALS__?: unknown;
  }
}

export function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && typeof window.__TAURI_INTERNALS__ !== "undefined";
}

export function fileUrlToLocalPath(fileUrl: string): string | null {
  try {
    const parsed = new URL(fileUrl);
    if (parsed.protocol !== "file:") return null;
    const decodedPath = decodeURIComponent(parsed.pathname);
    if (!decodedPath) return null;
    if (parsed.hostname && parsed.hostname.toLowerCase() !== "localhost") {
      return `//${parsed.hostname}${decodedPath}`;
    }
    if (/^\/[A-Za-z]:\//.test(decodedPath)) {
      return decodedPath.slice(1);
    }
    return decodedPath;
  } catch {
    const stripped = fileUrl.replace(/^file:\/\//i, "");
    if (!stripped) return null;
    try {
      const decoded = decodeURIComponent(stripped);
      return /^\/[A-Za-z]:\//.test(decoded) ? decoded.slice(1) : decoded;
    } catch {
      return stripped;
    }
  }
}

export function resolveArtworkSrc(urlOrPath?: string | null): string | undefined {
  if (!urlOrPath) return undefined;
  const trimmed = urlOrPath.trim();
  if (!trimmed) return undefined;
  if (
    trimmed.startsWith("https://") ||
    trimmed.startsWith("data:") ||
    trimmed.startsWith("asset://") ||
    trimmed.startsWith("http://asset.localhost/")
  ) {
    return trimmed;
  }
  if (trimmed.startsWith("http://")) {
    return undefined;
  }
  const localPath = trimmed.toLowerCase().startsWith("file://")
    ? fileUrlToLocalPath(trimmed)
    : trimmed;
  if (!localPath) return undefined;
  if (isTauriRuntime()) {
    try {
      return convertFileSrc(localPath);
    } catch {
      return undefined;
    }
  }
  return localPath;
}

export async function subscribeBackendState(
  onEvent: (ev: BackendStreamEvent) => void,
  generation?: number,
): Promise<() => void> {
  if (!isTauriRuntime()) {
    onEvent({ type: "Snapshot", data: createEmptySnapshot() });
    return () => {};
  }
  const channel = new Channel<BackendStreamEvent>();
  channel.onmessage = onEvent;
  await invoke("subscribe_state", { onEvent: channel, generation });
  return () => {
    channel.onmessage = () => {};
  };
}

export async function dispatchBackendCmd(cmd: BackendCmdDto): Promise<void> {
  if (!isTauriRuntime()) {
    return;
  }
  await invoke("dispatch_cmd", { cmd });
}

export async function fetchDesktopSettings(): Promise<DesktopSettingsDto> {
  if (!isTauriRuntime()) {
    return {
      language: "en",
      theme_mode: "dark",
      adaptive_art_color: true,
      show_queue_panel: true,
      pinned_collections: [],
    };
  }
  return invoke<DesktopSettingsDto>("get_desktop_settings");
}

export async function saveDesktopSettings(settings: DesktopSettingsDto): Promise<void> {
  if (!isTauriRuntime()) {
    return;
  }
  await invoke("update_desktop_settings", { settings });
}

export async function fetchPlatform(): Promise<PlatformKind> {
  if (!isTauriRuntime()) {
    return "linux";
  }
  return invoke<PlatformKind>("get_platform");
}

export async function fetchShowWindowControls(): Promise<boolean> {
  if (!isTauriRuntime()) {
    return false;
  }
  return invoke<boolean>("should_show_window_controls");
}

export async function windowMinimize(): Promise<void> {
  if (!isTauriRuntime()) return;
  await invoke("window_minimize");
}

export async function windowToggleMaximize(): Promise<void> {
  if (!isTauriRuntime()) return;
  await invoke("window_toggle_maximize");
}

export async function windowClose(): Promise<void> {
  if (!isTauriRuntime()) return;
  await invoke("window_close");
}

export async function windowStartDragging(): Promise<void> {
  if (!isTauriRuntime()) return;
  await invoke("window_start_dragging");
}

export async function windowToggleFullscreen(enabled?: boolean): Promise<boolean> {
  if (!isTauriRuntime()) return enabled ?? false;
  return invoke<boolean>("window_toggle_fullscreen", { enabled: enabled ?? null });
}

export async function windowSetMiniMode(enabled: boolean): Promise<boolean> {
  if (!isTauriRuntime()) return enabled;
  const result = await invoke<boolean>("window_set_mini_mode", { enabled });
  return typeof result === "boolean" ? result : enabled;
}

export const MAX_PLAYLIST_IMPORT_BYTES = 16 * 1024 * 1024;

function stripCrlf(value: string): string {
  return value.replace(/[\r\n]+/g, " ").trim();
}

function formatTrackExportUri(trackId: string): string {
  const trimmed = stripCrlf(trackId);
  if (trimmed.startsWith("local:")) {
    try {
      return decodeURIComponent(trimmed.slice("local:".length));
    } catch {
      return trimmed;
    }
  }
  const hasExternalPrefix =
    trimmed.startsWith("jellyfin:") ||
    trimmed.startsWith("subsonic:") ||
    trimmed.startsWith("smb:") ||
    trimmed.startsWith("webdav:") ||
    trimmed.startsWith("spotify:");
  if (hasExternalPrefix || !trimmed) {
    return trimmed;
  }
  return `https://music.youtube.com/watch?v=${encodeURIComponent(trimmed)}`;
}

export function sanitizePlaylistFilename(name: string): string {
  const withoutControl = Array.from(name, (ch) => (ch.charCodeAt(0) < 32 ? "_" : ch)).join("");
  const cleaned = withoutControl
    .replace(/[<>:"/\\|?*]/g, "_")
    .trim()
    .replace(/^[._\s]+|[._\s]+$/g, "");
  return cleaned || "playlist";
}

function derivePlaylistFallbackName(filename: string, defaultName: string): string {
  const base = filename.split(/[\\/]/).pop() ?? "";
  const stem = base.replace(/\.[^.]+$/, "").trim();
  return stem || defaultName;
}

export async function formatPlaylistExport(
  name: string,
  tracks: Track[],
  format: "m3u8" | "json",
): Promise<string> {
  if (isTauriRuntime()) {
    return invoke<string>("format_playlist_export", { name, tracks, format });
  }
  const cleanName = stripCrlf(name) || "Playlist";
  if (format === "json") {
    return JSON.stringify(
      {
        version: 1,
        name: cleanName,
        exported_at_epoch_secs: Math.floor(Date.now() / 1000),
        tracks,
      },
      null,
      2,
    );
  }
  const lines = ["#EXTM3U", `#PLAYLIST:${cleanName}`];
  for (const track of tracks) {
    const duration =
      track.duration_secs != null && Number.isFinite(track.duration_secs)
        ? Math.round(track.duration_secs)
        : -1;
    const artist = stripCrlf(track.artist);
    const title = stripCrlf(track.title);
    const id = stripCrlf(track.id);
    const album = stripCrlf(track.album);
    lines.push(`#EXTINF:${duration},${artist} - ${title}`);
    lines.push(`#EXT-SONATA-ID:${id}`);
    if (album) {
      lines.push(`#EXT-SONATA-ALBUM:${album}`);
    }
    lines.push(formatTrackExportUri(id));
  }
  return `${lines.join("\n")}\n`;
}

export function triggerTextFileDownload(
  filename: string,
  content: string,
  mimeType: string,
): void {
  if (
    typeof document === "undefined" ||
    typeof URL === "undefined" ||
    typeof URL.createObjectURL !== "function"
  ) {
    return;
  }
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  try {
    const link = document.createElement("a");
    link.href = url;
    link.download = filename;
    link.rel = "noopener";
    link.style.display = "none";
    document.body.appendChild(link);
    link.click();
    link.remove();
  } finally {
    if (typeof URL.revokeObjectURL === "function") {
      URL.revokeObjectURL(url);
    }
  }
}

export type PlaylistImportReadResult =
  | { ok: true; content: string; fallback_name: string }
  | { ok: false; reason: "too_large" | "read_error" };

function readFileAsText(file: File): Promise<string> {
  if (typeof file.text === "function") {
    return file.text();
  }
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(typeof reader.result === "string" ? reader.result : "");
    reader.onerror = () => reject(reader.error ?? new Error("Failed to read file"));
    reader.readAsText(file);
  });
}

export async function readPlaylistImportFile(
  file: File,
  defaultName: string,
): Promise<PlaylistImportReadResult> {
  if (file.size > MAX_PLAYLIST_IMPORT_BYTES) {
    return { ok: false, reason: "too_large" };
  }
  try {
    const content = await readFileAsText(file);
    return {
      ok: true,
      content,
      fallback_name: derivePlaylistFallbackName(file.name, defaultName),
    };
  } catch {
    return { ok: false, reason: "read_error" };
  }
}

export function createEmptySnapshot(): UiSnapshotDto {
  return {
    config: {
      language: "en",
      volume: 85,
      shuffle: false,
      repeat_mode: "off",
      autoplay: true,
      provider_mode: "both",
      audio_quality: "lossless",
      hifi_substitution: false,
      jiosaavn_enabled: false,
      cache_limit_gb: 2,
      motion_covers: false,
      reduce_motion: false,
      downloads_limit_gb: 10,
      discord_rpc_enabled: true,
      playback_speed: 1.0,
      skip_silence: false,
      lyrics_translate: false,
      lyrics_romanize: false,
      lyrics_provider_order: [
        "lrcred",
        "netease",
        "unison",
        "lrccx",
        "lrclib",
        "ytmusic",
        "megalobiz",
      ],
      video_quality: "Auto",
      scrobble_servers_to_ytm: false,
      personal_only_mode: false,
      auto_download_liked: false,
      auto_upgrade_downloads_to_flac: false,
      smart_sync_interval_hours: 6,
      active_user_counter_enabled: true,
      local_music_enabled: true,
      local_music_dirs: [],
      gapless_enabled: true,
      crossfade_secs: 0,
      automix_enabled: false,
      eq_enabled: false,
      eq_bands_db: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
      eq_preamp_db: 0,
      custom_eq_presets: [],
      device_auto_eq_enabled: true,
      device_eq_profiles: {},
      normalization_mode: "off",
      audio_device: "auto",
      audio_exclusive: false,
      connect_enabled: false,
      connect_device_name: "Sonata Desktop",
    },
    active_nav: { kind: "Home" },
    status_line: "",
    available_browsers: [],
    signing_in: false,
    provider_state: {
      active_provider: "you_tube_music",
      capabilities: {
        supports_music_video: true,
        supports_remote_history: true,
        supports_dislikes: true,
        supports_playlist_cover_upload: true,
        supports_explicit_switch: true,
        supports_mood_chips: true,
        supports_radio_mixes: true,
      },
      accounts: [
        { provider: "you_tube_music", signed_in: false, profile: null },
        { provider: "deezer", signed_in: false, profile: null },
        { provider: "tidal", signed_in: false, profile: null },
        { provider: "qobuz", signed_in: false, profile: null },
      ],
    },
    tidal_device_auth: null,
    ytm_playlists: [],
    library_albums: [],
    library_artists: [],
    library_extras_loading: false,
    home_chips: [],
    home_shelves: [],
    home_loading: false,
    explore_shelves: [],
    mood_tiles: [],
    explore_loading: false,
    mood_page_title: "",
    mood_page_shelves: [],
    mood_page_loading: false,
    radio_shelves: [],
    radio_loading: false,
    history_tracks: [],
    history_loading: false,
    last_played_tracks: [],
    recent_searches: [],
    search_suggestions: [],
    search_query: "",
    search_results: [],
    search_rich: { songs: [], albums: [], artists: [], playlists: [] },
    search_loading: false,
    playlist_heading: "",
    playlist_subtitle: "",
    playlist_editable: false,
    playlist_tracks: [],
    playlist_loading: false,
    album_detail: undefined,
    album_loading: false,
    artist_loading: false,
    liked_track_ids: [],
    queue: [],
    current_index: undefined,
    paused: true,
    muted: false,
    position_secs: 0,
    duration_secs: 0,
    volume: 85,
    shuffle: false,
    repeat: "off",
    autoplay: true,
    stream_badge: "",
    upgrading_quality: false,
    loading_track: false,
    playback_speed: 1.0,
    skip_silence: false,
    bit_transparent_dsp: true,
    audio_devices: [{ name: "auto", description: "Auto", kind: "system_default", backend: "auto", supports_exclusive: false }],
    audio_pipeline: {
      source_label: "",
      delivery: "stream",
      codec: null,
      bitrate_kbps: null,
      input_sample_rate_hz: null,
      input_bit_depth: null,
      input_channels: null,
      output_sample_rate_hz: null,
      output_bit_depth: null,
      output_channels: null,
      resampled: false,
      current_ao: null,
      configured_device: "auto",
      active_device: "auto",
      device_fallback_active: false,
      audio_exclusive: false,
      exclusive_supported: true,
      bit_perfect_state: "disabled",
      device_kind: "system_default",
      dac_contention_notice: null,
    },
    video_mode: false,
    video_loading: false,
    lyrics: { kind: "Empty" },
    lyrics_providers: [],
    active_lyrics_provider_id: null,
    lyrics_offset_ms: 0,
    ambient_rgb: [28, 28, 34],
    has_motion_cover: false,
    motion_cover_path: null,
    checking_updates: false,
    downloaded_tracks: [],
    downloaded_collections: [],
    synced_collection_ids: [],
    downloaded_track_ids: [],
    downloading_track_ids: [],
    upgrading_downloads: false,
    downloads_total_bytes: 0,
    discord_status: "",
    server_profiles: [],
    server_statuses: {},
    server_health: {},
    server_speed_tests: {},
    server_speed_testing: [],
    server_artists: [],
    server_albums: [],
    server_playlists: [],
    server_tracks: [],
    server_loading: false,
    local_tracks: [],
    local_scanning: false,
    personal_playlists: [],
    scrobble_status: {
      lastfm_enabled: false,
      lastfm_configured: false,
      lastfm_username: "",
      lastfm_api_key: "",
      listenbrainz_enabled: false,
      listenbrainz_configured: false,
      listenbrainz_username: "",
    },
    stats_window: "Week",
    stats_summary: {
      total_plays: 0,
      total_listening_secs: 0,
      unique_tracks: 0,
      unique_artists: 0,
      top_tracks: [],
      top_artists: [],
    },
    stats_loading: false,
    connect_running: false,
    connect_paired_devices: [],
    automix_models_ready: false,
    automix_models_downloading: false,
    automix_models_total_bytes: 0,
    automix_models_error: null,
    mixing_state: null,
  };
}
