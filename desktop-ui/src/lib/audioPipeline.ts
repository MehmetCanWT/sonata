import type { UiStrings } from "@/i18n/types";
import type { AudioOutputDeviceDto, NormalizationMode } from "@/types/sonata";

export const EQ_BAND_LABELS = ["60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz"] as const;
export const EQ_MIN_DB = -12;
export const EQ_MAX_DB = 12;
export const EQ_STEP_DB = 0.5;

export type EqPresetKey =
  | "flat"
  | "bass_boost"
  | "vocal"
  | "acoustic"
  | "electronic"
  | "late_night";

export const EQ_PRESETS: ReadonlyArray<{
  key: EqPresetKey;
  canonicalName: string;
  labelKey:
    | "eqPresetFlat"
    | "eqPresetBassBoost"
    | "eqPresetVocal"
    | "eqPresetAcoustic"
    | "eqPresetElectronic"
    | "eqPresetLateNight";
  bands: readonly [number, number, number, number, number];
}> = [
  { key: "flat", canonicalName: "Flat", labelKey: "eqPresetFlat", bands: [0, 0, 0, 0, 0] },
  {
    key: "bass_boost",
    canonicalName: "Bass Boost",
    labelKey: "eqPresetBassBoost",
    bands: [4.5, 2.5, 0, 0.5, 1.0],
  },
  {
    key: "vocal",
    canonicalName: "Vocal",
    labelKey: "eqPresetVocal",
    bands: [-1.5, 1.0, 3.5, 2.5, 0.5],
  },
  {
    key: "acoustic",
    canonicalName: "Acoustic",
    labelKey: "eqPresetAcoustic",
    bands: [2.0, 1.0, 1.5, 2.0, 2.5],
  },
  {
    key: "electronic",
    canonicalName: "Electronic",
    labelKey: "eqPresetElectronic",
    bands: [4.0, 2.0, -0.5, 2.0, 3.5],
  },
  {
    key: "late_night",
    canonicalName: "Late Night",
    labelKey: "eqPresetLateNight",
    bands: [2.5, 1.0, 0, -1.0, -2.5],
  },
];

export const NORMALIZATION_MODES: ReadonlyArray<{
  mode: NormalizationMode;
  labelKey:
    | "normModeOff"
    | "normModeReplayGainTrack"
    | "normModeReplayGainAlbum"
    | "normModeDynamic";
}> = [
  { mode: "off", labelKey: "normModeOff" },
  { mode: "replaygain_track", labelKey: "normModeReplayGainTrack" },
  { mode: "replaygain_album", labelKey: "normModeReplayGainAlbum" },
  { mode: "dynamic", labelKey: "normModeDynamic" },
];

export function bandsMatch(a: readonly number[], b: readonly number[]): boolean {
  return EQ_BAND_LABELS.every((_, idx) => Math.abs((a[idx] ?? 0) - (b[idx] ?? 0)) < 0.05);
}

export function detectEqPreset(bands: readonly number[]): EqPresetKey | "custom" {
  const match = EQ_PRESETS.find((preset) => bandsMatch(bands, preset.bands));
  return match ? match.key : "custom";
}

export function resolveEqPresetDisplayLabel(presetName: string, t: UiStrings): string {
  const normalized = presetName.trim().toLowerCase();
  const builtin = EQ_PRESETS.find((p) => p.canonicalName.toLowerCase() === normalized);
  return builtin ? t[builtin.labelKey] : presetName;
}

export function normalizeEqBands(bands?: readonly number[] | null): number[] {
  return EQ_BAND_LABELS.map((_, idx) => {
    const raw = bands?.[idx] ?? 0;
    if (!Number.isFinite(raw)) return 0;
    return Math.max(EQ_MIN_DB, Math.min(EQ_MAX_DB, raw));
  });
}

export function areEqBandsFlat(bands: readonly number[]): boolean {
  return bands.every((db) => Math.abs(db) < 0.05);
}

export function getActiveDspStages(
  t: UiStrings,
  eqEnabled: boolean,
  eqBandsDb: readonly number[],
  normalizationMode: NormalizationMode,
  skipSilence: boolean,
  videoMode: boolean,
  crossfadeSecs: number,
  playbackSpeed: number,
  audioExclusive = false,
): string[] {
  const stages: string[] = [];
  if (eqEnabled && !areEqBandsFlat(eqBandsDb)) {
    stages.push(t.dspStageEq);
  }
  if (normalizationMode === "replaygain_track" || normalizationMode === "replaygain_album") {
    stages.push(t.dspStageReplayGain);
  } else if (normalizationMode === "dynamic") {
    stages.push(t.dspStageDynamic);
  }
  if (skipSilence && !videoMode) {
    stages.push(t.dspStageSkipSilence);
  }
  if (crossfadeSecs > 0 && !videoMode && !audioExclusive) {
    stages.push(t.dspStageCrossfade);
  }
  if (Math.abs(playbackSpeed - 1.0) >= 0.01) {
    stages.push(t.dspStageSpeed);
  }
  return stages;
}

export function formatSampleRateNumber(hz?: number | null): string | null {
  if (hz == null || !Number.isFinite(hz) || hz <= 0) return null;
  return Number((hz / 1000).toFixed(2)).toString();
}

export function formatSampleRateKhz(hz?: number | null): string | null {
  const num = formatSampleRateNumber(hz);
  return num ? `${num} kHz` : null;
}

export function formatChannelLayout(channels: number | null | undefined, t: UiStrings): string | null {
  if (channels == null || !Number.isFinite(channels) || channels <= 0) return null;
  switch (channels) {
    case 1:
      return t.channelMono;
    case 2:
      return t.channelStereo;
    case 6:
      return t.channel51;
    case 8:
      return t.channel71;
    default:
      return `${channels} ${t.channelSuffix}`;
  }
}

export function formatAudioFormatSummary(
  sampleRateHz: number | null | undefined,
  bitDepth: number | null | undefined,
  channels: number | null | undefined,
  t: UiStrings,
): string {
  const parts: string[] = [];
  const rate = formatSampleRateKhz(sampleRateHz);
  if (rate) parts.push(rate);
  if (bitDepth != null && Number.isFinite(bitDepth) && bitDepth > 0) {
    parts.push(`${bitDepth}-bit`);
  }
  const ch = formatChannelLayout(channels, t);
  if (ch) parts.push(ch);
  return parts.length > 0 ? parts.join(" · ") : t.pipelineUnknown;
}

export function resolveDeviceDisplayName(
  deviceName: string,
  devices: readonly AudioOutputDeviceDto[],
  t: UiStrings,
): string {
  const normalized = deviceName.trim();
  if (!normalized || normalized === "auto") {
    return t.audioOutputAuto;
  }
  const found = devices.find((d) => d.name === normalized);
  return found?.description?.trim() || normalized;
}

export function buildOutputDevices(
  configuredAudioDevice: string | null | undefined,
  audioDevices: readonly AudioOutputDeviceDto[],
  t: UiStrings,
): AudioOutputDeviceDto[] {
  const configuredDevice = (configuredAudioDevice || "auto").trim() || "auto";
  const outputDevices: AudioOutputDeviceDto[] = [];
  const seen = new Set<string>();

  const pushDevice = (name: string, description: string) => {
    const trimmed = name.trim();
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    outputDevices.push({ name: trimmed, description: description.trim() || trimmed });
  };

  pushDevice("auto", t.audioOutputAuto);
  for (const dev of audioDevices) {
    if (dev.name === "auto") continue;
    pushDevice(dev.name, dev.description || dev.name);
  }
  if (configuredDevice !== "auto" && !seen.has(configuredDevice)) {
    pushDevice(configuredDevice, configuredDevice);
  }
  return outputDevices;
}
