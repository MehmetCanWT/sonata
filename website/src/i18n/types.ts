export type SiteLocale = "en" | "tr" | "ru";

export type PlatformId = "linux" | "android" | "macos" | "windows" | "source";

export type AndroidThemeId = "basic" | "crimson" | "material3";

export type EqPresetId = "flat" | "harman" | "bass" | "vocal" | "autoeq";

export type ProviderId = "deezer" | "qobuz" | "tidal" | "ytm";

export type LocalProtocolId = "local" | "jellyfin" | "navidrome" | "webdav" | "smb";

export interface SiteStrings {
  skipToContent: string;
  brandName: string;
  nav: {
    showcase: string;
    sound: string;
    platforms: string;
    sources: string;
    engine: string;
    download: string;
    privacy: string;
    github: string;
    openMenu: string;
    closeMenu: string;
    primaryNavLabel: string;
    mobileNavLabel: string;
    menuTitle: string;
    menuDescription: string;
    toggleTheme: string;
    switchLanguage: string;
  };
  hero: {
    eyebrow: string;
    headline: string;
    lead: string;
    primaryCta: string;
    secondaryCta: string;
    imageAlt: string;
    activeUserCounter: {
      liveBadge: string;
      singular: string;
      few?: string;
      plural: string;
      window30d: string;
      window24h: string;
      fallbackLabel: string;
    };
    ecosystemStripLabel: string;
    metrics: Array<{ value: string; label: string }>;
  };
  bento: {
    heading: string;
    lead: string;
    providersTile: {
      title: string;
      subtitle: string;
      isolationBadge: string;
      syncedLabel: string;
      providers: Array<{
        id: ProviderId;
        name: string;
        tier: string;
        codec: string;
        detail: string;
        synced: string;
      }>;
    };
    extensionsTile: {
      title: string;
      subtitle: string;
      beforeTier: string;
      afterTier: string;
      timestamp: string;
      sandboxBadge: string;
      roles: string[];
    };
    lyricsTile: {
      title: string;
      subtitle: string;
      providers: string[];
      lines: Array<{ time: string; text: string; translation: string }>;
    };
    ecosystemTile: {
      connectTitle: string;
      connectBadge: string;
      nodes: Array<{
        id: "android" | "desktop" | "tui";
        name: string;
        status: string;
      }>;
      offlineTitle: string;
      offlineBudget: string;
      offlineSchedule: string;
      offlineAutoFlac: string;
    };
  };
  soundLab: {
    heading: string;
    lead: string;
    imageAlt: string;
    eqTitle: string;
    eqSubtitle: string;
    presets: Array<{
      id: EqPresetId;
      label: string;
      note: string;
      bands: [number, number, number, number, number, number, number, number, number, number];
    }>;
    crossfeedLabel: string;
    crossfeedDetail: string;
    loudnessLabel: string;
    loudnessDetail: string;
    pipelineTitle: string;
    pipelineSubtitle: string;
    pipelineStages: Array<{
      step: string;
      label: string;
      value: string;
      detail: string;
    }>;
    automixTitle: string;
    automixSubtitle: string;
    automixBadge: string;
    automixDeckA: string;
    automixDeckB: string;
    automixNote: string;
  };
  platforms: {
    heading: string;
    lead: string;
    tabs: {
      android: string;
      desktop: string;
      tui: string;
    };
    android: {
      title: string;
      summary: string;
      imageAlt: string;
      badges: string[];
      themesTitle: string;
      themesLead: string;
      themes: Array<{
        id: AndroidThemeId;
        name: string;
        tagline: string;
        description: string;
        highlights: string[];
      }>;
      specs: Array<{ label: string; value: string }>;
    };
    desktop: {
      title: string;
      summary: string;
      studioAlt: string;
      realAlt: string;
      viewToggle: {
        studio: string;
        real: string;
      };
      specs: Array<{ label: string; value: string }>;
    };
    tui: {
      title: string;
      summary: string;
      specs: Array<{ label: string; value: string }>;
      mockup: {
        headerTitle: string;
        modeBadge: string;
        queueTitle: string;
        lyricsTitle: string;
        statusBadge: string;
        controlsHint: string;
        tracks: Array<{ title: string; artist: string; codec: string }>;
        lyricLines: string[];
      };
    };
    matrixTitle: string;
    matrixHeaders: [string, string, string, string];
    matrixRows: Array<[string, string, string, string]>;
  };
  sources: {
    heading: string;
    lead: string;
    personalToggleLabel: string;
    personalToggleOn: string;
    personalToggleOff: string;
    personalToggleHint: string;
    cloudIsolatedBadge: string;
    localActiveBadge: string;
    protocols: Array<{
      id: LocalProtocolId;
      name: string;
      transport: string;
      features: string;
    }>;
    personalMode: {
      badge: string;
      title: string;
      description: string;
      points: string[];
    };
    cloudSync: {
      badge: string;
      title: string;
      description: string;
      points: string[];
    };
    extensionSupport: {
      badge: string;
      title: string;
      description: string;
      points: string[];
    };
    offlineSync: {
      badge: string;
      title: string;
      description: string;
      points: string[];
    };
  };
  engine: {
    heading: string;
    lead: string;
    diagramTitle: string;
    diagramSubtitle: string;
    coreStackSummary: string;
    diagramSvg: {
      desktopTui: string;
      androidApp: string;
      runtime: string;
      androidFfi: string;
      core: string;
    };
    diagramNodes: {
      tui: string;
      desktop: string;
      runtime: string;
      androidApp: string;
      androidFfi: string;
      core: string;
    };
    blocks: Array<{
      title: string;
      subtitle: string;
      items: Array<{ label: string; detail: string }>;
    }>;
  };
  download: {
    heading: string;
    lead: string;
    tabs: Record<PlatformId, string>;
    copyLabel: string;
    copiedLabel: string;
    linux: {
      oneLinersTitle: string;
      desktopInstallLabel: string;
      tuiInstallLabel: string;
      packagesTitle: string;
      packagesNote: string;
      appImageLabel: string;
      debLabel: string;
      rpmLabel: string;
      tarballLabel: string;
      tuiFlagHint: string;
      distrosLabel: string;
      distrosItems: Array<{ label: string; detail: string; href: string }>;
    };
    android: {
      title: string;
      description: string;
      gmsCard: {
        title: string;
        badge: string;
        description: string;
        cta: string;
      };
      fossCard: {
        title: string;
        badge: string;
        description: string;
        cta: string;
      };
      obtainiumTitle: string;
      obtainiumRepoLabel: string;
      obtainiumFilterLabel: string;
      updaterNote: string;
    };
    macos: {
      title: string;
      description: string;
      dmgLabel: string;
      tarballLabel: string;
      tuiLabel: string;
      brewLabel: string;
      requirementsNote: string;
    };
    windows: {
      title: string;
      description: string;
      setupLabel: string;
      msiLabel: string;
      portableLabel: string;
      requirementsNote: string;
    };
    source: {
      title: string;
      description: string;
      rustLabel: string;
      androidLabel: string;
      verifyLabel: string;
    };
    checksumsLabel: string;
    allReleasesLabel: string;
  };
  privacy: {
    heading: string;
    lead: string;
    liveStatsTitle: string;
    liveStatsFallback: string;
    facts: Array<{ title: string; detail: string }>;
    readPolicyCta: string;
    readTermsCta: string;
    faqTitle: string;
    faqs: Array<{ question: string; answer: string }>;
  };
  footer: {
    disclaimer: string;
    licenseLine: string;
    groups: Array<{
      title: string;
      links: Array<{ label: string; href: string }>;
    }>;
  };
}
