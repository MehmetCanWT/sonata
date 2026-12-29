import { describe, expect, it } from "vitest";
import { resolveFromReleaseList } from "./release";

describe("resolveFromReleaseList", () => {
  it("uses the newest overall version and the newest release with Android assets", () => {
    const result = resolveFromReleaseList([
      {
        tag_name: "v1.2.4",
        assets: [
          {
            name: "sonata-1.2.4-windows-x64.msi",
            browser_download_url:
              "https://github.com/MehmetCanWT/sonata/releases/download/v1.2.4/sonata-1.2.4-windows-x64.msi",
          },
        ],
      },
      {
        tag_name: "v1.2.3",
        assets: [
          {
            name: "Sonata-v1.2.3-GMS-arm64.apk",
            browser_download_url:
              "https://github.com/MehmetCanWT/sonata/releases/download/v1.2.3/Sonata-v1.2.3-GMS-arm64.apk",
          },
        ],
      },
    ]);

    expect(result?.version).toBe("1.2.4");
    expect(result?.androidVersion).toBe("1.2.3");
    expect(result?.assets.androidGmsApk).toContain("v1.2.3/");
    expect(result?.assets.windowsMsi).toContain("v1.2.4/");
  });

  it("ignores drafts and prereleases when a stable release exists", () => {
    const result = resolveFromReleaseList([
      { tag_name: "v2.0.0-rc.1", prerelease: true },
      { tag_name: "v1.9.0", draft: true },
      { tag_name: "v1.8.0" },
    ]);

    expect(result?.version).toBe("1.8.0");
  });

  it("rejects release assets outside the official repository", () => {
    const result = resolveFromReleaseList([
      {
        tag_name: "v1.2.4",
        assets: [
          {
            name: "Sonata-v1.2.4-GMS-arm64.apk",
            browser_download_url: "https://attacker.example/Sonata-v1.2.4-GMS-arm64.apk",
          },
        ],
      },
    ]);

    expect(result?.assets.androidGmsApk).toBe(result?.releaseUrl);
    expect(result?.isLive).toBe(false);
  });
});
