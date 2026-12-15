import { Activity, ExternalLink, RefreshCw, RotateCcw, Upload, X } from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { Badge } from "@/components/ui/badge";
import { ArtworkImage } from "@/components/ArtworkImage";
import { ExtensionsSettingsSection } from "@/components/ExtensionsSettingsSection";
import {
  getCatalogProviderLabel,
  ProviderBrandIcon,
  StreamingPlatformPicker,
} from "@/components/StreamingPlatformPicker";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { Slider } from "@/components/ui/slider";
import { Switch } from "@/components/ui/switch";
import {
  bandsMatch,
  buildOutputDevices,
  clampEqDb,
  detectEqPreset,
  EQ_BAND_FREQS,
  EQ_BAND_LABELS,
  EQ_MAX_DB,
  EQ_MIN_DB,
  EQ_PRESETS,
  EQ_STEP_DB,
  evaluateEqCurveDb,
  formatBitPerfectStateLabel,
  getActiveDspStages,
  NORMALIZATION_MODES,
  normalizeEqBands,
  parseAutoEqText,
  resolveBitPerfectState,
  resolveDeviceDisplayName,
  resolveEqPresetDisplayLabel,
} from "@/lib/audioPipeline";
import { getStrings } from "@/i18n";
import { createLeadingTrailingThrottle } from "@/lib/timing";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";
import type {
  AppLanguage,
  StreamQualityTier,
  ThemeModePref,
} from "@/types/sonata";

const EQ_DRAG_THROTTLE_MS = 50;
const MAX_CUSTOM_PRESET_NAME_LEN = 48;
const NO_DEVICE_EQ_VALUE = "__sonata_no_preset__";
const DEVICE_EQ_VALUE_PREFIX = "preset:";

const RESERVED_EQ_PRESET_NAMES = new Set([
  "flat",
  "harman",
  "bass boost",
  "deep sub",
  "vocal",
  "acoustic",
  "electronic",
  "rock",
  "classical",
  "late night",
  "treble sparkle",
  "podcast",
  "custom",
]);

const CURVE_SAMPLE_FREQS = Array.from({ length: 64 }, (_, i) => {
  const minLog = Math.log10(20);
  const maxLog = Math.log10(20000);
  return Math.pow(10, minLog + ((maxLog - minLog) * i) / 63);
});

function freqToSvgX(freqHz: number, width: number, padX: number): number {
  const minLog = Math.log10(20);
  const maxLog = Math.log10(20000);
  const norm = Math.max(0, Math.min(1, (Math.log10(freqHz) - minLog) / (maxLog - minLog)));
  return padX + norm * (width - padX * 2);
}

function dbToSvgY(db: number, height: number, padY: number): number {
  const clamped = Math.max(-18, Math.min(18, db));
  const norm = (18 - clamped) / 36;
  return padY + norm * (height - padY * 2);
}

function svgYToDb(y: number, rectTop: number, rectHeight: number): number {
  const rel = (y - rectTop) / Math.max(1, rectHeight);
  const rawDb = EQ_MAX_DB - rel * (EQ_MAX_DB - EQ_MIN_DB);
  return clampEqDb(Math.round(rawDb * 2) / 2);
}

interface EqStudioCurveProps {
  enabled: boolean;
  bandsDb: readonly number[];
  preampDb: number;
  onBandDrag: (index: number, db: number) => void;
  onBandCommit: (index: number, db: number) => void;
}

function EqStudioCurve({
  enabled,
  bandsDb,
  preampDb,
  onBandDrag,
  onBandCommit,
}: EqStudioCurveProps) {
  const svgRef = useRef<SVGSVGElement | null>(null);
  const [activeBand, setActiveBand] = useState<number | null>(null);
  const activeBandRef = useRef<number | null>(null);

  const width = 600;
  const height = 164;
  const padX = 24;
  const padY = 18;

  const curveDb = useMemo(
    () => evaluateEqCurveDb(bandsDb, preampDb, CURVE_SAMPLE_FREQS),
    [bandsDb, preampDb],
  );

  const points = CURVE_SAMPLE_FREQS.map((f, idx) => {
    const x = freqToSvgX(f, width, padX);
    const y = dbToSvgY(curveDb[idx] ?? 0, height, padY);
    return `${idx === 0 ? "M" : "L"}${x.toFixed(1)},${y.toFixed(1)}`;
  }).join(" ");

  const zeroY = dbToSvgY(0, height, padY);
  const firstX = freqToSvgX(CURVE_SAMPLE_FREQS[0], width, padX).toFixed(1);
  const lastX = freqToSvgX(CURVE_SAMPLE_FREQS[CURVE_SAMPLE_FREQS.length - 1], width, padX).toFixed(1);
  const areaPath = `${points} L${lastX},${zeroY.toFixed(1)} L${firstX},${zeroY.toFixed(1)} Z`;

  return (
    <svg
      ref={svgRef}
      viewBox={`0 0 ${width} ${height}`}
      className={cn(
        "w-full h-36 select-none touch-none rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)]/60 transition-opacity",
        !enabled && "opacity-55",
      )}
      onPointerMove={(e) => {
        const idx = activeBandRef.current;
        if (idx === null || !svgRef.current) return;
        const rect = svgRef.current.getBoundingClientRect();
        const db = svgYToDb(e.clientY, rect.top, rect.height);
        onBandDrag(idx, db);
      }}
      onPointerUp={(e) => {
        const idx = activeBandRef.current;
        if (idx === null || !svgRef.current) return;
        const rect = svgRef.current.getBoundingClientRect();
        const db = svgYToDb(e.clientY, rect.top, rect.height);
        activeBandRef.current = null;
        setActiveBand(null);
        onBandCommit(idx, db);
      }}
      onPointerCancel={() => {
        activeBandRef.current = null;
        setActiveBand(null);
      }}
    >
      {[-12, -6, 0, 6, 12].map((db) => {
        const y = dbToSvgY(db, height, padY);
        return (
          <line
            key={db}
            x1={padX}
            y1={y}
            x2={width - padX}
            y2={y}
            stroke="currentColor"
            strokeOpacity={db === 0 ? 0.28 : 0.1}
            strokeDasharray={db === 0 ? "4 4" : undefined}
            strokeWidth={1}
          />
        );
      })}
      {EQ_BAND_FREQS.map((freq) => {
        const x = freqToSvgX(freq, width, padX);
        return (
          <line
            key={freq}
            x1={x}
            y1={padY}
            x2={x}
            y2={height - padY}
            stroke="currentColor"
            strokeOpacity={0.08}
            strokeWidth={1}
          />
        );
      })}
      <path d={areaPath} fill="var(--accent)" fillOpacity={0.14} />
      <path d={points} fill="none" stroke="var(--accent)" strokeWidth={2.25} strokeLinecap="round" />
      {EQ_BAND_FREQS.map((freq, idx) => {
        const cx = freqToSvgX(freq, width, padX);
        const cy = dbToSvgY((bandsDb[idx] ?? 0) + preampDb, height, padY);
        const isActive = activeBand === idx;
        return (
          <circle
            key={freq}
            cx={cx}
            cy={cy}
            r={isActive ? 6.5 : 5}
            fill={isActive ? "var(--ink-primary)" : "var(--accent)"}
            stroke="var(--bg-surface)"
            strokeWidth={2}
            className="cursor-ns-resize"
            onPointerDown={(e) => {
              e.stopPropagation();
              (e.currentTarget as Element).setPointerCapture?.(e.pointerId);
              activeBandRef.current = idx;
              setActiveBand(idx);
            }}
          />
        );
      })}
    </svg>
  );
}

function isReservedEqPresetName(raw: string): boolean {
  return RESERVED_EQ_PRESET_NAMES.has(raw.trim().toLowerCase());
}

function formatDb(db: number): string {
  const safe = Math.abs(db) < 0.05 ? 0 : db;
  return safe > 0 ? `+${safe.toFixed(1)} dB` : `${safe.toFixed(1)} dB`;
}

export function isSafeReleaseUrl(raw?: string | null): boolean {
  if (!raw) return false;
  try {
    const parsed = new URL(raw.trim());
    if (parsed.protocol !== "https:") return false;
    if (parsed.username || parsed.password) return false;
    return parsed.hostname.toLowerCase() === "github.com";
  } catch {
    return false;
  }
}

function SettingRow({
  label,
  description,
  children,
}: {
  label: string;
  description?: string;
  children: React.ReactNode;
}) {
  return (
    <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3 py-3 border-b border-[var(--border-hairline)] last:border-b-0">
      <div className="min-w-0 flex-1">
        <div className="text-sm font-medium text-[var(--ink-primary)]">{label}</div>
        {description && (
          <div className="text-xs text-[var(--ink-secondary)] mt-0.5 break-words">{description}</div>
        )}
      </div>
      <div className="flex max-w-full flex-wrap items-center gap-2 shrink-0">{children}</div>
    </div>
  );
}

export function SettingsView() {
  const snapshot = useSonataStore(
    useShallow((s) => ({
      config: s.snapshot.config,
      audio_pipeline: s.snapshot.audio_pipeline,
      audio_devices: s.snapshot.audio_devices,
      skip_silence: s.snapshot.skip_silence,
      video_mode: s.snapshot.video_mode,
      playback_speed: s.snapshot.playback_speed,
      bit_transparent_dsp: s.snapshot.bit_transparent_dsp,
      automix_models_ready: s.snapshot.automix_models_ready,
      automix_models_downloading: s.snapshot.automix_models_downloading,
      automix_models_total_bytes: s.snapshot.automix_models_total_bytes,
      automix_models_error: s.snapshot.automix_models_error,
      signed_in_browser: s.snapshot.signed_in_browser,
      provider_state: s.snapshot.provider_state,
      user_profile: s.snapshot.user_profile,
      user_avatar_path: s.snapshot.user_avatar_path,
      upgrading_downloads: s.snapshot.upgrading_downloads,
      discord_status: s.snapshot.discord_status,
      connect_running: s.snapshot.connect_running,
      connect_http_port: s.snapshot.connect_http_port,
      connect_pin: s.snapshot.connect_pin,
      connect_error: s.snapshot.connect_error,
      connect_pending_pair: s.snapshot.connect_pending_pair,
      connect_paired_devices: s.snapshot.connect_paired_devices,
      update_info: s.snapshot.update_info,
      checking_updates: s.snapshot.checking_updates,
    })),
  );
  const settings = useSonataStore((s) => s.settings);
  const platform = useSonataStore((s) => s.platform);
  const setThemeMode = useSonataStore((s) => s.setThemeMode);
  const updateSettings = useSonataStore((s) => s.updateSettings);
  const setModal = useSonataStore((s) => s.setModal);
  const dispatch = useSonataStore((s) => s.dispatch);

  const crossfadeThrottle = useMemo(
    () =>
      createLeadingTrailingThrottle((secs: number) => {
        void dispatch({ type: "SetCrossfade", secs });
      }, 60),
    [dispatch],
  );
  const playbackSpeedThrottle = useMemo(
    () =>
      createLeadingTrailingThrottle((speed: number) => {
        void dispatch({ type: "SetPlaybackSpeed", speed });
      }, 60),
    [dispatch],
  );

  const [connectName, setConnectName] = useState(snapshot.config.connect_device_name);
  const [draftEqEnabled, setDraftEqEnabled] = useState(snapshot.config.eq_enabled);
  const [draftEqBands, setDraftEqBands] = useState<number[]>(() =>
    normalizeEqBands(snapshot.config.eq_bands_db),
  );
  const [draftPreampDb, setDraftPreampDb] = useState(snapshot.config.eq_preamp_db ?? 0);
  const [autoEqNotice, setAutoEqNotice] = useState<{ kind: "ok" | "err"; text: string } | null>(
    null,
  );
  const [customPresetName, setCustomPresetName] = useState("");
  const autoEqFileRef = useRef<HTMLInputElement | null>(null);

  const isDraggingEqRef = useRef(false);
  const eqThrottleTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const eqLastDispatchAtRef = useRef(0);
  const eqPendingBandsRef = useRef<number[] | null>(null);
  const draftEqEnabledRef = useRef(draftEqEnabled);
  const draftEqBandsRef = useRef(draftEqBands);

  draftEqEnabledRef.current = draftEqEnabled;
  draftEqBandsRef.current = draftEqBands;

  useEffect(() => {
    setConnectName(snapshot.config.connect_device_name);
  }, [snapshot.config.connect_device_name]);

  useEffect(() => {
    if (!isDraggingEqRef.current) {
      setDraftEqEnabled(snapshot.config.eq_enabled);
      setDraftEqBands(normalizeEqBands(snapshot.config.eq_bands_db));
      setDraftPreampDb(snapshot.config.eq_preamp_db ?? 0);
    }
  }, [snapshot.config.eq_enabled, snapshot.config.eq_bands_db, snapshot.config.eq_preamp_db]);

  useEffect(() => {
    return () => {
      if (eqThrottleTimerRef.current !== null) {
        clearTimeout(eqThrottleTimerRef.current);
      }
      crossfadeThrottle.cancel();
      playbackSpeedThrottle.cancel();
    };
  }, [crossfadeThrottle, playbackSpeedThrottle]);

  const clearEqThrottleTimer = () => {
    if (eqThrottleTimerRef.current !== null) {
      clearTimeout(eqThrottleTimerRef.current);
      eqThrottleTimerRef.current = null;
    }
    eqPendingBandsRef.current = null;
  };

  const handleEqToggle = (enabled: boolean) => {
    clearEqThrottleTimer();
    isDraggingEqRef.current = false;
    setDraftEqEnabled(enabled);
    draftEqEnabledRef.current = enabled;
    void dispatch({
      type: "SetEqualizer",
      enabled,
      bands_db: draftEqBandsRef.current,
      persist: true,
    });
  };

  const handleEqPresetOrReset = (bands: readonly number[]) => {
    clearEqThrottleTimer();
    isDraggingEqRef.current = false;
    const nextBands = normalizeEqBands(bands);
    setDraftEqBands(nextBands);
    draftEqBandsRef.current = nextBands;
    void dispatch({
      type: "SetEqualizer",
      enabled: draftEqEnabledRef.current,
      bands_db: nextBands,
      persist: true,
    });
  };

  const handleEqBandChange = (bandIndex: number, db: number) => {
    isDraggingEqRef.current = true;
    const nextBands = draftEqBandsRef.current.map((val, idx) =>
      idx === bandIndex ? db : val,
    );
    setDraftEqBands(nextBands);
    draftEqBandsRef.current = nextBands;

    const now = Date.now();
    const elapsed = now - eqLastDispatchAtRef.current;
    if (elapsed >= EQ_DRAG_THROTTLE_MS) {
      clearEqThrottleTimer();
      eqLastDispatchAtRef.current = now;
      void dispatch({
        type: "SetEqualizer",
        enabled: draftEqEnabledRef.current,
        bands_db: nextBands,
        persist: false,
      });
    } else {
      eqPendingBandsRef.current = nextBands;
      if (eqThrottleTimerRef.current === null) {
        eqThrottleTimerRef.current = setTimeout(() => {
          eqThrottleTimerRef.current = null;
          const pending = eqPendingBandsRef.current;
          eqPendingBandsRef.current = null;
          if (pending) {
            eqLastDispatchAtRef.current = Date.now();
            void dispatch({
              type: "SetEqualizer",
              enabled: draftEqEnabledRef.current,
              bands_db: pending,
              persist: false,
            });
          }
        }, EQ_DRAG_THROTTLE_MS - elapsed);
      }
    }
  };

  const handleEqBandCommit = (bandIndex: number, db: number) => {
    clearEqThrottleTimer();
    isDraggingEqRef.current = false;
    const nextBands = draftEqBandsRef.current.map((val, idx) =>
      idx === bandIndex ? db : val,
    );
    setDraftEqBands(nextBands);
    draftEqBandsRef.current = nextBands;
    void dispatch({
      type: "SetEqualizer",
      enabled: draftEqEnabledRef.current,
      bands_db: nextBands,
      persist: true,
    });
  };

  const handleEqPreampChange = (preampDb: number) => {
    isDraggingEqRef.current = true;
    const clamped = clampEqDb(preampDb);
    setDraftPreampDb(clamped);
    void dispatch({ type: "SetEqualizerPreamp", preamp_db: clamped, persist: false });
  };

  const handleEqPreampCommit = (preampDb: number) => {
    isDraggingEqRef.current = false;
    const clamped = clampEqDb(preampDb);
    setDraftPreampDb(clamped);
    void dispatch({ type: "SetEqualizerPreamp", preamp_db: clamped, persist: true });
  };

  const handleAutoEqFileSelected = async (file: File | undefined) => {
    if (!file) return;
    try {
      const text = await file.text();
      const parsed = parseAutoEqText(text);
      if (!parsed) {
        setAutoEqNotice({ kind: "err", text: t.eqImportAutoEqError });
        return;
      }
      clearEqThrottleTimer();
      isDraggingEqRef.current = false;
      setDraftEqEnabled(true);
      draftEqEnabledRef.current = true;
      setDraftEqBands(parsed.bandsDb);
      draftEqBandsRef.current = parsed.bandsDb;
      void dispatch({
        type: "SetEqualizer",
        enabled: true,
        bands_db: parsed.bandsDb,
        persist: true,
      });
      if (parsed.preampDb !== null) {
        setDraftPreampDb(parsed.preampDb);
        void dispatch({
          type: "SetEqualizerPreamp",
          preamp_db: parsed.preampDb,
          persist: true,
        });
      }
      setAutoEqNotice({ kind: "ok", text: t.eqImportAutoEqSuccess });
    } catch {
      setAutoEqNotice({ kind: "err", text: t.eqImportAutoEqError });
    }
  };

  const t = getStrings(snapshot.config.language);
  const customPresets = snapshot.config.custom_eq_presets ?? [];
  const detectedBuiltinPreset = detectEqPreset(draftEqBands);
  const activeCustomPreset =
    detectedBuiltinPreset === "custom"
      ? customPresets.find((preset) =>
          bandsMatch(draftEqBands, normalizeEqBands(preset.bands_db)),
        )
      : undefined;
  const isUnsavedCustomCurve = detectedBuiltinPreset === "custom" && !activeCustomPreset;
  const trimmedPresetName = customPresetName.trim();
  const isReservedPresetName =
    trimmedPresetName.length > 0 && isReservedEqPresetName(trimmedPresetName);
  const canSaveCustomPreset =
    trimmedPresetName.length > 0 &&
    trimmedPresetName.length <= MAX_CUSTOM_PRESET_NAME_LEN &&
    !isReservedPresetName;

  const handleSaveCustomPreset = () => {
    if (!canSaveCustomPreset) return;
    void dispatch({
      type: "SaveCustomEqPreset",
      name: trimmedPresetName,
      bands_db: normalizeEqBands(draftEqBandsRef.current),
    });
    setCustomPresetName("");
  };

  const deviceAutoEqEnabled = snapshot.config.device_auto_eq_enabled ?? true;
  const deviceEqProfiles = snapshot.config.device_eq_profiles ?? {};
  const activeBindingDevice =
    (snapshot.audio_pipeline.active_device || snapshot.config.audio_device || "auto").trim() ||
    "auto";
  const activeBindingDeviceLabel = resolveDeviceDisplayName(
    activeBindingDevice,
    snapshot.audio_devices,
    t,
  );
  const boundPresetRaw = deviceEqProfiles[activeBindingDevice];
  const matchedBuiltinForDevice = boundPresetRaw
    ? EQ_PRESETS.find(
        (p) => p.canonicalName.toLowerCase() === boundPresetRaw.trim().toLowerCase(),
      )
    : undefined;
  const matchedCustomForDevice =
    !matchedBuiltinForDevice && boundPresetRaw
      ? customPresets.find(
          (p) => p.name.toLowerCase() === boundPresetRaw.trim().toLowerCase(),
        )
      : undefined;
  const selectedDeviceEqValue = matchedBuiltinForDevice
    ? `${DEVICE_EQ_VALUE_PREFIX}${matchedBuiltinForDevice.canonicalName}`
    : matchedCustomForDevice
      ? `${DEVICE_EQ_VALUE_PREFIX}${matchedCustomForDevice.name}`
      : boundPresetRaw
        ? `${DEVICE_EQ_VALUE_PREFIX}${boundPresetRaw}`
        : NO_DEVICE_EQ_VALUE;
  const savedDeviceBindings = Object.entries(deviceEqProfiles).sort(([a], [b]) =>
    a.localeCompare(b),
  );

  const maxPositiveBoost = Math.max(0, ...draftEqBands.map((b) => b + draftPreampDb));
  const activeDspStages = getActiveDspStages(
    t,
    snapshot.config.eq_enabled,
    normalizeEqBands(snapshot.config.eq_bands_db),
    snapshot.config.normalization_mode,
    snapshot.skip_silence,
    snapshot.video_mode,
    snapshot.config.crossfade_secs,
    snapshot.playback_speed,
    snapshot.config.audio_exclusive,
    snapshot.config.eq_preamp_db ?? 0,
  );
  const configuredDevice = snapshot.config.audio_device || "auto";
  const outputDevices = buildOutputDevices(configuredDevice, snapshot.audio_devices, t);

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36">
      <div className="mx-auto max-w-3xl space-y-6">
        <div>
          <h1 className="text-3xl font-bold tracking-tight">{t.settings}</h1>
          <p className="mt-1 text-xs text-[var(--ink-secondary)]">
            {t.desktopPrefsSubtitle} ({platform})
          </p>
        </div>

        {/* Streaming Platforms (pinned at top, matching Android v1.1.8) */}
        <section className="space-y-3 rounded-[24px] border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-5 py-4">
          <div>
            <h2 className="text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
              {t.streamingPlatforms}
            </h2>
            <p className="mt-1 text-xs text-[var(--ink-secondary)]">
              {t.streamingPlatformsDesc}
            </p>
          </div>
          <StreamingPlatformPicker />
        </section>

        {/* Appearance */}
        <section className="rounded-[24px] border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-5 py-2.5">
          <h2 className="py-3 text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {t.appearance}
          </h2>
          <SettingRow label={t.themeMode} description={t.themeModeDesc}>
            <Select
              value={settings.theme_mode}
              onValueChange={(v) => void setThemeMode(v as ThemeModePref)}
            >
              <SelectTrigger className="w-32">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="dark">{t.darkMode}</SelectItem>
                <SelectItem value="light">{t.lightMode}</SelectItem>
                <SelectItem value="system">{t.systemMode}</SelectItem>
              </SelectContent>
            </Select>
          </SettingRow>

          <SettingRow label={t.languageLabel}>
            <Select
              value={snapshot.config.language}
              onValueChange={(lang) => {
                void dispatch({ type: "SetLanguage", language: lang as AppLanguage });
                void updateSettings({ language: lang as AppLanguage });
              }}
            >
              <SelectTrigger className="w-36">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="en">English</SelectItem>
                <SelectItem value="tr">Türkçe</SelectItem>
                <SelectItem value="ru">Русский</SelectItem>
              </SelectContent>
            </Select>
          </SettingRow>

          <SettingRow
            label={t.adaptiveArtColor}
            description={t.adaptiveArtColorDesc}
          >
            <Switch
              checked={settings.adaptive_art_color}
              onCheckedChange={(v) => void updateSettings({ adaptive_art_color: v })}
            />
          </SettingRow>

          <SettingRow
            label={t.motionCovers}
            description={t.motionCoversDesc}
          >
            <Switch
              checked={snapshot.config.motion_covers}
              onCheckedChange={() => void dispatch({ type: "ToggleMotionCovers" })}
            />
          </SettingRow>

          <SettingRow label={t.reduceMotion}>
            <Switch
              checked={snapshot.config.reduce_motion}
              onCheckedChange={() => void dispatch({ type: "ToggleReduceMotion" })}
            />
          </SettingRow>
        </section>

        {/* Playback & Audio */}
        <section className="rounded-[24px] border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-5 py-2.5">
          <h2 className="py-3 text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {t.playbackAndAudio}
          </h2>
          <SettingRow label={t.audioQuality} description={t.audioQualityDesc}>
            <Select
              value={snapshot.config.audio_quality ?? "lossless"}
              onValueChange={(tier) =>
                void dispatch({
                  type: "SetAudioQuality",
                  tier: tier as StreamQualityTier,
                })
              }
            >
              <SelectTrigger aria-label={t.audioQuality} className="w-44">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="lossless">{t.qualityLossless}</SelectItem>
                <SelectItem value="high">{t.qualityHigh}</SelectItem>
                <SelectItem value="medium">{t.qualityMedium}</SelectItem>
                <SelectItem value="low">{t.qualityLow}</SelectItem>
              </SelectContent>
            </Select>
          </SettingRow>

          {(snapshot.provider_state?.active_provider ?? "you_tube_music") === "you_tube_music" && (
            <>
              <SettingRow
                label={t.hiFiSubstitution}
                description={t.hiFiSubstitutionDesc}
              >
                <Switch
                  checked={snapshot.config.hifi_substitution}
                  onCheckedChange={() => void dispatch({ type: "ToggleHiFi" })}
                />
              </SettingRow>

              <SettingRow label={t.jiosaavnFallback}>
                <Switch
                  checked={snapshot.config.jiosaavn_enabled}
                  onCheckedChange={() => void dispatch({ type: "ToggleJioSaavn" })}
                />
              </SettingRow>
            </>
          )}

          <SettingRow label={t.gaplessPlayback}>
            <Switch
              checked={snapshot.config.gapless_enabled}
              onCheckedChange={() => void dispatch({ type: "ToggleGapless" })}
            />
          </SettingRow>

          <SettingRow
            label={t.crossfade}
            description={`${snapshot.config.crossfade_secs}${t.crossfadeSuffix}`}
          >
            <div className="w-36">
              <Slider
                value={[snapshot.config.crossfade_secs]}
                min={0}
                max={12}
                step={1}
                onValueChange={([secs]) => crossfadeThrottle.call(secs)}
                onValueCommit={([secs]) => crossfadeThrottle.flush(secs)}
              />
            </div>
          </SettingRow>

          <SettingRow label={t.automix} description={t.automixDesc}>
            <Switch
              aria-label={t.automix}
              checked={snapshot.config.automix_enabled}
              onCheckedChange={() => void dispatch({ type: "ToggleAutomix" })}
            />
          </SettingRow>

          <div className="border-b border-[var(--border-hairline)]">
            <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3 py-3">
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-sm font-medium text-[var(--ink-primary)]">
                    {t.automixModels}
                  </span>
                  <Badge
                    data-testid="automix-models-status"
                    className={cn(
                      "normal-case tracking-normal",
                      snapshot.automix_models_ready
                        ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400"
                        : "border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]",
                    )}
                  >
                    {snapshot.automix_models_downloading
                      ? t.automixModelsDownloading
                      : snapshot.automix_models_ready
                        ? snapshot.automix_models_total_bytes > 0
                          ? `${t.automixModelsReady} (${(snapshot.automix_models_total_bytes / (1024 * 1024)).toFixed(1)} MB)`
                          : t.automixModelsReady
                        : t.automixModelsMissing}
                  </Badge>
                </div>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                {!snapshot.automix_models_ready ? (
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    disabled={snapshot.automix_models_downloading}
                    onClick={() => void dispatch({ type: "DownloadAutomixModels" })}
                  >
                    {snapshot.automix_models_downloading
                      ? t.automixModelsDownloading
                      : t.automixDownloadModels}
                  </Button>
                ) : (
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    disabled={snapshot.automix_models_downloading}
                    onClick={() => void dispatch({ type: "DeleteAutomixModels" })}
                  >
                    {t.automixDeleteModels}
                  </Button>
                )}
              </div>
            </div>
            {snapshot.automix_models_error && (
              <div
                data-testid="automix-models-error"
                role="status"
                className="mb-3 rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-200"
              >
                {snapshot.automix_models_error === "automix_models_release_missing"
                  ? t.automixModelsReleaseMissing
                  : snapshot.automix_models_error}
              </div>
            )}
          </div>

          <SettingRow
            label={t.playbackSpeed}
            description={`${snapshot.playback_speed.toFixed(2)}x`}
          >
            <div className="w-36">
              <Slider
                value={[Math.round(snapshot.playback_speed * 100)]}
                min={50}
                max={200}
                step={5}
                onValueChange={([pct]) => playbackSpeedThrottle.call(pct / 100)}
                onValueCommit={([pct]) => playbackSpeedThrottle.flush(pct / 100)}
              />
            </div>
          </SettingRow>

          <SettingRow label={t.skipSilence}>
            <Switch
              checked={snapshot.skip_silence}
              onCheckedChange={() => void dispatch({ type: "ToggleSkipSilence" })}
            />
          </SettingRow>

          {/* One-Click Bit-Perfect DAC Hero Card (Material 3 Expressive) */}
          <div
            data-testid="bit-perfect-one-click-card"
            className="my-3 flex flex-col justify-between gap-3 rounded-[20px] bg-[var(--md-primary-container)]/30 p-4 @sm:flex-row @sm:items-center"
          >
            <div className="min-w-0 space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-sm font-semibold text-[var(--md-on-surface)]">
                  {t.bitPerfectMode}
                </span>
                <Badge
                  className={
                    resolveBitPerfectState(snapshot.audio_pipeline, snapshot.bit_transparent_dsp) ===
                    "active"
                      ? "bg-[var(--md-success-container)] text-[var(--md-on-success-container)] normal-case tracking-normal"
                      : "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)] normal-case tracking-normal"
                  }
                >
                  {formatBitPerfectStateLabel(
                    resolveBitPerfectState(snapshot.audio_pipeline, snapshot.bit_transparent_dsp),
                    t,
                  )}
                </Badge>
              </div>
              <p className="text-xs text-[var(--md-on-surface-variant)]">
                {t.bitPerfectOneClickDesc}
              </p>
              {snapshot.config.audio_exclusive && (
                <p className="text-[11px] text-[var(--md-primary)]">
                  {t.bitPerfectAutoBypassNotice}
                </p>
              )}
              {snapshot.audio_pipeline.dac_contention_notice && (
                <p className="text-[11px] text-[var(--md-error)]">{t.dacContentionNotice}</p>
              )}
            </div>
            <Button
              type="button"
              size="sm"
              variant={snapshot.config.audio_exclusive ? "default" : "tonal"}
              data-testid="settings-bitperfect-toggle"
              className="shrink-0"
              onClick={() => void dispatch({ type: "ToggleBitPerfectMode" })}
            >
              <Activity className="h-3.5 w-3.5" />
              {snapshot.config.audio_exclusive ? t.bitPerfectActive : t.bitPerfectMode}
            </Button>
          </div>

          <div className="border-b border-[var(--border-hairline)]">
            <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3 py-3">
              <div className="min-w-0">
                <div className="text-sm font-medium text-[var(--ink-primary)]">
                  {t.audioOutputDevice}
                </div>
                <div className="text-xs text-[var(--ink-secondary)] mt-0.5">
                  {t.audioOutputDeviceDesc}
                </div>
              </div>
              <div className="flex flex-wrap items-center gap-2 max-w-full shrink-0">
                <Select
                  value={configuredDevice}
                  onValueChange={(device) => void dispatch({ type: "SetAudioDevice", device })}
                >
                  <SelectTrigger aria-label={t.audioOutputDevice} className="w-48 max-w-full @md:w-60">
                    <SelectValue />
                  </SelectTrigger>
                  <SelectContent>
                    {outputDevices.map((dev) => (
                      <SelectItem key={dev.name} value={dev.name}>
                        {dev.description}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  aria-label={t.refreshDevices}
                  title={t.refreshDevices}
                  onClick={() => void dispatch({ type: "RefreshAudioDevices" })}
                >
                  <RefreshCw className="h-3.5 w-3.5" />
                  <span className="hidden @sm:inline">{t.refreshDevices}</span>
                </Button>
              </div>
            </div>
            {snapshot.audio_pipeline.device_fallback_active && (
              <div
                data-testid="audio-device-fallback-warning"
                role="status"
                className="mb-3 rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-200"
              >
                {t.audioDeviceFallbackNotice}{" "}
                <span className="font-semibold">
                  {resolveDeviceDisplayName(
                    snapshot.audio_pipeline.active_device,
                    snapshot.audio_devices,
                    t,
                  )}
                </span>
              </div>
            )}
          </div>

          <div className="border-b border-[var(--border-hairline)]">
            <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3 py-3">
              <div className="min-w-0">
                <div className="text-sm font-medium text-[var(--ink-primary)]">
                  {t.exclusiveMode}
                </div>
                <div className="text-xs text-[var(--ink-secondary)] mt-0.5">
                  {t.exclusiveModeDesc}
                </div>
              </div>
              <div className="shrink-0">
                <Switch
                  aria-label={t.exclusiveMode}
                  checked={snapshot.config.audio_exclusive}
                  onCheckedChange={(enabled) =>
                    void dispatch({ type: "SetAudioExclusive", enabled })
                  }
                />
              </div>
            </div>
            {snapshot.config.audio_exclusive && !snapshot.audio_pipeline.exclusive_supported && (
              <div
                data-testid="exclusive-unsupported-warning"
                role="status"
                className="mb-3 rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-200"
              >
                {t.exclusiveModeUnsupportedNotice}
              </div>
            )}
          </div>

          <SettingRow label={t.signalPath} description={t.signalPathDesc}>
            <div className="flex flex-wrap items-center justify-end gap-2">
              <button
                type="button"
                data-testid="signal-path-pill"
                onClick={() => setModal({ type: "audioPipeline" })}
                className="flex flex-wrap items-center justify-end gap-1.5 rounded-full focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]"
              >
                {snapshot.bit_transparent_dsp ? (
                  <Badge className="border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal hover:bg-emerald-500/15">
                    <span className="h-1.5 w-1.5 rounded-full bg-emerald-500 dark:bg-emerald-400" aria-hidden="true" />
                    {t.bitTransparent}
                  </Badge>
                ) : activeDspStages.length > 0 ? (
                  activeDspStages.map((stage) => (
                    <Badge
                      key={stage}
                      className="border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] normal-case tracking-normal hover:bg-[var(--bg-hover)]"
                    >
                      {stage}
                    </Badge>
                  ))
                ) : (
                  <Badge className="border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] normal-case tracking-normal hover:bg-[var(--bg-hover)]">
                    {t.activeDspLabel}
                  </Badge>
                )}
              </button>
              <Button
                type="button"
                size="sm"
                variant="secondary"
                onClick={() => setModal({ type: "audioPipeline" })}
              >
                <Activity className="h-3.5 w-3.5" />
                {t.statsForNerds}
              </Button>
            </div>
          </SettingRow>

          <div className="py-3 border-b border-[var(--border-hairline)] space-y-2.5">
            <div>
              <div className="text-sm font-medium text-[var(--ink-primary)]">
                {t.audioNormalization}
              </div>
              <div className="text-xs text-[var(--ink-secondary)] mt-0.5">
                {t.audioNormalizationDesc}
              </div>
            </div>
            <div
              role="group"
              aria-label={t.audioNormalization}
              className="flex flex-wrap gap-2"
            >
              {NORMALIZATION_MODES.map(({ mode, labelKey }) => {
                const active = snapshot.config.normalization_mode === mode;
                return (
                  <button
                    key={mode}
                    type="button"
                    aria-pressed={active}
                    onClick={() => void dispatch({ type: "SetNormalizationMode", mode })}
                    className={cn(
                      "rounded-lg border px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer",
                      active
                        ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)]",
                    )}
                  >
                    {t[labelKey]}
                  </button>
                );
              })}
            </div>
          </div>

          <div className="py-3 border-b border-[var(--border-hairline)] space-y-3">
            <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3">
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-sm font-medium text-[var(--ink-primary)]">
                    {t.equalizer}
                  </span>
                  {isUnsavedCustomCurve && (
                    <Badge className="normal-case tracking-normal">
                      {t.eqPresetCustom}
                    </Badge>
                  )}
                  {maxPositiveBoost > 0.05 && (
                    <Badge className="normal-case tracking-normal text-[var(--ink-secondary)]">
                      {t.eqHeadroomTrim}: -{maxPositiveBoost.toFixed(1)} dB
                    </Badge>
                  )}
                </div>
                <div className="text-xs text-[var(--ink-secondary)] mt-0.5">
                  {t.equalizerDesc}
                </div>
              </div>
              <div className="flex flex-wrap items-center gap-2 shrink-0">
                <input
                  ref={autoEqFileRef}
                  type="file"
                  accept=".txt,text/plain"
                  className="hidden"
                  onChange={(e) => {
                    const f = e.target.files?.[0];
                    e.target.value = "";
                    void handleAutoEqFileSelected(f);
                  }}
                />
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  onClick={() => autoEqFileRef.current?.click()}
                >
                  <Upload className="h-3.5 w-3.5" />
                  {t.eqImportAutoEq}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  onClick={() => {
                    handleEqPresetOrReset(EQ_PRESETS[0].bands);
                    handleEqPreampCommit(0);
                  }}
                >
                  <RotateCcw className="h-3.5 w-3.5" />
                  {t.eqReset}
                </Button>
                <Switch
                  aria-label={t.equalizer}
                  checked={draftEqEnabled}
                  onCheckedChange={handleEqToggle}
                />
              </div>
            </div>

            {autoEqNotice && (
              <p
                className={cn(
                  "text-xs",
                  autoEqNotice.kind === "err"
                    ? "text-amber-600 dark:text-amber-300"
                    : "text-emerald-600 dark:text-emerald-300",
                )}
              >
                {autoEqNotice.text}
              </p>
            )}

            <EqStudioCurve
              enabled={draftEqEnabled}
              bandsDb={draftEqBands}
              preampDb={draftPreampDb}
              onBandDrag={handleEqBandChange}
              onBandCommit={handleEqBandCommit}
            />

            <div className="flex flex-wrap gap-1.5" role="group" aria-label={t.equalizer}>
              {EQ_PRESETS.map((preset) => {
                const selected = detectedBuiltinPreset === preset.key;
                return (
                  <button
                    key={preset.key}
                    type="button"
                    aria-pressed={selected}
                    onClick={() => handleEqPresetOrReset(preset.bands)}
                    className={cn(
                      "rounded-full border px-3 py-1 text-xs font-medium transition-colors cursor-pointer",
                      selected
                        ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)]",
                    )}
                  >
                    {t[preset.labelKey]}
                  </button>
                );
              })}
              {customPresets.map((preset) => {
                const normalized = normalizeEqBands(preset.bands_db);
                const selected = activeCustomPreset?.name === preset.name;
                return (
                  <div
                    key={preset.name}
                    className={cn(
                      "inline-flex items-center rounded-full border text-xs font-medium transition-colors",
                      selected
                        ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--ink-primary)]",
                    )}
                  >
                    <button
                      type="button"
                      aria-pressed={selected}
                      onClick={() => handleEqPresetOrReset(normalized)}
                      className="rounded-l-full py-1 pl-3 pr-1.5 cursor-pointer focus-visible:outline-none"
                    >
                      {preset.name}
                    </button>
                    <button
                      type="button"
                      aria-label={`${t.eqDeleteCustomPreset} ${preset.name}`}
                      title={t.eqDeleteCustomPreset}
                      onClick={() =>
                        void dispatch({ type: "DeleteCustomEqPreset", name: preset.name })
                      }
                      className="rounded-r-full py-1 pl-0.5 pr-2 text-[var(--ink-muted)] hover:text-[var(--ink-primary)] cursor-pointer focus-visible:outline-none"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </div>
                );
              })}
            </div>

            <form
              onSubmit={(e) => {
                e.preventDefault();
                handleSaveCustomPreset();
              }}
              className="space-y-1.5"
            >
              <div className="flex flex-col @sm:flex-row items-stretch @sm:items-center gap-2">
                <Input
                  value={customPresetName}
                  onChange={(e) => setCustomPresetName(e.target.value)}
                  placeholder={t.eqSaveCustomPresetPlaceholder}
                  aria-label={t.eqSaveCustomPresetPlaceholder}
                  maxLength={MAX_CUSTOM_PRESET_NAME_LEN}
                  className="h-8 flex-1 text-xs"
                />
                <Button
                  type="submit"
                  size="sm"
                  variant="secondary"
                  disabled={!canSaveCustomPreset}
                  className="shrink-0"
                >
                  {t.eqSaveCustomPreset}
                </Button>
              </div>
              {isReservedPresetName && (
                <p
                  data-testid="reserved-preset-name-hint"
                  className="text-[11px] text-amber-600 dark:text-amber-300"
                >
                  {t.eqReservedPresetNameHint}
                </p>
              )}
            </form>

            <div
              className={cn(
                "rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 py-2.5 space-y-2.5 transition-opacity",
                !draftEqEnabled && "opacity-65",
              )}
            >
              <div className="flex items-center gap-3 border-b border-[var(--border-hairline)] pb-2">
                <span className="w-14 shrink-0 text-xs font-semibold text-[var(--ink-primary)] tabular-nums">
                  {t.eqPreamp}
                </span>
                <div className="flex-1">
                  <Slider
                    aria-label={t.eqPreamp}
                    value={[draftPreampDb]}
                    min={EQ_MIN_DB}
                    max={EQ_MAX_DB}
                    step={EQ_STEP_DB}
                    onValueChange={([val]) => handleEqPreampChange(val)}
                    onValueCommit={([val]) => handleEqPreampCommit(val)}
                  />
                </div>
                <span className="w-16 shrink-0 text-right text-xs font-semibold text-[var(--ink-primary)] tabular-nums">
                  {formatDb(draftPreampDb)}
                </span>
              </div>
              {EQ_BAND_LABELS.map((bandLabel, index) => {
                const db = draftEqBands[index] ?? 0;
                return (
                  <div key={bandLabel} className="flex items-center gap-3">
                    <span className="w-14 shrink-0 text-xs font-medium text-[var(--ink-secondary)] tabular-nums">
                      {bandLabel}
                    </span>
                    <div className="flex-1">
                      <Slider
                        aria-label={bandLabel}
                        value={[db]}
                        min={EQ_MIN_DB}
                        max={EQ_MAX_DB}
                        step={EQ_STEP_DB}
                        onValueChange={([val]) => handleEqBandChange(index, val)}
                        onValueCommit={([val]) => handleEqBandCommit(index, val)}
                      />
                    </div>
                    <span className="w-16 shrink-0 text-right text-xs font-medium text-[var(--ink-primary)] tabular-nums">
                      {formatDb(db)}
                    </span>
                  </div>
                );
              })}
            </div>

            <div className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 py-3 space-y-3">
              <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-3">
                <div className="min-w-0">
                  <div className="text-xs font-medium text-[var(--ink-primary)]">
                    {t.eqAutoPerDevice}
                  </div>
                  <div className="text-[11px] text-[var(--ink-secondary)] mt-0.5">
                    {t.eqAutoPerDeviceDesc}
                  </div>
                </div>
                <Switch
                  aria-label={t.eqAutoPerDevice}
                  checked={deviceAutoEqEnabled}
                  onCheckedChange={(enabled) =>
                    void dispatch({ type: "SetDeviceAutoEqEnabled", enabled })
                  }
                />
              </div>

              <div className="flex flex-col @sm:flex-row @sm:items-center justify-between gap-2">
                <div className="min-w-0 text-xs text-[var(--ink-secondary)]">
                  <span>{t.eqDeviceBindingLabel}: </span>
                  <span className="font-medium text-[var(--ink-primary)]">
                    {activeBindingDeviceLabel}
                  </span>
                </div>
                <Select
                  value={selectedDeviceEqValue}
                  onValueChange={(val) => {
                    const preset =
                      val === NO_DEVICE_EQ_VALUE
                        ? null
                        : val.startsWith(DEVICE_EQ_VALUE_PREFIX)
                          ? val.slice(DEVICE_EQ_VALUE_PREFIX.length)
                          : null;
                    void dispatch({
                      type: "SetDeviceEqProfile",
                      device: activeBindingDevice,
                      preset,
                    });
                  }}
                >
                  <SelectTrigger
                    aria-label={t.eqDeviceBindingLabel}
                    className="w-full @sm:w-56 h-8 text-xs"
                  >
                    <SelectValue />
                  </SelectTrigger>
                  <SelectContent>
                    <SelectItem value={NO_DEVICE_EQ_VALUE}>{t.eqDeviceNoPreset}</SelectItem>
                    {EQ_PRESETS.map((preset) => (
                      <SelectItem
                        key={preset.canonicalName}
                        value={`${DEVICE_EQ_VALUE_PREFIX}${preset.canonicalName}`}
                      >
                        {t[preset.labelKey]}
                      </SelectItem>
                    ))}
                    {customPresets.map((preset) => (
                      <SelectItem
                        key={preset.name}
                        value={`${DEVICE_EQ_VALUE_PREFIX}${preset.name}`}
                      >
                        {preset.name}
                      </SelectItem>
                    ))}
                    {boundPresetRaw &&
                      !matchedBuiltinForDevice &&
                      !matchedCustomForDevice && (
                        <SelectItem value={`${DEVICE_EQ_VALUE_PREFIX}${boundPresetRaw}`}>
                          {boundPresetRaw}
                        </SelectItem>
                      )}
                  </SelectContent>
                </Select>
              </div>

              {savedDeviceBindings.length > 0 && (
                <div className="space-y-1.5 pt-1" data-testid="saved-device-eq-bindings">
                  <div className="text-[11px] font-medium uppercase tracking-wider text-[var(--ink-muted)]">
                    {t.eqSavedDeviceBindings}
                  </div>
                  <div className="space-y-1">
                    {savedDeviceBindings.map(([deviceId, presetName]) => {
                      const deviceLabel = resolveDeviceDisplayName(
                        deviceId,
                        snapshot.audio_devices,
                        t,
                      );
                      const presetLabel = resolveEqPresetDisplayLabel(presetName, t);
                      return (
                        <div
                          key={deviceId}
                          className="flex items-center justify-between gap-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 py-1.5 text-xs"
                        >
                          <div className="min-w-0 truncate">
                            <span className="font-medium text-[var(--ink-primary)]">
                              {deviceLabel}
                            </span>
                            <span className="mx-1.5 text-[var(--ink-muted)]">→</span>
                            <span className="text-[var(--ink-secondary)]">{presetLabel}</span>
                          </div>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            aria-label={`${t.eqUnbindDevice} ${deviceLabel}`}
                            onClick={() =>
                              void dispatch({
                                type: "SetDeviceEqProfile",
                                device: deviceId,
                                preset: null,
                              })
                            }
                            className="h-6 px-2 text-xs shrink-0"
                          >
                            {t.eqUnbindDevice}
                          </Button>
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}
            </div>
          </div>

          <SettingRow
            label={t.personalOnlyMode}
            description={t.personalOnlySettingsDesc}
          >
            <Switch
              checked={snapshot.config.personal_only_mode}
              onCheckedChange={() => void dispatch({ type: "TogglePersonalOnlyMode" })}
            />
          </SettingRow>
        </section>

        {/* Accounts & Integrations */}
        <section className="rounded-[24px] border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-5 py-2.5">
          <h2 className="py-3 text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {t.accountsAndSync}
          </h2>
          {(() => {
            const activeProvider = snapshot.provider_state?.active_provider ?? "you_tube_music";
            const activeAccount = snapshot.provider_state?.accounts.find(
              (a) => a.provider === activeProvider,
            );
            const activeSignedIn = Boolean(
              activeAccount?.signed_in ||
                (activeProvider === "you_tube_music" && snapshot.signed_in_browser),
            );
            const activeProfile = activeSignedIn
              ? (snapshot.user_profile ?? activeAccount?.profile ?? null)
              : null;
            const activeAvatar = activeSignedIn
              ? snapshot.user_avatar_path || activeProfile?.avatar_url || null
              : null;
            const activeLabel = getCatalogProviderLabel(activeProvider);
            const sessionDesc = activeSignedIn
              ? activeProfile?.name?.trim()
                ? `${activeProfile.name.trim()} · ${activeLabel}`
                : activeProvider === "you_tube_music" && snapshot.signed_in_browser
                  ? `${t.signedInVia} ${snapshot.signed_in_browser}`
                  : `${t.connectedLabel} · ${activeLabel}`
              : t.notSignedIn;
            return (
              <SettingRow
                label={t.platformSessionLabel.replace("{platform}", activeLabel)}
                description={sessionDesc}
              >
                <div className="flex items-center gap-2.5">
                  {activeSignedIn && (
                    <div className="flex items-center gap-1.5">
                      {activeAvatar ? (
                        <ArtworkImage
                          src={activeAvatar}
                          alt={t.accountAvatar}
                          className="h-6 w-6"
                          rounded="rounded-full"
                        />
                      ) : (
                        <ProviderBrandIcon provider={activeProvider} size={16} />
                      )}
                    </div>
                  )}
                  {activeSignedIn ? (
                    <Button
                      size="sm"
                      variant="secondary"
                      onClick={() =>
                        void dispatch(
                          activeProvider === "you_tube_music"
                            ? { type: "SignOut" }
                            : { type: "SignOutProvider", provider: activeProvider },
                        )
                      }
                    >
                      {t.signOut}
                    </Button>
                  ) : (
                    <Button size="sm" variant="accent" onClick={() => setModal({ type: "login" })}>
                      {t.signIn}
                    </Button>
                  )}
                </div>
              </SettingRow>
            );
          })()}

          <SettingRow
            label={t.discordPresence}
            description={`${t.discordDesc} (${snapshot.discord_status})`}
          >
            <div className="flex flex-wrap items-center gap-2">
              <Badge>{snapshot.discord_status}</Badge>
              <Button
                size="sm"
                variant={snapshot.config.discord_rpc_enabled ? "secondary" : "accent"}
                onClick={() => void dispatch({ type: "ToggleDiscordRpc" })}
              >
                {snapshot.config.discord_rpc_enabled ? t.disconnectDiscord : t.connectDiscord}
              </Button>
            </div>
          </SettingRow>

          <SettingRow
            label={t.sonataConnect}
            description={
              snapshot.connect_running
                ? `${t.connectActiveOnPort} ${snapshot.connect_http_port ?? ""} • ${t.pinLabel}: ${snapshot.connect_pin ?? "------"}`
                : t.connectInactiveDesc
            }
          >
            <Switch
              checked={snapshot.connect_running}
              onCheckedChange={() => void dispatch({ type: "ToggleConnect" })}
            />
          </SettingRow>

          {snapshot.connect_error && (
            <div className="my-2 rounded-lg border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-300">
              {snapshot.connect_error}
            </div>
          )}

          {snapshot.connect_running && snapshot.connect_pending_pair && (
            <SettingRow
              label={t.pendingPairingRequest}
              description={`${snapshot.connect_pending_pair.device_name} ${t.connectPairRequestDesc}`}
            >
              <div className="flex items-center gap-2">
                <Button
                  size="sm"
                  variant="secondary"
                  onClick={() =>
                    void dispatch({
                      type: "RejectConnectPair",
                      request_id: snapshot.connect_pending_pair!.request_id,
                    })
                  }
                >
                  {t.reject}
                </Button>
                <Button
                  size="sm"
                  variant="accent"
                  onClick={() =>
                    void dispatch({
                      type: "ApproveConnectPair",
                      request_id: snapshot.connect_pending_pair!.request_id,
                    })
                  }
                >
                  {t.approve}
                </Button>
              </div>
            </SettingRow>
          )}

          {snapshot.connect_running && (
            <>
              <SettingRow label={t.connectDeviceName}>
                <div className="flex flex-wrap items-center gap-2">
                  <Input
                    value={connectName}
                    onChange={(e) => setConnectName(e.target.value)}
                    className="w-36 max-w-full h-8 text-xs"
                  />
                  <Button
                    size="sm"
                    variant="secondary"
                    onClick={() =>
                      void dispatch({ type: "SetConnectDeviceName", name: connectName })
                    }
                  >
                    {t.save}
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    onClick={() => void dispatch({ type: "RegenerateConnectPin" })}
                  >
                    {t.newPin}
                  </Button>
                </div>
              </SettingRow>

              <SettingRow
                label={t.connectPairedDevices}
                description={
                  snapshot.connect_paired_devices.length === 0
                    ? t.connectNoPairedDevices
                    : undefined
                }
              >
                {snapshot.connect_paired_devices.length > 0 && (
                  <div className="flex flex-col items-end gap-1.5">
                    {snapshot.connect_paired_devices.map((dev) => (
                      <div key={dev.device_id} className="flex items-center gap-2 text-xs">
                        <span className="text-[var(--ink-primary)]">{dev.device_name}</span>
                        <Button
                          size="sm"
                          variant="ghost"
                          onClick={() =>
                            void dispatch({
                              type: "UnpairConnectDevice",
                              device_id: dev.device_id,
                            })
                          }
                        >
                          {t.unpair}
                        </Button>
                      </div>
                    ))}
                  </div>
                )}
              </SettingRow>
            </>
          )}
        </section>

        {/* Storage & Updates */}
        <section className="rounded-[24px] border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] px-5 py-2.5">
          <h2 className="py-3 text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
            {t.libraryAndStorage} & {t.aboutAndUpdates}
          </h2>
          <SettingRow
            label={t.mediaCacheLimit}
            description={`${snapshot.config.cache_limit_gb} GB`}
          >
            <div className="flex items-center gap-1.5">
              <Button size="sm" variant="secondary" onClick={() => void dispatch({ type: "StepCacheLimit", up: false })}>
                -
              </Button>
              <Button size="sm" variant="secondary" onClick={() => void dispatch({ type: "StepCacheLimit", up: true })}>
                +
              </Button>
            </div>
          </SettingRow>

          <SettingRow
            label={t.autoDownloadLiked}
            description={t.autoDownloadLikedDesc}
          >
            <Switch
              aria-label={t.autoDownloadLiked}
              checked={snapshot.config.auto_download_liked}
              onCheckedChange={(checked) =>
                void dispatch({ type: "SetAutoDownloadLiked", enabled: checked })
              }
            />
          </SettingRow>

          {(snapshot.provider_state?.active_provider ?? "you_tube_music") === "you_tube_music" && (
            <SettingRow
              label={t.autoUpgradeDownloadsFlac}
              description={t.autoUpgradeDownloadsFlacDesc}
            >
              <div className="flex items-center gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="secondary"
                  disabled={snapshot.upgrading_downloads}
                  onClick={() => void dispatch({ type: "UpgradeLossyDownloads" })}
                >
                  <RefreshCw
                    className={cn(
                      "h-3.5 w-3.5",
                      snapshot.upgrading_downloads && "animate-spin",
                    )}
                  />
                  {snapshot.upgrading_downloads ? t.updatingDownloads : t.updateDownloadsNow}
                </Button>
                <Switch
                  aria-label={t.autoUpgradeDownloadsFlac}
                  checked={snapshot.config.auto_upgrade_downloads_to_flac ?? false}
                  onCheckedChange={(checked) =>
                    void dispatch({
                      type: "SetAutoUpgradeDownloadsToFlac",
                      enabled: checked,
                    })
                  }
                />
              </div>
            </SettingRow>
          )}

          <SettingRow
            label={t.smartSyncInterval}
            description={t.smartSyncIntervalDesc}
          >
            <Select
              value={String(snapshot.config.smart_sync_interval_hours ?? 6)}
              onValueChange={(val) =>
                void dispatch({
                  type: "SetSmartSyncIntervalHours",
                  hours: Number(val),
                })
              }
            >
              <SelectTrigger aria-label={t.smartSyncInterval} className="w-36">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {[1, 3, 6, 12, 24].map((h) => (
                  <SelectItem key={h} value={String(h)}>
                    {t.smartSyncEveryHours.replace("{hours}", String(h))}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </SettingRow>

          <SettingRow
            label={t.activeUserCounter}
            description={t.activeUserCounterDesc}
          >
            <Switch
              aria-label={t.activeUserCounter}
              checked={snapshot.config.active_user_counter_enabled ?? true}
              onCheckedChange={(checked) =>
                void dispatch({
                  type: "SetActiveUserCounterEnabled",
                  enabled: checked,
                })
              }
            />
          </SettingRow>

          <SettingRow
            label={t.checkUpdates}
            description={
              snapshot.update_info
                ? snapshot.update_info.update_available
                  ? `${t.updateAvailable} v${snapshot.update_info.latest_version}`
                  : `${t.upToDate} (v${snapshot.update_info.current_version})`
                : t.githubReleases
            }
          >
            <div className="flex items-center gap-2">
              {snapshot.update_info?.update_available && (
                <Badge>v{snapshot.update_info.latest_version}</Badge>
              )}
              <Button
                size="sm"
                variant="secondary"
                onClick={() => void dispatch({ type: "CheckForUpdates" })}
              >
                <RefreshCw className={cn("h-3.5 w-3.5", snapshot.checking_updates && "animate-spin")} />
                {t.checkUpdates}
              </Button>
              {snapshot.update_info?.update_available &&
                isSafeReleaseUrl(snapshot.update_info.release_url) && (
                <a
                  href={snapshot.update_info.release_url}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex h-8 items-center gap-1 rounded-lg border border-[var(--border-hairline)] px-2.5 text-xs hover:bg-[var(--bg-hover)]"
                >
                  <ExternalLink className="h-3.5 w-3.5" />
                  {t.releaseLink}
                </a>
              )}
            </div>
          </SettingRow>
        </section>

        <ExtensionsSettingsSection />
      </div>
    </div>
  );
}
