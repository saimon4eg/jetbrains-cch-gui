#!/usr/bin/env bash
# Release script for CCH GUI
# Usage: ./release.sh [--dry-run]
# Requires: gh CLI (github.com/cli/cli) authenticated and buildPlugin completed
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
DRY_RUN=false
[[ "${1:-}" == "--dry-run" ]] && DRY_RUN=true

# Read version from build.gradle
VERSION=$(grep "^version = " "$PROJECT_DIR/build.gradle" | sed "s/version = '\(.*\)'/\1/")
TAG="v${VERSION}"
ZIP=$(ls "$PROJECT_DIR/build/distributions/idea-cch-gui-"*.zip 2>/dev/null | head -1)

if [[ -z "$ZIP" ]]; then
    echo "ERROR: No zip found in build/distributions/. Run ./gradlew buildPlugin first."
    exit 1
fi

echo "Version: $VERSION"
echo "Tag:     $TAG"
echo "Zip:     $ZIP"

if $DRY_RUN; then
    echo "[DRY RUN] would create tag $TAG and GitHub Release"
    exit 0
fi

# Create and push tag
cd "$PROJECT_DIR"
git tag -a "$TAG" -m "Release $TAG"
git push origin "$TAG"

# Create GitHub Release
gh release create "$TAG" "$ZIP" \
    --title "CCH GUI $TAG" \
    --notes "CCH GUI (Claude · Codex · Hermes) release $TAG.

Install: Settings → Plugins → ⚙️ → Install Plugin from Disk → this zip."
echo "Release $TAG created: https://github.com/saimon4eg/jetbrains-cch-gui/releases/tag/$TAG"
