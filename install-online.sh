#!/usr/bin/env bash
# Standalone downloader. The selected checkout supplies the normal installer.
set -euo pipefail

repo=
branch=master
method=git
options=()
for arg in "$@"; do
    case "$arg" in
        --git|--ssh|--curl|--gh) method=${arg#--} ;;
        --check|--yes|-y|--with-webcam|--with-audio-share) options+=("$arg") ;;
        --help|-h)
            echo 'Usage: bash install-online.sh OWNER/REPO [--git|--ssh|--curl|--gh] [install.sh options]'
            echo 'Use Git HTTPS (default), Git SSH, curl or the signed-in GitHub CLI.'
            echo 'Installer options: --check --with-audio-share --with-webcam --yes'
            exit 0 ;;
        -*) echo "Unknown option $arg. Use --help." >&2; exit 2 ;;
        *)
            if [[ -n $repo ]]; then echo "Specify only one repository." >&2; exit 2; fi
            repo=$arg ;;
    esac
done

if [[ ! $repo =~ ^[a-zA-Z0-9][a-zA-Z0-9-]*/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$ ]]; then
    echo "Specify a GitHub repository as OWNER/REPO. Use --help for options." >&2
    exit 2
fi
if [[ -f /.flatpak-info || $EUID == 0 || $(uname -s) != Linux ]]; then
    echo "Use a Linux desktop terminal outside Flatpak as your normal user." >&2
    exit 1
fi

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
src="$work/source"
echo "Fetching $repo ($branch) using $method"
case $method in
    git|ssh)
        url="https://github.com/$repo.git"
        if [[ $method == ssh ]]; then url="git@github.com:$repo.git"; fi
        git clone --depth 1 --single-branch --branch "$branch" -- "$url" "$src"
        ;;
    curl|gh)
        archive="$work/source.tar.gz"
        path="repos/$repo/tarball/$branch"
        if [[ $method == gh ]]; then
            gh api --hostname github.com "$path" > "$archive"
        else
            # Anonymous downloads only. Private access stays with Git or gh.
            curl -q --fail --silent --show-error --location \
                --proto '=https' --proto-redir '=https' --connect-timeout 15 \
                --max-time 180 --retry 2 --output "$archive" "https://api.github.com/$path" || {
                echo "Download failed. For private repositories, try --git, --ssh or --gh." >&2
                exit 1
            }
        fi
        mkdir "$src"
        tar --extract --gzip --file "$archive" --directory "$src" \
            --strip-components=1 --no-same-owner --no-same-permissions
        ;;
esac

for item in install.sh uninstall.py bootstrap.sh packaging/dependencies.sh Cargo.lock companion/cpyshare-companion.apk; do
    if [[ ! -f "$src/$item" || ! -s "$src/$item" || -L "$src/$item" ]]; then
        echo "Incomplete cpyshare control source. Missing or invalid $item." >&2
        exit 1
    fi
done
bash "$src/install.sh" "${options[@]}"
