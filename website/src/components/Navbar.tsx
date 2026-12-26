import { useEffect, useState } from "react";
import { Globe, Menu, Moon, Sun } from "lucide-react";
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
import { cn } from "@/lib/utils";

interface NavbarProps {
  t: SiteStrings;
  locale: SiteLocale;
  onCycleLocale: () => void;
  theme: "dark" | "light";
  onToggleTheme: () => void;
}

export function Navbar({
  t,
  locale,
  onCycleLocale,
  theme,
  onToggleTheme,
}: NavbarProps) {
  const [sheetOpen, setSheetOpen] = useState(false);
  const [scrolled, setScrolled] = useState(false);

  useEffect(() => {
    const update = () => setScrolled(window.scrollY > 24);
    update();
    window.addEventListener("scroll", update, { passive: true });
    return () => window.removeEventListener("scroll", update);
  }, []);

  const navItems = [
    { href: "#showcase", label: t.nav.showcase },
    { href: "#capabilities", label: t.nav.capabilities },
    { href: "#download", label: t.nav.download },
    { href: "#privacy", label: t.nav.privacy },
  ];

  return (
    <header
      className={cn(
        "sonata-header fixed inset-x-0 top-0 z-40",
        scrolled && "sonata-header-scrolled",
      )}
    >
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:fixed focus:top-3 focus:left-4 focus:z-[60] focus:rounded-md focus:bg-primary focus:px-3 focus:py-2 focus:text-sm focus:font-semibold focus:text-primary-foreground"
      >
        {t.skipToContent}
      </a>

      <div className="mx-auto flex h-16 w-full max-w-6xl items-center justify-between gap-4 px-6">
        <a
          href="#top"
          className="inline-flex min-h-10 shrink-0 items-center gap-2.5 text-foreground"
        >
          <img
            src="./media/sonata-icon.webp"
            alt=""
            width={28}
            height={28}
            className="size-7 rounded-lg ring-1 ring-border-strong"
          />
          <span className="text-[18px] font-bold tracking-[-0.03em]">
            {t.brandName}
          </span>
        </a>

        <nav
          aria-label={t.nav.primaryNavLabel}
          className="hidden items-center gap-1 md:flex"
        >
          {navItems.map((item) => (
            <a
              key={item.href}
              href={item.href}
              className="type-sm inline-flex min-h-10 items-center rounded-full px-3.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground whitespace-nowrap"
            >
              {item.label}
            </a>
          ))}
        </nav>

        <div className="hidden items-center gap-1 md:flex">
          <button
            type="button"
            onClick={onCycleLocale}
            aria-label={`${t.nav.switchLanguage}: ${locale.toUpperCase()}`}
            className="type-sm inline-flex min-h-10 items-center gap-1.5 rounded-full px-3 font-medium uppercase text-muted-foreground transition-colors duration-150 hover:text-foreground tabular-nums"
          >
            <Globe className="size-4" aria-hidden="true" />
            <span>{locale}</span>
          </button>
          <button
            type="button"
            onClick={onToggleTheme}
            aria-label={t.nav.toggleTheme}
            className="inline-flex min-h-10 min-w-10 items-center justify-center rounded-full text-muted-foreground transition-colors duration-150 hover:text-foreground"
          >
            {theme === "dark" ? (
              <Sun className="size-4" aria-hidden="true" />
            ) : (
              <Moon className="size-4" aria-hidden="true" />
            )}
          </button>
          <a
            href="https://github.com/MehmetCanWT/sonata"
            target="_blank"
            rel="noopener noreferrer"
            className="type-sm inline-flex min-h-10 items-center gap-2 rounded-full border border-border-strong px-4 font-medium text-foreground transition-colors duration-150 hover:bg-secondary whitespace-nowrap"
          >
            <GitHubIcon size={14} />
            <span>{t.nav.github}</span>
          </a>
        </div>

        <div className="flex items-center gap-1 md:hidden">
          <button
            type="button"
            onClick={onToggleTheme}
            aria-label={t.nav.toggleTheme}
            className="inline-flex min-h-10 min-w-10 items-center justify-center rounded-full text-muted-foreground transition-colors duration-150 hover:text-foreground"
          >
            {theme === "dark" ? (
              <Sun className="size-4" aria-hidden="true" />
            ) : (
              <Moon className="size-4" aria-hidden="true" />
            )}
          </button>
          <Sheet open={sheetOpen} onOpenChange={setSheetOpen}>
            <SheetTrigger asChild>
              <Button
                type="button"
                variant="ghost"
                size="icon"
                aria-label={t.nav.openMenu}
                className="min-h-10 min-w-10"
              >
                <Menu />
              </Button>
            </SheetTrigger>
            <SheetContent closeLabel={t.nav.closeMenu}>
              <SheetHeader>
                <SheetTitle>{t.nav.menuTitle}</SheetTitle>
                <SheetDescription>{t.nav.menuDescription}</SheetDescription>
              </SheetHeader>
              <nav
                aria-label={t.nav.mobileNavLabel}
                className="flex flex-col gap-1"
              >
                {navItems.map((item) => (
                  <SheetClose asChild key={item.href}>
                    <a
                      href={item.href}
                      className="type-body inline-flex min-h-11 items-center rounded-lg px-3 font-medium text-foreground transition-colors duration-150 hover:bg-accent"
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
                  className="min-h-11 justify-between"
                >
                  <span className="inline-flex items-center gap-2">
                    <Globe className="size-4" aria-hidden="true" />
                    {t.nav.switchLanguage}
                  </span>
                  <span className="uppercase tabular-nums">{locale}</span>
                </Button>
                <Button variant="default" asChild className="min-h-11">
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

      <div aria-hidden="true" className="scroll-progress" />
    </header>
  );
}
