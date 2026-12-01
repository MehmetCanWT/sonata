import {
  ArrowDownUp,
  BadgeCheck,
  Check,
  CopyMinus,
  Download,
  FileDown,
  MoreHorizontal,
  Music2,
  Pencil,
  Pin,
  Play,
  Plus,
  Search,
  Shuffle,
  Trash2,
} from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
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
import { getStrings } from "@/lib/i18n";
import {
  formatPlaylistExport,
  sanitizePlaylistFilename,
  triggerTextFileDownload,
} from "@/lib/ipc";
import { sanitizeAccentRgb, sanitizeAmbientBgRgb } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

interface AlbumViewProps {
  mode: "album" | "playlist";
}

export function AlbumView({ mode }: AlbumViewProps) {
  const {
    language,
    albumDetail,
    playlistLoading,
    albumLoading,
    activeNav,
    playlistId,
    playlistHeading,
    playlistSubtitle,
    playlistCoverUrl,
    playlistTracks,
    playlistEditable,
    syncedCollectionIds,
    ambientRgb,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      albumDetail: s.snapshot.album_detail,
      playlistLoading: s.snapshot.playlist_loading,
      albumLoading: s.snapshot.album_loading,
      activeNav: s.snapshot.active_nav,
      playlistId: s.snapshot.playlist_id,
      playlistHeading: s.snapshot.playlist_heading,
      playlistSubtitle: s.snapshot.playlist_subtitle,
      playlistCoverUrl: s.snapshot.playlist_cover_url,
      playlistTracks: s.snapshot.playlist_tracks,
      playlistEditable: s.snapshot.playlist_editable,
      syncedCollectionIds: s.snapshot.synced_collection_ids ?? [],
      ambientRgb: s.snapshot.ambient_rgb,
    })),
  );
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const adaptiveArtColor = useSonataStore((s) => s.settings.adaptive_art_color);
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);
  const togglePin = useSonataStore((s) => s.togglePinCollection);

  const [filterText, setFilterText] = useState("");
  const [sortBy, setSortBy] = useState<"default" | "title" | "duration">("default");
  const [exportingFormat, setExportingFormat] = useState<"m3u8" | "json" | null>(null);
  const [exportNotice, setExportNotice] = useState<string | null>(null);
  const [dragIndex, setDragIndex] = useState<number | null>(null);
  const [dropTargetIndex, setDropTargetIndex] = useState<number | null>(null);

  const t = getStrings(language);

  const album = albumDetail;
  const isPlaylist = mode === "playlist";
  const loading = isPlaylist ? playlistLoading : albumLoading;

  const navPlaylistId = activeNav.kind === "Playlist" ? activeNav.id : "";
  const id = isPlaylist ? (playlistId || navPlaylistId) : (album?.id ?? "");
  const isPersonalPlaylist = isPlaylist && id.startsWith("personal:");
  const isSystemPlaylist = id === "VLLM" || id === "LM" || id === "SONATA:DOWNLOADS";
  const canEditPlaylist = isPlaylist && playlistEditable && Boolean(id) && !isSystemPlaylist;
  const canReorderTracks = canEditPlaylist && sortBy === "default" && filterText.trim() === "";
  const title = isPlaylist ? playlistHeading : (album?.title ?? t.albumLabel);
  const subtitle = isPlaylist ? playlistSubtitle : (album?.artist ?? "");
  const coverUrl = isPlaylist
    ? playlistCoverUrl || playlistTracks[0]?.thumbnail_url
    : album?.thumbnail_url;
  const tracks = isPlaylist ? playlistTracks : (album?.tracks ?? []);
  const year = isPlaylist ? null : album?.year;
  const isSaved = album?.is_saved ?? false;
  const isPinned = pinnedCollections.some((p) => p.id === id);
  const collectionId = id || `${isPlaylist ? "playlist" : "album"}:${title}`;
  const normalizedCollectionId = collectionId === "LM" ? "VLLM" : collectionId;
  const isCollectionSynced =
    id !== "SONATA:DOWNLOADS" && syncedCollectionIds.includes(normalizedCollectionId);

  useEffect(() => {
    setExportNotice(null);
    setFilterText("");
    setSortBy("default");
  }, [id, mode]);

  const handleExport = async (format: "m3u8" | "json") => {
    const playlistName = title.trim() || t.playlistLabel;
    setExportingFormat(format);
    setExportNotice(null);
    try {
      const content = await formatPlaylistExport(playlistName, tracks, format);
      const safeBase = sanitizePlaylistFilename(playlistName);
      const mimeType =
        format === "json"
          ? "application/json;charset=utf-8"
          : "application/vnd.apple.mpegurl;charset=utf-8";
      triggerTextFileDownload(`${safeBase}.${format}`, content, mimeType);
      await dispatch({ type: "ExportPlaylist", name: playlistName, tracks, format });
      setExportNotice(`${t.playlistExported} (${safeBase}.${format})`);
    } catch (err) {
      console.error("playlist export failed", err);
      setExportNotice(null);
    } finally {
      setExportingFormat(null);
    }
  };

  const filteredEntries = useMemo(() => {
    const q = filterText.trim().toLowerCase();
    let list = tracks.map((track, originalIndex) => ({ track, originalIndex }));
    if (q) {
      list = list.filter(
        ({ track }) =>
          track.title.toLowerCase().includes(q) ||
          track.artist.toLowerCase().includes(q),
      );
    }
    if (sortBy === "title") {
      list.sort((a, b) => a.track.title.localeCompare(b.track.title));
    } else if (sortBy === "duration") {
      list.sort(
        (a, b) => (a.track.duration_secs ?? 0) - (b.track.duration_secs ?? 0),
      );
    }
    return list;
  }, [tracks, filterText, sortBy]);
  const filteredTracks = useMemo(
    () => filteredEntries.map(({ track }) => track),
    [filteredEntries],
  );

  const [ar, ag, ab] = sanitizeAmbientBgRgb(
    adaptiveArtColor ? ambientRgb : null,
  );
  const [br, bg, bb] = sanitizeAccentRgb(
    adaptiveArtColor ? ambientRgb : null,
  );

  if (loading && tracks.length === 0) {
    return (
      <div className="flex h-full items-center justify-center text-sm text-[var(--ink-secondary)]">
        {t.loading}
      </div>
    );
  }

  return (
    <div className="sonata-scroll h-full overflow-y-auto pb-36">
      {/* Matte radial ambient header matching research/theme/Screenshot-2026-11-26-181639.png */}
      <div
        className="relative px-5 @md:px-8 pt-16 pb-7"
        style={{
          background: `radial-gradient(ellipse 95% 115% at 55% 0%, rgba(${ar}, ${ag}, ${ab}, 0.72) 0%, rgba(${ar}, ${ag}, ${ab}, 0.16) 58%, transparent 100%)`,
        }}
      >
        <div className="hero-enter flex flex-col @md:flex-row items-start @md:items-end gap-5 @md:gap-7">
          <ArtworkImage
            src={coverUrl}
            alt={title}
            className="size-36 @md:size-48 @lg:size-52 shrink-0 shadow-2xl border-white/15"
            rounded="rounded-2xl"
          />

          <div className="min-w-0 flex-1 flex flex-col gap-3">
            <h1 className="text-2xl @md:text-3xl @lg:text-4xl font-bold tracking-tight text-[var(--ink-primary)] line-clamp-2">
              {title || t.collectionLabel}
            </h1>

            {subtitle &&
              (isPlaylist ? (
                <div className="inline-flex items-center gap-2 text-sm font-medium text-[var(--ink-primary)]/90">
                  <span>{subtitle}</span>
                </div>
              ) : (
                <button
                  type="button"
                  onClick={() => {
                    if (album?.artist_id) {
                      void dispatch({ type: "OpenArtist", id: album.artist_id });
                    } else if (album?.artist) {
                      void dispatch({ type: "OpenArtistByName", name: album.artist });
                    }
                  }}
                  className="inline-flex items-center gap-2 text-sm font-medium text-[var(--ink-primary)]/90 hover:underline"
                >
                  <span>{subtitle}</span>
                  <BadgeCheck className="h-4 w-4 text-[var(--ink-secondary)]" />
                </button>
              ))}

            <div className="flex flex-wrap items-center gap-2">
              {year && <Badge>{year}</Badge>}
              <Badge>
                <Music2 className="h-3 w-3" />
                {tracks.length} {t.tracks}
              </Badge>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 pt-2">
              <div className="flex items-center gap-2.5">
                <Button
                  size="pill"
                  disabled={tracks.length === 0}
                  onClick={() =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks,
                      start_index: 0,
                      shuffle: false,
                    })
                  }
                  style={{
                    backgroundColor: `rgb(${br}, ${bg}, ${bb})`,
                    color: "#111113",
                  }}
                  className="font-semibold"
                >
                  <Play className="h-4 w-4 fill-current" />
                  {t.play}
                </Button>

                <Button
                  size="pill"
                  disabled={tracks.length === 0}
                  onClick={() =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks,
                      start_index: 0,
                      shuffle: true,
                    })
                  }
                  style={{
                    backgroundColor: `rgb(${br}, ${bg}, ${bb})`,
                    color: "#111113",
                  }}
                  className="font-semibold"
                >
                  <Shuffle className="h-4 w-4" />
                  {t.shuffle}
                </Button>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                {!isPlaylist && album && (
                  <Button
                    size="pill"
                    variant="secondary"
                    onClick={() => void dispatch({ type: "ToggleSaveAlbum" })}
                  >
                    {isSaved ? <Check className="h-4 w-4" /> : <Plus className="h-4 w-4" />}
                    {isSaved ? t.saved : t.add}
                  </Button>
                )}

                {isPlaylist && (
                  <>
                    <Button
                      size="sm"
                      variant="secondary"
                      disabled={tracks.length === 0 || exportingFormat !== null}
                      onClick={() => void handleExport("m3u8")}
                    >
                      <FileDown className="h-3.5 w-3.5" />
                      {t.exportM3u8}
                    </Button>
                    <Button
                      size="sm"
                      variant="secondary"
                      disabled={tracks.length === 0 || exportingFormat !== null}
                      onClick={() => void handleExport("json")}
                    >
                      <FileDown className="h-3.5 w-3.5" />
                      {t.exportJson}
                    </Button>
                    {isPersonalPlaylist && (
                      <Button
                        size="sm"
                        variant="secondary"
                        disabled={tracks.length === 0}
                        onClick={() =>
                          void dispatch({
                            type: "DeduplicatePersonalPlaylist",
                            id,
                          })
                        }
                      >
                        <CopyMinus className="h-3.5 w-3.5" />
                        {t.removeDuplicates}
                      </Button>
                    )}
                    {canEditPlaylist && (
                      <Button
                        size="sm"
                        variant="secondary"
                        onClick={() =>
                          setModal({
                            type: "editPlaylist",
                            playlistId: id,
                            currentTitle: title,
                            isPersonal: isPersonalPlaylist,
                            ...(coverUrl ? { currentCoverUrl: coverUrl } : {}),
                          })
                        }
                      >
                        <Pencil className="h-3.5 w-3.5" />
                        {t.editLabel}
                      </Button>
                    )}
                  </>
                )}

                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <Button size="icon" variant="secondary" className="rounded-full" aria-label={t.moreOptions}>
                      <MoreHorizontal className="h-4 w-4" />
                    </Button>
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end">
                    {canEditPlaylist && (
                      <DropdownMenuItem
                        onSelect={() =>
                          setModal({
                            type: "editPlaylist",
                            playlistId: id,
                            currentTitle: title,
                            isPersonal: isPersonalPlaylist,
                            ...(coverUrl ? { currentCoverUrl: coverUrl } : {}),
                          })
                        }
                      >
                        <Pencil className="h-3.5 w-3.5" />
                        {t.editPlaylist}
                      </DropdownMenuItem>
                    )}
                    {id && (
                      <DropdownMenuItem
                        onSelect={() =>
                          void togglePin({
                            id,
                            title,
                            subtitle,
                            thumbnail_url: coverUrl,
                            is_album: !isPlaylist,
                            is_artist: false,
                          })
                        }
                      >
                        <Pin className="h-3.5 w-3.5" />
                        {isPinned ? t.unpinFromSidebar : t.pinToSidebar}
                      </DropdownMenuItem>
                    )}
                    {id !== "SONATA:DOWNLOADS" && (tracks.length > 0 || isCollectionSynced) && (
                      <DropdownMenuItem
                        onSelect={() => {
                          if (isCollectionSynced) {
                            void dispatch({
                              type: "RemoveDownloadedCollection",
                              collection_id: normalizedCollectionId,
                            });
                          } else {
                            void dispatch({
                              type: "DownloadCollection",
                              collection_id: collectionId,
                              title: title || (isPlaylist ? t.playlistLabel : t.albumLabel),
                              source: tracks[0]?.source ?? "YouTubeMusic",
                              artwork_url: coverUrl ?? tracks[0]?.thumbnail_url ?? null,
                              tracks,
                            });
                          }
                        }}
                      >
                        {isCollectionSynced ? (
                          <Trash2 className="h-3.5 w-3.5 text-red-400" />
                        ) : (
                          <Download className="h-3.5 w-3.5" />
                        )}
                        {isCollectionSynced ? t.removePlaylistDownloads : t.downloadAll}
                      </DropdownMenuItem>
                    )}
                    {isPersonalPlaylist && (
                      <>
                        <DropdownMenuSeparator />
                        <DropdownMenuItem
                          onSelect={() =>
                            setModal({
                              type: "deletePlaylist",
                              playlistId: id,
                              title,
                            })
                          }
                        >
                          <Trash2 className="h-3.5 w-3.5 text-red-400" />
                          {t.deletePlaylist}
                        </DropdownMenuItem>
                      </>
                    )}
                  </DropdownMenuContent>
                </DropdownMenu>
              </div>
            </div>
            {exportNotice && (
              <p role="status" className="text-xs text-[var(--ink-secondary)]">
                {exportNotice}
              </p>
            )}
          </div>
        </div>
      </div>

      {/* Inline filter + sort bar */}
      <div className="flex flex-wrap items-center justify-between gap-3 px-5 @md:px-8 pb-3">
        <div className="relative w-full max-w-64">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--ink-muted)]" />
          <input
            type="text"
            value={filterText}
            onChange={(e) => setFilterText(e.target.value)}
            placeholder={t.filterTracks}
            className="h-8 w-full rounded-lg border border-transparent bg-transparent pl-8 pr-3 text-xs text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] hover:bg-[var(--bg-elevated)] focus:bg-[var(--bg-elevated)] focus:border-[var(--border-hairline)] focus:outline-none"
          />
        </div>

        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button size="sm" variant="ghost" aria-label={t.sortTracks}>
              <ArrowDownUp className="h-3.5 w-3.5" />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem onSelect={() => setSortBy("default")}>
              {t.sortOrder}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => setSortBy("title")}>
              {t.sortTitle}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => setSortBy("duration")}>
              {t.sortDuration}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </div>

      {/* Track table */}
      <div className="px-3 @md:px-6">
        {filteredTracks.length === 0 ? (
          <div className="py-12 text-center text-sm text-[var(--ink-muted)]">
            {t.noMatchingTracks}
          </div>
        ) : (
          filteredEntries.map(({ track, originalIndex }, idx) => (
            <TrackRow
              key={`${track.id}-${originalIndex}`}
              track={track}
              index={idx}
              playlistIndex={originalIndex}
              allTracks={filteredTracks}
              showCover={isPlaylist}
              showAlbum={isPlaylist}
              removableFromPlaylist={isPlaylist && playlistEditable}
              draggable={canReorderTracks && tracks.length > 1}
              isDropTarget={
                canReorderTracks &&
                dragIndex !== null &&
                dropTargetIndex === originalIndex &&
                dragIndex !== originalIndex
              }
              canMoveUp={canReorderTracks && originalIndex > 0}
              canMoveDown={canReorderTracks && originalIndex + 1 < tracks.length}
              onMoveUp={() =>
                void dispatch({
                  type: isPersonalPlaylist ? "ReorderPersonalPlaylistTrack" : "ReorderPlaylistTrack",
                  playlist_id: id,
                  from_index: originalIndex,
                  to_index: originalIndex - 1,
                })
              }
              onMoveDown={() =>
                void dispatch({
                  type: isPersonalPlaylist ? "ReorderPersonalPlaylistTrack" : "ReorderPlaylistTrack",
                  playlist_id: id,
                  from_index: originalIndex,
                  to_index: originalIndex + 1,
                })
              }
              onDragStart={() => {
                setDragIndex(originalIndex);
                setDropTargetIndex(originalIndex);
              }}
              onDragOver={(e) => {
                if (!canReorderTracks) return;
                e.preventDefault();
                setDropTargetIndex(originalIndex);
              }}
              onDrop={() => {
                if (canReorderTracks && dragIndex !== null && dragIndex !== originalIndex) {
                  void dispatch({
                    type: isPersonalPlaylist ? "ReorderPersonalPlaylistTrack" : "ReorderPlaylistTrack",
                    playlist_id: id,
                    from_index: dragIndex,
                    to_index: originalIndex,
                  });
                }
                setDragIndex(null);
                setDropTargetIndex(null);
              }}
              onDragEnd={() => {
                setDragIndex(null);
                setDropTargetIndex(null);
              }}
            />
          ))
        )}
      </div>
    </div>
  );
}
