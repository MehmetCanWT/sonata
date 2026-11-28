import type { UiStrings } from "@/i18n/types";
import type { AudioOutputDeviceDto, NormalizationMode } from "@/types/sonata";

export const EQ_BAND_LABELS = ["60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz"] as const;
export const EQ_MIN_DB = -12;
export const EQ_MAX_DB = 12;
export const EQ_STEP_DB = 0.5;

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
  if (crossfadeSecs > 0) {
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
