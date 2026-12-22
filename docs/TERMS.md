# Terms of Service

**Effective Date:** December 20, 2026

These Terms of Service ("Terms") govern your use of **Sonata** — including the Android application (`GMS` and `FOSS` flavors), Cross-Platform Desktop application (`sonata-desktop`), Terminal client (`sonata`), and the Sonata project website.

---

## 1. Open-Source License & Acceptance

Sonata is free and open-source software dual-licensed under the [MIT License](../LICENSE-MIT) or the [Apache License, Version 2.0](../LICENSE-APACHE) (`MIT OR Apache-2.0`). These terms do not limit the rights granted by those licenses. Third-party components retain their own licenses. See the [notices](THIRD_PARTY_NOTICES.md).

## 2. Independent Third-Party Client

Sonata is an independent, community-developed music player and client. It is **not** affiliated with, endorsed by, sponsored by, or connected to Google LLC, YouTube Music, Tidal, Qobuz, Deezer, Spotify AB, JioSaavn, Apple Inc., Discord Inc., Last.fm, or ListenBrainz. All trademarks, service marks, and logos belong to their respective owners.

## 3. Third-Party Accounts & User Responsibility

- **Bring Your Own Accounts:** Sonata does not provide music subscriptions, media hosting, or shared streaming accounts. To access cloud streaming catalogs (YouTube Music, Tidal, Qobuz, Deezer, or Spotify), you authenticate directly with your own account.
- **Compliance with Service Terms & Law:** You are solely responsible for ensuring that your use of Sonata, your streaming accounts, offline caching/downloads, and any media you play complies with the respective third-party provider's terms of service and all applicable copyright and local laws in your jurisdiction.
- **No Circumvention Guarantee:** Third-party platforms may change their APIs, playback policies, or access rules at any time. Sonata makes no guarantee of uninterrupted compatibility with any third-party service.

## 4. Local Libraries & Self-Hosted Servers

When you connect local device storage or self-hosted servers (Jellyfin, Subsonic / OpenSubsonic / Navidrome, WebDAV, or SMB2/SMB3), you represent that you own or have permission to access those files. Local and self-hosted playback remains strictly local and is never attributed to third-party cloud streaming accounts.

## 5. Optional Third-Party Extensions

Sonata does not host, bundle, operate, or verify third-party media extensions. If you choose to install or enable third-party extensions, you do so entirely at your own risk and are responsible for reviewing their source, permissions, privacy practices, and legal compliance.

## 6. Privacy & Anonymous Active User Counter

Your use of Sonata is also governed by our [Privacy Policy](PRIVACY.md).

- Sonata includes **zero** advertising networks, crash-reporting SDKs, or behavioral analytics SDKs.
- To measure active installations across both `GMS` and `FOSS` builds without tracking users or double-counting devices, Sonata includes a lightweight, **opt-out** anonymous active user counter (enabled by default; toggleable anytime in *Settings → Data & Updates*). It sends a one-way salted SHA-256 device hash, platform, flavor, and app version at most once every 24 hours — with zero listening history, account data, or personal identifiers.

## 7. Disclaimer of Warranties & Limitation of Liability

SONATA IS PROVIDED **"AS IS"**, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE, AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES, OR OTHER LIABILITY ARISING FROM, OUT OF, OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## 8. Updates to These Terms

We may update these Terms as Sonata evolves. Changes take effect when published in this repository's `docs/TERMS.md` file. Continued use of updated releases constitutes acceptance of the revised Terms.

## 9. Contact

Questions, bug reports, or legal notices can be opened via the official repository: [github.com/MehmetCanWT/sonata](https://github.com/MehmetCanWT/sonata).
