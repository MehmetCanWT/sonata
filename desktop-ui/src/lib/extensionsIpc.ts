import { invoke } from "@tauri-apps/api/core";
import { isTauriRuntime } from "@/lib/ipc";
import type { Track } from "@/types/sonata";

export interface RegistryExtensionEntryDto {
  id: string;
  name: string;
  display_name: string;
  version: string;
  description: string;
  download_url: string;
  sha256: string;
  icon_url?: string | null;
  category: string;
  tags: string[];
  updated_at: string;
  min_app_version?: string | null;
  runtime?: string | null;
}

export interface RegistryDocumentDto {
  version: number;
  updated_at: string;
  extensions: RegistryExtensionEntryDto[];
}

export interface ExtensionRegistrySourceDto {
  url: string;
  name?: string | null;
  addedAt: string;
}

export interface ExtensionRoleConfigDto {
  metadata: boolean;
  download: boolean;
  lyrics: boolean;
  enrichment: boolean;
  urlHandler: boolean;
}

export interface QualityOptionDto {
  id: string;
  label: string;
  description: string;
  kind?: string | null;
}

export interface SettingFieldDto {
  key: string;
  label: string;
  type: string;
  default?: unknown;
  required: boolean;
  secret: boolean;
  options: string[];
  grantsNetwork: boolean;
  action?: string | null;
  description: string;
}

export interface SearchFilterDto {
  id: string;
  label: string;
  icon?: string | null;
}

export interface ExtensionManifestDto {
  name: string;
  displayName: string;
  version: string;
  description: string;
  author: string;
  homepage: string;
  icon?: string | null;
  type: string[];
  permissions: {
    network: string[];
    storage: boolean;
    file: boolean;
    allowHttp: boolean;
  };
  qualityOptions: QualityOptionDto[];
  capabilities: {
    homeFeed: boolean;
    browseCategories: boolean;
    relatedTracks: boolean;
  };
  searchBehavior?: {
    enabled: boolean;
    primary: boolean;
    placeholder: string;
    filters: SearchFilterDto[];
  } | null;
  urlHandler?: {
    enabled: boolean;
    patterns: string[];
  } | null;
  serviceHealth: Array<{
    id: string;
    label: string;
    url: string;
    method: string;
  }>;
  settings: SettingFieldDto[];
}

export interface InstalledExtensionViewDto {
  id: string;
  manifest: ExtensionManifestDto;
  registryUrl?: string | null;
  sha256: string;
  installedAt: string;
  enabled: boolean;
  roles: ExtensionRoleConfigDto;
  selectedQuality?: string | null;
  settings: Record<string, unknown>;
  populatedSecretKeys: string[];
  requiresSignedSession: boolean;
  sessionAuthenticated: boolean;
  pendingAuthUrl?: string | null;
}

export interface PendingSessionVerificationDto {
  extensionId: string;
  authUrl: string;
  callbackUrl: string;
  state: string;
  createdAtSecs: number;
}

export interface ExtensionsSnapshotDto {
  registries: ExtensionRegistrySourceDto[];
  installed: InstalledExtensionViewDto[];
  streamPriority: string[];
  lyricsPriority: string[];
  metadataPriority: string[];
  allowLocalNetwork: boolean;
}

export interface ServiceHealthStatusDto {
  id: string;
  label: string;
  ok: boolean;
  statusCode?: number | null;
  message: string;
}

export interface ExtensionCollectionSummaryDto {
  id: string;
  extensionId: string;
  name: string;
  artist: string;
  thumbnailUrl?: string | null;
  totalTracks?: number | null;
  releaseDate?: string | null;
  kind: string;
}

export interface ExtensionArtistSummaryDto {
  id: string;
  extensionId: string;
  name: string;
  thumbnailUrl?: string | null;
  listeners?: number | null;
}

export interface ExtensionSearchResultDto {
  extensionId: string;
  tracks: Track[];
  albums: ExtensionCollectionSummaryDto[];
  artists: ExtensionArtistSummaryDto[];
  playlists: ExtensionCollectionSummaryDto[];
}

export type ExtensionRoleKind = "metadata" | "stream" | "lyrics";

export function emptyExtensionsSnapshot(): ExtensionsSnapshotDto {
  return {
    registries: [],
    installed: [],
    streamPriority: [],
    lyricsPriority: [],
    metadataPriority: [],
    allowLocalNetwork: false,
  };
}

export async function getExtensionsSnapshot(): Promise<ExtensionsSnapshotDto> {
  if (!isTauriRuntime()) return emptyExtensionsSnapshot();
  return invoke<ExtensionsSnapshotDto>("extensions_get_snapshot");
}

export async function addExtensionRegistry(
  url: string,
  name?: string,
): Promise<RegistryDocumentDto> {
  return invoke<RegistryDocumentDto>("extensions_add_registry", { url, name: name ?? null });
}

export async function removeExtensionRegistry(url: string): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_remove_registry", { url });
}

export async function fetchExtensionRegistry(url: string): Promise<RegistryDocumentDto> {
  return invoke<RegistryDocumentDto>("extensions_fetch_registry", { url });
}

export async function installExtensionFromRegistry(
  registryUrl: string,
  extId: string,
): Promise<InstalledExtensionViewDto> {
  return invoke<InstalledExtensionViewDto>("extensions_install_from_registry", {
    registryUrl,
    extId,
  });
}

export async function installExtensionFromFile(path: string): Promise<InstalledExtensionViewDto> {
  return invoke<InstalledExtensionViewDto>("extensions_install_from_file", { path });
}

export async function uninstallExtension(extId: string): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_uninstall", { extId });
}

export async function updateExtensionConfig(
  extId: string,
  enabled: boolean,
  roles: ExtensionRoleConfigDto,
  selectedQuality: string | null,
  settings: Record<string, unknown>,
): Promise<InstalledExtensionViewDto> {
  return invoke<InstalledExtensionViewDto>("extensions_update_config", {
    extId,
    enabled,
    roles,
    selectedQuality,
    settings,
  });
}

export async function setExtensionPriority(
  kind: ExtensionRoleKind,
  orderedIds: string[],
): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_set_priority", { kind, orderedIds });
}

export async function setExtensionAllowLocalNetwork(allow: boolean): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_set_allow_local_network", { allow });
}

export async function runExtensionAction(extId: string, action: string): Promise<unknown> {
  return invoke<unknown>("extensions_run_action", { extId, action });
}

export async function checkExtensionHealth(extId: string): Promise<ServiceHealthStatusDto[]> {
  return invoke<ServiceHealthStatusDto[]>("extensions_check_health", { extId });
}

export async function searchExtension(
  extId: string,
  query: string,
  filter?: string,
  limit = 25,
): Promise<ExtensionSearchResultDto> {
  return invoke<ExtensionSearchResultDto>("extensions_search", {
    extId,
    query,
    filter: filter ?? null,
    limit,
  });
}

export type ExtensionUrlMatchDto =
  | { track: Track }
  | { album: { id: string; extensionId: string; name: string; artist: string; tracks: Track[] } }
  | { playlist: { id: string; extensionId: string; name: string; artist: string; tracks: Track[] } }
  | { artist: { id: string; extensionId: string; name: string; topTracks: Track[] } };

export async function handleExtensionUrl(url: string): Promise<ExtensionUrlMatchDto | null> {
  if (!isTauriRuntime()) return null;
  return invoke<ExtensionUrlMatchDto | null>("extensions_handle_url", { url });
}

export async function startExtensionVerification(
  extId: string,
): Promise<PendingSessionVerificationDto | null> {
  if (!isTauriRuntime()) return null;
  return invoke<PendingSessionVerificationDto | null>("extensions_start_verification", { extId });
}

export async function getPendingExtensionVerification(
  extId?: string,
): Promise<PendingSessionVerificationDto | null> {
  if (!isTauriRuntime()) return null;
  return invoke<PendingSessionVerificationDto | null>("extensions_pending_verification", {
    extId: extId ?? null,
  });
}

export async function completeExtensionGrant(
  extId: string,
  grantOrUrl: string,
): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_complete_grant", { extId, grantOrUrl });
}

export async function clearExtensionSession(extId: string): Promise<ExtensionsSnapshotDto> {
  return invoke<ExtensionsSnapshotDto>("extensions_clear_session", { extId });
}
