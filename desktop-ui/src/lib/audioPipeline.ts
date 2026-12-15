import type { UiStrings } from "@/i18n/types";
import type {
  AudioDeviceKind,
  AudioOutputDeviceDto,
  AudioPipelineDto,
  BitPerfectState,
  NormalizationMode,
} from "@/types/sonata";

export const EQ_BAND_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000] as const;
export const EQ_BAND_LABELS = [
  "31 Hz",
  "62 Hz",
  "125 Hz",
  "250 Hz",
  "500 Hz",
  "1 kHz",
  "2 kHz",
  "4 kHz",
  "8 kHz",
  "16 kHz",
] as const;
const LEGACY_EQ_BAND_FREQS = [60, 230, 910, 3600, 14000] as const;
export const EQ_MIN_DB = -12;
export const EQ_MAX_DB = 12;
export const EQ_STEP_DB = 0.5;
const EQ_PEAKING_Q = 1.41;

export type EqPresetKey =
  | "flat"
  | "harman"
  | "bass_boost"
  | "deep_sub"
  | "vocal"
  | "acoustic"
  | "electronic"
  | "rock"
  | "classical"
  | "late_night"
  | "treble_sparkle"
  | "podcast";

export type EqPresetLabelKey =
  | "eqPresetFlat"
  | "eqPresetHarman"
  | "eqPresetBassBoost"
  | "eqPresetDeepSub"
  | "eqPresetVocal"
  | "eqPresetAcoustic"
  | "eqPresetElectronic"
  | "eqPresetRock"
  | "eqPresetClassical"
  | "eqPresetLateNight"
  | "eqPresetTrebleSparkle"
  | "eqPresetPodcast";

export const EQ_PRESETS: ReadonlyArray<{
  key: EqPresetKey;
  canonicalName: string;
  labelKey: EqPresetLabelKey;
  bands: readonly [
    number,
    number,
    number,
    number,
    number,
    number,
    number,
    number,
    number,
    number,
  ];
}> = [
  {
    key: "flat",
    canonicalName: "Flat",
    labelKey: "eqPresetFlat",
    bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  },
  {
    key: "harman",
    canonicalName: "Harman",
    labelKey: "eqPresetHarman",
    bands: [3.5, 4.0, 2.0, 0, -0.5, 0, 1.5, 2.5, 1.5, 0.5],
  },
  {
    key: "bass_boost",
    canonicalName: "Bass Boost",
    labelKey: "eqPresetBassBoost",
    bands: [5.0, 4.5, 3.0, 1.5, 0, 0, 0.5, 0.5, 1.0, 1.0],
  },
  {
    key: "deep_sub",
    canonicalName: "Deep Sub",
    labelKey: "eqPresetDeepSub",
    bands: [7.5, 6.0, 2.5, 0, -0.5, 0, 0.5, 1.0, 0.5, 0],
  },
  {
    key: "vocal",
    canonicalName: "Vocal",
    labelKey: "eqPresetVocal",
    bands: [-2.0, -1.5, -0.5, 0.5, 2.0, 3.5, 4.0, 3.0, 1.0, 0.5],
  },
  {
    key: "acoustic",
    canonicalName: "Acoustic",
    labelKey: "eqPresetAcoustic",
    bands: [2.0, 2.0, 1.5, 1.0, 1.0, 1.5, 2.0, 2.0, 2.5, 2.0],
  },
  {
    key: "electronic",
    canonicalName: "Electronic",
    labelKey: "eqPresetElectronic",
    bands: [4.5, 4.0, 2.0, 0.5, -0.5, -0.5, 1.0, 2.5, 3.5, 3.5],
  },
  {
    key: "rock",
    canonicalName: "Rock",
    labelKey: "eqPresetRock",
    bands: [4.0, 3.5, 2.0, 0.5, -1.0, 0, 1.5, 3.0, 3.5, 3.0],
  },
  {
    key: "classical",
    canonicalName: "Classical",
    labelKey: "eqPresetClassical",
    bands: [1.5, 1.5, 0.5, 0, 0, 0.5, 1.0, 2.0, 2.5, 3.0],
  },
  {
    key: "late_night",
    canonicalName: "Late Night",
    labelKey: "eqPresetLateNight",
    bands: [3.0, 2.5, 1.5, 0.5, 0, 0, -0.5, -1.5, -2.5, -3.0],
  },
  {
    key: "treble_sparkle",
    canonicalName: "Treble Sparkle",
    labelKey: "eqPresetTrebleSparkle",
    bands: [0, 0, 0, 0, 0, 0.5, 1.5, 3.0, 4.5, 5.0],
  },
  {
    key: "podcast",
    canonicalName: "Podcast",
    labelKey: "eqPresetPodcast",
    bands: [-4.0, -3.0, -1.0, 0.5, 2.5, 4.0, 4.0, 2.5, 1.0, -1.0],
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

export function clampEqDb(raw: number): number {
  if (!Number.isFinite(raw)) return 0;
  return Math.max(EQ_MIN_DB, Math.min(EQ_MAX_DB, raw));
}

export function normalizeEqBands(bands?: readonly number[] | null): number[] {
  if (bands && bands.length === 5) {
    const legacy = bands.map((v) => clampEqDb(v));
    return EQ_BAND_FREQS.map((freq) => {
      const logF = Math.log(freq);
      let val: number;
      if (logF <= Math.log(LEGACY_EQ_BAND_FREQS[0])) {
        val = legacy[0];
      } else if (logF >= Math.log(LEGACY_EQ_BAND_FREQS[4])) {
        val = legacy[4];
      } else {
        let seg = 0;
        for (let i = 0; i < 4; i++) {
          if (
            logF >= Math.log(LEGACY_EQ_BAND_FREQS[i]) &&
            logF <= Math.log(LEGACY_EQ_BAND_FREQS[i + 1])
          ) {
            seg = i;
            break;
          }
        }
        const l0 = Math.log(LEGACY_EQ_BAND_FREQS[seg]);
        const l1 = Math.log(LEGACY_EQ_BAND_FREQS[seg + 1]);
        const t = Math.max(0, Math.min(1, (logF - l0) / (l1 - l0)));
        val = legacy[seg] + (legacy[seg + 1] - legacy[seg]) * t;
      }
      return clampEqDb(Math.round(val * 2) / 2);
    });
  }
  return EQ_BAND_LABELS.map((_, idx) => clampEqDb(bands?.[idx] ?? 0));
}

interface BiquadFilterSpec {
  type: "PK" | "LS" | "HS" | "LP" | "HP";
  fc: number;
  gainDb: number;
  q: number;
}

function evalBiquadMagnitudeDb(
  filter: BiquadFilterSpec,
  freqHz: number,
  sampleRateHz = 48000,
): number {
  if (filter.type !== "LP" && filter.type !== "HP" && Math.abs(filter.gainDb) < 0.01) {
    return 0;
  }
  const nyquistSafeFc = Math.max(10, Math.min(sampleRateHz * 0.49, filter.fc));
  const w0 = (2 * Math.PI * nyquistSafeFc) / sampleRateHz;
  const cosW0 = Math.cos(w0);
  const sinW0 = Math.sin(w0);
  const q = Math.max(0.1, filter.q);
  const aGain = Math.pow(10, filter.gainDb / 40);
  const alpha = sinW0 / (2 * q);

  let b0 = 1;
  let b1 = 0;
  let b2 = 0;
  let a0 = 1;
  let a1 = 0;
  let a2 = 0;

  switch (filter.type) {
    case "PK": {
      b0 = 1 + alpha * aGain;
      b1 = -2 * cosW0;
      b2 = 1 - alpha * aGain;
      a0 = 1 + alpha / aGain;
      a1 = -2 * cosW0;
      a2 = 1 - alpha / aGain;
      break;
    }
    case "LS": {
      const twoSqrtAAlpha = 2 * Math.sqrt(aGain) * alpha;
      b0 = aGain * (aGain + 1 - (aGain - 1) * cosW0 + twoSqrtAAlpha);
      b1 = 2 * aGain * (aGain - 1 - (aGain + 1) * cosW0);
      b2 = aGain * (aGain + 1 - (aGain - 1) * cosW0 - twoSqrtAAlpha);
      a0 = aGain + 1 + (aGain - 1) * cosW0 + twoSqrtAAlpha;
      a1 = -2 * (aGain - 1 + (aGain + 1) * cosW0);
      a2 = aGain + 1 + (aGain - 1) * cosW0 - twoSqrtAAlpha;
      break;
    }
    case "HS": {
      const twoSqrtAAlpha = 2 * Math.sqrt(aGain) * alpha;
      b0 = aGain * (aGain + 1 + (aGain - 1) * cosW0 + twoSqrtAAlpha);
      b1 = -2 * aGain * (aGain - 1 + (aGain + 1) * cosW0);
      b2 = aGain * (aGain + 1 + (aGain - 1) * cosW0 - twoSqrtAAlpha);
      a0 = aGain + 1 - (aGain - 1) * cosW0 + twoSqrtAAlpha;
      a1 = 2 * (aGain - 1 - (aGain + 1) * cosW0);
      a2 = aGain + 1 - (aGain - 1) * cosW0 - twoSqrtAAlpha;
      break;
    }
    case "LP": {
      b0 = (1 - cosW0) / 2;
      b1 = 1 - cosW0;
      b2 = (1 - cosW0) / 2;
      a0 = 1 + alpha;
      a1 = -2 * cosW0;
      a2 = 1 - alpha;
      break;
    }
    case "HP": {
      b0 = (1 + cosW0) / 2;
      b1 = -(1 + cosW0);
      b2 = (1 + cosW0) / 2;
      a0 = 1 + alpha;
      a1 = -2 * cosW0;
      a2 = 1 - alpha;
      break;
    }
  }

  const w = (2 * Math.PI * freqHz) / sampleRateHz;
  const cosW = Math.cos(w);
  const sinW = Math.sin(w);
  const cos2W = Math.cos(2 * w);
  const sin2W = Math.sin(2 * w);

  const numRe = b0 + b1 * cosW + b2 * cos2W;
  const numIm = -b1 * sinW - b2 * sin2W;
  const denRe = a0 + a1 * cosW + a2 * cos2W;
  const denIm = -a1 * sinW - a2 * sin2W;

  const numMag2 = numRe * numRe + numIm * numIm;
  const denMag2 = Math.max(1e-24, denRe * denRe + denIm * denIm);
  return 10 * Math.log10(Math.max(1e-12, numMag2 / denMag2));
}

export function evaluateEqCurveDb(
  bandsDb: readonly number[],
  preampDb: number,
  freqsHz: readonly number[],
): number[] {
  const sanitized = normalizeEqBands(bandsDb);
  const cleanPreamp = Number.isFinite(preampDb) ? clampEqDb(preampDb) : 0;
  return freqsHz.map((freq) => {
    let total = cleanPreamp;
    for (let i = 0; i < EQ_BAND_FREQS.length; i++) {
      total += evalBiquadMagnitudeDb(
        { type: "PK", fc: EQ_BAND_FREQS[i], gainDb: sanitized[i], q: EQ_PEAKING_Q },
        freq,
      );
    }
    return total;
  });
}

export interface ParsedAutoEqResult {
  preampDb: number | null;
  bandsDb: number[];
}

export function parseAutoEqText(text: string): ParsedAutoEqResult | null {
  let preampDb: number | null = null;
  const filters: BiquadFilterSpec[] = [];
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const preampMatch = /^Preamp:\s*([+-]?\d+(?:\.\d+)?)\s*dB/i.exec(line);
    if (preampMatch) {
      const parsed = Number.parseFloat(preampMatch[1]);
      if (Number.isFinite(parsed)) preampDb = clampEqDb(parsed);
      continue;
    }
    const filterMatch =
      /^Filter\s+\d+\s*:\s*(ON|OFF)\s+(PK|LSC|LS|HSC|HS|LPQ|LP|HPQ|HP)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:\.\d+)?))?/i.exec(
        line,
      );
    if (filterMatch && filterMatch[1].toUpperCase() === "ON") {
      const rawType = filterMatch[2].toUpperCase();
      const type: BiquadFilterSpec["type"] =
        rawType === "LSC" || rawType === "LS"
          ? "LS"
          : rawType === "HSC" || rawType === "HS"
            ? "HS"
            : rawType === "LPQ" || rawType === "LP"
              ? "LP"
              : rawType === "HPQ" || rawType === "HP"
                ? "HP"
                : "PK";
      const fc = Number.parseFloat(filterMatch[3]);
      const gainDb = filterMatch[4] ? Number.parseFloat(filterMatch[4]) : 0;
      const q = filterMatch[5] ? Number.parseFloat(filterMatch[5]) : EQ_PEAKING_Q;
      if (Number.isFinite(fc) && fc > 0 && Number.isFinite(gainDb) && Number.isFinite(q) && q > 0) {
        filters.push({ type, fc, gainDb, q });
      }
    }
  }
  if (filters.length === 0 && preampDb === null) {
    return null;
  }
  const bandsDb = EQ_BAND_FREQS.map((freq) => {
    const sum = filters.reduce((acc, f) => acc + evalBiquadMagnitudeDb(f, freq), 0);
    return clampEqDb(Math.round(sum * 2) / 2);
  });
  return { preampDb, bandsDb };
}

function areEqBandsFlat(bands: readonly number[]): boolean {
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
  eqPreampDb = 0,
): string[] {
  const stages: string[] = [];
  if (eqEnabled && (!areEqBandsFlat(eqBandsDb) || Math.abs(eqPreampDb) >= 0.05)) {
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

function formatSampleRateKhz(hz?: number | null): string | null {
  const num = formatSampleRateNumber(hz);
  return num ? `${num} kHz` : null;
}

function formatChannelLayout(channels: number | null | undefined, t: UiStrings): string | null {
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

  const pushDevice = (
    name: string,
    description: string,
    extra?: Pick<AudioOutputDeviceDto, "kind" | "backend" | "supports_exclusive">,
  ) => {
    const trimmed = name.trim();
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    outputDevices.push({
      name: trimmed,
      description: description.trim() || trimmed,
      ...extra,
    });
  };

  pushDevice("auto", t.audioOutputAuto, {
    kind: "system_default",
    backend: "auto",
    supports_exclusive: false,
  });
  for (const dev of audioDevices) {
    if (dev.name === "auto") continue;
    pushDevice(dev.name, dev.description || dev.name, {
      kind: dev.kind,
      backend: dev.backend,
      supports_exclusive: dev.supports_exclusive,
    });
  }
  if (configuredDevice !== "auto" && !seen.has(configuredDevice)) {
    pushDevice(configuredDevice, configuredDevice);
  }
  return outputDevices;
}

export function resolveBitPerfectState(
  pipeline: AudioPipelineDto,
  bitTransparentDsp: boolean,
): BitPerfectState {
  if (pipeline.bit_perfect_state) {
    return pipeline.bit_perfect_state;
  }
  if (pipeline.audio_exclusive) {
    if (!pipeline.exclusive_supported) return "unsupported_by_device_or_os";
    if (!bitTransparentDsp) return "bypassed_by_dsp";
    if (pipeline.resampled) return "resampled";
    return "active";
  }
  if (pipeline.resampled) return "resampled";
  if (!bitTransparentDsp) return "bypassed_by_dsp";
  if (
    pipeline.input_sample_rate_hz != null &&
    pipeline.output_sample_rate_hz != null &&
    pipeline.input_sample_rate_hz === pipeline.output_sample_rate_hz
  ) {
    return "rate_matched_shared";
  }
  return "disabled";
}

export function formatBitPerfectStateLabel(state: BitPerfectState, t: UiStrings): string {
  switch (state) {
    case "active":
      return t.bitPerfectActive;
    case "rate_matched_shared":
      return t.bitPerfectRateMatched;
    case "resampled":
      return t.pipelineResampled;
    case "bypassed_by_dsp":
      return t.dspActiveBadge;
    case "unsupported_by_device_or_os":
      return t.bitPerfectUnsupported;
    default:
      return t.bitPerfectDisabled;
  }
}

export function formatDeviceKindLabel(kind: AudioDeviceKind | undefined, t: UiStrings): string | null {
  switch (kind) {
    case "usb_dac":
      return t.deviceKindUsbDac;
    case "digital_out":
      return t.deviceKindDigital;
    case "wired":
      return t.deviceKindWired;
    case "bluetooth":
      return t.deviceKindBluetooth;
    case "speaker":
      return t.deviceKindSpeaker;
    default:
      return null;
  }
}
