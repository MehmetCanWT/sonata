import { useId, useRef, useState, type KeyboardEvent } from "react";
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
  const baseId = useId();
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const activeIndex = Math.max(
    0,
    t.showcase.tabs.findIndex((tab) => tab.id === activeId),
  );
  const activeTab = t.showcase.tabs[activeIndex] ?? t.showcase.tabs[0];

  const handleKeyDown = (event: KeyboardEvent<HTMLButtonElement>, idx: number) => {
    const count = t.showcase.tabs.length;
    let next = idx;
    if (event.key === "ArrowRight") next = (idx + 1) % count;
    else if (event.key === "ArrowLeft") next = (idx - 1 + count) % count;
    else if (event.key === "Home") next = 0;
    else if (event.key === "End") next = count - 1;
    else return;

    event.preventDefault();
    const target = t.showcase.tabs[next];
    if (target) {
      setActiveId(target.id);
      const node = tabRefs.current[next];
      node?.focus();
      node?.scrollIntoView({ block: "nearest", inline: "nearest" });
    }
  };

  return (
    <section id="showcase" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex max-w-2xl flex-col gap-3">
          <h2 className="type-heading font-bold text-foreground">
            {t.showcase.heading}
          </h2>
          <p className="type-body text-muted-foreground">{t.showcase.lead}</p>
        </div>

        <div className="flex flex-col gap-6">
          <div
            role="tablist"
            aria-label={t.showcase.heading}
            className="tabs-scroll flex flex-nowrap items-center gap-6 border-b border-border"
          >
            {t.showcase.tabs.map((tab, idx) => {
              const selected = tab.id === activeTab.id;
              return (
                <button
                  key={tab.id}
                  id={`${baseId}-tab-${tab.id}`}
                  ref={(el) => {
                    tabRefs.current[idx] = el;
                  }}
                  type="button"
                  role="tab"
                  aria-selected={selected}
                  tabIndex={selected ? 0 : -1}
                  onClick={() => setActiveId(tab.id)}
                  onKeyDown={(event) => handleKeyDown(event, idx)}
                  className={cn(
                    "sonata-tab type-sm min-h-11 shrink-0 whitespace-nowrap pb-3 font-medium snap-start",
                    selected
                      ? "text-foreground"
                      : "text-muted-foreground hover:text-foreground",
                  )}
                >
                  {tab.label}
                </button>
              );
            })}
          </div>

          <div
            role="tabpanel"
            aria-labelledby={`${baseId}-tab-${activeTab.id}`}
            // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard users need to focus the selected tab panel.
            tabIndex={0}
            className="flex flex-col gap-5 focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-ring"
          >
            {activeTab.id === "desktop" ? (
              <div className="grid gap-5 lg:grid-cols-2">
                <figure className="flex flex-col gap-2.5">
                  <div className="media-stage overflow-hidden rounded-[20px]">
                    <img
                      src="./media/desktop-app.webp"
                      alt={t.showcase.desktopLeftLabel}
                      width={1920}
                      height={1080}
                      loading="lazy"
                      className="block aspect-video w-full object-cover"
                    />
                  </div>
                  <figcaption className="type-sm font-medium text-muted-foreground">
                    {t.showcase.desktopLeftLabel}
                  </figcaption>
                </figure>

                <figure className="flex flex-col gap-2.5">
                  <div className="media-stage overflow-hidden rounded-[20px]">
                    <img
                      src="./media/terminal-tui.webp"
                      alt={t.showcase.desktopRightLabel}
                      width={1920}
                      height={1080}
                      loading="lazy"
                      className="block aspect-video w-full object-cover"
                    />
                  </div>
                  <figcaption className="type-sm font-medium text-muted-foreground">
                    {t.showcase.desktopRightLabel}
                  </figcaption>
                </figure>
              </div>
            ) : (
              <div className="media-stage overflow-hidden rounded-[22px]">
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

            <div className="flex flex-col gap-2 pt-1 lg:flex-row lg:items-baseline lg:justify-between lg:gap-8">
              <p className="type-body max-w-[60ch] text-foreground/90">
                {activeTab.caption}
              </p>
              <p className="type-sm shrink-0 text-muted-foreground tabular-nums">
                {activeTab.tags.join(" · ")}
              </p>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
