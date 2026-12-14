import { Terminal } from "lucide-react";
import { motion } from "motion/react";
import {
  AndroidIcon,
  IconSquircle,
  KotlinIcon,
  RustIcon,
  TauriIcon,
} from "@/components/BrandIcons";
import type { SiteStrings } from "@/i18n";

interface EngineSectionProps {
  t: SiteStrings;
}

export function EngineSection({ t }: EngineSectionProps) {
  const nodes = t.engine.diagramNodes;

  return (
    <section id="engine" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-12 px-6">
        <div className="flex max-w-2xl flex-col gap-3">
          <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
            {t.engine.heading}
          </h2>
          <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
            {t.engine.lead}
          </p>
        </div>

        <div className="grid items-start gap-6 lg:grid-cols-12">
          <div className="bento-card flex min-w-0 flex-col gap-5 rounded-[24px] p-6 lg:col-span-5">
            <div className="flex items-start justify-between gap-3">
              <div className="flex flex-col gap-1">
                <h3 className="text-lg font-semibold text-foreground">
                  {t.engine.diagramTitle}
                </h3>
                <p className="text-xs text-muted-foreground">{t.engine.diagramSubtitle}</p>
              </div>
              <IconSquircle className="size-10 rounded-xl border-[#F74C00]/30 bg-[#F74C00]/10">
                <RustIcon size={18} />
              </IconSquircle>
            </div>

            <div className="hardware-panel overflow-hidden rounded-2xl p-4 text-[#f5f5f7]">
              <svg
                viewBox="0 0 420 272"
                className="h-auto w-full"
                role="img"
                aria-label={t.engine.diagramTitle}
              >
                <line
                  x1="100"
                  y1="56"
                  x2="132"
                  y2="104"
                  stroke="rgba(255,255,255,0.28)"
                  strokeWidth="1.5"
                />
                <line
                  x1="312"
                  y1="56"
                  x2="280"
                  y2="104"
                  stroke="rgba(255,255,255,0.28)"
                  strokeWidth="1.5"
                />
                <motion.line
                  x1="132"
                  y1="150"
                  x2="178"
                  y2="202"
                  stroke="#8c95ff"
                  strokeWidth="1.75"
                  strokeDasharray="4 4"
                  animate={{ strokeDashoffset: [0, -16] }}
                  transition={{ duration: 1.8, repeat: Infinity, ease: "linear" }}
                />
                <motion.line
                  x1="280"
                  y1="150"
                  x2="242"
                  y2="202"
                  stroke="#34d399"
                  strokeWidth="1.75"
                  strokeDasharray="4 4"
                  animate={{ strokeDashoffset: [0, -16] }}
                  transition={{ duration: 1.8, repeat: Infinity, ease: "linear" }}
                />

                <rect
                  x="14"
                  y="14"
                  width="176"
                  height="42"
                  rx="10"
                  fill="#141418"
                  stroke="rgba(255,255,255,0.16)"
                />
                <text
                  x="102"
                  y="39"
                  textAnchor="middle"
                  fill="#f5f5f7"
                  fontSize="11.5"
                  fontWeight="500"
                >
                  {t.engine.diagramSvg.desktopTui}
                </text>

                <rect
                  x="220"
                  y="14"
                  width="186"
                  height="42"
                  rx="10"
                  fill="#141418"
                  stroke="rgba(255,255,255,0.16)"
                />
                <text
                  x="313"
                  y="39"
                  textAnchor="middle"
                  fill="#f5f5f7"
                  fontSize="11.5"
                  fontWeight="500"
                >
                  {t.engine.diagramSvg.androidApp}
                </text>

                <rect
                  x="36"
                  y="104"
                  width="170"
                  height="46"
                  rx="10"
                  fill="#0c0c0f"
                  stroke="rgba(140,149,255,0.45)"
                />
                <text
                  x="121"
                  y="131"
                  textAnchor="middle"
                  fill="#f5f5f7"
                  fontSize="11.5"
                  fontWeight="500"
                >
                  {t.engine.diagramSvg.runtime}
                </text>

                <rect
                  x="224"
                  y="104"
                  width="168"
                  height="46"
                  rx="10"
                  fill="#0c0c0f"
                  stroke="rgba(52,211,153,0.45)"
                />
                <text
                  x="308"
                  y="131"
                  textAnchor="middle"
                  fill="#f5f5f7"
                  fontSize="11.5"
                  fontWeight="500"
                >
                  {t.engine.diagramSvg.androidFfi}
                </text>

                <rect
                  x="36"
                  y="202"
                  width="348"
                  height="56"
                  rx="12"
                  fill="#141418"
                  stroke="rgba(255,255,255,0.32)"
                  strokeWidth="1.5"
                />
                <text
                  x="210"
                  y="226"
                  textAnchor="middle"
                  fill="#ffffff"
                  fontSize="13"
                  fontWeight="600"
                >
                  {t.engine.diagramSvg.core}
                </text>
                <text
                  x="210"
                  y="243"
                  textAnchor="middle"
                  fill="#8e8e93"
                  fontSize="10"
                >
                  {t.engine.coreStackSummary}
                </text>
              </svg>
            </div>

            <ul className="flex flex-col gap-2.5 text-xs text-muted-foreground">
              <li className="flex items-center gap-2.5 border-b border-border pb-2.5 font-mono text-foreground">
                <RustIcon size={14} />
                <span>{nodes.core}</span>
              </li>
              <li className="flex items-center gap-2.5 border-b border-border pb-2.5 font-mono text-foreground">
                <TauriIcon size={14} />
                <span>{nodes.runtime}</span>
              </li>
              <li className="flex items-center gap-2.5 border-b border-border pb-2.5 font-mono text-foreground">
                <KotlinIcon size={14} />
                <span>{nodes.androidFfi}</span>
              </li>
              <li className="flex items-center gap-2.5 font-mono text-foreground">
                <AndroidIcon size={14} />
                <Terminal className="size-3.5 text-emerald-400 shrink-0" />
                <span>
                  {nodes.desktop} · {nodes.tui}
                </span>
              </li>
            </ul>
          </div>

          <div className="flex min-w-0 flex-col gap-5 lg:col-span-7">
            {t.engine.blocks.map((block) => (
              <div
                key={block.title}
                className="bento-card flex flex-col gap-4 rounded-[24px] p-6"
              >
                <div className="flex flex-col gap-1">
                  <h3 className="text-lg font-semibold text-foreground">{block.title}</h3>
                  <p className="text-xs text-muted-foreground">{block.subtitle}</p>
                </div>
                <div className="grid gap-3.5 sm:grid-cols-2">
                  {block.items.map((item) => (
                    <div
                      key={item.label}
                      className="flex flex-col gap-1.5 rounded-2xl border border-border bg-secondary/40 p-4"
                    >
                      <span className="text-sm font-medium text-foreground">
                        {item.label}
                      </span>
                      <span className="text-xs leading-relaxed text-muted-foreground">
                        {item.detail}
                      </span>
                    </div>
                  ))}
                </div>
              </div>
            ))}
          </div>
        </div>
      </div>
    </section>
  );
}
