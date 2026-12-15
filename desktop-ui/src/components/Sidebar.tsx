import {
  ChevronDown,
  ChevronRight,
  Clock,
  Compass,
  Disc3,
  Download,
  ExternalLink,
  FolderOpen,
  Heart,
  Home,
  LayoutGrid,
  ListMusic,
  Mic2,
  Music2,
  Pencil,
  Pin,
  PinOff,
  Play,
  Plus,
  Radio,
  Settings,
  Shuffle,
  Trash2,
  TrendingUp,
  User,
} from "lucide-react";
import { type ReactNode, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { ProviderBrandIcon } from "@/components/StreamingPlatformPicker";
import {
  ContextMenu,
  ContextMenuContent,
  ContextMenuItem,
  ContextMenuSeparator,
  ContextMenuTrigger,
} from "@/components/ui/context-menu";
import { getStrings, type UiStrings } from "@/i18n";
import { isLikedPlaylistId, resolveActiveProviderSession } from "@/lib/providerSession";
import { cn } from "@/lib/utils";
import { type LibrarySection, useSonataStore } from "@/store/useSonataStore";
import type { NavTargetDto } from "@/types/sonata";

function isActiveNav(active: NavTargetDto, kind: NavTargetDto["kind"]): boolean {
  return active.kind === kind;
}

interface SidebarPlaylistRowProps {
  name: string;
  icon: ReactNode;
  active: boolean;
  isPinned: boolean;
  navItemClass: (active: boolean) => string;
  t: UiStrings;
  onOpen: () => void;
  onTogglePin: () => void;
  onPlay?: () => void;
  onShuffle?: () => void;
  onEdit?: () => void;
  onDelete?: () => void;
}

function SidebarPlaylistRow({
  name,
  icon,
  active,
  isPinned,
  navItemClass,
  t,
  onOpen,
  onTogglePin,
  onPlay,
  onShuffle,
  onEdit,
  onDelete,
}: SidebarPlaylistRowProps) {
  return (
    <ContextMenu>
      <ContextMenuTrigger asChild>
        <button type="button" onClick={onOpen} className={navItemClass(active)}>
          {icon}
          <span className="truncate">{name}</span>
        </button>
      </ContextMenuTrigger>
      <ContextMenuContent>
        <ContextMenuItem onSelect={onOpen}>
          <ExternalLink className="h-3.5 w-3.5" />
          {t.openLabel}
        </ContextMenuItem>
        {onPlay && onShuffle && (
          <>
            <ContextMenuItem onSelect={onPlay}>
              <Play className="h-3.5 w-3.5" />
              {t.play}
            </ContextMenuItem>
            <ContextMenuItem onSelect={onShuffle}>
              <Shuffle className="h-3.5 w-3.5" />
              {t.shuffle}
            </ContextMenuItem>
            <ContextMenuSeparator />
          </>
        )}
        <ContextMenuItem onSelect={onTogglePin}>
          {isPinned ? <PinOff className="h-3.5 w-3.5" /> : <Pin className="h-3.5 w-3.5" />}
          {isPinned ? t.unpinFromSidebar : t.pinToSidebar}
        </ContextMenuItem>
        {(onEdit || onDelete) && (
          <>
            <ContextMenuSeparator />
            {onEdit && (
              <ContextMenuItem onSelect={onEdit}>
                <Pencil className="h-3.5 w-3.5" />
                {t.editPlaylist}
              </ContextMenuItem>
            )}
            {onDelete && (
              <ContextMenuItem onSelect={onDelete}>
                <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                {t.deletePlaylist}
              </ContextMenuItem>
            )}
          </>
        )}
      </ContextMenuContent>
    </ContextMenu>
  );
}

export function Sidebar() {
  const {
    language,
    activeNav,
    personalOnlyMode,
    signedInBrowser,
    playlistId,
    ytmPlaylists,
    personalPlaylists,
    userAvatarPath,
    userProfile,
    providerState,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      activeNav: s.snapshot.active_nav,
      personalOnlyMode: s.snapshot.config.personal_only_mode,
      signedInBrowser: s.snapshot.signed_in_browser,
      playlistId: s.snapshot.playlist_id,
      ytmPlaylists: s.snapshot.ytm_playlists,
      personalPlaylists: s.snapshot.personal_playlists,
      userAvatarPath: s.snapshot.user_avatar_path,
      userProfile: s.snapshot.user_profile,
      providerState: s.snapshot.provider_state,
    })),
  );
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const pinnedCollectionsCount = pinnedCollections.length;
  const togglePin = useSonataStore((s) => s.togglePinCollection);
  const t = getStrings(language);
  const {
    provider: activeProvider,
    label: providerDisplayName,
    signedIn: isActiveSignedIn,
    profile: effectiveProfile,
    avatar: effectiveAvatar,
  } = resolveActiveProviderSession({
    providerState,
    signedInBrowser,
    userProfile,
    userAvatarPath,
  });
  const accountDisplayName = isActiveSignedIn
    ? effectiveProfile?.name?.trim() ||
      effectiveProfile?.handle?.trim() ||
      (activeProvider === "you_tube_music" && signedInBrowser
        ? signedInBrowser
        : providerDisplayName)
    : t.signIn;
  const platform = useSonataStore((s) => s.platform);
  const librarySection = useSonataStore((s) => s.librarySection);
  const navigate = useSonataStore((s) => s.navigate);
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);
  const setLibrarySection = useSonataStore((s) => s.setLibrarySection);
  const toggleSidebar = useSonataStore((s) => s.toggleSidebar);

  const [libExpanded, setLibExpanded] = useState(true);
  const [playlistsExpanded, setPlaylistsExpanded] = useState(true);

  const openLibrarySection = (section: LibrarySection) => {
    setLibrarySection(section);
    void navigate({ kind: "Library" }, section);
  };

  const navItemClass = (active: boolean) =>
    cn(
      "group flex w-full items-center gap-3 rounded-full px-3.5 py-2 text-left text-[13px] transition-all duration-150",
      active
        ? "bg-[var(--md-secondary-container)] font-semibold text-[var(--md-on-secondary-container)]"
        : "font-medium text-[var(--md-on-surface-variant)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]",
    );

  return (
    <aside
      aria-label={t.sidebarNavigation}
      className={cn(
        "flex h-full w-[244px] shrink-0 flex-col bg-[var(--md-surface-container-low)] select-none",
        platform === "macos" ? "pt-9" : "pt-0",
      )}
    >
      <div
        className="flex h-[68px] shrink-0 items-center justify-between px-4"
        data-tauri-drag-region
      >
        <button
          type="button"
          onClick={() => void navigate({ kind: "Home" })}
          data-no-drag
          className="flex items-center gap-2.5 text-left"
        >
          <img
            src="/sonata-icon.png"
            alt="Sonata"
            width={28}
            height={28}
            draggable={false}
            className="size-7 shrink-0 rounded-[9px] object-cover"
          />
          <span className="text-[17px] font-extrabold tracking-tight text-[var(--md-on-surface)]">
            Sonata
          </span>
        </button>
        <button
          type="button"
          onClick={toggleSidebar}
          data-no-drag
          aria-label={t.closeSidebar}
          title={t.toggleSidebar}
          className="flex size-8 items-center justify-center rounded-lg text-[var(--md-on-surface-variant)] transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]"
        >
          <ChevronRight className="size-4 rotate-180" />
        </button>
      </div>

      <div className="sonata-scroll flex-1 space-y-5 overflow-y-auto px-3 pb-3 pt-1">
        <div className="space-y-1">
          <button
            type="button"
            onClick={() => void navigate({ kind: "Home" })}
            className={navItemClass(isActiveNav(activeNav, "Home"))}
          >
            <Home className="h-[18px] w-[18px] shrink-0" />
            <span>{t.home}</span>
          </button>
          <button
            type="button"
            onClick={() => void navigate({ kind: "Explore" })}
            className={navItemClass(isActiveNav(activeNav, "Explore"))}
          >
            <LayoutGrid className="h-[18px] w-[18px] shrink-0" />
            <span>{t.explore}</span>
          </button>
          <button
            type="button"
            onClick={() => void navigate({ kind: "Radio" })}
            className={navItemClass(isActiveNav(activeNav, "Radio"))}
          >
            <Radio className="h-[18px] w-[18px] shrink-0" />
            <span>{t.radio}</span>
          </button>
          <button
            type="button"
            onClick={() => void navigate({ kind: "History" })}
            className={navItemClass(isActiveNav(activeNav, "History"))}
          >
            <Clock className="h-[18px] w-[18px] shrink-0" />
            <span>{t.history}</span>
          </button>
          <button
            type="button"
            onClick={() => void navigate({ kind: "Stats" })}
            className={navItemClass(isActiveNav(activeNav, "Stats"))}
          >
            <TrendingUp className="h-[18px] w-[18px] shrink-0" />
            <span>{t.stats}</span>
          </button>
        </div>

        <div>
          <button
            type="button"
            onClick={() => setLibExpanded((v) => !v)}
            className="flex w-full items-center justify-between px-3.5 py-1.5 text-[11px] font-bold uppercase tracking-wider text-[var(--md-outline)] hover:text-[var(--md-on-surface-variant)]"
          >
            <span>{t.library}</span>
            {libExpanded ? (
              <ChevronDown className="h-3.5 w-3.5" />
            ) : (
              <ChevronRight className="h-3.5 w-3.5" />
            )}
          </button>
          {libExpanded && (
            <div className="mt-1 space-y-0.5">
              <button
                type="button"
                onClick={() => openLibrarySection("pins")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "pins",
                )}
              >
                <Pin className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.pins}</span>
                {pinnedCollectionsCount > 0 && (
                  <span className="ml-auto rounded-full bg-[var(--md-surface-container-highest)] px-2 py-0.5 text-[10px] font-semibold tabular-nums text-[var(--md-on-surface-variant)]">
                    {pinnedCollectionsCount}
                  </span>
                )}
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("recent")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "recent",
                )}
              >
                <Compass className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.recentlyAdded}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("songs")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "songs",
                )}
              >
                <Music2 className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.songs}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("albums")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "albums",
                )}
              >
                <Disc3 className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.albums}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("artists")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "artists",
                )}
              >
                <Mic2 className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.artists}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("downloads")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "downloads",
                )}
              >
                <Download className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.downloads}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("local_servers")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "local_servers",
                )}
              >
                <FolderOpen className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.localAndServers}</span>
              </button>
            </div>
          )}
        </div>

        <div>
          <button
            type="button"
            onClick={() => setPlaylistsExpanded((v) => !v)}
            className="flex w-full items-center justify-between px-3.5 py-1.5 text-[11px] font-bold uppercase tracking-wider text-[var(--md-outline)] hover:text-[var(--md-on-surface-variant)]"
          >
            <span>{t.playlists}</span>
            {playlistsExpanded ? (
              <ChevronDown className="h-3.5 w-3.5" />
            ) : (
              <ChevronRight className="h-3.5 w-3.5" />
            )}
          </button>
          {playlistsExpanded && (
            <div className="mt-1 space-y-0.5">
              <button
                type="button"
                onClick={() =>
                  setModal({
                    type: "createPlaylist",
                    kind: isActiveSignedIn && !personalOnlyMode ? "ytm" : "personal",
                  })
                }
                className={navItemClass(false)}
              >
                <Plus className="h-4 w-4 shrink-0 text-[var(--md-primary)]" />
                <span className="truncate">{t.createNew}</span>
              </button>
              <button
                type="button"
                onClick={() => openLibrarySection("all_playlists")}
                className={navItemClass(
                  activeNav.kind === "Library" && librarySection === "all_playlists",
                )}
              >
                <ListMusic className="h-4 w-4 shrink-0" />
                <span className="truncate">{t.allPlaylists}</span>
              </button>
              {ytmPlaylists
                .filter((p) => isLikedPlaylistId(p.id))
                .map((pl) => (
                  <SidebarPlaylistRow
                    key={pl.id}
                    name={pl.name}
                    icon={<Heart className="h-4 w-4 shrink-0 text-[var(--md-tertiary)]" />}
                    active={activeNav.kind === "Playlist" && playlistId === pl.id}
                    isPinned={pinnedCollections.some((p) => p.id === pl.id)}
                    navItemClass={navItemClass}
                    t={t}
                    onOpen={() =>
                      void dispatch({
                        type: "OpenCollection",
                        id: pl.id,
                        title: pl.name,
                        subtitle: providerDisplayName,
                        thumbnail_url: pl.thumbnail_url,
                        editable: true,
                      })
                    }
                    onTogglePin={() =>
                      void togglePin({
                        id: pl.id,
                        title: pl.name,
                        subtitle: providerDisplayName,
                        thumbnail_url: pl.thumbnail_url,
                        is_album: false,
                        is_artist: false,
                      })
                    }
                  />
                ))}

              {personalPlaylists.map((pl) => {
                const subtitle = `${pl.tracks.length} ${t.tracks} • ${t.localTag}`;
                return (
                  <SidebarPlaylistRow
                    key={pl.id}
                    name={pl.name}
                    icon={<ListMusic className="h-4 w-4 shrink-0 text-[var(--md-outline)]" />}
                    active={activeNav.kind === "Playlist" && playlistId === pl.id}
                    isPinned={pinnedCollections.some((p) => p.id === pl.id)}
                    navItemClass={navItemClass}
                    t={t}
                    onOpen={() =>
                      void dispatch({
                        type: "OpenCollection",
                        id: pl.id,
                        title: pl.name,
                        subtitle,
                        editable: true,
                      })
                    }
                    onTogglePin={() =>
                      void togglePin({
                        id: pl.id,
                        title: pl.name,
                        subtitle,
                        thumbnail_url: pl.tracks[0]?.thumbnail_url ?? null,
                        is_album: false,
                        is_artist: false,
                      })
                    }
                    {...(pl.tracks.length > 0
                      ? {
                          onPlay: () =>
                            void dispatch({
                              type: "PlayTracks",
                              tracks: pl.tracks,
                              start_index: 0,
                              shuffle: false,
                            }),
                          onShuffle: () =>
                            void dispatch({
                              type: "PlayTracks",
                              tracks: pl.tracks,
                              start_index: 0,
                              shuffle: true,
                            }),
                        }
                      : {})}
                    onEdit={() =>
                      setModal({
                        type: "editPlaylist",
                        playlistId: pl.id,
                        currentTitle: pl.name,
                        isPersonal: true,
                      })
                    }
                    onDelete={() =>
                      setModal({
                        type: "deletePlaylist",
                        playlistId: pl.id,
                        title: pl.name,
                      })
                    }
                  />
                );
              })}

              {ytmPlaylists
                .filter((p) => !isLikedPlaylistId(p.id))
                .map((pl) => (
                  <SidebarPlaylistRow
                    key={pl.id}
                    name={pl.name}
                    icon={<ListMusic className="h-4 w-4 shrink-0 text-[var(--md-outline)]" />}
                    active={activeNav.kind === "Playlist" && playlistId === pl.id}
                    isPinned={pinnedCollections.some((p) => p.id === pl.id)}
                    navItemClass={navItemClass}
                    t={t}
                    onOpen={() =>
                      void dispatch({
                        type: "OpenCollection",
                        id: pl.id,
                        title: pl.name,
                        subtitle: providerDisplayName,
                        thumbnail_url: pl.thumbnail_url,
                        editable: pl.is_owned,
                      })
                    }
                    onTogglePin={() =>
                      void togglePin({
                        id: pl.id,
                        title: pl.name,
                        subtitle: providerDisplayName,
                        thumbnail_url: pl.thumbnail_url,
                        is_album: false,
                        is_artist: false,
                      })
                    }
                    {...(pl.is_owned
                      ? {
                          onEdit: () =>
                            setModal({
                              type: "editPlaylist",
                              playlistId: pl.id,
                              currentTitle: pl.name,
                              isPersonal: false,
                              ...(pl.thumbnail_url ? { currentCoverUrl: pl.thumbnail_url } : {}),
                            }),
                          onDelete: () =>
                            setModal({
                              type: "deletePlaylist",
                              playlistId: pl.id,
                              title: pl.name,
                            }),
                        }
                      : {})}
                  />
                ))}
            </div>
          )}
        </div>
      </div>

      <div className="p-3 pt-1.5">
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() =>
              isActiveSignedIn
                ? void navigate({ kind: "Settings" })
                : setModal({ type: "login" })
            }
            className="flex min-w-0 flex-1 items-center gap-2.5 rounded-full bg-[var(--md-surface-container-high)] px-3 py-2 text-left transition-colors hover:bg-[var(--md-surface-container-highest)]"
          >
            <div className="relative shrink-0">
              {effectiveAvatar ? (
                <ArtworkImage
                  src={effectiveAvatar}
                  alt={t.accountAvatar}
                  className="h-6 w-6"
                  rounded="rounded-full"
                />
              ) : (
                <div className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full bg-[var(--md-primary-container)] text-[var(--md-on-primary-container)]">
                  <User className="h-3.5 w-3.5" />
                </div>
              )}
              {isActiveSignedIn && (
                <span className="absolute -bottom-0.5 -right-0.5 flex h-3.5 w-3.5 items-center justify-center rounded-full bg-[var(--md-surface-container-low)] ring-1 ring-[var(--md-surface-container-low)]">
                  <ProviderBrandIcon provider={activeProvider} size={10} />
                </span>
              )}
            </div>
            <div className="min-w-0 flex-1">
              <div className="truncate text-xs font-semibold text-[var(--md-on-surface)]">
                {accountDisplayName}
              </div>
              {isActiveSignedIn && (
                <div className="truncate text-[10px] leading-tight text-[var(--md-on-surface-variant)]">
                  {providerDisplayName}
                </div>
              )}
            </div>
          </button>

          <button
            type="button"
            onClick={() => void navigate({ kind: "Settings" })}
            aria-label={t.settings}
            className={cn(
              "flex h-10 w-10 shrink-0 items-center justify-center rounded-full transition-colors",
              activeNav.kind === "Settings"
                ? "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)]"
                : "bg-[var(--md-surface-container-high)] text-[var(--md-on-surface-variant)] hover:bg-[var(--md-surface-container-highest)] hover:text-[var(--md-on-surface)]",
            )}
          >
            <Settings className="h-4 w-4" />
          </button>
        </div>
      </div>
    </aside>
  );
}
