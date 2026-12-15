import {
  ArrowDownUp,
  BadgeCheck,
  Check,
  Clock3,
  CopyMinus,
  Download,
  FileDown,
  MoreHorizontal,
  Pencil,
  Pin,
  Play,
  Plus,
  Search,
  Shuffle,
  Trash2,
} from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { TrackRow } from "@/components/TrackRow";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { getStrings } from "@/i18n";
import {
  formatPlaylistExport,
  sanitizePlaylistFilename,
  triggerTextFileDownload,
} from "@/lib/ipc";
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
    })),
  );
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);
  const togglePin = useSonataStore((s) => s.togglePinCollection);

  const [filterText, setFilterText] = useState("");
  const [sortBy, setSortBy] = useState<"default" | "title" | "artist" | "duration">("default");
  const [sortDir, setSortDir] = useState<"asc" | "desc">("asc");
  const [exportingFormat, setExportingFormat] = useState<"m3u8" | "json" | null>(null);
  const [exportNotice, setExportNotice] = useState<string | null>(null);
  const [dragIndex, setDragIndex] = useState<number | null>(null);
  const [dropTargetIndex, setDropTargetIndex] = useState<number | null>(null);
  const dragIndexRef = useRef<number | null>(null);

  const t = getStrings(language);

  const album = albumDetail;
  const isPlaylist = mode === "playlist";
  const loading = isPlaylist ? playlistLoading : albumLoading;

  const navPlaylistId = activeNav.kind === "Playlist" ? activeNav.id : "";
  const id = isPlaylist ? (playlistId || navPlaylistId) : (album?.id ?? "");
  const isPersonalPlaylist = isPlaylist && id.startsWith("personal:");
  const isSystemPlaylist =
    id === "VLLM" ||
    id === "LM" ||
    id === "TIDAL:LIKED" ||
    id === "QOBUZ:LIKED" ||
    id === "DEEZER:LIKED" ||
    id === "SONATA:DOWNLOADS";
  const canEditPlaylist = isPlaylist && playlistEditable && Boolean(id) && !isSystemPlaylist;
  const title = isPlaylist ? playlistHeading : (album?.title ?? t.albumLabel);
  const subtitle = isPlaylist ? playlistSubtitle : (album?.artist ?? "");
  const coverUrl = isPlaylist
    ? playlistCoverUrl || playlistTracks[0]?.thumbnail_url
    : album?.thumbnail_url;
  const tracks = isPlaylist ? playlistTracks : (album?.tracks ?? []);
  const supportsTrackReorder =
    isPersonalPlaylist || (tracks.length > 0 && tracks.every((tr) => Boolean(tr.set_video_id)));
  const canReorderTracks =
    canEditPlaylist && supportsTrackReorder && sortBy === "default" && filterText.trim() === "";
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
    setSortDir("asc");
  }, [id, mode]);

  const selectSort = (next: "default" | "title" | "artist" | "duration") => {
    if (next === "default") {
      setSortBy("default");
      setSortDir("asc");
      return;
    }
    if (sortBy === next) {
      setSortDir((prev) => (prev === "asc" ? "desc" : "asc"));
    } else {
      setSortBy(next);
      setSortDir("asc");
    }
  };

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
    const dir = sortDir === "asc" ? 1 : -1;
    if (sortBy === "title") {
      list.sort(
        (a, b) =>
          dir *
          a.track.title.localeCompare(b.track.title, undefined, {
            sensitivity: "base",
            numeric: true,
          }),
      );
    } else if (sortBy === "artist") {
      list.sort(
        (a, b) =>
          dir *
          (a.track.artist.localeCompare(b.track.artist, undefined, {
            sensitivity: "base",
            numeric: true,
          }) ||
            a.track.title.localeCompare(b.track.title, undefined, {
              sensitivity: "base",
              numeric: true,
            })),
      );
    } else if (sortBy === "duration") {
      list.sort((a, b) => {
        const da = a.track.duration_secs;
        const db = b.track.duration_secs;
        if (da == null && db == null) return 0;
        if (da == null) return 1;
        if (db == null) return -1;
        return dir * (da - db);
      });
    }
    return list;
  }, [tracks, filterText, sortBy, sortDir]);
  const filteredTracks = useMemo(
    () => filteredEntries.map(({ track }) => track),
    [filteredEntries],
  );

  if (loading && tracks.length === 0) {
    return (
      <div className="flex h-full items-center justify-center text-sm text-[var(--md-on-surface-variant)]">
        {t.loading}
      </div>
    );
  }

  return (
    <div className="sonata-scroll h-full overflow-y-auto pb-12">
      {/* Zero-noise flat-canvas detail hero (Deezer 04 & 06 proportions in M3 Expressive) */}
      <div className="px-6 @md:px-10 pt-8 pb-6">
        <div className="flex flex-col @md:flex-row items-start @md:items-center gap-6 @lg:gap-8">
          <ArtworkImage
            src={coverUrl}
            alt={title}
            className="size-44 @md:size-52 @lg:size-60 shrink-0 shadow-lg"
            rounded="rounded-2xl"
          />

          <div className="min-w-0 flex-1 flex flex-col gap-2.5">
            <h1 className="text-3xl @md:text-4xl @lg:text-[46px] font-extrabold leading-[1.06] tracking-[-0.03em] text-[var(--md-on-surface)] line-clamp-2">
              {title || t.collectionLabel}
            </h1>

            {subtitle &&
              (isPlaylist ? (
                <div className="inline-flex items-center gap-2 text-sm font-semibold text-[var(--md-on-surface)]">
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
                  className="inline-flex w-fit items-center gap-1.5 text-sm font-semibold text-[var(--md-on-surface)] hover:underline"
                >
                  <span>{subtitle}</span>
                  <BadgeCheck className="h-4 w-4 text-[var(--md-primary)]" />
                </button>
              ))}

            <div className="flex flex-wrap items-center gap-2 text-[13px] text-[var(--md-on-surface-variant)]">
              <span>
                {tracks.length} {t.tracks}
              </span>
              {year && (
                <>
                  <span aria-hidden="true">•</span>
                  <span>{year}</span>
                </>
              )}
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 pt-3">
              <div className="flex items-center gap-3">
                <button
                  type="button"
                  disabled={tracks.length === 0}
                  aria-label={t.play}
                  onClick={() =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks,
                      start_index: 0,
                      shuffle: false,
                    })
                  }
                  className="matte-btn flex size-12 shrink-0 items-center justify-center rounded-full bg-[var(--md-primary)] text-[var(--md-on-primary)] shadow-md hover:opacity-92 disabled:opacity-40"
                >
                  <Play className="size-5 translate-x-[1px] fill-current" />
                </button>

                <Button
                  size="pill"
                  variant="tonal"
                  disabled={tracks.length === 0}
                  onClick={() =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks,
                      start_index: 0,
                      shuffle: true,
                    })
                  }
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
                    {(isPersonalPlaylist || canEditPlaylist) && (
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
      <div className="flex flex-wrap items-center justify-between gap-3 px-6 @md:px-10 pb-3">
        <div className="relative w-full max-w-[320px]">
          <Search className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--md-outline)]" />
          <input
            type="text"
            value={filterText}
            onChange={(e) => setFilterText(e.target.value)}
            placeholder={t.filterTracks}
            className="h-9 w-full rounded-xl bg-[var(--md-surface-container-high)] pl-9 pr-3 text-xs text-[var(--md-on-surface)] placeholder:text-[var(--md-outline)] focus:bg-[var(--md-surface-container-highest)] focus:outline-none focus:ring-1 focus:ring-[var(--md-primary)]"
          />
        </div>

        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button size="sm" variant={sortBy === "default" ? "ghost" : "tonal"} aria-label={t.sortTracks}>
              <ArrowDownUp className="h-3.5 w-3.5" />
              <span className="text-xs">
                {sortBy === "title"
                  ? `${t.sortTitle} ${sortDir === "asc" ? "↑" : "↓"}`
                  : sortBy === "artist"
                    ? `${t.sortArtist} ${sortDir === "asc" ? "↑" : "↓"}`
                    : sortBy === "duration"
                      ? `${t.sortDuration} ${sortDir === "asc" ? "↑" : "↓"}`
                      : t.sortOrder}
              </span>
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem onSelect={() => selectSort("default")}>
              <Check className={sortBy === "default" ? "h-3.5 w-3.5 opacity-100" : "h-3.5 w-3.5 opacity-0"} />
              {t.sortOrder}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => selectSort("title")}>
              <Check className={sortBy === "title" ? "h-3.5 w-3.5 opacity-100" : "h-3.5 w-3.5 opacity-0"} />
              {t.sortTitle}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => selectSort("artist")}>
              <Check className={sortBy === "artist" ? "h-3.5 w-3.5 opacity-100" : "h-3.5 w-3.5 opacity-0"} />
              {t.sortArtist}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => selectSort("duration")}>
              <Check className={sortBy === "duration" ? "h-3.5 w-3.5 opacity-100" : "h-3.5 w-3.5 opacity-0"} />
              {t.sortDuration}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </div>

      {/* Crisp table column header with single 1px hairline (Deezer 04 & 06) */}
      <div className="px-6 @md:px-10">
        {filteredTracks.length > 0 && (
          <div className="mb-1.5 flex items-center gap-3 border-b border-[var(--border-hairline)] px-3 pb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--md-outline)]">
            <span className="w-7 text-center">#</span>
            <span className="flex-1">{t.songs}</span>
            {isPlaylist && <span className="hidden @xl:block w-48">{t.albumLabel}</span>}
            <span className="flex w-[112px] justify-end pr-10">
              <Clock3 className="size-3.5" />
            </span>
          </div>
        )}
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
              onDragStart={(e) => {
                dragIndexRef.current = originalIndex;
                setDragIndex(originalIndex);
                setDropTargetIndex(originalIndex);
                if (e.dataTransfer) {
                  e.dataTransfer.effectAllowed = "move";
                  e.dataTransfer.setData("text/plain", String(originalIndex));
                }
              }}
              onDragOver={(e) => {
                if (!canReorderTracks) return;
                e.preventDefault();
                if (e.dataTransfer) {
                  e.dataTransfer.dropEffect = "move";
                }
                setDropTargetIndex(originalIndex);
              }}
              onDrop={(e) => {
                e.preventDefault();
                const raw = e.dataTransfer?.getData("text/plain");
                const parsed =
                  raw != null && raw !== "" ? Number.parseInt(raw, 10) : Number.NaN;
                const fromIdx =
                  dragIndexRef.current ??
                  dragIndex ??
                  (Number.isInteger(parsed) ? parsed : null);
                if (canReorderTracks && fromIdx !== null && fromIdx !== originalIndex) {
                  void dispatch({
                    type: isPersonalPlaylist ? "ReorderPersonalPlaylistTrack" : "ReorderPlaylistTrack",
                    playlist_id: id,
                    from_index: fromIdx,
                    to_index: originalIndex,
                  });
                }
                dragIndexRef.current = null;
                setDragIndex(null);
                setDropTargetIndex(null);
              }}
              onDragEnd={() => {
                dragIndexRef.current = null;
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
