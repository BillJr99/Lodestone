#!/usr/bin/env bash
# Lodestone releases, on the maintainer's machine.
#
#   tools/lodestone/release.sh bump [patch|minor|major]
#       Raise LODESTONE_VERSION (default: patch) and companion/VERSION-CODE (the phone app's build number, which must go
#       up with every release so each build installs over the last), add a CHANGES-LODESTONE.md line, and commit.
#   tools/lodestone/release.sh publish DIST_DIR [--prerelease|--final] [--from-tag]
#       Publish needs LODESTONE_PREVIOUS_COMPANION_CODE (the last published APK's versionCode, 0 for the
#       first): before anything is staged, the dist's one signed companion APK must verify against the
#       committed public pin, with its exact package and an increased versionCode, or nothing is published.
#       Publish an already built dist/lodestone-<version>/ folder (from release-build.sh) as GitHub release
#       v<version>. First copies this version's two firmware update files (lodestone-<v>-rx.ffw,
#       lodestone-<v>-tx.ffw) and a release/SHA256SUMS-<v> holding their checksum lines into the committed
#       top-level release/ folder (one file per version, never overwritten: refuses when a file for this
#       version is already there with different bytes) and commits them, then tags that commit, pushes the
#       tag, and uploads every file in DIST_DIR (the firmware images, the phone app, the install tools and
#       SHA256SUMS). The GitHub release is a prerelease by default, while the firmware is not bench-verified;
#       --final turns that off. --from-tag is for a tag run: the tag v<version> already exists on HEAD, so
#       this skips staging the release files, the commit and the tag push, and only uploads the assets. It
#       still refuses an unsigned app. Refuses when the version in DIST_DIR does not match LODESTONE_VERSION,
#       when either firmware update file is missing or another .ffw is in DIST_DIR, when the tag already exists
#       (unless --from-tag), or when the working tree has uncommitted changes (unless --from-tag). Needs `gh`
#       signed in to an account that can write the repository. The release notes list each asset with what it is.
#
# Build offline first, so GitHub Actions minutes are not used, for example in Docker (the owner's key folder is mounted
# read-only so the phone app is signed; without it the app is left out, or unsigned with --with-companion):
#   # Export LODESTONE_PREVIOUS_COMPANION_CODE from the previous published APK (0 for the first).
#   docker build -f tools/lodestone/Dockerfile.build -t lodestone-build . &&
#   docker run --rm -v "$PWD":/work -v "$HOME/Documents/lodestone-signing":/signing:ro -e LODESTONE_PREVIOUS_COMPANION_CODE lodestone-build bash tools/lodestone/release-build.sh
# The on-demand GitHub workflow (.github/workflows/lodestone-release.yml) runs the same build script when
# started by hand from the Actions tab; it never runs on its own.
set -euo pipefail
cd "$(dirname "$0")/../.."

version() { tr -d ' \n' < LODESTONE_VERSION; }

# One line per asset kind: what it is. Used for the release notes.
asset_line() {
    local f=$1 v=$2
    case "$f" in
        lodestone-"$v"-rx.btf) echo "the receive-only firmware image";;
        lodestone-"$v"-rx.ffw) echo "the receive-only firmware update file, with its flash parts (what the flash tool takes)";;
        lodestone-"$v"-tx.btf) echo "the transmit firmware image";;
        lodestone-"$v"-tx.ffw) echo "the transmit firmware update file, with its flash parts";;
        LodestoneCompanion-"$v".apk) echo "the Android app, Lodestone Companion, signed with the project's key: installs over the last release";;
        LodestoneCompanion-"$v"-unsigned.apk) echo "the Android app built WITHOUT the project's key: it will not install over a signed build";;
        COMPANION-BUILD.txt) echo "the app's version name and build number, and whether it is signed (the next build checks it)";;
        lodestone-install-tools-"$v".tar.gz) echo "the tools to back up your radio and flash this release from one archive (see INSTALL.md inside)";;
        lodestone-web-"$v".zip) echo "the browser simulator and its wasm: unpack it, serve the folder over HTTP and open index.html";;
        SHA256SUMS) echo "SHA-256 of every file here: check before you flash or install";;
        BUILD-INFO.txt) echo "the source commit, toolchain and build time";;
        LICENSE.md) echo "the licence, with its Required Notice";;
        THIRD-PARTY-LICENSES.md) echo "licences of the parts Lodestone is built from";;
        *) echo "another file of this release";;
    esac
}

case "${1:-}" in
bump)
    part=${2:-patch}
    IFS=. read -r ma mi pa <<< "$(version)"
    case "$part" in
        patch) pa=$((pa + 1));;
        minor) mi=$((mi + 1)); pa=0;;
        major) ma=$((ma + 1)); mi=0; pa=0;;
        *) echo "release: bump takes patch, minor or major" >&2; exit 2;;
    esac
    [ -z "$(git status --porcelain)" ] || { echo "release: commit or move your changes first" >&2; exit 3; }
    new="$ma.$mi.$pa"
    code=$(( $(tr -d ' \n' < companion/VERSION-CODE) + 1 ))
    echo "$new" > LODESTONE_VERSION
    echo "$code" > companion/VERSION-CODE
    echo "- Release $new: version bump (tools/lodestone/release.sh bump $part); phone app build $code." >> CHANGES-LODESTONE.md
    git add LODESTONE_VERSION companion/VERSION-CODE CHANGES-LODESTONE.md
    git commit -q -m "Lodestone $new"
    echo "version $new (phone app build $code) committed; build it, then: tools/lodestone/release.sh publish dist/lodestone-$new"
    ;;
publish)
    dist=${2:?usage: release.sh publish DIST_DIR [--prerelease|--final] [--from-tag]}
    prerelease=1
    from_tag=0
    for a in "${3:-}" "${4:-}"; do
        case "$a" in
            ""|--prerelease) ;;
            --final) prerelease=0;;
            --from-tag) from_tag=1;;
            *) echo "release: publish takes [--prerelease|--final] [--from-tag]" >&2; exit 2;;
        esac
    done
    v=$(version)
    [ "$(basename "$dist")" = "lodestone-$v" ] || { echo "release: $dist is not dist/lodestone-$v" >&2; exit 2; }
    [ -s "$dist/SHA256SUMS" ] || { echo "release: $dist has no SHA256SUMS (build with release-build.sh)" >&2; exit 2; }
    verified=$(python3 -B tools/lodestone/checks/check.py publish-list --dist "$dist")
    mapfile -t names <<< "$verified"
    assets=()
    for f in "${names[@]}"; do assets+=("$dist/$f"); done
    # Only this version's two firmware update files may enter release/: no stock firmware, backups or
    # other files (refuse any other .ffw in DIST_DIR outright, before anything is staged).
    for f in "${names[@]}"; do
        case "$f" in
            *.ffw) case "$f" in
                       lodestone-"$v"-rx.ffw|lodestone-"$v"-tx.ffw) ;;
                       *) echo "release: $f is not lodestone-$v-rx.ffw or lodestone-$v-tx.ffw; refusing" >&2; exit 2;;
                   esac;;
        esac
    done
    for f in "lodestone-$v-rx.ffw" "lodestone-$v-tx.ffw"; do
        case " ${names[*]} " in *" $f "*) ;; *) echo "release: $dist has no $f" >&2; exit 2;; esac
    done
    # Fail closed: a release must never carry an unsigned Companion APK. Without the signing
    # secrets the build cannot produce one marked signed, so the publish refuses instead.
    for f in "${names[@]}"; do
        case "$f" in
            *-unsigned.apk) echo "release: $f is an unsigned APK; refusing to publish it as signed" >&2; exit 2;;
        esac
    done
    if [ -f "$dist/COMPANION-BUILD.txt" ] && grep -q '^signed=no$' "$dist/COMPANION-BUILD.txt"; then
        echo "release: $dist/COMPANION-BUILD.txt says signed=no (unsigned APK); refusing to publish" >&2; exit 2
    fi
    # Fail closed before any mutation: the checksummed signed companion APK must match the committed
    # public certificate pin, exact package/versionName and an increased versionCode (SDK tools).
    python3 -B tools/lodestone/checks/check.py release --strict-signed --dist "$dist" \
        --previous-code "${LODESTONE_PREVIOUS_COMPANION_CODE:?LODESTONE_PREVIOUS_COMPANION_CODE is not set: publish needs the previous companion versionCode (0 for the first)}"
    if [ "$from_tag" = 1 ]; then
        # Tag run: HEAD must already be tagged v<version>. Skip staging, the release-files commit
        # and the tag push; still upload the assets below.
        case " $(git tag --points-at HEAD | tr '\n' ' ') " in *" v$v "*) ;; *) echo "release: --from-tag needs HEAD tagged v$v; bump first" >&2; exit 3;; esac
    else
    [ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "release: uncommitted changes" >&2; exit 3; }
    if git rev-parse -q --verify "refs/tags/v$v" >/dev/null; then echo "release: tag v$v exists; bump first" >&2; exit 3; fi
    # Stage this version's firmware update files and their checksum lines in release/ (committed, one
    # file per version). A file already there with the same bytes is kept; different bytes refuse.
    mkdir -p release
    staged=()
    for f in "lodestone-$v-rx.ffw" "lodestone-$v-tx.ffw"; do
        if [ -e "release/$f" ]; then
            cmp -s "$dist/$f" "release/$f" || { echo "release: release/$f already exists with different bytes; refusing" >&2; exit 3; }
        else
            cp "$dist/$f" "release/$f"
        fi
        staged+=("release/$f")
    done
    sums=$(mktemp)
    grep -E "[* ]lodestone-$v-(rx|tx)[.]ffw$" "$dist/SHA256SUMS" > "$sums" || true
    [ "$(wc -l < "$sums")" = 2 ] || { echo "release: $dist/SHA256SUMS does not hold both firmware update files" >&2; rm -f "$sums"; exit 2; }
    if [ -e "release/SHA256SUMS-$v" ]; then
        cmp -s "$sums" "release/SHA256SUMS-$v" || { echo "release: release/SHA256SUMS-$v already exists with different bytes; refusing" >&2; rm -f "$sums"; exit 3; }
    else
        cp "$sums" "release/SHA256SUMS-$v"
    fi
    rm -f "$sums"
    staged+=("release/SHA256SUMS-$v")
    git add -- "${staged[@]}"
    if ! git diff --cached --quiet; then
        git commit -q -m "Lodestone $v release files"
    fi
    git tag -a "v$v" -m "Lodestone $v"
    git push origin "v$v"
    fi
    notes=$(mktemp)
    {
        echo "**UNTESTED: Lodestone has never been tested on a real radio. Do not use it on a real radio. If you do, it is at your own risk: there is no warranty, and the author accepts no liability for damage, injury, license violations or legal trouble. Transmit only with a license for the band.**"
        echo
        echo "Lodestone $v: an unofficial build based on Ferrite for the Radtel RT-950 Pro. Not supported by the Ferrite project."
        echo
        echo '```'; cat "$dist/BUILD-INFO.txt"; echo '```'
        echo
        echo "Assets:"
        for f in "${names[@]}"; do echo "- \`$f\`: $(asset_line "$f" "$v")"; done
        echo
        echo "The firmware images are unsigned. Flashing changes your radio: back it up first and follow the README's flashing section, or use the install tools. Check SHA256SUMS before flashing or installing."
    } > "$notes"
    pre=()
    [ "$prerelease" = 1 ] && pre=(--prerelease)
    gh release create "v$v" "${assets[@]}" --title "Lodestone $v" --notes-file "$notes" "${pre[@]}"
    rm -f "$notes"
    ;;
*)
    sed -n '2,18p' "$0"; exit 2;;
esac
