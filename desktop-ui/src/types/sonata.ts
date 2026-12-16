export type PlatformKind = "macos" | "windows" | "linux";
export type AppLanguage = "en" | "tr" | "ru";
export type ThemeModePref = "system" | "dark" | "light";
type RepeatMode = "off" | "all" | "one";
export type NormalizationMode = "off" | "replaygain_track" | "replaygain_album" | "dynamic";
export type ProviderSource =
  | "YouTubeMusic"
  | "Tidal"
  | "Qobuz"
  | "Deezer"
  | "Spotify"
  | "Extension";
export type CatalogProvider = "you_tube_music" | "tidal" | "qobuz" | "deezer";
export type StreamQualityTier = "lossless" | "high" | "medium" | "low";
export type LyricsSyncKind = "plain" | "line_synced" | "word_synced";
type ProviderMode = "both" | "you_tube_music" | "spotify";
export type ServerKind = "Jellyfin" | "Subsonic" | "Smb" | "WebDav";
export type StatsWindow = "Week" | "Month" | "AllTime";
type AudioDeliveryKind = "offline" | "cached" | "stream";
export type BitPerfectState =
  | "active"
  | "rate_matched_shared"
  | "resampled"
  | "bypassed_by_dsp"
  | "unsupported_by_device_or_os"
  | "disabled";
export type AudioDeviceKind =
  | "usb_dac"
  | "digital_out"
  | "wired"
  | "bluetooth"
  | "speaker"
  | "system_default";
export type AudioBackendKind =
  | "alsa_direct"
  | "pipe_wire"
  | "pulse_audio"
  | "wasapi"
  | "core_audio"
  | "core_audio_exclusive"
  | "auto";

export const MIN_LYRIC_OFFSET_MS = -5000;
export const MAX_LYRIC_OFFSET_MS = 5000;
export const LYRIC_OFFSET_STEP_MS = 100;

export interface AudioOutputDeviceDto {
  name: string;
  description: string;
  kind?: AudioDeviceKind;
  backend?: AudioBackendKind;
  supports_exclusive?: boolean;
}

interface CustomEqPresetDto {
  name: string;
  bands_db: number[];
}

export interface AudioPipelineDto {
  source_label: string;
  delivery: AudioDeliveryKind;
  codec: string | null;
  bitrate_kbps: number | null;
  input_sample_rate_hz: number | null;
  input_bit_depth: number | null;
  input_channels: number | null;
  output_sample_rate_hz: number | null;
  output_bit_depth: number | null;
  output_channels: number | null;
  resampled: boolean;
  current_ao: string | null;
  configured_device: string;
  active_device: string;
  device_fallback_active: boolean;
  audio_exclusive: boolean;
  exclusive_supported: boolean;
  bit_perfect_state?: BitPerfectState;
  device_kind?: AudioDeviceKind;
  dac_contention_notice?: string | null;
}

export interface Track {
  id: string;
  title: string;
  artist: string;
  album: string;
  album_id?: string | null;
  duration_secs?: number | null;
  thumbnail_url?: string | null;
  liked: boolean;
  set_video_id?: string | null;
  audio_badge?: string | null;
  is_explicit: boolean;
  source: ProviderSource;
}

interface Playlist {
  id: string;
  name: string;
  track_count?: number | null;
  thumbnail_url?: string | null;
  is_owned: boolean;
  source: ProviderSource;
}

interface PersonalPlaylist {
  id: string;
  name: string;
  tracks: Track[];
  created_at_epoch_secs: number;
  updated_at_epoch_secs: number;
}

type HomeCardKind =
  | "Playlist"
  | "Album"
  | "Artist"
  | "Song"
  | "Video"
  | "Mood";

export interface HomeCard {
  id: string;
  title: string;
  subtitle: string;
  thumbnail_url?: string | null;
  kind?: HomeCardKind;
  is_playlist: boolean;
  is_album: boolean;
  is_artist: boolean;
  source: ProviderSource;
  browse_params?: string | null;
  track?: Track | null;
}

interface HomeShelf {
  title: string;
  cards: HomeCard[];
  tracks: Track[];
}

interface MoodChip {
  title: string;
  params: string;
}

interface MoodCategoryTile {
  title: string;
  browse_id: string;
  params: string;
  color?: string | null;
  thumbnail_url?: string | null;
}

interface AlbumDetail {
  id: string;
  title: string;
  artist: string;
  artist_id?: string | null;
  year?: string | null;
  thumbnail_url?: string | null;
  tracks: Track[];
  description?: string | null;
  audio_playlist_id?: string | null;
  is_saved?: boolean;
}

interface ArtistPage {
  id: string;
  channel_id?: string | null;
  is_subscribed?: boolean;
  name: string;
  description?: string | null;
  thumbnail_url?: string | null;
  banner_url?: string | null;
  subscribers?: string | null;
  top_tracks: Track[];
  songs_browse_id?: string | null;
  albums: HomeCard[];
  albums_browse_id?: string | null;
  singles: HomeCard[];
  singles_browse_id?: string | null;
  playlists: HomeCard[];
  related_artists: HomeCard[];
}

interface RichSearchResult {
  top_result?: HomeCard | null;
  top_track?: Track | null;
  songs: Track[];
  albums: HomeCard[];
  artists: HomeCard[];
  playlists: HomeCard[];
}

interface TimedWord {
  text: string;
  start_ms: number;
  end_ms: number;
}

export interface TimedLine {
  text: string;
  start_ms: number;
  end_ms: number;
  words: TimedWord[];
  speaker?: string | null;
  background?: boolean;
}

type LyricsState =
  | { kind: "Empty" }
  | { kind: "Loading" }
  | { kind: "Synced"; lines: TimedLine[]; source?: string }
  | { kind: "Plain"; text: string; source?: string }
  | { kind: "Unavailable" };

export interface LyricsProviderDto {
  provider_id: string;
  provider_name: string;
  sync_kind: LyricsSyncKind;
  is_synced: boolean;
  is_word_synced: boolean;
}

export interface ProviderCapabilitiesDto {
  supports_music_video: boolean;
  supports_remote_history: boolean;
  supports_dislikes: boolean;
  supports_playlist_cover_upload: boolean;
  supports_explicit_switch: boolean;
  supports_mood_chips: boolean;
  supports_radio_mixes: boolean;
}

export interface ProviderAccountProfileDto {
  name: string;
  email?: string | null;
  handle?: string | null;
  avatar_url?: string | null;
}

export interface ProviderAccountStatusDto {
  provider: CatalogProvider;
  signed_in: boolean;
  profile?: ProviderAccountProfileDto | null;
}

export interface ActiveProviderStateDto {
  active_provider: CatalogProvider;
  capabilities: ProviderCapabilitiesDto;
  accounts: ProviderAccountStatusDto[];
}

export interface TidalDeviceAuthSessionDto {
  device_code: string;
  user_code: string;
  verification_uri: string;
  verification_uri_complete: string;
  expires_in_secs: number;
  interval_secs: number;
}

interface BrowserOption {
  id: string;
  label: string;
  detected: boolean;
}

export interface YtAccountProfile {
  name?: string | null;
  handle?: string | null;
  avatar_url?: string | null;
}

interface DownloadedTrack {
  track_id: string;
  title: string;
  artist: string;
  album: string;
  duration_secs?: number | null;
  file_path: string;
  artwork_path?: string | null;
  badge: string;
  bytes: number;
}

interface DownloadedCollection {
  collection_id: string;
  title: string;
  artwork_path?: string | null;
  track_ids: string[];
}

export interface ServerProfile {
  id: string;
  name: string;
  kind: ServerKind;
  base_url: string;
  username?: string | null;
  library_ids: string[];
  share?: string | null;
  domain?: string | null;
  local_mount_path?: string | null;
  allow_insecure_lan_http?: boolean;
  enabled: boolean;
}

interface ServerHealthReport {
  alive: boolean;
  latency_ms?: number | null;
  message: string;
}

interface ServerSpeedTestReport {
  alive: boolean;
  latency_ms: number;
  download_mbps?: number | null;
  bytes_tested: number;
  sample_note: string;
}

interface ScrobbleUiStatus {
  lastfm_enabled: boolean;
  lastfm_configured: boolean;
  lastfm_username: string;
  lastfm_api_key: string;
  listenbrainz_enabled: boolean;
  listenbrainz_configured: boolean;
  listenbrainz_username: string;
  last_error?: string | null;
}

interface StatsSummary {
  total_plays: number;
  total_listening_secs: number;
  unique_tracks: number;
  unique_artists: number;
  top_tracks: Array<{ title: string; artist: string; play_count: number; total_secs: number }>;
  top_artists: Array<{ artist: string; play_count: number; total_secs: number }>;
}

interface PairedDeviceInfo {
  device_id: string;
  device_name: string;
  paired_at_unix: number;
}

interface PendingPairRequest {
  request_id: string;
  device_id: string;
  device_name: string;
  created_at_unix: number;
}

interface UpdateCheckResult {
  current_version: string;
  latest_version: string;
  update_available: boolean;
  release_url: string;
  notes?: string | null;
}

export type NavTargetDto =
  | { kind: "Home" }
  | { kind: "Explore" }
  | { kind: "Radio" }
  | { kind: "Library" }
  | { kind: "History" }
  | { kind: "Stats" }
  | { kind: "Search" }
  | { kind: "Queue" }
  | { kind: "Playlist"; id: string }
  | { kind: "Album"; id: string }
  | { kind: "Artist"; id: string }
  | { kind: "MoodCategory"; title: string; browse_id: string; params: string }
  | { kind: "ShelfDetail"; title: string }
  | { kind: "Settings" };

interface DesktopConfigDto {
  language: AppLanguage;
  volume: number;
  shuffle: boolean;
  repeat_mode: RepeatMode;
  autoplay: boolean;
  provider_mode: ProviderMode;
  audio_quality: StreamQualityTier;
  hifi_substitution: boolean;
  jiosaavn_enabled: boolean;
  cache_limit_gb: number;
  motion_covers: boolean;
  reduce_motion: boolean;
  preferred_browser?: string | null;
  desktop_ytm_browser?: string | null;
  downloads_dir?: string | null;
  downloads_limit_gb: number;
  discord_rpc_enabled: boolean;
  playback_speed: number;
  skip_silence: boolean;
  lyrics_translate: boolean;
  lyrics_romanize: boolean;
  lyrics_provider_order: string[];
  video_quality: string;
  scrobble_servers_to_ytm: boolean;
  personal_only_mode: boolean;
  auto_download_liked: boolean;
  auto_upgrade_downloads_to_flac: boolean;
  smart_sync_interval_hours: number;
  active_user_counter_enabled: boolean;
  local_music_enabled: boolean;
  local_music_dirs: string[];
  gapless_enabled: boolean;
  crossfade_secs: number;
  automix_enabled: boolean;
  eq_enabled: boolean;
  eq_bands_db: number[];
  eq_preamp_db: number;
  custom_eq_presets?: CustomEqPresetDto[];
  device_auto_eq_enabled?: boolean;
  device_eq_profiles?: Record<string, string>;
  normalization_mode: NormalizationMode;
  audio_device: string;
  audio_exclusive: boolean;
  connect_enabled: boolean;
  connect_device_name: string;
}

type UiConfigDto = DesktopConfigDto;

export interface DesktopSettingsDto {
  language: AppLanguage;
  theme_mode: ThemeModePref;
  adaptive_art_color: boolean;
  show_queue_panel: boolean;
  pinned_collections: Array<{
    id: string;
    title: string;
    subtitle: string;
    thumbnail_url?: string | null;
    is_album: boolean;
    is_artist?: boolean;
  }>;
}

export interface UiSnapshotDto {
  config: DesktopConfigDto;
  active_nav: NavTargetDto;
  status_line: string;
  available_browsers: BrowserOption[];
  signed_in_browser?: string | null;
  user_profile?: YtAccountProfile | null;
  user_avatar_path?: string | null;
  signing_in: boolean;
  sign_in_error?: string | null;
  provider_state: ActiveProviderStateDto;
  tidal_device_auth?: TidalDeviceAuthSessionDto | null;
  ytm_playlists: Playlist[];
  library_albums: HomeCard[];
  library_artists: HomeCard[];
  library_extras_loading: boolean;
  home_chips: MoodChip[];
  active_home_chip?: MoodChip | null;
  home_shelves: HomeShelf[];
  home_loading: boolean;
  home_error?: string | null;
  explore_shelves: HomeShelf[];
  mood_tiles: MoodCategoryTile[];
  explore_loading: boolean;
  mood_page_title: string;
  mood_page_shelves: HomeShelf[];
  mood_page_loading: boolean;
  shelf_detail?: HomeShelf | null;
  radio_shelves: HomeShelf[];
  radio_loading: boolean;
  history_tracks: Track[];
  history_loading: boolean;
  last_played_tracks: Track[];
  recent_searches: string[];
  search_suggestions: string[];
  search_query: string;
  search_results: Track[];
  search_rich: RichSearchResult;
  search_loading: boolean;
  playlist_id?: string | null;
  playlist_heading: string;
  playlist_subtitle: string;
  playlist_cover_url?: string | null;
  playlist_editable: boolean;
  playlist_tracks: Track[];
  playlist_loading: boolean;
  album_detail?: AlbumDetail | null;
  album_loading: boolean;
  album_error?: string | null;
  artist_page?: ArtistPage | null;
  artist_banner_url?: string | null;
  artist_loading: boolean;
  artist_error?: string | null;
  liked_track_ids: string[];
  queue: Track[];
  current_index?: number | null;
  paused: boolean;
  muted: boolean;
  position_secs: number;
  duration_secs: number;
  volume: number;
  shuffle: boolean;
  repeat: RepeatMode;
  autoplay: boolean;
  stream_badge: string;
  upgrading_quality: boolean;
  loading_track: boolean;
  playback_speed: number;
  skip_silence: boolean;
  bit_transparent_dsp: boolean;
  audio_devices: AudioOutputDeviceDto[];
  audio_pipeline: AudioPipelineDto;
  sleep_timer_remaining_secs?: number | null;
  video_mode: boolean;
  video_loading: boolean;
  has_music_video_candidate?: boolean;
  available_video_qualities?: string[];
  lyrics: LyricsState;
  lyrics_providers: LyricsProviderDto[];
  active_lyrics_provider_id?: string | null;
  lyrics_offset_ms?: number;
  translated_lyrics?: string[] | null;
  romanized_lyrics?: string[] | null;
  art_path?: string | null;
  ambient_rgb: [number, number, number];
  has_motion_cover: boolean;
  motion_cover_path?: string | null;
  spotify_notice?: string | null;
  update_info?: UpdateCheckResult | null;
  checking_updates: boolean;
  downloaded_tracks: DownloadedTrack[];
  downloaded_collections: DownloadedCollection[];
  synced_collection_ids: string[];
  downloaded_track_ids: string[];
  downloading_track_ids: string[];
  upgrading_downloads: boolean;
  downloads_total_bytes: number;
  discord_status: string;
  server_profiles: ServerProfile[];
  server_statuses: Record<string, string>;
  server_health: Record<string, ServerHealthReport>;
  server_speed_tests: Record<string, ServerSpeedTestReport>;
  server_speed_testing: string[];
  active_server_id?: string | null;
  server_libraries?: Array<{ id: string; name: string; kind: string }>;
  server_artists: HomeCard[];
  server_albums: HomeCard[];
  server_playlists: Playlist[];
  server_tracks: Track[];
  server_current_folder?: string | null;
  server_loading: boolean;
  server_test_result?: { Ok?: string; Err?: string } | null;
  local_tracks: Track[];
  local_scanning: boolean;
  personal_playlists: PersonalPlaylist[];
  scrobble_status: ScrobbleUiStatus;
  stats_window: StatsWindow;
  stats_summary: StatsSummary;
  stats_loading: boolean;
  connect_running: boolean;
  connect_http_port?: number | null;
  connect_pin?: string | null;
  connect_paired_devices: PairedDeviceInfo[];
  connect_pending_pair?: PendingPairRequest | null;
  connect_error?: string | null;
  automix_models_ready: boolean;
  automix_models_downloading: boolean;
  automix_models_total_bytes: number;
  automix_models_error?: string | null;
  mixing_state?: MixingStateDto | null;
}

interface MixingStateDto {
  active: boolean;
  kind: string;
  outgoing_title: string;
  incoming_title: string;
  progress: number;
  duration_secs: number;
  out_bpm?: number | null;
  in_bpm?: number | null;
  current_tempo_ratio: number;
  loop_bars?: number | null;
}

interface SnapshotRevisionsDto {
  config: number;
  status: number;
  auth: number;
  playlists: number;
  home: number;
  explore: number;
  radio: number;
  history: number;
  search: number;
  detail: number;
  liked: number;
  queue: number;
  playback: number;
  audio: number;
  lyrics: number;
  downloads: number;
  servers: number;
  local: number;
  stats: number;
  connect: number;
}

export interface UiSnapshotDeltaDto {
  snapshot_revision: number;
  revisions: SnapshotRevisionsDto;
  config?: UiConfigDto;
  status?: Pick<
    UiSnapshotDto,
    | "active_nav"
    | "status_line"
    | "spotify_notice"
    | "update_info"
    | "checking_updates"
    | "discord_status"
  >;
  auth?: Pick<
    UiSnapshotDto,
    | "available_browsers"
    | "signed_in_browser"
    | "user_profile"
    | "user_avatar_path"
    | "signing_in"
    | "sign_in_error"
    | "provider_state"
    | "tidal_device_auth"
  >;
  playlists?: Pick<
    UiSnapshotDto,
    | "ytm_playlists"
    | "library_albums"
    | "library_artists"
    | "library_extras_loading"
    | "personal_playlists"
  >;
  home?: Pick<
    UiSnapshotDto,
    "home_chips" | "active_home_chip" | "home_shelves" | "home_loading" | "home_error"
  >;
  explore?: Pick<
    UiSnapshotDto,
    | "explore_shelves"
    | "mood_tiles"
    | "explore_loading"
    | "mood_page_title"
    | "mood_page_shelves"
    | "mood_page_loading"
    | "shelf_detail"
  >;
  radio?: Pick<UiSnapshotDto, "radio_shelves" | "radio_loading">;
  history?: Pick<
    UiSnapshotDto,
    "history_tracks" | "history_loading" | "last_played_tracks" | "recent_searches"
  >;
  search?: Pick<
    UiSnapshotDto,
    "search_suggestions" | "search_query" | "search_results" | "search_rich" | "search_loading"
  >;
  detail?: Pick<
    UiSnapshotDto,
    | "playlist_id"
    | "playlist_heading"
    | "playlist_subtitle"
    | "playlist_cover_url"
    | "playlist_editable"
    | "playlist_tracks"
    | "playlist_loading"
    | "album_detail"
    | "album_loading"
    | "album_error"
    | "artist_page"
    | "artist_banner_url"
    | "artist_loading"
    | "artist_error"
  >;
  liked?: Pick<UiSnapshotDto, "liked_track_ids">;
  queue?: Pick<UiSnapshotDto, "queue">;
  playback?: Pick<
    UiSnapshotDto,
    | "current_index"
    | "paused"
    | "muted"
    | "position_secs"
    | "duration_secs"
    | "volume"
    | "shuffle"
    | "repeat"
    | "autoplay"
    | "stream_badge"
    | "upgrading_quality"
    | "loading_track"
    | "playback_speed"
    | "skip_silence"
    | "bit_transparent_dsp"
    | "sleep_timer_remaining_secs"
    | "video_mode"
    | "video_loading"
    | "has_music_video_candidate"
    | "available_video_qualities"
    | "art_path"
    | "ambient_rgb"
    | "has_motion_cover"
    | "motion_cover_path"
    | "mixing_state"
  >;
  audio?: Pick<UiSnapshotDto, "audio_devices" | "audio_pipeline">;
  lyrics?: Pick<
    UiSnapshotDto,
    | "lyrics"
    | "lyrics_providers"
    | "active_lyrics_provider_id"
    | "lyrics_offset_ms"
    | "translated_lyrics"
    | "romanized_lyrics"
  >;
  downloads?: Pick<
    UiSnapshotDto,
    | "downloaded_tracks"
    | "downloaded_collections"
    | "synced_collection_ids"
    | "downloaded_track_ids"
    | "downloading_track_ids"
    | "upgrading_downloads"
    | "downloads_total_bytes"
  >;
  servers?: Pick<
    UiSnapshotDto,
    | "server_profiles"
    | "server_statuses"
    | "server_health"
    | "server_speed_tests"
    | "server_speed_testing"
    | "active_server_id"
    | "server_libraries"
    | "server_artists"
    | "server_albums"
    | "server_playlists"
    | "server_tracks"
    | "server_current_folder"
    | "server_loading"
    | "server_test_result"
  >;
  local?: Pick<UiSnapshotDto, "local_tracks" | "local_scanning">;
  stats?: Pick<UiSnapshotDto, "scrobble_status" | "stats_window" | "stats_summary" | "stats_loading">;
  connect?: Pick<
    UiSnapshotDto,
    | "connect_running"
    | "connect_http_port"
    | "connect_pin"
    | "connect_paired_devices"
    | "connect_pending_pair"
    | "connect_error"
    | "automix_models_ready"
    | "automix_models_downloading"
    | "automix_models_total_bytes"
    | "automix_models_error"
  >;
}

export interface ProgressTickDto {
  position_secs: number;
  duration_secs: number;
  paused: boolean;
  loading_track: boolean;
  playback_speed: number;
}

export type BackendStreamEvent =
  | { type: "Snapshot"; data: UiSnapshotDto }
  | { type: "SnapshotDelta"; data: UiSnapshotDeltaDto }
  | { type: "Progress"; data: ProgressTickDto };

export type BackendCmdDto =
  | { type: "Navigate"; target: NavTargetDto }
  | {
      type: "OpenCollection";
      id: string;
      title: string;
      subtitle: string;
      thumbnail_url?: string | null;
      editable: boolean;
    }
  | { type: "OpenArtist"; id: string }
  | { type: "OpenArtistByName"; name: string }
  | {
      type: "OpenAlbum";
      album_id?: string | null;
      title: string;
      artist: string;
      thumbnail_url?: string | null;
    }
  | { type: "OpenMoodCategory"; title: string; browse_id: string; params: string }
  | { type: "OpenShelfDetail"; shelf: HomeShelf }
  | { type: "SelectHomeChip"; chip?: MoodChip | null }
  | { type: "RefreshActivePlaylist" }
  | { type: "RefreshHome" }
  | { type: "RefreshExplore" }
  | { type: "RefreshRadio" }
  | { type: "RefreshLibrary" }
  | { type: "RefreshHistory" }
  | { type: "StartTrackRadio"; track: Track }
  | { type: "StartQuickRadio" }
  | { type: "SignInWithBrowser"; browser_id: string }
  | { type: "ClearSignInError" }
  | { type: "SignOut" }
  | { type: "FetchSearchSuggestions"; query: string }
  | { type: "Search"; query: string }
  | { type: "PlayTracks"; tracks: Track[]; start_index: number; shuffle: boolean }
  | { type: "PlayQueueIndex"; index: number }
  | { type: "PlayTrackNext"; track: Track }
  | { type: "AddTrackToQueue"; track: Track }
  | { type: "RemoveFromQueue"; index: number }
  | { type: "MoveQueueItem"; from: number; to: number }
  | { type: "ClearQueue" }
  | { type: "ShuffleQueue" }
  | { type: "TogglePause" }
  | { type: "Stop" }
  | { type: "NextTrack" }
  | { type: "PrevTrack" }
  | { type: "SeekAbsolute"; secs: number }
  | { type: "SeekRelative"; secs: number }
  | { type: "SetVolume"; volume: number }
  | { type: "ToggleMute" }
  | { type: "ToggleShuffle" }
  | { type: "CycleRepeat" }
  | { type: "ToggleAutoplay" }
  | { type: "ToggleHiFi" }
  | { type: "ToggleJioSaavn" }
  | { type: "TogglePersonalOnlyMode" }
  | { type: "SetAutoDownloadLiked"; enabled: boolean }
  | { type: "ToggleLocalMusicEnabled" }
  | { type: "AddLocalMusicDir"; path: string }
  | { type: "RemoveLocalMusicDir"; path: string }
  | { type: "ScanLocalMusic" }
  | { type: "ToggleAttributePersonalToYtm" }
  | { type: "StepCacheLimit"; up: boolean }
  | { type: "ToggleMotionCovers" }
  | { type: "ToggleReduceMotion" }
  | { type: "SetLanguage"; language: AppLanguage }
  | { type: "SetPlaybackSpeed"; speed: number }
  | { type: "ToggleSkipSilence" }
  | { type: "SetSleepTimer"; minutes?: number | null }
  | { type: "ToggleLyricsTranslate" }
  | { type: "ToggleLyricsRomanize" }
  | { type: "SetLyricsOffset"; offset_ms: number }
  | { type: "StepLyricsOffset"; delta_ms: number }
  | { type: "ToggleLike"; track: Track }
  | { type: "ToggleSaveAlbum" }
  | {
      type: "ToggleSavePlaylist";
      id: string;
      title: string;
      thumbnail_url?: string | null;
      save: boolean;
    }
  | { type: "CreateYtmPlaylist"; name: string }
  | { type: "CreatePersonalPlaylist"; name: string }
  | { type: "SaveQueueAsPersonalPlaylist"; name: string }
  | { type: "ImportPersonalPlaylist"; content: string; fallback_name: string }
  | { type: "DeduplicatePersonalPlaylist"; id: string }
  | { type: "ExportPlaylist"; name: string; tracks: Track[]; format: "m3u8" | "json" }
  | { type: "DeletePersonalPlaylist"; id: string }
  | {
      type: "EditPlaylist";
      playlist_id: string;
      title?: string | null;
      description?: string | null;
      privacy?: "PRIVATE" | "UNLISTED" | "PUBLIC" | null;
      cover_path?: string | null;
      cover_base64?: string | null;
      cover_mime?: string | null;
    }
  | {
      type: "ReorderPlaylistTrack";
      playlist_id: string;
      from_index: number;
      to_index: number;
    }
  | {
      type: "ReorderPersonalPlaylistTrack";
      playlist_id: string;
      from_index: number;
      to_index: number;
    }
  | { type: "AddTrackToPlaylist"; track: Track; playlist_id: string; playlist_name: string }
  | { type: "AddTrackToPersonalPlaylist"; track: Track; playlist_id: string }
  | { type: "RemoveTrackFromPlaylist"; index: number }
  | { type: "CheckForUpdates" }
  | { type: "DownloadTrack"; track: Track; collection_id?: string | null; collection_title?: string | null }
  | {
      type: "DownloadCollection";
      collection_id: string;
      title: string;
      source: ProviderSource;
      artwork_url?: string | null;
      tracks: Track[];
    }
  | { type: "RemoveDownloadedTrack"; track_id: string }
  | { type: "RemoveDownloadedCollection"; collection_id: string }
  | { type: "StepDownloadsLimit"; up: boolean }
  | { type: "ClearAllDownloads" }
  | { type: "ToggleDiscordRpc" }
  | { type: "RefreshServers" }
  | {
      type: "SaveServerProfile";
      id?: string | null;
      name: string;
      kind: ServerKind;
      base_url: string;
      username?: string | null;
      password?: string | null;
      api_key?: string | null;
      bearer_token?: string | null;
      share?: string | null;
      allow_insecure_lan_http?: boolean;
    }
  | {
      type: "TestServerDraft";
      name: string;
      kind: ServerKind;
      base_url: string;
      username?: string | null;
      password?: string | null;
      api_key?: string | null;
      bearer_token?: string | null;
      share?: string | null;
      allow_insecure_lan_http?: boolean;
    }
  | { type: "ProbeServerHealth"; id: string }
  | { type: "RunServerSpeedTest"; id: string }
  | { type: "ToggleServerEnabled"; id: string }
  | { type: "RemoveServerProfile"; id: string }
  | { type: "SelectServer"; server_id: string }
  | { type: "ToggleGapless" }
  | { type: "SetCrossfade"; secs: number }
  | { type: "ToggleAutomix" }
  | { type: "DownloadAutomixModels" }
  | { type: "DeleteAutomixModels" }
  | { type: "SetEqualizer"; enabled: boolean; bands_db: number[]; persist?: boolean }
  | { type: "SetEqualizerPreamp"; preamp_db: number; persist?: boolean }
  | { type: "SaveCustomEqPreset"; name: string; bands_db: number[] }
  | { type: "DeleteCustomEqPreset"; name: string }
  | { type: "SetDeviceAutoEqEnabled"; enabled: boolean }
  | { type: "SetDeviceEqProfile"; device: string; preset: string | null }
  | { type: "SetNormalizationMode"; mode: NormalizationMode }
  | { type: "SetAudioDevice"; device: string }
  | { type: "SetAudioExclusive"; enabled: boolean }
  | { type: "ToggleBitPerfectMode" }
  | { type: "RefreshAudioDevices" }
  | {
      type: "SaveScrobbleConfig";
      lastfm_enabled: boolean;
      lastfm_api_key: string;
      lastfm_api_secret?: string | null;
      lastfm_session_key?: string | null;
      lastfm_username: string;
      listenbrainz_enabled: boolean;
      listenbrainz_token?: string | null;
      listenbrainz_username: string;
    }
  | { type: "ClearScrobbleBackend"; lastfm: boolean; listenbrainz: boolean }
  | { type: "LoadListeningStats"; window: StatsWindow }
  | { type: "ToggleConnect" }
  | { type: "SetConnectDeviceName"; name: string }
  | { type: "RegenerateConnectPin" }
  | { type: "UnpairConnectDevice"; device_id: string }
  | { type: "ApproveConnectPair"; request_id: string }
  | { type: "RejectConnectPair"; request_id: string }
  | { type: "SetActiveProvider"; provider: CatalogProvider }
  | { type: "SignOutProvider"; provider: CatalogProvider }
  | { type: "SignInDeezerArl"; arl: string }
  | { type: "SignInQobuzCredentials"; email_or_username: string; password: string }
  | { type: "SignInQobuzToken"; token: string }
  | { type: "StartTidalDeviceAuth" }
  | { type: "PollTidalDeviceAuth"; device_code: string }
  | { type: "CancelTidalDeviceAuth" }
  | { type: "SetAudioQuality"; tier: StreamQualityTier }
  | { type: "SelectLyricsProvider"; provider_id: string }
  | { type: "SetLyricsProviderOrder"; order: string[] }
  | { type: "SetAutoUpgradeDownloadsToFlac"; enabled: boolean }
  | { type: "UpgradeLossyDownloads" }
  | { type: "SetSmartSyncIntervalHours"; hours: number }
  | { type: "SetActiveUserCounterEnabled"; enabled: boolean }
  | { type: "DeleteRemotePlaylist"; playlist_id: string }
  | { type: "ToggleFollowArtist"; channel_id: string; subscribe: boolean };
