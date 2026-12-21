#!/bin/sh
set -eu

repo_url="${SONATA_REPO_URL:-https://github.com/MehmetCanWT/sonata.git}"
install_root="${HOME}/.local"
tmp_dir=""
ytdlp_tmp_dir=""

# >>> BEGIN GENERATED: scripts/install-common.sh (do not edit; run ./scripts/sync_install_scripts.sh)
validate_repo_url() {
    case "${repo_url}" in
        https://*)
            ;;
        *)
            echo "Invalid SONATA_REPO_URL '${repo_url}': must start with https://" >&2
            exit 1
            ;;
    esac
}

cleanup() {
    if [ -n "${tmp_dir}" ] && [ -d "${tmp_dir}" ]; then
        rm -rf "${tmp_dir}"
    fi
    if [ -n "${ytdlp_tmp_dir}" ] && [ -d "${ytdlp_tmp_dir}" ]; then
        rm -rf "${ytdlp_tmp_dir}"
    fi
}
trap cleanup EXIT INT TERM

run_as_root() {
    if [ "$(id -u)" -eq 0 ]; then
        "$@"
    else
        sudo "$@"
    fi
}

calc_build_jobs() {
    cpus=4
    if command -v nproc >/dev/null 2>&1; then
        cpus="$(nproc)"
    elif command -v getconf >/dev/null 2>&1; then
        cpus="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
    fi
    if [ "${cpus}" -gt 2 ]; then
        echo "$((cpus - 2))"
    else
        echo "1"
    fi
}

verify_sha256() {
    expected_hash="$1"
    target_file="$2"
    if command -v sha256sum >/dev/null 2>&1; then
        printf '%s  %s\n' "${expected_hash}" "${target_file}" | sha256sum -c - >/dev/null
    elif command -v shasum >/dev/null 2>&1; then
        printf '%s  %s\n' "${expected_hash}" "${target_file}" | shasum -a 256 -c - >/dev/null
    else
        echo "Neither sha256sum nor shasum is available to verify yt-dlp." >&2
        exit 1
    fi
}

install_standalone_ytdlp() {
    mkdir -p "${install_root}/bin"
    ytdlp_tmp_dir="$(mktemp -d)"
    curl --proto '=https' --tlsv1.2 -fsSL \
        "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp" \
        -o "${ytdlp_tmp_dir}/yt-dlp"
    curl --proto '=https' --tlsv1.2 -fsSL \
        "https://github.com/yt-dlp/yt-dlp/releases/latest/download/SHA2-256SUMS" \
        -o "${ytdlp_tmp_dir}/SHA2-256SUMS"
    expected_sha="$(awk '$2 == "yt-dlp" { print $1; exit }' "${ytdlp_tmp_dir}/SHA2-256SUMS")"
    if ! printf '%s\n' "${expected_sha}" | grep -Eq '^[0-9a-fA-F]{64}$'; then
        echo "Failed to parse valid SHA-256 checksum for yt-dlp from SHA2-256SUMS." >&2
        exit 1
    fi
    verify_sha256 "${expected_sha}" "${ytdlp_tmp_dir}/yt-dlp"
    install -m 0755 "${ytdlp_tmp_dir}/yt-dlp" "${install_root}/bin/yt-dlp"
    rm -rf "${ytdlp_tmp_dir}"
    ytdlp_tmp_dir=""
}

verify_runtime_tools() {
    export PATH="${install_root}/bin:${HOME}/.cargo/bin:${PATH}"

    if ! command -v yt-dlp >/dev/null 2>&1; then
        echo "yt-dlp not found on PATH; installing standalone yt-dlp binary..." >&2
        install_standalone_ytdlp
    fi

    if [ "$#" -eq 0 ]; then
        set -- mpv ffmpeg yt-dlp
    fi
    for tool in "$@"; do
        if ! command -v "${tool}" >/dev/null 2>&1; then
            echo "Required runtime tool '${tool}' is missing after dependency installation." >&2
            exit 1
        fi
    done

    echo "Verified runtime tools:"
    echo "  mpv:    $(mpv --version | head -n 1)"
    echo "  ffmpeg: $(ffmpeg -version | head -n 1)"
    echo "  yt-dlp: $(yt-dlp --version | head -n 1)"
    if command -v node >/dev/null 2>&1; then
        echo "  node:   $(node --version | head -n 1)"
    else
        echo "  node:   not found (optional extractor fallback)"
    fi
}

ensure_rust() {
    if [ -f "${HOME}/.cargo/env" ]; then
        # shellcheck disable=SC1091
        . "${HOME}/.cargo/env"
    fi

    if ! command -v cargo >/dev/null 2>&1; then
        curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal
    fi

    if [ -f "${HOME}/.cargo/env" ]; then
        # shellcheck disable=SC1091
        . "${HOME}/.cargo/env"
    fi

    if ! command -v cargo >/dev/null 2>&1; then
        echo "Cargo is unavailable after Rust installation." >&2
        exit 1
    fi
}

ensure_profile_path() {
    profile_file="${HOME}/.profile"
    path_line='export PATH="$HOME/.local/bin:$HOME/.cargo/bin:$PATH"'
    if ! grep -Fqx "${path_line}" "${profile_file}" 2>/dev/null; then
        printf '\n%s\n' "${path_line}" >> "${profile_file}"
    fi
}
# <<< END GENERATED: scripts/install-common.sh

install_system_deps() {
    if [ -e /etc/NIXOS ] || command -v nix >/dev/null 2>&1; then
        if command -v nix >/dev/null 2>&1; then
            echo "Nix/NixOS detected. Installing Sonata Desktop flake or dev dependencies..."
            if nix --extra-experimental-features "nix-command flakes" profile install "github:MehmetCanWT/sonata#sonata-desktop"; then
                echo "Installed sonata-desktop via Nix Flakes."
                exit 0
            fi
            echo "Nix profile install failed; falling back to system package manager..." >&2
        fi
    fi

    if command -v pacman >/dev/null 2>&1; then
        run_as_root pacman -S --needed --noconfirm \
            base-devel pkgconf openssl sqlite ca-certificates curl ffmpeg git mpv yt-dlp \
            wayland libxkbcommon libxcb libx11 vulkan-icd-loader alsa-lib libpulse fontconfig freetype2 dbus
    elif command -v apt-get >/dev/null 2>&1; then
        run_as_root apt-get update
        run_as_root apt-get install -y \
            build-essential pkg-config ca-certificates curl ffmpeg git mpv python3 \
            libwayland-dev libxkbcommon-dev libxkbcommon-x11-dev libxcb1-dev libxcb-render0-dev libxcb-shape0-dev libxcb-xfixes0-dev libx11-dev \
            libvulkan-dev libasound2-dev libpulse-dev libfontconfig1-dev libfreetype-dev \
            libdbus-1-dev libssl-dev libsqlite3-dev
        if ! run_as_root apt-get install -y yt-dlp; then
            echo "apt-get yt-dlp unavailable; installing standalone yt-dlp binary..." >&2
            install_standalone_ytdlp
        fi
    elif command -v dnf >/dev/null 2>&1; then
        if ! run_as_root dnf install -y \
            gcc gcc-c++ make pkgconf-pkg-config ca-certificates curl ffmpeg-free git mpv yt-dlp \
            wayland-devel libxkbcommon-devel libxkbcommon-x11-devel libxcb-devel libX11-devel \
            vulkan-loader-devel alsa-lib-devel pulseaudio-libs-devel fontconfig-devel freetype-devel \
            dbus-devel openssl-devel sqlite-devel; then
            run_as_root dnf install -y \
                gcc gcc-c++ make pkgconf-pkg-config ca-certificates curl ffmpeg git mpv yt-dlp \
                wayland-devel libxkbcommon-devel libxkbcommon-x11-devel libxcb-devel libX11-devel \
                vulkan-loader-devel alsa-lib-devel pulseaudio-libs-devel fontconfig-devel freetype-devel \
                dbus-devel openssl-devel sqlite-devel
        fi
    elif command -v zypper >/dev/null 2>&1; then
        run_as_root zypper --non-interactive install -y \
            gcc gcc-c++ make pkg-config ca-certificates curl ffmpeg git mpv yt-dlp \
            wayland-devel libxkbcommon-devel libxkbcommon-x11-devel libxcb-devel libX11-devel \
            vulkan-devel alsa-devel libpulse-devel fontconfig-devel freetype2-devel \
            dbus-1-devel libopenssl-devel sqlite3-devel
    else
        echo "Unsupported package manager. Install mpv, yt-dlp, ffmpeg, Wayland/X11/Vulkan/ALSA/PulseAudio/fontconfig/FreeType/D-Bus dev libraries, git, curl, and a C compiler first." >&2
        exit 1
    fi
}

install_sonata_desktop() {
    export PATH="${install_root}/bin:${HOME}/.cargo/bin:${PATH}"
    jobs="$(calc_build_jobs)"
    echo "Building Sonata GPUI Desktop with ${jobs} parallel jobs..."

    tmp_dir="$(mktemp -d)"
    git clone --depth=1 "${repo_url}" "${tmp_dir}/sonata"
    (
        cd "${tmp_dir}/sonata/crates/sonata-gpui"
        cargo build --release -j "${jobs}" -p sonata --bin sonata
    )

    install -Dm755 "${tmp_dir}/sonata/crates/sonata-gpui/target/release/sonata" "${install_root}/bin/sonata-desktop"
    if [ -d "${tmp_dir}/sonata/crates/sonata-gpui/assets/models" ]; then
        mkdir -p "${install_root}/bin/models"
        install -m644 "${tmp_dir}/sonata/crates/sonata-gpui/assets/models/"*.onnx "${install_root}/bin/models/"
    fi
    install -Dm644 "${tmp_dir}/sonata/assets/sonata-desktop.svg" "${install_root}/share/icons/hicolor/scalable/apps/sonata-desktop.svg"
    for size in 16 22 24 32 48 64 128 256 512; do
        icon_src="${tmp_dir}/sonata/crates/sonata-gpui/vendor/sonata/assets/linux/icons/hicolor/${size}x${size}/apps/sonata.png"
        if [ -f "${icon_src}" ]; then
            install -Dm644 "${icon_src}" "${install_root}/share/icons/hicolor/${size}x${size}/apps/sonata-desktop.png"
        fi
    done
    install -Dm644 "${tmp_dir}/sonata/assets/sonata-desktop.desktop" "${install_root}/share/applications/sonata-desktop.desktop"

    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "${install_root}/share/applications" >/dev/null 2>&1 || true
    fi
    if command -v gtk-update-icon-cache >/dev/null 2>&1; then
        gtk-update-icon-cache -q -t -f "${install_root}/share/icons/hicolor" >/dev/null 2>&1 || true
    fi
}

validate_repo_url
install_system_deps
verify_runtime_tools mpv ffmpeg yt-dlp
ensure_rust
install_sonata_desktop
ensure_profile_path

echo
echo "Sonata Desktop installed: ${install_root}/bin/sonata-desktop"
echo "Desktop launcher installed: ${install_root}/share/applications/sonata-desktop.desktop"
echo "Run it from your app launcher or with: sonata-desktop"
echo "If 'sonata-desktop' is not found in your current shell, run: export PATH=\"\$HOME/.local/bin:\$HOME/.cargo/bin:\$PATH\""
