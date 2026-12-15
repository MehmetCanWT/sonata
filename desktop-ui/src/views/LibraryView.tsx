import {
  Activity,
  FolderPlus,
  HardDrive,
  MoreHorizontal,
  Pencil,
  PinOff,
  Plus,
  RefreshCw,
  Server,
  Trash2,
  Upload,
} from "lucide-react";
import { type ChangeEvent, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { MediaCard } from "@/components/MediaCard";
import { getCatalogProviderLabel } from "@/components/StreamingPlatformPicker";
import { TrackRow } from "@/components/TrackRow";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Input } from "@/components/ui/input";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { getStrings } from "@/i18n";
import { readPlaylistImportFile } from "@/lib/ipc";
import { cn } from "@/lib/utils";
import { type LibrarySection, useSonataStore } from "@/store/useSonataStore";

export function LibraryView() {
  const {
    language,
    personalOnlyMode,
    localMusicDirs,
    downloadedTracks,
    libraryExtrasLoading,
    libraryAlbums,
    libraryArtists,
    signedInBrowser,
    providerState,
    personalPlaylists,
    ytmPlaylists,
    lastPlayedTracks,
    localTracks,
    downloadsTotalBytes,
    localScanning,
    serverProfiles,
    serverHealth,
    serverSpeedTests,
    serverTracks,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      personalOnlyMode: s.snapshot.config.personal_only_mode,
      localMusicDirs: s.snapshot.config.local_music_dirs,
      downloadedTracks: s.snapshot.downloaded_tracks,
      libraryExtrasLoading: s.snapshot.library_extras_loading,
      libraryAlbums: s.snapshot.library_albums,
      libraryArtists: s.snapshot.library_artists,
      signedInBrowser: s.snapshot.signed_in_browser,
      providerState: s.snapshot.provider_state,
      personalPlaylists: s.snapshot.personal_playlists,
      ytmPlaylists: s.snapshot.ytm_playlists,
      lastPlayedTracks: s.snapshot.last_played_tracks,
      localTracks: s.snapshot.local_tracks,
      downloadsTotalBytes: s.snapshot.downloads_total_bytes,
      localScanning: s.snapshot.local_scanning,
      serverProfiles: s.snapshot.server_profiles,
      serverHealth: s.snapshot.server_health,
      serverSpeedTests: s.snapshot.server_speed_tests,
      serverTracks: s.snapshot.server_tracks,
    })),
  );
  const likedTrackIdsSet = useSonataStore((s) => s.likedTrackIdsSet);
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const librarySection = useSonataStore((s) => s.librarySection);
  const setLibrarySection = useSonataStore((s) => s.setLibrarySection);
  const togglePin = useSonataStore((s) => s.togglePinCollection);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);

  const [newDirInput, setNewDirInput] = useState("");
  const [importError, setImportError] = useState<string | null>(null);
  const importInputRef = useRef<HTMLInputElement | null>(null);
  const t = getStrings(language);
  const activePlatformLabel = getCatalogProviderLabel(
    providerState?.active_provider ?? "YouTubeMusic",
  );

  const handleImportChange = async (e: ChangeEvent<HTMLInputElement>) => {
    const input = e.target;
    const file = input.files?.[0];
    if (!file) return;
    setImportError(null);
    try {
      const result = await readPlaylistImportFile(file, t.importedPlaylistDefault);
      if (!result.ok) {
        setImportError(
          result.reason === "too_large"
            ? t.playlistImportTooLarge
            : t.playlistImportReadError,
        );
        return;
      }
      await dispatch({
        type: "ImportPersonalPlaylist",
        content: result.content,
        fallback_name: result.fallback_name,
      });
    } finally {
      input.value = "";
    }
  };

  const sections: Array<{ id: LibrarySection; label: string }> = [
    { id: "albums", label: t.albums },
    { id: "artists", label: t.artists },
    { id: "all_playlists", label: t.playlists },
    { id: "songs", label: t.songs },
    { id: "pins", label: t.pins },
    { id: "recent", label: t.recentlyAdded },
    { id: "downloads", label: t.downloads },
    { id: "local_servers", label: t.localAndServers },
  ];

  const downloadedAsTracks = downloadedTracks.map((dt) => ({
    id: dt.track_id,
    title: dt.title,
    artist: dt.artist,
    album: dt.album,
    duration_secs: dt.duration_secs,
    thumbnail_url: dt.artwork_path || null,
    liked: likedTrackIdsSet.has(dt.track_id),
    audio_badge: dt.badge,
    is_explicit: false,
    source: "YouTubeMusic" as const,
  }));

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h1 className="text-3xl font-bold tracking-tight">{t.library}</h1>
        <Button
          size="sm"
          variant="ghost"
          onClick={() => void dispatch({ type: "RefreshLibrary" })}
        >
          <RefreshCw
            className={cn("h-3.5 w-3.5", libraryExtrasLoading && "animate-spin")}
          />
          {t.refresh}
        </Button>
      </div>

      <Tabs
        value={librarySection}
        onValueChange={(v) => setLibrarySection(v as LibrarySection)}
      >
        <TabsList className="flex-wrap h-auto">
          {sections.map((sec) => (
            <TabsTrigger key={sec.id} value={sec.id}>
              {sec.label}
            </TabsTrigger>
          ))}
        </TabsList>
      </Tabs>

      {librarySection === "pins" && (
        <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
          {pinnedCollections.length === 0 ? (
            <p className="col-span-full text-sm text-[var(--ink-muted)]">
              {t.noPinsYet}
            </p>
          ) : (
            pinnedCollections.map((pin) => {
              const isArtist =
                Boolean(pin.is_artist) ||
                (!pin.is_album &&
                  (pin.id.startsWith("UC") ||
                    pin.subtitle === "Artist" ||
                    pin.subtitle === "Sanatçı" ||
                    pin.subtitle === "Исполнитель"));
              return (
                <div key={pin.id} className="relative group">
                  <MediaCard
                    layout="grid"
                    card={{
                      id: pin.id,
                      title: pin.title,
                      subtitle: pin.subtitle,
                      thumbnail_url: pin.thumbnail_url,
                      is_album: pin.is_album,
                      is_playlist: !pin.is_album && !isArtist,
                      is_artist: isArtist,
                      source: "YouTubeMusic",
                    }}
                  />
                  <button
                    type="button"
                    aria-label={t.unpin}
                    onClick={() => void togglePin(pin)}
                    className="absolute top-3 right-3 hidden group-hover:flex h-7 w-7 items-center justify-center rounded-full bg-black/70 text-white"
                  >
                    <PinOff className="h-3.5 w-3.5" />
                  </button>
                </div>
              );
            })
          )}
        </div>
      )}

      {librarySection === "albums" && (
        <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
          {libraryAlbums.map((card) => (
            <MediaCard key={card.id} card={card} layout="grid" />
          ))}
          {libraryAlbums.length === 0 && (
            <p className="col-span-full text-sm text-[var(--ink-muted)]">
              {t.signInAlbumsPrompt}
            </p>
          )}
        </div>
      )}

      {librarySection === "artists" && (
        <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
          {libraryArtists.map((card) => (
            <MediaCard key={card.id} card={card} layout="grid" />
          ))}
          {libraryArtists.length === 0 && (
            <p className="col-span-full text-sm text-[var(--ink-muted)]">
              {t.followArtistsPrompt.replace("{platform}", activePlatformLabel)}
            </p>
          )}
        </div>
      )}

      {librarySection === "all_playlists" && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center gap-2">
            <Button
              size="sm"
              variant="secondary"
              onClick={() => setModal({ type: "createPlaylist", kind: "personal" })}
            >
              <Plus className="h-3.5 w-3.5" />
              {t.newLocalPlaylist}
            </Button>
            <Button
              size="sm"
              variant="secondary"
              onClick={() => importInputRef.current?.click()}
            >
              <Upload className="h-3.5 w-3.5" />
              {t.importPlaylist}
            </Button>
            <input
              ref={importInputRef}
              type="file"
              accept=".m3u8,.m3u,.json"
              aria-label={t.importPlaylist}
              data-testid="library-import-playlist-input"
              className="hidden"
              onChange={(e) => void handleImportChange(e)}
            />
            {(signedInBrowser ||
              providerState?.accounts.some(
                (a) => a.provider === providerState.active_provider && a.signed_in,
              )) &&
              !personalOnlyMode && (
              <Button
                size="sm"
                variant="secondary"
                onClick={() => setModal({ type: "createPlaylist", kind: "ytm" })}
              >
                <Plus className="h-3.5 w-3.5" />
                {t.newYtmPlaylist.replace("{platform}", activePlatformLabel)}
              </Button>
            )}
          </div>
          {importError && (
            <p role="alert" className="text-xs text-red-400">
              {importError}
            </p>
          )}
          <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
            {personalPlaylists.map((pl) => {
              const editPersonal = () =>
                setModal({
                  type: "editPlaylist",
                  playlistId: pl.id,
                  currentTitle: pl.name,
                  isPersonal: true,
                });
              const deletePersonal = () =>
                setModal({
                  type: "deletePlaylist",
                  playlistId: pl.id,
                  title: pl.name,
                });
              return (
                <div key={pl.id} className="relative group min-w-0">
                  <MediaCard
                    layout="grid"
                    onEdit={editPersonal}
                    onDelete={deletePersonal}
                    card={{
                      id: pl.id,
                      title: pl.name,
                      subtitle: `${pl.tracks.length} ${t.tracks} • ${t.localTag}`,
                      thumbnail_url: pl.tracks[0]?.thumbnail_url,
                      is_album: false,
                      is_playlist: true,
                      is_artist: false,
                      source: "YouTubeMusic",
                    }}
                  />
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button
                        size="icon"
                        variant="secondary"
                        aria-label={`${t.moreOptions} ${pl.name}`}
                        onClick={(e) => e.stopPropagation()}
                        className="absolute top-2 right-2 size-7 rounded-full opacity-80 sm:opacity-0 group-hover:opacity-100 focus-visible:opacity-100 shadow-md"
                      >
                        <MoreHorizontal className="h-3.5 w-3.5" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end">
                      <DropdownMenuItem onSelect={editPersonal}>
                        <Pencil className="h-3.5 w-3.5" />
                        {t.editPlaylist}
                      </DropdownMenuItem>
                      <DropdownMenuSeparator />
                      <DropdownMenuItem onSelect={deletePersonal}>
                        <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                        {t.deletePlaylist}
                      </DropdownMenuItem>
                    </DropdownMenuContent>
                  </DropdownMenu>
                </div>
              );
            })}
            {ytmPlaylists.map((pl) => {
              const isSystemLiked =
                pl.id === "VLLM" ||
                pl.id === "LM" ||
                pl.id === "TIDAL:LIKED" ||
                pl.id === "QOBUZ:LIKED" ||
                pl.id === "DEEZER:LIKED";
              const canEditYtm = pl.is_owned && !isSystemLiked;
              const editRemote = () =>
                setModal({
                  type: "editPlaylist",
                  playlistId: pl.id,
                  currentTitle: pl.name,
                  isPersonal: false,
                  ...(pl.thumbnail_url ? { currentCoverUrl: pl.thumbnail_url } : {}),
                });
              const deleteRemote = () =>
                setModal({
                  type: "deletePlaylist",
                  playlistId: pl.id,
                  title: pl.name,
                });
              return (
                <div key={pl.id} className="relative group min-w-0">
                  <MediaCard
                    layout="grid"
                    onEdit={canEditYtm ? editRemote : undefined}
                    onDelete={canEditYtm ? deleteRemote : undefined}
                    card={{
                      id: pl.id,
                      title: pl.name,
                      subtitle: pl.track_count ? `${pl.track_count} ${t.tracks}` : t.playlistLabel,
                      thumbnail_url: pl.thumbnail_url,
                      is_album: false,
                      is_playlist: true,
                      is_artist: false,
                      source: pl.source,
                    }}
                  />
                  {canEditYtm && (
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button
                          size="icon"
                          variant="secondary"
                          aria-label={`${t.moreOptions} ${pl.name}`}
                          onClick={(e) => e.stopPropagation()}
                          className="absolute top-2 right-2 size-7 rounded-full opacity-80 sm:opacity-0 group-hover:opacity-100 focus-visible:opacity-100 shadow-md"
                        >
                          <MoreHorizontal className="h-3.5 w-3.5" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end">
                        <DropdownMenuItem onSelect={editRemote}>
                          <Pencil className="h-3.5 w-3.5" />
                          {t.editPlaylist}
                        </DropdownMenuItem>
                        <DropdownMenuSeparator />
                        <DropdownMenuItem onSelect={deleteRemote}>
                          <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                          {t.deletePlaylist}
                        </DropdownMenuItem>
                      </DropdownMenuContent>
                    </DropdownMenu>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {(librarySection === "songs" || librarySection === "recent") && (
        <div>
          {(librarySection === "recent"
            ? lastPlayedTracks
            : [...localTracks, ...lastPlayedTracks]
          ).map((track, idx, arr) => (
            <TrackRow
              key={`${track.id}-${idx}`}
              track={track}
              index={idx}
              allTracks={arr}
              showCover
              showAlbum
            />
          ))}
        </div>
      )}

      {librarySection === "downloads" && (
        <div className="space-y-4">
          <div className="flex items-center justify-between rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3.5">
            <div className="text-xs text-[var(--ink-secondary)]">
              {downloadedTracks.length} {t.offlineTracksSuffix} (
              {(downloadsTotalBytes / (1024 * 1024)).toFixed(1)} {t.usedSuffix})
            </div>
            {downloadedTracks.length > 0 && (
              <Button
                size="sm"
                variant="destructive"
                onClick={() => void dispatch({ type: "ClearAllDownloads" })}
              >
                <Trash2 className="h-3.5 w-3.5" />
                {t.clearDownloads}
              </Button>
            )}
          </div>
          {downloadedAsTracks.map((tr, idx) => (
            <TrackRow
              key={`${tr.id}-${idx}`}
              track={tr}
              index={idx}
              allTracks={downloadedAsTracks}
              showCover
              showAlbum
            />
          ))}
        </div>
      )}

      {librarySection === "local_servers" && (
        <div className="space-y-6">
          {/* Local directories */}
          <section className="rounded-2xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-4 space-y-3">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2 text-sm font-semibold">
                <HardDrive className="h-4 w-4 text-[var(--accent)]" />
                <span>{t.localMusicDirs} ({localTracks.length} {t.tracks})</span>
              </div>
              <Button
                size="sm"
                variant="secondary"
                onClick={() => void dispatch({ type: "ScanLocalMusic" })}
              >
                <RefreshCw className={cn("h-3.5 w-3.5", localScanning && "animate-spin")} />
                {t.scan}
              </Button>
            </div>
            <div className="flex items-center gap-2">
              <Input
                value={newDirInput}
                onChange={(e) => setNewDirInput(e.target.value)}
                placeholder={t.folderPathPlaceholder}
                className="max-w-md"
              />
              <Button
                size="sm"
                variant="secondary"
                onClick={() => {
                  const path = newDirInput.trim();
                  if (!path) return;
                  void dispatch({ type: "AddLocalMusicDir", path });
                  setNewDirInput("");
                }}
              >
                <FolderPlus className="h-3.5 w-3.5" />
                {t.addFolder}
              </Button>
            </div>
            <div className="flex flex-wrap gap-2">
              {localMusicDirs.map((dir) => (
                <Badge key={dir} className="normal-case gap-2 py-1">
                  <span>{dir}</span>
                  <button
                    type="button"
                    aria-label={`${t.deleteLabel} ${dir}`}
                    onClick={() => void dispatch({ type: "RemoveLocalMusicDir", path: dir })}
                    className="hover:text-red-400"
                  >
                    ×
                  </button>
                </Badge>
              ))}
            </div>
          </section>

          {/* Self-hosted Servers */}
          <section className="rounded-2xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-4 space-y-3">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2 text-sm font-semibold">
                <Server className="h-4 w-4 text-[var(--accent)]" />
                <span>{t.selfHostedServers}</span>
              </div>
              <Button
                size="sm"
                variant="secondary"
                onClick={() => setModal({ type: "serverEditor" })}
              >
                <Plus className="h-3.5 w-3.5" />
                {t.addServer}
              </Button>
            </div>
            <div className="space-y-2">
              {serverProfiles.map((srv) => {
                const health = serverHealth[srv.id];
                const speed = serverSpeedTests[srv.id];
                return (
                  <div
                    key={srv.id}
                    className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 py-2.5"
                  >
                    <div>
                      <div className="flex items-center gap-2 text-sm font-semibold">
                        <span>{srv.name}</span>
                        <Badge>{srv.kind}</Badge>
                        {health && (
                          <Badge>{health.alive ? `${health.latency_ms ?? 0}ms` : t.offlineStatus}</Badge>
                        )}
                        {speed?.download_mbps && (
                          <Badge>{speed.download_mbps.toFixed(1)} Mbps</Badge>
                        )}
                      </div>
                      <div className="text-xs text-[var(--ink-muted)]">{srv.base_url}</div>
                    </div>
                    <div className="flex items-center gap-1.5">
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => void dispatch({ type: "SelectServer", server_id: srv.id })}
                      >
                        {t.browse}
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => void dispatch({ type: "ProbeServerHealth", id: srv.id })}
                      >
                        <Activity className="h-3.5 w-3.5" />
                        {t.ping}
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => void dispatch({ type: "RunServerSpeedTest", id: srv.id })}
                      >
                        {t.speed}
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        aria-label={`${t.deleteLabel} ${srv.name}`}
                        onClick={() => void dispatch({ type: "RemoveServerProfile", id: srv.id })}
                      >
                        <Trash2 className="h-3.5 w-3.5 text-red-400" />
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          </section>

          {serverTracks.length > 0 && (
            <section className="space-y-2">
              <h2 className="text-base font-semibold">{t.serverTracks}</h2>
              {serverTracks.map((tr, idx) => (
                <TrackRow
                  key={`${tr.id}-${idx}`}
                  track={tr}
                  index={idx}
                  allTracks={serverTracks}
                  showCover
                  showAlbum
                />
              ))}
            </section>
          )}
        </div>
      )}
    </div>
  );
}
