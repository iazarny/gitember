#!/bin/bash

# Regenerates inst/flatpak/flathub/maven-sources.json: the list of Maven artifacts the
# Flathub build downloads up front, because the build itself runs without network.
# Run it on Linux whenever pom.xml or the runtime version in the manifest changes:
#
#   inst/flatpak/update-flathub.sh [git-ref]      # default: the tag named in the manifest
#
# The build of that ref runs inside the same Flatpak SDK (and so the same Maven) Flathub uses,
# with an empty local repository; whatever Maven downloads ends up in the list.
# Needs flatpak, python3 and git.

set -e

cd "$(dirname "$0")/../.."
FLATHUB=inst/flatpak/flathub
MANIFEST=${FLATHUB}/org.gitember.Gitember.yml

REF=${1:-$(sed -n 's/^ *tag: *//p' "$MANIFEST")}
RUNTIME_VERSION=$(sed -n "s/^runtime-version: *'\(.*\)'/\1/p" "$MANIFEST")
JDK=$(sed -n 's/^ *- org\.freedesktop\.Sdk\.Extension\.//p' "$MANIFEST")

flatpak remote-add --user --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
flatpak install --user -y --noninteractive flathub \
    "org.freedesktop.Sdk//${RUNTIME_VERSION}" \
    "org.freedesktop.Sdk.Extension.${JDK}//${RUNTIME_VERSION}"

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/src"
git archive "$REF" | tar -x -C "$WORK/src"

# Keep the mvn options the same as in the manifest.
flatpak run --user --share=network --filesystem="$WORK" --devel --command=sh \
    "org.freedesktop.Sdk//${RUNTIME_VERSION}" -c "
        . /usr/lib/sdk/${JDK}/enable.sh
        cd '$WORK/src'
        mvn --batch-mode --quiet -Dmaven.repo.local='$WORK/m2' -Dmaven.test.skip=true \
            -Dspring-boot.repackage.skip=true package"

python3 inst/flatpak/maven-sources.py "$WORK/m2" "$WORK/src/pom.xml" > "${FLATHUB}/maven-sources.json"

echo "Wrote ${FLATHUB}/maven-sources.json for ${REF}: $(grep -c '"url"' "${FLATHUB}/maven-sources.json") artifacts"
