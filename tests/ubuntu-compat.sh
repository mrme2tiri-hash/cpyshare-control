#!/usr/bin/env bash
# Run from the checkout. Disposable containers, no device or host mounts.
set -euo pipefail
cd "$(dirname "$0")/.."
if (( $# == 0 )); then set -- 22.04 24.04; fi
for version in "$@"; do
    echo "Ubuntu $version"
    git ls-files -z | tar --null -T - -cf - | docker run --rm -i "ubuntu:$version" bash -ec '
        mkdir /app && cd /app && tar xf -
        apt-get update -qq
        DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
            python3 openssl ca-certificates pulseaudio-utils git >/dev/null
        python3 --version
        pactl --version
        source packaging/dependencies.sh
        manager=$(detect_manager)
        test "$manager" = apt-get
        audio=1 webcam=1
        probe_dependencies
        apt-get -s --no-install-recommends --no-remove install "${packages[@]}" >/dev/null
        chmod -R a+rX /app
        mkdir -p /tmp/test-home && chown nobody /tmp/test-home
        runuser -u nobody -- env HOME=/tmp/test-home python3 -B -m unittest discover -s tests -p "test_*.py"
    '
done
