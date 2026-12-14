import { ArrowUpRight } from "lucide-react";
import { GitHubIcon, LosslessWaveIcon, RustIcon } from "@/components/BrandIcons";
import type { SiteStrings } from "@/i18n";
import type { ActiveUserStats } from "@/lib/stats";

interface FooterProps {
  t: SiteStrings;
  userStats?: ActiveUserStats | null;
}

const REPO = "https://github.com/MehmetCanWT/sonata";

export function Footer({ t, userStats }: FooterProps) {
  const legalLinks = [
    { label: t.footer.links.privacy, href: `${REPO}/blob/main/docs/PRIVACY.md` },
    { label: t.footer.links.terms, href: `${REPO}/blob/main/docs/TERMS.md` },
    { label: t.footer.links.license, href: `${REPO}/blob/main/LICENSE` },
    { label: t.footer.links.localGuide, href: `${REPO}/blob/main/docs/local-and-cloud-sources.md` },
    { label: t.footer.links.integrations, href: `${REPO}/blob/main/docs/integrations.md` },
    { label: t.footer.links.architecture, href: `${REPO}/blob/main/docs/architecture.md` },
    { label: t.footer.links.releases, href: `${REPO}/releases` },
  ];

  return (
    <footer id="privacy" className="border-t border-border bg-background py-16 lg:py-20">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <h2 className="text-xl font-bold tracking-tight text-foreground sm:text-2xl">
            {t.footer.privacyHeading}
          </h2>

          {userStats && userStats.totalUsers >= 0 && (
            <div className="inline-flex items-center gap-2.5 rounded-full border border-border bg-card px-3.5 py-1.5 font-mono text-xs text-muted-foreground tabular-nums">
              <span className="size-2 rounded-full bg-emerald" aria-hidden="true" />
              <span>{t.footer.liveCounterLabel}:</span>
              <span className="font-semibold text-foreground">
                {userStats.totalUsers.toLocaleString()}
              </span>
              {userStats.byFlavor && (
                <span className="hidden sm:inline">
                  (GMS {userStats.byFlavor.gms.toLocaleString()} / FOSS{" "}
                  {userStats.byFlavor.foss.toLocaleString()})
                </span>
              )}
            </div>
          )}
        </div>

        {/* 4 compact privacy guarantees */}
        <div className="grid gap-6 border-y border-border py-6 sm:grid-cols-2 lg:grid-cols-4">
          {t.footer.privacyItems.map((item) => (
            <div key={item.title} className="flex flex-col gap-1">
              <h3 className="text-sm font-semibold text-foreground">{item.title}</h3>
              <p className="text-xs leading-relaxed text-muted-foreground">{item.detail}</p>
            </div>
          ))}
        </div>

        {/* Concise disclaimer + links */}
        <div className="grid gap-6 lg:grid-cols-12">
          <div className="flex flex-col gap-2.5 text-xs leading-relaxed text-muted-foreground lg:col-span-7">
            <p>{t.footer.disclaimer}</p>
            <p>{t.footer.extensionsNotice}</p>
          </div>

          <div className="flex flex-wrap items-start gap-x-5 gap-y-2 lg:col-span-5 lg:justify-end">
            {legalLinks.map((link) => (
              <a
                key={link.href}
                href={link.href}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground transition-colors hover:text-foreground"
              >
                {link.label}
                <ArrowUpRight className="size-3" />
              </a>
            ))}
          </div>
        </div>

        {/* Bottom brand & license row */}
        <div className="flex flex-wrap items-center justify-between gap-4 border-t border-border pt-6 text-xs text-muted-foreground">
          <div className="flex items-center gap-2.5">
            <img
              src="./media/sonata-icon.webp"
              alt=""
              width={22}
              height={22}
              loading="lazy"
              className="size-5.5 rounded-md"
            />
            <span className="font-semibold text-foreground">{t.brandName}</span>
            <LosslessWaveIcon size={15} className="text-muted-foreground" />
            <span>·</span>
            <span>{t.footer.licenseLine}</span>
          </div>
          <div className="flex items-center gap-3">
            <RustIcon size={15} />
            <a
              href={REPO}
              target="_blank"
              rel="noopener noreferrer"
              aria-label="GitHub"
              className="text-muted-foreground transition-colors hover:text-foreground"
            >
              <GitHubIcon size={15} />
            </a>
          </div>
        </div>
      </div>
    </footer>
  );
}
