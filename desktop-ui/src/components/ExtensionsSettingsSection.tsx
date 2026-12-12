import {
  Activity,
  ArrowDown,
  ArrowUp,
  Download,
  FolderOpen,
  Globe,
  Plus,
  Puzzle,
  RefreshCw,
  ShieldCheck,
  Trash2,
} from "lucide-react";
import { listen } from "@tauri-apps/api/event";
import { useCallback, useEffect, useState } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { Switch } from "@/components/ui/switch";
import {
  addExtensionRegistry,
  checkExtensionHealth,
  clearExtensionSession,
  completeExtensionGrant,
  emptyExtensionsSnapshot,
  fetchExtensionRegistry,
  getExtensionsSnapshot,
  installExtensionFromFile,
  installExtensionFromRegistry,
  removeExtensionRegistry,
  runExtensionAction,
  setExtensionAllowLocalNetwork,
  setExtensionPriority,
  startExtensionVerification,
  uninstallExtension,
  updateExtensionConfig,
  type ExtensionRoleConfigDto,
  type ExtensionsSnapshotDto,
  type InstalledExtensionViewDto,
  type RegistryDocumentDto,
  type ServiceHealthStatusDto,
} from "@/lib/extensionsIpc";
import { isTauriRuntime } from "@/lib/ipc";

import { useSonataStore } from "@/store/useSonataStore";
import type { AppLanguage } from "@/types/sonata";

function getExtStrings(lang: AppLanguage) {
  if (lang === "tr") {
    return {
      title: "Eklentiler",
      subtitle:
        "Kendi eklenti registry adresini veya yerel eklenti paketini ekle. Her sağlayıcı için Metadata, Stream, Şarkı Sözü ve yardımcı rolleri yönet.",
      allowLocalNetwork: "Yerel Ağ Erişimine İzin Ver",
      addRegistry: "Registry Ekle",
      installPackage: "Paket Yükle",
      registries: "Registry'ler",
      browse: "Göz At",
      catalog: "Katalog",
      close: "Kapat",
      install: "Kur",
      update: "Güncelle",
      reinstall: "Yeniden Kur",
      installedTitle: "Kurulu Eklentiler",
      roleMetadata: "Metadata Sağlayıcı",
      roleStream: "Stream Sağlayıcı",
      roleLyrics: "Şarkı Sözü Sağlayıcı",
      roleEnrichment: "Zenginleştirme",
      roleUrlHandler: "URL Yakalayıcı",
      streamQuality: "Akış Kalitesi",
      saved: "kayıtlı",
      save: "Kaydet",
    };
  }
  if (lang === "ru") {
    return {
      title: "Расширения",
      subtitle:
        "Добавьте свой URL реестра или локальный пакет расширения. Настройте роли Metadata, Stream, Lyrics и вспомогательные функции.",
      allowLocalNetwork: "Доступ к локальной сети",
      addRegistry: "Добавить реестр",
      installPackage: "Установить пакет",
      registries: "Реестры",
      browse: "Обзор",
      catalog: "Каталог",
      close: "Закрыть",
      install: "Установить",
      update: "Обновить",
      reinstall: "Переустановить",
      installedTitle: "Установленные расширения",
      roleMetadata: "Провайдер метаданных",
      roleStream: "Провайдер потока",
      roleLyrics: "Провайдер текстов",
      roleEnrichment: "Обогащение",
      roleUrlHandler: "Обработчик URL",
      streamQuality: "Качество потока",
      saved: "сохранено",
      save: "Сохранить",
    };
  }
  return {
    title: "Extensions",
    subtitle:
      "Add your own extension registry URL or local extension package. Configure Metadata, Stream, Lyrics, and helper roles per provider.",
    allowLocalNetwork: "Allow Local Network",
    addRegistry: "Add Registry",
    installPackage: "Install Package",
    registries: "Registries",
    browse: "Browse",
    catalog: "Catalog",
    close: "Close",
    install: "Install",
    update: "Update",
    reinstall: "Reinstall",
    installedTitle: "Installed Extensions",
    roleMetadata: "Metadata Provider",
    roleStream: "Stream Provider",
    roleLyrics: "Lyrics Provider",
    roleEnrichment: "Enrichment",
    roleUrlHandler: "URL Handler",
    streamQuality: "Stream Quality",
    saved: "saved",
    save: "Save",
  };
}

function supportsRole(ext: InstalledExtensionViewDto, role: keyof ExtensionRoleConfigDto): boolean {
  const types = ext.manifest.type ?? [];
  switch (role) {
    case "metadata":
      return (
        types.includes("metadata_provider") ||
        types.includes("metadata") ||
        Boolean(ext.manifest.searchBehavior?.enabled)
      );
    case "download":
      return types.includes("download_provider") || types.includes("download");
    case "lyrics":
      return types.includes("lyrics_provider") || types.includes("lyrics");
    case "enrichment":
      return (
        types.includes("metadata_provider") ||
        types.includes("download_provider") ||
        types.includes("metadata") ||
        types.includes("download")
      );
    case "urlHandler":
      return Boolean(
        ext.manifest.urlHandler?.enabled && (ext.manifest.urlHandler.patterns?.length ?? 0) > 0,
      );
  }
}

export function ExtensionsSettingsSection() {
  const language = useSonataStore((s) => s.snapshot.config.language);
  const et = getExtStrings(language);
  const [snapshot, setSnapshot] = useState<ExtensionsSnapshotDto>(emptyExtensionsSnapshot);
  const [registryUrlInput, setRegistryUrlInput] = useState("");
  const [localFileInput, setLocalFileInput] = useState("");
  const [selectedRegistryUrl, setSelectedRegistryUrl] = useState<string | null>(null);
  const [catalog, setCatalog] = useState<RegistryDocumentDto | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [statusMsg, setStatusMsg] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [healthByExt, setHealthByExt] = useState<Record<string, ServiceHealthStatusDto[]>>({});
  const [draftSettings, setDraftSettings] = useState<Record<string, Record<string, string>>>({});
  const [grantInputByExt, setGrantInputByExt] = useState<Record<string, string>>({});

  const refresh = useCallback(async () => {
    try {
      const snap = await getExtensionsSnapshot();
      setSnapshot(snap);
    } catch (e) {
      setErrorMsg(String(e));
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  useEffect(() => {
    if (!isTauriRuntime()) return;
    let unlisten: (() => void) | undefined;
    void listen<{ extId: string; ok: boolean; error?: string | null }>(
      "extension-verification-completed",
      (event) => {
        const { extId, ok, error } = event.payload;
        if (ok) {
          setErrorMsg(null);
          setStatusMsg(`Verified ${extId} session.`);
        } else if (error) {
          setErrorMsg(`Verification failed for ${extId}: ${error}`);
        }
        void refresh();
      },
    ).then((fn) => {
      unlisten = fn;
    });
    return () => {
      unlisten?.();
    };
  }, [refresh]);

  const handleStartVerification = async (extId: string) => {
    setBusy(`verify:${extId}`);
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const pending = await startExtensionVerification(extId);
      await refresh();
      if (pending) {
        setStatusMsg(`Verification window opened for ${extId}. Complete the check to authenticate.`);
      } else {
        setStatusMsg(`${extId} session is already authenticated.`);
      }
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleCompleteGrant = async (extId: string) => {
    const raw = (grantInputByExt[extId] ?? "").trim();
    if (!raw) return;
    setBusy(`grant:${extId}`);
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const next = await completeExtensionGrant(extId, raw);
      setSnapshot(next);
      setGrantInputByExt((prev) => ({ ...prev, [extId]: "" }));
      setStatusMsg(`Authenticated ${extId} session.`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleClearSession = async (extId: string) => {
    setBusy(`clear-session:${extId}`);
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const next = await clearExtensionSession(extId);
      setSnapshot(next);
      setStatusMsg(`Cleared ${extId} session.`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleAddRegistry = async () => {
    const trimmed = registryUrlInput.trim();
    if (!trimmed) return;
    setBusy("add-registry");
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const doc = await addExtensionRegistry(trimmed);
      setRegistryUrlInput("");
      setSelectedRegistryUrl(trimmed);
      setCatalog(doc);
      await refresh();
      setStatusMsg(`Registry loaded (${doc.extensions.length} JS extensions).`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleBrowseRegistry = async (url: string) => {
    setBusy(`browse:${url}`);
    setErrorMsg(null);
    try {
      const doc = await fetchExtensionRegistry(url);
      setSelectedRegistryUrl(url);
      setCatalog(doc);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleRemoveRegistry = async (url: string) => {
    setBusy(`remove:${url}`);
    setErrorMsg(null);
    try {
      const next = await removeExtensionRegistry(url);
      setSnapshot(next);
      if (selectedRegistryUrl === url) {
        setSelectedRegistryUrl(null);
        setCatalog(null);
      }
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleInstallFromRegistry = async (registryUrl: string, extId: string) => {
    setBusy(`install:${extId}`);
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const installed = await installExtensionFromRegistry(registryUrl, extId);
      await refresh();
      setStatusMsg(`Installed ${installed.manifest.displayName || installed.id} v${installed.manifest.version}.`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleInstallLocal = async () => {
    const trimmed = localFileInput.trim();
    if (!trimmed) return;
    setBusy("install-local");
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const installed = await installExtensionFromFile(trimmed);
      setLocalFileInput("");
      await refresh();
      setStatusMsg(`Installed local package ${installed.manifest.displayName || installed.id}.`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleUninstall = async (extId: string) => {
    setBusy(`uninstall:${extId}`);
    setErrorMsg(null);
    try {
      const next = await uninstallExtension(extId);
      setSnapshot(next);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleSaveExtConfig = async (
    ext: InstalledExtensionViewDto,
    nextEnabled: boolean,
    nextRoles: ExtensionRoleConfigDto,
    nextQuality: string | null,
    settingsPatch: Record<string, unknown> = {},
  ) => {
    setBusy(`cfg:${ext.id}`);
    setErrorMsg(null);
    try {
      await updateExtensionConfig(ext.id, nextEnabled, nextRoles, nextQuality, settingsPatch);
      await refresh();
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleMoveStreamPriority = async (extId: string, delta: -1 | 1) => {
    const list = [...snapshot.streamPriority];
    const idx = list.indexOf(extId);
    const target = idx + delta;
    if (idx < 0 || target < 0 || target >= list.length) return;
    [list[idx], list[target]] = [list[target], list[idx]];
    try {
      const next = await setExtensionPriority("stream", list);
      setSnapshot(next);
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleCheckHealth = async (extId: string) => {
    setBusy(`health:${extId}`);
    setErrorMsg(null);
    try {
      const res = await checkExtensionHealth(extId);
      setHealthByExt((prev) => ({ ...prev, [extId]: res }));
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const handleRunAction = async (extId: string, action: string) => {
    setBusy(`action:${extId}:${action}`);
    setErrorMsg(null);
    setStatusMsg(null);
    try {
      const out = await runExtensionAction(extId, action);
      setStatusMsg(`${extId}.${action}: ${typeof out === "string" ? out : JSON.stringify(out)}`);
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(null);
    }
  };

  const installedById = new Map(snapshot.installed.map((e) => [e.id, e]));

  return (
    <section className="space-y-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <Puzzle className="h-4 w-4 text-[var(--ink-secondary)]" />
          <div>
            <h2 className="text-sm font-semibold text-[var(--ink-primary)]">
              {et.title}
            </h2>
            <p className="text-xs text-[var(--ink-muted)]">
              {et.subtitle}
            </p>
          </div>
        </div>
        <div className="flex items-center gap-2 text-xs text-[var(--ink-secondary)]">
          <span>{et.allowLocalNetwork}</span>
          <Switch
            checked={snapshot.allowLocalNetwork}
            onCheckedChange={(checked) => {
              void setExtensionAllowLocalNetwork(checked).then(setSnapshot).catch((e) => setErrorMsg(String(e)));
            }}
          />
        </div>
      </div>

      {statusMsg && (
        <div className="rounded-lg border border-emerald-500/30 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-300">
          {statusMsg}
        </div>
      )}
      {errorMsg && (
        <div className="rounded-lg border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-300">
          {errorMsg}
        </div>
      )}

      {/* Add Registry URL */}
      <div className="flex flex-col gap-2 @md:flex-row">
        <div className="relative flex-1">
          <Globe className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--ink-muted)]" />
          <Input
            value={registryUrlInput}
            onChange={(e) => setRegistryUrlInput(e.target.value)}
            placeholder="https://.../registry.json"
            className="pl-9 text-xs"
          />
        </div>
        <Button
          size="sm"
          variant="secondary"
          disabled={busy !== null || !registryUrlInput.trim()}
          onClick={() => void handleAddRegistry()}
        >
          <Plus className="h-3.5 w-3.5" />
          {et.addRegistry}
        </Button>
      </div>

      {/* Install local .sflx */}
      <div className="flex flex-col gap-2 @md:flex-row">
        <div className="relative flex-1">
          <FolderOpen className="pointer-events-none absolute left-3 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--ink-muted)]" />
          <Input
            value={localFileInput}
            onChange={(e) => setLocalFileInput(e.target.value)}
            placeholder="/path/to/extension-package"
            className="pl-9 text-xs"
          />
        </div>
        <Button
          size="sm"
          variant="secondary"
          disabled={busy !== null || !localFileInput.trim()}
          onClick={() => void handleInstallLocal()}
        >
          <Download className="h-3.5 w-3.5" />
          {et.installPackage}
        </Button>
      </div>

      {/* Added Registries */}
      {snapshot.registries.length > 0 && (
        <div className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {et.registries}
          </h3>
          <div className="space-y-1.5">
            {snapshot.registries.map((reg) => (
              <div
                key={reg.url}
                className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3 py-2 text-xs"
              >
                <span className="truncate font-mono text-[var(--ink-secondary)]">{reg.url}</span>
                <div className="flex items-center gap-1.5">
                  <Button
                    size="sm"
                    variant="secondary"
                    disabled={busy !== null}
                    onClick={() => void handleBrowseRegistry(reg.url)}
                  >
                    <RefreshCw className="h-3 w-3" />
                    {et.browse}
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={busy !== null}
                    onClick={() => void handleRemoveRegistry(reg.url)}
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </Button>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* Registry Catalog Browser */}
      {catalog && selectedRegistryUrl && (
        <div className="space-y-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3">
          <div className="flex items-center justify-between">
            <h3 className="text-xs font-semibold text-[var(--ink-primary)]">
              {et.catalog} ({catalog.extensions.length})
            </h3>
            <Button size="sm" variant="ghost" onClick={() => setCatalog(null)}>
              {et.close}
            </Button>
          </div>
          <div className="grid grid-cols-1 gap-2 @lg:grid-cols-2">
            {catalog.extensions.map((entry) => {
              const existing = installedById.get(entry.id);
              const needsUpdate = existing && existing.manifest.version !== entry.version;
              return (
                <div
                  key={entry.id}
                  className="flex flex-col justify-between gap-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-3"
                >
                  <div className="space-y-1">
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-semibold text-[var(--ink-primary)]">
                        {entry.display_name || entry.name || entry.id}
                      </span>
                      <Badge>v{entry.version}</Badge>
                    </div>
                    <p className="line-clamp-2 text-[11px] text-[var(--ink-muted)]">
                      {entry.description}
                    </p>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex flex-wrap gap-1">
                      {entry.tags.slice(0, 3).map((tag) => (
                        <span
                          key={tag}
                          className="rounded bg-[var(--bg-elevated)] px-1.5 py-0.5 text-[10px] text-[var(--ink-muted)]"
                        >
                          {tag}
                        </span>
                      ))}
                    </div>
                    <Button
                      size="sm"
                      variant={existing && !needsUpdate ? "secondary" : "default"}
                      disabled={busy !== null}
                      onClick={() => void handleInstallFromRegistry(selectedRegistryUrl, entry.id)}
                    >
                      {existing ? (needsUpdate ? et.update : et.reinstall) : et.install}
                    </Button>
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      )}

      {/* Installed Extensions */}
      {snapshot.installed.length > 0 && (
        <div className="space-y-3">
          <h3 className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {et.installedTitle} ({snapshot.installed.length})
          </h3>
          {snapshot.installed.map((ext) => {
            const streamIdx = snapshot.streamPriority.indexOf(ext.id);
            const draft = draftSettings[ext.id] ?? {};
            const healthList = healthByExt[ext.id];

            return (
              <div
                key={ext.id}
                className="space-y-3 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2">
                    <span className="text-sm font-semibold text-[var(--ink-primary)]">
                      {ext.manifest.displayName || ext.id}
                    </span>
                    <Badge>v{ext.manifest.version}</Badge>
                    {ext.requiresSignedSession && (
                      <Badge
                        className={
                          ext.sessionAuthenticated
                            ? "border-emerald-500/40 text-emerald-300"
                            : "border-amber-500/40 text-amber-300"
                        }
                      >
                        <ShieldCheck className="mr-1 h-3 w-3" />
                        {ext.sessionAuthenticated ? "Verified Session" : "Verify Required"}
                      </Badge>
                    )}
                  </div>
                  <div className="flex items-center gap-2">
                    {streamIdx >= 0 && (
                      <div className="flex items-center gap-1">
                        <Button
                          size="sm"
                          variant="ghost"
                          disabled={streamIdx === 0}
                          onClick={() => void handleMoveStreamPriority(ext.id, -1)}
                          title="Move stream priority up"
                        >
                          <ArrowUp className="h-3.5 w-3.5" />
                        </Button>
                        <Button
                          size="sm"
                          variant="ghost"
                          disabled={streamIdx === snapshot.streamPriority.length - 1}
                          onClick={() => void handleMoveStreamPriority(ext.id, 1)}
                          title="Move stream priority down"
                        >
                          <ArrowDown className="h-3.5 w-3.5" />
                        </Button>
                      </div>
                    )}
                    {ext.manifest.serviceHealth.length > 0 && (
                      <Button
                        size="sm"
                        variant="ghost"
                        disabled={busy !== null}
                        onClick={() => void handleCheckHealth(ext.id)}
                        title="Check provider health"
                      >
                        <Activity className="h-3.5 w-3.5" />
                      </Button>
                    )}
                    <Switch
                      checked={ext.enabled}
                      onCheckedChange={(checked) =>
                        void handleSaveExtConfig(ext, checked, ext.roles, ext.selectedQuality ?? null)
                      }
                    />
                    <Button
                      size="sm"
                      variant="ghost"
                      disabled={busy !== null}
                      onClick={() => void handleUninstall(ext.id)}
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </Button>
                  </div>
                </div>

                {/* Signed-session gateway controls */}
                {ext.requiresSignedSession && (
                  <div className="space-y-2 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-2.5 text-xs">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="text-[var(--ink-secondary)]">
                        {ext.sessionAuthenticated
                          ? "Gateway session is authenticated."
                          : "Complete in-app gateway verification to stream from this extension."}
                      </span>
                      <div className="flex items-center gap-1.5">
                        <Button
                          size="sm"
                          variant={ext.sessionAuthenticated ? "secondary" : "default"}
                          disabled={busy !== null}
                          onClick={() => void handleStartVerification(ext.id)}
                        >
                          <ShieldCheck className="h-3.5 w-3.5" />
                          {ext.sessionAuthenticated ? "Re-verify" : "Verify"}
                        </Button>
                        {ext.sessionAuthenticated && (
                          <Button
                            size="sm"
                            variant="ghost"
                            disabled={busy !== null}
                            onClick={() => void handleClearSession(ext.id)}
                          >
                            Reset
                          </Button>
                        )}
                      </div>
                    </div>
                    {!ext.sessionAuthenticated && (
                      <div className="flex items-center gap-1.5">
                        <Input
                          value={grantInputByExt[ext.id] ?? ""}
                          onChange={(e) =>
                            setGrantInputByExt((prev) => ({ ...prev, [ext.id]: e.target.value }))
                          }
                          placeholder="Paste grant token (gr_...) or callback URL (optional fallback)"
                          className="h-7 text-[11px]"
                        />
                        <Button
                          size="sm"
                          variant="secondary"
                          disabled={busy !== null || !(grantInputByExt[ext.id] ?? "").trim()}
                          onClick={() => void handleCompleteGrant(ext.id)}
                        >
                          Apply
                        </Button>
                      </div>
                    )}
                  </div>
                )}

                {/* Per-capability role toggles */}
                <div className="flex flex-wrap gap-3 text-xs">
                  {(
                    [
                      ["metadata", et.roleMetadata],
                      ["download", et.roleStream],
                      ["lyrics", et.roleLyrics],
                      ["enrichment", et.roleEnrichment],
                      ["urlHandler", et.roleUrlHandler],
                    ] as const
                  )
                    .filter(([key]) => supportsRole(ext, key))
                    .map(([key, label]) => (
                      <label
                        key={key}
                        className="flex items-center gap-2 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-1.5"
                      >
                        <Switch
                          checked={ext.roles[key]}
                          disabled={!ext.enabled}
                          onCheckedChange={(checked) =>
                            void handleSaveExtConfig(
                              ext,
                              ext.enabled,
                              { ...ext.roles, [key]: checked },
                              ext.selectedQuality ?? null,
                            )
                          }
                        />
                        <span className="text-[var(--ink-secondary)]">{label}</span>
                      </label>
                    ))}
                </div>

                {/* Quality selector */}
                {ext.manifest.qualityOptions.length > 0 && (
                  <div className="flex items-center gap-3">
                    <span className="text-xs text-[var(--ink-muted)]">{et.streamQuality}</span>
                    <Select
                      value={ext.selectedQuality ?? ext.manifest.qualityOptions[0]?.id}
                      onValueChange={(val) =>
                        void handleSaveExtConfig(ext, ext.enabled, ext.roles, val)
                      }
                    >
                      <SelectTrigger className="h-8 w-64 text-xs">
                        <SelectValue />
                      </SelectTrigger>
                      <SelectContent>
                        {ext.manifest.qualityOptions.map((opt) => (
                          <SelectItem key={opt.id} value={opt.id}>
                            {opt.label}
                          </SelectItem>
                        ))}
                      </SelectContent>
                    </Select>
                  </div>
                )}

                {/* Dynamic manifest.settings */}
                {ext.manifest.settings.length > 0 && (
                  <div className="space-y-2 border-t border-[var(--border-hairline)] pt-2">
                    {ext.manifest.settings.map((field) => {
                      if (field.type === "button" && field.action) {
                        return (
                          <div key={field.key} className="flex items-center justify-between gap-2">
                            <span className="text-xs text-[var(--ink-secondary)]">
                              {field.label}
                            </span>
                            <Button
                              size="sm"
                              variant="secondary"
                              disabled={busy !== null}
                              onClick={() => void handleRunAction(ext.id, field.action!)}
                            >
                              {field.label}
                            </Button>
                          </div>
                        );
                      }
                      const savedVal = ext.settings[field.key];
                      const currentStr =
                        draft[field.key] ??
                        (typeof savedVal === "string"
                          ? savedVal
                          : savedVal != null
                            ? String(savedVal)
                            : typeof field.default === "string"
                              ? field.default
                              : "");
                      const secretSaved =
                        field.secret && ext.populatedSecretKeys.includes(field.key);
                      return (
                        <div key={field.key} className="flex flex-col gap-1 @md:flex-row @md:items-center">
                          <div className="min-w-44 text-xs text-[var(--ink-secondary)]">
                            {field.label}
                            {secretSaved && (
                              <span className="ml-1.5 text-[10px] text-emerald-400">({et.saved})</span>
                            )}
                          </div>
                          <div className="flex flex-1 items-center gap-1.5">
                            <Input
                              type={field.secret ? "password" : "text"}
                              value={currentStr}
                              placeholder={secretSaved ? "••••••••" : field.description || field.key}
                              onChange={(e) =>
                                setDraftSettings((prev) => ({
                                  ...prev,
                                  [ext.id]: { ...(prev[ext.id] ?? {}), [field.key]: e.target.value },
                                }))
                              }
                              className="h-8 text-xs"
                            />
                            <Button
                              size="sm"
                              variant="secondary"
                              disabled={busy !== null}
                              onClick={() =>
                                void handleSaveExtConfig(
                                  ext,
                                  ext.enabled,
                                  ext.roles,
                                  ext.selectedQuality ?? null,
                                  { [field.key]: currentStr },
                                )
                              }
                            >
                              {et.save}
                            </Button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                )}

                {healthList && healthList.length > 0 && (
                  <div className="flex flex-wrap gap-2 text-[11px]">
                    {healthList.map((h) => (
                      <Badge
                        key={h.id}
                        className={h.ok ? "border-emerald-500/40 text-emerald-300" : "border-red-500/40 text-red-300"}
                      >
                        {h.label}: {h.message}
                      </Badge>
                    ))}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
