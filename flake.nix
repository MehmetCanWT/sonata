{
  description = "Sonata: High-fidelity cross-platform GPUI desktop & terminal music player for YouTube Music, Deezer, Tidal, and Qobuz";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachDefaultSystem (system:
      let
        pkgs = nixpkgs.legacyPackages.${system};
        runtimeTools = with pkgs; [ mpv ffmpeg yt-dlp nodejs xdg-utils ];
        desktopLibs = with pkgs; [
          wayland
          libxkbcommon
          xorg.libxcb
          xorg.libX11
          vulkan-loader
          alsa-lib
          libpulseaudio
          fontconfig
          freetype
          dbus
          openssl
          sqlite
        ];
        commonMeta = {
          description = "Cross-platform GPUI desktop & terminal music player for YouTube Music, Deezer, Tidal, Qobuz, and self-hosted servers";
          homepage = "https://github.com/MehmetCanWT/sonata";
          license = pkgs.lib.licenses.gpl3Only;
          platforms = pkgs.lib.platforms.linux;
        };
      in
      {
        packages = {
          sonata = pkgs.rustPlatform.buildRustPackage {
            pname = "sonata";
            version = "1.2.3";
            src = ./.;
            cargoLock.lockFile = ./Cargo.lock;
            cargoBuildFlags = [ "-p" "sonata-tui" ];
            cargoTestFlags = [ "-p" "sonata-core" "-p" "sonata-tui" ];
            nativeBuildInputs = with pkgs; [ pkg-config makeWrapper ];
            buildInputs = with pkgs; [ openssl sqlite ];
            postInstall = ''
              wrapProgram $out/bin/sonata \
                --prefix PATH : ${pkgs.lib.makeBinPath runtimeTools}
            '';
            meta = commonMeta // { mainProgram = "sonata"; };
          };

          sonata-desktop = pkgs.rustPlatform.buildRustPackage {
            pname = "sonata-desktop";
            version = "1.2.3";
            src = ./.;
            cargoRoot = "crates/sonata-gpui";
            cargoLock.lockFile = ./crates/sonata-gpui/Cargo.lock;
            cargoBuildFlags = [ "-p" "sonata" "--bin" "sonata" ];
            doCheck = false;
            nativeBuildInputs = with pkgs; [ pkg-config makeWrapper ];
            buildInputs = desktopLibs;
            postInstall = ''
              mv $out/bin/sonata $out/bin/sonata-desktop
              if [ -d crates/sonata-gpui/assets/models ]; then
                mkdir -p $out/bin/models
                cp crates/sonata-gpui/assets/models/*.onnx $out/bin/models/
              fi
              install -Dm644 assets/sonata-desktop.desktop $out/share/applications/sonata-desktop.desktop
              install -Dm644 assets/sonata-desktop.svg $out/share/icons/hicolor/scalable/apps/sonata-desktop.svg
              for size in 16 22 24 32 48 64 128 256 512; do
                icon_src="crates/sonata-gpui/vendor/sonata/assets/linux/icons/hicolor/''${size}x''${size}/apps/sonata.png"
                if [ -f "$icon_src" ]; then
                  install -Dm644 "$icon_src" "$out/share/icons/hicolor/''${size}x''${size}/apps/sonata-desktop.png"
                fi
              done
              wrapProgram $out/bin/sonata-desktop \
                --prefix PATH : ${pkgs.lib.makeBinPath runtimeTools} \
                --prefix LD_LIBRARY_PATH : ${pkgs.lib.makeLibraryPath desktopLibs}
            '';
            meta = commonMeta // { mainProgram = "sonata-desktop"; };
          };

          default = self.packages.${system}.sonata-desktop;
        };

        devShells.default = pkgs.mkShell {
          nativeBuildInputs = with pkgs; [ cargo rustc rustfmt clippy pkg-config ];
          buildInputs = desktopLibs ++ runtimeTools;
          LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath desktopLibs;
        };
      });
}
