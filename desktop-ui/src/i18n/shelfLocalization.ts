import type { AppLanguage, HomeCard } from "@/types/sonata";

type LocalizedShelfMap = Record<string, string>;

const TR_SHELVES: LocalizedShelfMap = {
  "quick picks": "Hızlı seçimler",
  "listen again": "Son Çalınanlar",
  "back to your favorites": "Son Çalınanlar",
  "jump back in": "Son Çalınanlar",
  "recently played": "Son Çalınanlar",
  "forgotten favorites": "Unutulan Favoriler",
  "recommended albums": "Önerilen Albümler",
  "suggested albums": "Önerilen Albümler",
  "suggested albums for you": "Önerilen Albümler",
  "new releases": "Yeni Çıkanlar",
  "new arrivals": "Yeni Çıkanlar",
  "suggested new albums": "Yeni Çıkanlar",
  "popular releases": "Yeni Çıkanlar",
  "new releases for you": "Senin için yeni çıkanlar",
  "new for you": "Senin için yeni çıkanlar",
  "suggested new tracks": "Senin için yeni çıkanlar",
  "suggested tracks for you": "Senin için yeni çıkanlar",
  "trending": "Trendler",
  "trending songs": "Trendler",
  "rising": "Trendler",
  "charts": "Listeler",
  "moods & genres": "Ruh Halleri ve Türler",
  "moods and genres": "Ruh Halleri ve Türler",
  "explore by genre": "Ruh Halleri ve Türler",
  "moods": "Ruh Halleri ve Türler",
  "genres": "Ruh Halleri ve Türler",
  "similar artists": "Benzer Sanatçılar",
  "fans might also like": "Hayranların sevebilecekleri",
  "from your library": "Kitaplığından",
  "mixed for you": "Senin İçin Mikslendi",
  "mixes for you": "Senin İçin Mikslendi",
  "custom mixes": "Senin İçin Mikslendi",
  "signature mixes": "Öne çıkan miksler",
  "your mixes": "Mikslerin",
  "my mixes": "Mikslerin",
  "mood mixes": "Ruh hali miksleri",
  "music videos": "Müzik Videoları",
  "featured playlists for you": "Senin için öne çıkan listeler",
  "suggested playlists for you": "Senin için öne çıkan listeler",
  "playlists you'll love": "Senin için öne çıkan listeler",
  "playlists you’ll love": "Senin için öne çıkan listeler",
  "from the community": "Topluluktan",
  "your mix": "Miksin",
  "mixes & stations": "Miksler ve İstasyonlar",
  "mixes and stations": "Miksler ve İstasyonlar",
  "deezer curated playlists": "Deezer Seçkileri",
  "qobuz curated playlists": "Qobuz Seçkileri",
  "deezer stations": "Deezer İstasyonları",
  "mood & theme mixes": "Ruh Hali ve Tema Miksleri",
  "mood and theme mixes": "Ruh Hali ve Tema Miksleri",
  "qobuz editorial stations": "Qobuz Editör İstasyonları",
  "curated mixes": "Seçilmiş Miksler",
  "ideal discography": "İdeal Diskografi",
  "press awards": "Basın Ödülleri",
  "fresh playlists": "Yeni Çalma Listeleri",
  "editors' picks": "Editörün Seçimleri",
  "editor's picks": "Editörün Seçimleri",
  "editors’ picks": "Editörün Seçimleri",
  "editor's selection": "Editörün Seçimleri",
  "staff picks": "Editör Seçimleri",
  "essential albums": "Temel Albümler",
  "trending playlists": "Trend Çalma Listeleri",
  "made for you": "Senin İçin",
  "for you": "Senin İçin",
  "just for you": "Senin İçin",
  "recommended for you": "Senin İçin Önerilenler",
  "recommended": "Senin İçin Önerilenler",
  "daily discovery": "Günlük Keşif",
  "my daily discovery": "Günlük Keşif",
  "daily": "Günlük Keşif",
  "discover": "Günlük Keşif",
  "radio stations": "Radyo İstasyonları",
  "stations": "Radyo İstasyonları",
  "featured albums": "Öne Çıkan Albümler",
  "genre playlists": "Türlere Göre Çalma Listeleri",
  "top picks for you": "Senin İçin Seçilenler",
  "top tracks": "Popüler Şarkılar",
  "top worldwide": "Dünya Çapında Popüler",
  "top global": "Dünya Çapında Popüler",
  "top songs": "Popüler Şarkılar",
  "popular tracks": "Popüler Şarkılar",
  "popular songs": "Popüler Şarkılar",
  "top artists": "Popüler Sanatçılar",
  "popular artists": "Popüler Sanatçılar",
  "most played artists": "En Çok Dinlenen Sanatçılar",
  "your top artists": "En Çok Dinlenen Sanatçılar",
  "popular": "Popülerler",
  "popular now": "Popülerler",
  "most streamed": "En Çok Dinlenenler",
  "most played": "En Çok Dinlenenler",
  "top playlist": "Popüler Çalma Listeleri",
  "top playlists": "Popüler Çalma Listeleri",
  "popular playlists": "Popüler Çalma Listeleri",
  "top albums": "Popüler Albümler",
  "popular albums": "Popüler Albümler",
};

const RU_SHELVES: LocalizedShelfMap = {
  "quick picks": "Быстрый выбор",
  "listen again": "Послушать снова",
  "back to your favorites": "Послушать снова",
  "jump back in": "Послушать снова",
  "recently played": "Недавно прослушанные",
  "forgotten favorites": "Забытое любимое",
  "recommended albums": "Рекомендуемые альбомы",
  "suggested albums": "Рекомендуемые альбомы",
  "suggested albums for you": "Рекомендуемые альбомы",
  "new releases": "Новые релизы",
  "new arrivals": "Новые релизы",
  "suggested new albums": "Новые релизы",
  "popular releases": "Новые релизы",
  "new releases for you": "Новые релизы для вас",
  "new for you": "Новые релизы для вас",
  "suggested new tracks": "Новые релизы для вас",
  "suggested tracks for you": "Новые релизы для вас",
  "trending": "В тренде",
  "trending songs": "В тренде",
  "rising": "В тренде",
  "charts": "Чарты",
  "moods & genres": "Настроения и жанры",
  "moods and genres": "Настроения и жанры",
  "explore by genre": "Настроения и жанры",
  "moods": "Настроения и жанры",
  "genres": "Настроения и жанры",
  "similar artists": "Похожие исполнители",
  "fans might also like": "Поклонникам также нравится",
  "from your library": "Из вашей медиатеки",
  "mixed for you": "Микс для вас",
  "mixes for you": "Микс для вас",
  "custom mixes": "Микс для вас",
  "signature mixes": "Фирменные миксы",
  "your mixes": "Ваши миксы",
  "my mixes": "Ваши миксы",
  "mood mixes": "Миксы по настроению",
  "music videos": "Музыкальные клипы",
  "featured playlists for you": "Рекомендованные плейлисты",
  "suggested playlists for you": "Рекомендованные плейлисты",
  "playlists you'll love": "Рекомендованные плейлисты",
  "playlists you’ll love": "Рекомендованные плейлисты",
  "from the community": "От сообщества",
  "your mix": "Ваш микс",
  "mixes & stations": "Миксы и станции",
  "mixes and stations": "Миксы и станции",
  "deezer curated playlists": "Подборки Deezer",
  "qobuz curated playlists": "Подборки Qobuz",
  "deezer stations": "Станции Deezer",
  "mood & theme mixes": "Миксы по настроению и темам",
  "mood and theme mixes": "Миксы по настроению и темам",
  "qobuz editorial stations": "Станции редакции Qobuz",
  "curated mixes": "Подборки миксов",
  "ideal discography": "Идеальная дискография",
  "press awards": "Награды прессы",
  "fresh playlists": "Новые плейлисты",
  "editors' picks": "Выбор редакции",
  "editor's picks": "Выбор редакции",
  "editors’ picks": "Выбор редакции",
  "editor's selection": "Выбор редакции",
  "staff picks": "Выбор редакции",
  "essential albums": "Главные альбомы",
  "trending playlists": "Плейлисты в тренде",
  "made for you": "Для вас",
  "for you": "Для вас",
  "just for you": "Для вас",
  "recommended for you": "Рекомендовано для вас",
  "recommended": "Рекомендовано для вас",
  "daily discovery": "Открытия дня",
  "my daily discovery": "Открытия дня",
  "daily": "Открытия дня",
  "discover": "Открытия дня",
  "radio stations": "Радиостанции",
  "stations": "Радиостанции",
  "featured albums": "Избранные альбомы",
  "genre playlists": "Плейлисты по жанрам",
  "top picks for you": "Специально для вас",
  "top tracks": "Популярные треки",
  "top worldwide": "Мировой топ",
  "top global": "Мировой топ",
  "top songs": "Популярные треки",
  "popular tracks": "Популярные треки",
  "popular songs": "Популярные треки",
  "top artists": "Популярные исполнители",
  "popular artists": "Популярные исполнители",
  "most played artists": "Самые прослушиваемые исполнители",
  "your top artists": "Самые прослушиваемые исполнители",
  "popular": "Популярное",
  "popular now": "Популярное",
  "most streamed": "Самые прослушиваемые",
  "most played": "Самые прослушиваемые",
  "top playlist": "Популярные плейлисты",
  "top playlists": "Популярные плейлисты",
  "popular playlists": "Популярные плейлисты",
  "top albums": "Популярные альбомы",
  "popular albums": "Популярные альбомы",
};

export function localizeShelfTitle(raw: string, lang: AppLanguage): string {
  const trimmed = raw.trim();
  if (!trimmed || lang === "en") return trimmed;
  const lower = trimmed.toLowerCase();

  if (lower.startsWith("similar to ") && trimmed.length > 11) {
    const subject = trimmed.slice(11).trim();
    return lang === "tr" ? `${subject} benzerleri` : `Похожее на ${subject}`;
  }
  if (lower.startsWith("more like ") && trimmed.length > 10) {
    const subject = trimmed.slice(10).trim();
    return lang === "tr" ? `${subject} benzerleri` : `Похожее на ${subject}`;
  }
  if (lower.startsWith("more from ") && trimmed.length > 10) {
    const subject = trimmed.slice(10).trim();
    return lang === "tr" ? `${subject} sanatçısından daha fazlası` : `Ещё от ${subject}`;
  }
  if (lower.startsWith("because you listened to ") && trimmed.length > 24) {
    const subject = trimmed.slice(24).trim();
    return lang === "tr"
      ? `${subject} dinlediğin için`
      : `Потому что вы слушали ${subject}`;
  }
  if (lower.startsWith("inspired by ") && trimmed.length > 12) {
    const subject = trimmed.slice(12).trim();
    return lang === "tr"
      ? `${subject} dinlediğin için`
      : `Потому что вы слушали ${subject}`;
  }

  const map = lang === "tr" ? TR_SHELVES : RU_SHELVES;
  return map[lower] ?? trimmed;
}

const FAN_RE = /^(\d+(?:\.\d+)?[KM]?)\s+fans$/i;
const TRACKS_RE = /^(\d+)\s+(?:tracks?|songs?)$/i;

export function localizeCardSubtitle(
  raw: string,
  kind: HomeCard["kind"],
  lang: AppLanguage,
): string {
  const trimmed = raw.trim();
  if (!trimmed || lang === "en") return raw;
  const lower = trimmed.toLowerCase();

  if (kind === "Artist" && lower === "artist") {
    return lang === "tr" ? "Sanatçı" : "Исполнитель";
  }
  if (lower === "infinite personalized mix") {
    return lang === "tr" ? "Sınırsız kişisel miks" : "Бесконечный личный микс";
  }
  if (lower === "deezer mix") {
    return lang === "tr" ? "Deezer Miksi" : "Микс Deezer";
  }
  if (kind === "Playlist") {
    const m = TRACKS_RE.exec(trimmed);
    if (m) {
      return lang === "tr" ? `${m[1]} parça` : `${m[1]} треков`;
    }
  }
  if (kind === "Artist") {
    const m = FAN_RE.exec(trimmed);
    if (m) {
      return lang === "tr" ? `${m[1]} hayran` : `Поклонники — ${m[1]}`;
    }
  }
  return raw;
}
