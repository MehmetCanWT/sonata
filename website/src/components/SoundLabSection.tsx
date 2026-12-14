import { useState } from "react";
import { motion } from "motion/react";
import { LosslessWaveIcon } from "@/components/BrandIcons";
import { Badge } from "@/components/ui/badge";
import type { EqPresetId, SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface SoundLabSectionProps {
  t: SiteStrings;
}

const BAND_FREQS = ["31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"];

function buildCurvePath(bands: number[]): string {
  const width = 560;
  const height = 140;
  const midY = 70;
  const scaleY = 8;
  const points = bands.map((db, i) => ({
    x: 16 + (i * (width - 32)) / (bands.length - 1),
    y: Math.max(14, Math.min(height - 14, midY - db * scaleY)),
  }));

  if (points.length === 0) return "";
  let d = `M ${points[0].x} ${points[0].y}`;
  for (let i = 0; i < points.length - 1; i++) {
    const p0 = points[i];
    const p1 = points[i + 1];
    const cx = (p0.x + p1.x) / 2;
    d += ` C ${cx} ${p0.y}, ${cx} ${p1.y}, ${p1.x} ${p1.y}`;
  }
  return d;
}

function buildAreaPath(bands: number[]): string {
  const line = buildCurvePath(bands);
  if (!line) return "";
  return `${line} L 544 132 L 16 132 Z`;
}

export function SoundLabSection({ t }: SoundLabSectionProps) {
  const [presetId, setPresetId] = useState<EqPresetId>("harman");
  const [crossfeedOn, setCrossfeedOn] = useState(true);
  const [loudnessOn, setLoudnessOn] = useState(true);

  const activePreset =
    t.soundLab.presets.find((p) => p.id === presetId) ?? t.soundLab.presets[0];
  const curvePath = buildCurvePath(activePreset.bands);
  const areaPath = buildAreaPath(activePreset.bands);

  return (
    <section
      id="sound"
      className="relative overflow-x-clip border-t border-border py-20 lg:py-28"
    >
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-12 px-6">
        <div className="grid items-center gap-8 lg:grid-cols-12">
          <div className="flex flex-col gap-4 lg:col-span-6">
            <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
              {t.soundLab.heading}
            </h2>
            <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
              {t.soundLab.lead}
            </p>
          </div>

          <div className="lg:col-span-6">
            <div className="overflow-hidden rounded-[24px] border border-border bg-[#050507] shadow-[0_24px_64px_-18px_rgba(0,0,0,0.28)] dark:border-white/[0.07] dark:shadow-2xl">
              <img
                src="./media/audio-prism.webp"
                alt={t.soundLab.imageAlt}
                width={1600}
                height={900}
                className="block aspect-video w-full object-cover"
              />
            </div>
          </div>
        </div>

        <div className="grid items-stretch gap-5 lg:grid-cols-12">
          {/* Machined 10-Band 64-Bit Studio EQ Hardware Module */}
          <div className="bento-card flex min-w-0 flex-col justify-between gap-5 rounded-[24px] p-6 sm:p-7 lg:col-span-7">
            <div className="flex flex-wrap items-start justify-between gap-2">
              <div className="flex flex-col gap-1">
                <h3 className="text-xl font-semibold tracking-tight text-foreground">
                  {t.soundLab.eqTitle}
                </h3>
                <p className="text-xs text-muted-foreground">{t.soundLab.eqSubtitle}</p>
              </div>
              <span className="inline-flex items-center gap-1.5 rounded-full border border-border bg-secondary/70 px-3 py-1 font-mono text-[11px] text-foreground">
                <LosslessWaveIcon size={15} />
                64-bit RBJ
              </span>
            </div>

            <div className="flex flex-wrap gap-1.5">
              {t.soundLab.presets.map((preset) => {
                const selected = preset.id === activePreset.id;
                return (
                  <button
                    key={preset.id}
                    type="button"
                    onClick={() => setPresetId(preset.id)}
                    className={cn(
                      "rounded-full border px-3.5 py-1.5 text-xs font-medium transition-colors",
                      selected
                        ? "border-foreground bg-primary text-primary-foreground"
                        : "border-border bg-secondary/50 text-muted-foreground hover:text-foreground",
                    )}
                  >
                    {preset.label}
                  </button>
                );
              })}
            </div>

            <div className="hardware-panel rounded-2xl p-4 sm:p-5 text-[#f5f5f7]">
              <div className="flex items-stretch gap-3">
                <div
                  aria-hidden="true"
                  className="relative flex w-10 shrink-0 flex-col justify-between py-3 text-right font-mono text-[10px] leading-none text-zinc-400 tabular-nums"
                >
                  <span>+6 dB</span>
                  <span>0 dB</span>
                  <span>-6 dB</span>
                </div>
                <svg
                  viewBox="0 0 560 140"
                  preserveAspectRatio="none"
                  className="h-32 w-full"
                  role="img"
                  aria-label={activePreset.label}
                >
                  <defs>
                    <linearGradient id="eqStroke" x1="0%" y1="0%" x2="100%" y2="0%">
                      <stop offset="0%" stopColor="#8c95ff" />
                      <stop offset="55%" stopColor="#ffffff" />
                      <stop offset="100%" stopColor="#e5484d" />
                    </linearGradient>
                    <linearGradient id="eqArea" x1="0%" y1="0%" x2="0%" y2="100%">
                      <stop offset="0%" stopColor="rgba(140,149,255,0.22)" />
                      <stop offset="100%" stopColor="rgba(140,149,255,0)" />
                    </linearGradient>
                  </defs>
                  <line x1="16" y1="22" x2="544" y2="22" vectorEffect="non-scaling-stroke" stroke="rgba(255,255,255,0.08)" />
                  <line x1="16" y1="70" x2="544" y2="70" vectorEffect="non-scaling-stroke" stroke="rgba(255,255,255,0.18)" strokeDasharray="3 4" />
                  <line x1="16" y1="118" x2="544" y2="118" vectorEffect="non-scaling-stroke" stroke="rgba(255,255,255,0.08)" />
                  <motion.path
                    d={areaPath}
                    fill="url(#eqArea)"
                    animate={{ d: areaPath }}
                    transition={{ type: "spring", stiffness: 200, damping: 24 }}
                  />
                  <motion.path
                    d={curvePath}
                    fill="none"
                    stroke="url(#eqStroke)"
                    strokeWidth="2.4"
                    vectorEffect="non-scaling-stroke"
                    strokeLinecap="round"
                    animate={{ d: curvePath }}
                    transition={{ type: "spring", stiffness: 200, damping: 24 }}
                  />
                </svg>
              </div>

              {/* Tactile Vertical Fader Tracks */}
              <div className="mt-2 grid grid-cols-10 gap-1.5 border-t border-white/10 pt-3">
                {activePreset.bands.map((db, idx) => {
                  const pct = Math.max(8, Math.min(96, Math.round(((db + 6) / 12) * 100)));
                  return (
                    <div key={BAND_FREQS[idx]} className="flex flex-col items-center gap-1.5">
                      <span className="font-mono text-[10px] text-zinc-400 tabular-nums">
                        {db > 0 ? `+${db.toFixed(1)}` : db.toFixed(1)}
                      </span>
                      <div className="relative flex h-14 w-2 items-end rounded-full bg-white/[0.08] p-[1px]">
                        <motion.div
                          className="relative w-full rounded-full bg-gradient-to-t from-[#6873f5] to-white"
                          animate={{ height: `${pct}%` }}
                          transition={{ type: "spring", stiffness: 230, damping: 25 }}
                        >
                          <span className="absolute -top-1 left-1/2 size-2.5 -translate-x-1/2 rounded-full bg-white shadow-[0_0_6px_rgba(255,255,255,0.8)]" />
                        </motion.div>
                      </div>
                      <span className="font-mono text-[10px] text-zinc-500">
                        {BAND_FREQS[idx]}
                      </span>
                    </div>
                  );
                })}
              </div>
            </div>

            <p className="text-xs leading-relaxed text-muted-foreground">
              {activePreset.note}
            </p>

            {/* Physical-Style Hardware Toggle Switches */}
            <div className="grid gap-3 sm:grid-cols-2">
              <button
                type="button"
                role="switch"
                aria-checked={crossfeedOn}
                onClick={() => setCrossfeedOn((v) => !v)}
                className="flex items-center justify-between gap-3 rounded-2xl border border-border bg-secondary/50 px-4 py-3 text-left transition-colors hover:border-border-strong"
              >
                <div className="flex flex-col gap-0.5">
                  <span className="text-xs font-semibold text-foreground">
                    {t.soundLab.crossfeedLabel}
                  </span>
                  <span className="text-[11px] text-muted-foreground">
                    {t.soundLab.crossfeedDetail}
                  </span>
                </div>
                <span
                  aria-hidden="true"
                  className={cn(
                    "relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors",
                    crossfeedOn
                      ? "border-emerald-400/50 bg-emerald-500/25"
                      : "border-border bg-background",
                  )}
                >
                  <span
                    className={cn(
                      "inline-block size-4 rounded-full bg-foreground transition-transform",
                      crossfeedOn ? "translate-x-5.5 bg-emerald-400" : "translate-x-1 bg-muted-foreground",
                    )}
                  />
                </span>
              </button>

              <button
                type="button"
                role="switch"
                aria-checked={loudnessOn}
                onClick={() => setLoudnessOn((v) => !v)}
                className="flex items-center justify-between gap-3 rounded-2xl border border-border bg-secondary/50 px-4 py-3 text-left transition-colors hover:border-border-strong"
              >
                <div className="flex flex-col gap-0.5">
                  <span className="text-xs font-semibold text-foreground">
                    {t.soundLab.loudnessLabel}
                  </span>
                  <span className="text-[11px] text-muted-foreground">
                    {t.soundLab.loudnessDetail}
                  </span>
                </div>
                <span
                  aria-hidden="true"
                  className={cn(
                    "relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors",
                    loudnessOn
                      ? "border-emerald-400/50 bg-emerald-500/25"
                      : "border-border bg-background",
                  )}
                >
                  <span
                    className={cn(
                      "inline-block size-4 rounded-full bg-foreground transition-transform",
                      loudnessOn ? "translate-x-5.5 bg-emerald-400" : "translate-x-1 bg-muted-foreground",
                    )}
                  />
                </span>
              </button>
            </div>
          </div>

          {/* 4-Stage Connected Signal Bus + Dual-Deck Automix */}
          <div className="flex min-w-0 flex-col gap-5 lg:col-span-5">
            <div className="bento-card flex flex-col gap-4 rounded-[24px] p-6">
              <div className="flex items-center justify-between gap-2">
                <div className="flex flex-col gap-0.5">
                  <h3 className="text-lg font-semibold tracking-tight text-foreground">
                    {t.soundLab.pipelineTitle}
                  </h3>
                  <p className="text-xs text-muted-foreground">
                    {t.soundLab.pipelineSubtitle}
                  </p>
                </div>
                <LosslessWaveIcon size={20} className="text-emerald-400" />
              </div>

              <div className="relative flex flex-col gap-2.5 pl-4">
                {/* Vertical optical signal spine */}
                <div
                  aria-hidden="true"
                  className="absolute top-3 bottom-3 left-1.5 w-px bg-gradient-to-b from-[#8c95ff] via-foreground/40 to-emerald-400"
                />
                {t.soundLab.pipelineStages.map((stage, sIdx) => (
                  <div
                    key={stage.step}
                    className="relative flex flex-col gap-0.5 rounded-xl border border-border bg-secondary/45 px-3.5 py-2.5"
                  >
                    <span
                      aria-hidden="true"
                      className={cn(
                        "absolute top-4 -left-[13px] size-2 rounded-full ring-2 ring-background",
                        sIdx === 3 ? "bg-emerald-400" : "bg-[#8c95ff]",
                      )}
                    />
                    <div className="flex flex-col gap-0.5 sm:flex-row sm:items-center sm:justify-between sm:gap-2">
                      <span className="font-mono text-[11px] text-muted-foreground">
                        {stage.step} · {stage.label}
                      </span>
                      <span className="font-mono text-xs font-semibold text-foreground">
                        {stage.value}
                      </span>
                    </div>
                    <span className="text-[11px] text-muted-foreground">{stage.detail}</span>
                  </div>
                ))}
              </div>
            </div>

            <div className="bento-card flex flex-1 flex-col justify-between gap-4 rounded-[24px] p-6">
              <div className="flex flex-wrap items-start justify-between gap-2">
                <div className="flex flex-col gap-0.5">
                  <h3 className="text-lg font-semibold tracking-tight text-foreground">
                    {t.soundLab.automixTitle}
                  </h3>
                  <p className="text-xs text-muted-foreground">
                    {t.soundLab.automixSubtitle}
                  </p>
                </div>
                <Badge variant="brand" className="font-mono text-[11px]">
                  {t.soundLab.automixBadge}
                </Badge>
              </div>

              <div className="hardware-panel flex flex-col gap-2.5 rounded-2xl p-4 text-xs text-white">
                <div className="flex items-center justify-between font-mono text-[11px]">
                  <span className="text-[#8c95ff]">{t.soundLab.automixDeckA}</span>
                  <span className="text-[#e5484d]">{t.soundLab.automixDeckB}</span>
                </div>
                <svg viewBox="0 0 360 48" className="h-12 w-full" aria-hidden="true">
                  <path
                    d="M0 38 C 60 38, 110 8, 170 22 C 210 32, 235 44, 270 44 L 0 44 Z"
                    fill="rgba(104,115,245,0.32)"
                    stroke="#8c95ff"
                    strokeWidth="1.5"
                  />
                  <path
                    d="M110 44 C 145 44, 175 28, 215 16 C 260 4, 310 22, 360 22 L 360 44 Z"
                    fill="rgba(229,72,77,0.30)"
                    stroke="#e5484d"
                    strokeWidth="1.5"
                  />
                </svg>
              </div>

              <p className="text-xs leading-relaxed text-muted-foreground">
                {t.soundLab.automixNote}
              </p>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
