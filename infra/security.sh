#!/usr/bin/env bash
set -euo pipefail

tools="$(mktemp -d)"
export TRIVY_CACHE_DIR="$tools/cache"
export TRIVY_DISABLE_TELEMETRY=true TRIVY_SKIP_VERSION_CHECK=true
fetch() {
  curl -fsSL --retry 3 -o "$tools/$1.tgz" "$2"
  printf '%s  %s\n' "$3" "$tools/$1.tgz" | sha256sum --check --status
  tar -xzf "$tools/$1.tgz" -C "$tools" "$1"
}

fetch gitleaks https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_linux_x64.tar.gz \
  551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb
mkdir "$tools/source" "$tools/app"
git ls-files --cached --others --exclude-standard -z | tar --null -T - -cf - | tar -xf - -C "$tools/source"
"$tools/gitleaks" dir "$tools/source" --redact=100 --no-banner

fetch trivy https://github.com/aquasecurity/trivy/releases/download/v0.77.0/trivy_0.77.0_Linux-64bit.tar.gz \
  c9504e6ff8184b91e8e7266c84ad8538f76347f1e5488e07cb083855883cd9a6
"$tools/trivy" rootfs --download-db-only --no-progress --timeout 5m
"$tools/trivy" rootfs --download-java-db-only --no-progress --timeout 5m
cp build/libs/orders.jar "$tools/app/"
"$tools/trivy" rootfs --offline-scan --scanners vuln --skip-java-db-update --skip-db-update \
  --list-all-pkgs --severity HIGH,CRITICAL --format json --output build/trivy.json "$tools/app"
python3 infra/quality.py --vulnerabilities build/trivy.json
