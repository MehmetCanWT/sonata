export type SiteLocale = "en" | "tr" | "ru";
export type PlatformId = "android" | "linux" | "macos" | "windows" | "source";
export type ShowcaseSlideId = "themes" | "dsp" | "mobile" | "desktop";

export interface SiteStrings {
  brandName: string;
  skipToContent: string;
  nav: {
    primaryNavLabel: string;
    mobileNavLabel: string;
    showcase: string;
    capabilities: string;
    download: string;
    privacy: string;
    github: string;
    switchLanguage: string;
    toggleTheme: string;
    openMenu: string;
    closeMenu: string;
    menuTitle: string;
    menuDescription: string;
  };
  hero: {
    androidBadgePrefix: string;
    headline: string;
    lead: string;
    primaryCta: string;
    secondaryCta: string;
    imageAlt: string;
    activeUsers: {
      live: string;
      singular: string;
      plural: string;
      few?: string;
    };
  };
  showcase: {
    heading: string;
    lead: string;
    tabs: Array<{
      id: ShowcaseSlideId;
      label: string;
      caption: string;
      alt: string;
      tags: string[];
    }>;
    desktopLeftLabel: string;
    desktopRightLabel: string;
  };
  capabilities: {
    heading: string;
    lead: string;
    personalModeLabel: string;
    personalModeOn: string;
    personalModeOff: string;
    streamingLabel: string;
    localLabel: string;
    extensionsLabel: string;
    extensionsNote: string;
    rows: Array<{
      title: string;
      detail: string;
      tag: string;
    }>;
  };
  download: {
    heading: string;
    lead: string;
    androidBadgePrefix: string;
    checksumsLabel: string;
    allReleasesLabel: string;
    copyLabel: string;
    copiedLabel: string;
    tabs: Record<PlatformId, string>;
    android: {
      gmsTitle: string;
      gmsDesc: string;
      gmsCta: string;
      fossTitle: string;
      fossDesc: string;
      fossCta: string;
      obtainiumTitle: string;
      obtainiumRepoLabel: string;
      obtainiumFilterLabel: string;
    };
    linux: {
      oneLinersTitle: string;
      desktopInstallLabel: string;
      tuiInstallLabel: string;
      packagesTitle: string;
      packagesHint: string;
      appImageLabel: string;
      debLabel: string;
      rpmLabel: string;
      tarballLabel: string;
      distros: Array<{ label: string; detail: string; href: string }>;
    };
    macos: {
      title: string;
      description: string;
      dmgLabel: string;
      tarballLabel: string;
      tuiLabel: string;
      brewLabel: string;
    };
    windows: {
      title: string;
      description: string;
      setupLabel: string;
      msiLabel: string;
      portableLabel: string;
    };
    source: {
      title: string;
      rustLabel: string;
      androidLabel: string;
      verifyLabel: string;
    };
  };
  footer: {
    privacyHeading: string;
    privacyItems: Array<{ title: string; detail: string }>;
    liveCounterLabel: string;
    disclaimer: string;
    extensionsNotice: string;
    licenseLine: string;
    links: {
      privacy: string;
      terms: string;
      license: string;
      localGuide: string;
      integrations: string;
      architecture: string;
      releases: string;
    };
  };
}
