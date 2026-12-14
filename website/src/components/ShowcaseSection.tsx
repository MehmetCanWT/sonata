import { useState } from "react";
import { AnimatePresence, motion } from "motion/react";
import type { ShowcaseSlideId, SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface ShowcaseSectionProps {
  t: SiteStrings;
}

const SLIDE_IMAGES: Record<Exclude<ShowcaseSlideId, "desktop">, string> = {
  themes: "./media/three-themes.webp",
  dsp: "./media/audiophile-dsp.webp",
  mobile: "./media/mobile-experience.webp",
};

export function ShowcaseSection({ t }: ShowcaseSectionProps) {
  const [activeId, setActiveId] = useState<ShowcaseSlideId>("themes");
  const activeTab =
    t.showcase.tabs.find((tab) => tab.id === activeId) ?? t.showcase.tabs[0];

  return (
    <section id="showcase" className="border-t border-border py-18 lg:py-24">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-8 px-6">
        <div className="flex flex-col gap-6 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-xl flex-col gap-2.5">
            <h2 className="text-3xl font-bold tracking-[-0.03em] text-foreground sm:text-4xl">
              {t.showcase.heading}
            </h2>
            <p className="text-sm leading-relaxed text-muted-foreground sm:text-base">
              {t.showcase.lead}
            </p>
          </div>

          <div
            role="tablist"
            aria-label={t.showcase.heading}
            className="inline-flex w-fit flex-wrap items-center gap-1 rounded-full border border-border bg-secondary/70 p-1"
          >
            {t.showcase.tabs.map((tab) => {
              const selected = tab.id === activeTab.id;
              return (
                <button
                  key={tab.id}
                  type="button"
                  role="tab"
                  aria-selected={selected}
                  onClick={() => setActiveId(tab.id)}
                  className={cn(
                    "rounded-full px-4 py-2 text-xs font-medium transition-colors sm:text-sm",
                    selected
                      ? "bg-primary text-primary-foreground"
                      : "text-muted-foreground hover:text-foreground",
                  )}
                >
                  {tab.label}
                </button>
              );
            })}
          </div>
        </div>

        <AnimatePresence mode="wait">
          <motion.div
            key={activeTab.id}
            initial={{ opacity: 0, y: 6 }}
            animate={{ opacity: 1, y: 0 }}
            exit={{ opacity: 0, y: -6 }}
            transition={{ duration: 0.22 }}
            className="flex flex-col gap-4"
          >
            {activeTab.id === "desktop" ? (
              <div className="grid gap-4 lg:grid-cols-2">
                <figure className="flex flex-col gap-2.5">
                  <div className="media-frame overflow-hidden rounded-[18px]">
                    <img
                      src="./media/hyprland-desktop-real.webp"
                      alt={t.showcase.desktopLeftLabel}
                      width={1920}
                      height={1080}
                      loading="lazy"
                      className="block aspect-video w-full object-cover"
                    />
                  </div>
                  <figcaption className="text-xs font-medium text-muted-foreground">
                    {t.showcase.desktopLeftLabel}
                  </figcaption>
                </figure>

                <figure className="flex flex-col gap-2.5">
                  <div className="media-frame overflow-hidden rounded-[18px]">
                    <img
                      src="./media/hyprland-tui-real.webp"
                      alt={t.showcase.desktopRightLabel}
                      width={1920}
                      height={1080}
                      loading="lazy"
                      className="block aspect-video w-full object-cover"
                    />
                  </div>
                  <figcaption className="text-xs font-medium text-muted-foreground">
                    {t.showcase.desktopRightLabel}
                  </figcaption>
                </figure>
              </div>
            ) : (
              <div className="media-frame overflow-hidden rounded-[22px]">
                <img
                  src={SLIDE_IMAGES[activeTab.id]}
                  alt={activeTab.alt}
                  width={1920}
                  height={1080}
                  loading="lazy"
                  className="block aspect-video w-full object-cover"
                />
              </div>
            )}

            <div className="flex flex-col justify-between gap-3 pt-1 sm:flex-row sm:items-center">
              <p className="max-w-2xl text-sm text-muted-foreground">
                {activeTab.caption}
              </p>
              <div className="flex flex-wrap items-center gap-2">
                {activeTab.tags.map((tag) => (
                  <span
                    key={tag}
                    className="rounded-full border border-border bg-card px-3 py-1 font-mono text-[11px] text-foreground/85"
                  >
                    {tag}
                  </span>
                ))}
              </div>
            </div>
          </motion.div>
        </AnimatePresence>
      </div>
    </section>
  );
}
