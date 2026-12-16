import { EN } from "@/i18n/en";
import { RU } from "@/i18n/ru";
import { TR } from "@/i18n/tr";
import type { UiStrings } from "@/i18n/types";
import type { AppLanguage } from "@/types/sonata";

export { localizeCardSubtitle, localizeShelfTitle } from "@/i18n/shelfLocalization";
export type { UiStrings } from "@/i18n/types";

const SUPPORTED_LANGUAGES: ReadonlyArray<{ code: AppLanguage; label: string }> = [
  { code: "en", label: "English" },
  { code: "tr", label: "Türkçe" },
  { code: "ru", label: "Русский" },
];

export function getStrings(lang: AppLanguage): UiStrings {
  switch (lang) {
    case "tr":
      return TR;
    case "ru":
      return RU;
    default:
      return EN;
  }
}

export function getLanguageLabel(lang: AppLanguage): string {
  return SUPPORTED_LANGUAGES.find((entry) => entry.code === lang)?.label ?? "English";
}

const INTL_LOCALE_BY_LANGUAGE: Record<AppLanguage, string> = {
  en: "en-US",
  tr: "tr-TR",
  ru: "ru-RU",
};

export function getIntlLocale(lang: AppLanguage): string {
  return INTL_LOCALE_BY_LANGUAGE[lang] ?? "en-US";
}

export function formatMixingLoopBars(lang: AppLanguage, bars: number): string {
  return getStrings(lang).mixingLoopBars.replace("{bars}", String(bars));
}
