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
    { label: t.footer.links.license, href: `${REPO}#license` },
    {
      label: t.footer.links.localGuide,
      href: `${REPO}/blob/main/docs/local-and-cloud-sources.md`,
    },
    { label: t.footer.links.integrations, href: `${REPO}/blob/main/docs/integrations.md` },
    { label: t.footer.links.architecture, href: `${REPO}/blob/main/docs/architecture.md` },
    { label: t.footer.links.releases, href: `${REPO}/releases` },
  ];

  return (
    <footer
      id="privacy"
      className="border-t border-border bg-[var(--surface-low)]/40 py-18 lg:py-22"
    >
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-wrap items-baseline justify-between gap-4">
          <h2 className="type-heading font-bold text-foreground">
            {t.footer.privacyHeading}
          </h2>

          {userStats && userStats.totalUsers >= 0 && (
            <p className="type-sm text-muted-foreground tabular-nums">
              {t.footer.liveCounterLabel}:{" "}
              <span className="font-semibold text-foreground">
                {userStats.totalUsers.toLocaleString()}
              </span>
              {userStats.byFlavor && (
                <span className="hidden sm:inline">
                  {" "}
                  (GMS {userStats.byFlavor.gms.toLocaleString()} / FOSS{" "}
                  {userStats.byFlavor.foss.toLocaleString()})
                </span>
              )}
            </p>
          )}
        </div>

        <div className="grid gap-8 border-y border-border py-8 sm:grid-cols-2 lg:grid-cols-4">
          {t.footer.privacyItems.map((item) => (
            <div key={item.title} className="flex flex-col gap-1.5">
              <h3 className="type-sm font-semibold text-foreground">
                {item.title}
              </h3>
              <p className="type-sm text-muted-foreground">{item.detail}</p>
            </div>
          ))}
        </div>

        <div className="grid gap-8 lg:grid-cols-12">
          <div className="type-sm flex flex-col gap-2.5 text-muted-foreground lg:col-span-7">
            <p className="max-w-[65ch]">{t.footer.disclaimer}</p>
            <p className="max-w-[65ch]">{t.footer.extensionsNotice}</p>
          </div>

          <div className="flex flex-wrap items-start gap-x-5 gap-y-2.5 lg:col-span-5 lg:justify-end">
            {legalLinks.map((link) => (
              <a
                key={link.href}
                href={link.href}
                target="_blank"
                rel="noopener noreferrer"
                className="type-sm inline-flex items-center gap-1 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
              >
                {link.label}
                <ArrowUpRight className="size-3.5" aria-hidden="true" />
              </a>
            ))}
          </div>
        </div>

        <div className="type-sm flex flex-wrap items-center justify-between gap-4 border-t border-border pt-6 text-muted-foreground">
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
            <span aria-hidden="true">·</span>
            <span>{t.footer.licenseLine}</span>
          </div>
          <div className="flex items-center gap-4">
            <RustIcon size={16} />
            <a
              href={REPO}
              target="_blank"
              rel="noopener noreferrer"
              aria-label="GitHub"
              className="inline-flex min-h-9 min-w-9 items-center justify-center rounded-full text-muted-foreground transition-colors duration-150 hover:text-foreground"
            >
              <GitHubIcon size={16} />
            </a>
          </div>
        </div>
      </div>
    </footer>
  );
}
