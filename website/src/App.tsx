import { useEffect, useState } from "react";
import { CapabilitiesSection } from "@/components/CapabilitiesSection";
import { DownloadSection } from "@/components/DownloadSection";
import { Footer } from "@/components/Footer";
import { HeroSection } from "@/components/HeroSection";
import { MotionShell } from "@/components/MotionShell";
import { Navbar } from "@/components/Navbar";
import { ShowcaseSection } from "@/components/ShowcaseSection";
import {
  getInitialLocale,
  nextLocale,
  SITE_STRINGS,
  type SiteLocale,
} from "@/i18n";
import { useLatestRelease } from "@/lib/release";
import { useActiveUserStats } from "@/lib/stats";

function getInitialTheme(): "dark" | "light" {
  if (typeof document !== "undefined" && document.documentElement.classList.contains("light")) {
    return "light";
  }
  return "dark";
}

function App() {
  const [locale, setLocale] = useState<SiteLocale>(() => getInitialLocale());
  const [theme, setTheme] = useState<"dark" | "light">(() => getInitialTheme());
  const release = useLatestRelease();
  const userStats = useActiveUserStats();
  const t = SITE_STRINGS[locale];

  useEffect(() => {
    document.documentElement.lang = locale;
    try {
      localStorage.setItem("sonata-site-lang", locale);
    } catch {
      // Ignore storage access errors.
    }
  }, [locale]);

  useEffect(() => {
    const root = document.documentElement;
    root.classList.remove("dark", "light");
    root.classList.add(theme);
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) {
      meta.setAttribute("content", theme === "dark" ? "#0A0E17" : "#F4F7FC");
    }
    try {
      localStorage.setItem("sonata-site-theme", theme);
    } catch {
      // Ignore storage access errors.
    }
  }, [theme]);

  return (
    <MotionShell>
      <div className="min-h-screen bg-background text-foreground">
        <Navbar
          t={t}
          locale={locale}
          onCycleLocale={() => setLocale((prev) => nextLocale(prev))}
          theme={theme}
          onToggleTheme={() => setTheme((prev) => (prev === "dark" ? "light" : "dark"))}
        />

        <main id="main">
          <HeroSection t={t} release={release} userStats={userStats} />
          <ShowcaseSection t={t} />
          <CapabilitiesSection t={t} />
          <DownloadSection t={t} release={release} />
        </main>

        <Footer t={t} userStats={userStats} />
      </div>
    </MotionShell>
  );
}

export default App;
