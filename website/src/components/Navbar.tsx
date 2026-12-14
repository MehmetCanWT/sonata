import { useState } from "react";
import { Globe, Menu, Moon, Sun } from "lucide-react";
import { motion, useScroll, useSpring } from "motion/react";
import { GitHubIcon } from "@/components/BrandIcons";
import { Button } from "@/components/ui/button";
import { Separator } from "@/components/ui/separator";
import {
  Sheet,
  SheetClose,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  SheetTrigger,
} from "@/components/ui/sheet";
import type { SiteLocale, SiteStrings } from "@/i18n";

interface NavbarProps {
  t: SiteStrings;
  locale: SiteLocale;
  onCycleLocale: () => void;
  theme: "dark" | "light";
  onToggleTheme: () => void;
  version: string;
}

export function Navbar({
  t,
  locale,
  onCycleLocale,
  theme,
  onToggleTheme,
  version,
}: NavbarProps) {
  const [sheetOpen, setSheetOpen] = useState(false);
  const { scrollYProgress } = useScroll();
  const progressScale = useSpring(scrollYProgress, {
    stiffness: 180,
    damping: 32,
    restDelta: 0.001,
  });

  const navItems = [
    { href: "#showcase", label: t.nav.showcase },
    { href: "#sound", label: t.nav.sound },
    { href: "#platforms", label: t.nav.platforms },
    { href: "#sources", label: t.nav.sources },
    { href: "#download", label: t.nav.download },
    { href: "#privacy", label: t.nav.privacy },
  ];

  return (
    <header className="sonata-glass fixed inset-x-0 top-0 z-50 border-b border-border backdrop-blur-2xl backdrop-saturate-150">
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:fixed focus:top-3 focus:left-4 focus:z-[60] focus:rounded-md focus:bg-primary focus:px-3 focus:py-2 focus:text-sm focus:font-medium focus:text-primary-foreground"
      >
        {t.skipToContent}
      </a>

      <div className="mx-auto flex h-15 w-full max-w-6xl items-center justify-between gap-4 px-6">
        <div className="flex items-center gap-3">
          <a href="#top" className="inline-flex min-h-10 items-center gap-2.5 text-foreground">
            <img
              src="./media/sonata-icon.webp"
              alt=""
              width={28}
              height={28}
              className="size-7 rounded-lg ring-1 ring-white/15"
            />
            <span className="text-[15px] font-semibold tracking-tight">{t.brandName}</span>
          </a>
          <span className="hidden rounded-full border border-border bg-secondary/70 px-2.5 py-0.5 font-mono text-[11px] text-muted-foreground sm:inline-flex">
            v{version}
          </span>
        </div>

        <nav aria-label={t.nav.primaryNavLabel} className="hidden items-center gap-1 lg:flex">
          {navItems.map((item) => (
            <a
              key={item.href}
              href={item.href}
              className="inline-flex min-h-10 items-center rounded-full px-3.5 text-[13px] font-medium text-muted-foreground transition-colors hover:bg-secondary/60 hover:text-foreground"
            >
              {item.label}
            </a>
          ))}
        </nav>

        <div className="hidden items-center gap-1.5 md:flex">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            onClick={onCycleLocale}
            aria-label={`${t.nav.switchLanguage}: ${locale.toUpperCase()}`}
            className="min-h-9 rounded-full px-3 font-mono text-xs uppercase text-muted-foreground hover:text-foreground"
          >
            <Globe data-icon="inline-start" />
            {locale}
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon"
            onClick={onToggleTheme}
            aria-label={t.nav.toggleTheme}
            className="size-9 rounded-full text-muted-foreground hover:text-foreground"
          >
            {theme === "dark" ? <Sun className="size-4" /> : <Moon className="size-4" />}
          </Button>
          <Button
            variant="outline"
            size="sm"
            asChild
            className="min-h-9 rounded-full border-border-strong bg-secondary/60 px-4 text-xs font-medium hover:bg-secondary"
          >
            <a
              href="https://github.com/MehmetCanWT/sonata"
              target="_blank"
              rel="noopener noreferrer"
            >
              <GitHubIcon size={14} />
              {t.nav.github}
            </a>
          </Button>
        </div>

        <div className="flex items-center gap-1 md:hidden">
          <Button
            type="button"
            variant="ghost"
            size="icon"
            onClick={onToggleTheme}
            aria-label={t.nav.toggleTheme}
          >
            {theme === "dark" ? <Sun className="size-4" /> : <Moon className="size-4" />}
          </Button>
          <Sheet open={sheetOpen} onOpenChange={setSheetOpen}>
            <SheetTrigger asChild>
              <Button
                type="button"
                variant="outline"
                size="icon"
                aria-label={t.nav.openMenu}
              >
                <Menu />
              </Button>
            </SheetTrigger>
            <SheetContent closeLabel={t.nav.closeMenu}>
              <SheetHeader>
                <SheetTitle>{t.nav.menuTitle}</SheetTitle>
                <SheetDescription>{t.nav.menuDescription}</SheetDescription>
              </SheetHeader>
              <nav aria-label={t.nav.mobileNavLabel} className="flex flex-col gap-1">
                {navItems.map((item) => (
                  <SheetClose asChild key={item.href}>
                    <a
                      href={item.href}
                      className="inline-flex min-h-11 items-center rounded-md px-3 text-sm font-medium text-foreground transition-colors hover:bg-accent"
                    >
                      {item.label}
                    </a>
                  </SheetClose>
                ))}
              </nav>
              <Separator />
              <div className="flex flex-col gap-3">
                <Button
                  type="button"
                  variant="outline"
                  onClick={onCycleLocale}
                  className="justify-between"
                >
                  <span className="inline-flex items-center gap-2">
                    <Globe />
                    {t.nav.switchLanguage}
                  </span>
                  <span className="font-mono uppercase">{locale}</span>
                </Button>
                <Button variant="default" asChild>
                  <a
                    href="https://github.com/MehmetCanWT/sonata"
                    target="_blank"
                    rel="noopener noreferrer"
                  >
                    <GitHubIcon size={15} />
                    {t.nav.github}
                  </a>
                </Button>
              </div>
            </SheetContent>
          </Sheet>
        </div>
      </div>

      <motion.div
        aria-hidden="true"
        className="h-px w-full origin-left bg-foreground/60"
        style={{ scaleX: progressScale }}
      />
    </header>
  );
}
