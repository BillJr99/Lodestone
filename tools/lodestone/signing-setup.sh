#!/usr/bin/env bash
# Lodestone Companion: the owner's signing-key steps. THE OWNER RUNS THIS, on their own machine. No agent, build script
# or CI job ever runs it, and nothing here prints a password.
#
# Why a key: Android installs an update over an app only when both are signed with the same key, so every release of
# the companion app is signed with ONE key, made once and kept outside the source. Lose the key and
# the app can never be updated in place again: back the folder up.
#
#   tools/lodestone/signing-setup.sh create
#       Makes ~/Documents/lodestone-signing (mode 700) holding lodestone-companion.jks (RSA 4096, valid 30 years) and
#       signing.properties (storePassword, keyAlias, keyPassword; the passwords are random, read from /dev/urandom,
#       and never printed). Also writes cert-sha256.txt, the key's public fingerprint, and prints that one line.
#       Refuses when a key is already there. LODESTONE_SIGNING_DIR changes the folder.
#
#   tools/lodestone/signing-setup.sh install-local REPO
#       Copies the two key files into REPO/keystore/ (mode 700, files 600; git ignores the folder), and the public
#       fingerprint into REPO/companion/SIGNING-CERT-SHA256 (commit that one: the build refuses any other key).
#       Use it for a checkout where you build without Docker's mount, for example CI-like local runs.
#
#   tools/lodestone/signing-setup.sh install-x
#       The build host and the X copy of the repository take the key too (copy, never a git push). It prints the exact
#       commands for you to review and run; with --run it runs them through the X job mechanism. Settings come from
#       LODESTONE_BUILD_HOST (ssh name of the build host), LODESTONE_X_REPO (the repository folder on X).
#
#   tools/lodestone/signing-setup.sh push-ci
#       Sets the two GitHub Actions secrets on BillJr99/Lodestone (LODESTONE_KEYSTORE_B64 and
#       LODESTONE_SIGNING_PROPERTIES) from the folder's files, through gh's standard input: nothing is echoed or put
#       on a command line. Needs gh signed in with permission to write the repository's secrets.
set -euo pipefail

DIR="${LODESTONE_SIGNING_DIR:-$HOME/Documents/lodestone-signing}"
JKS=lodestone-companion.jks
PROPS=signing.properties
ALIAS=lodestone-companion
SLUG="${LODESTONE_GH_REPO:-BillJr99/Lodestone}"

die() { echo "signing-setup: $*" >&2; exit 1; }

have_key() { [ -f "$DIR/$JKS" ] && [ -f "$DIR/$PROPS" ]; }

random_secret() { head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32; }

cmd_create() {
    if [ -e "$DIR/$JKS" ] || [ -e "$DIR/$PROPS" ]; then
        die "a key already exists in $DIR; it is never replaced (a new key could not update installed apps)"
    fi
    command -v keytool >/dev/null || die "keytool is not installed (a JDK is needed on this machine, once)"
    umask 077
    mkdir -p "$DIR"; chmod 700 "$DIR"
    local pass; pass=$(random_secret)
    [ "${#pass}" -ge 24 ] || die "could not read random bytes"
    # The password reaches keytool through its standard input prompt, never a command line (which others can see).
    printf '%s\n%s\n' "$pass" "$pass" | keytool -genkeypair -v -keystore "$DIR/$JKS" -alias "$ALIAS" -keyalg RSA -keysize 4096 \
        -validity 10950 -dname "CN=Lodestone Companion, O=Lodestone" -storetype PKCS12 >/dev/null 2>&1 \
        || { rm -f "$DIR/$JKS"; die "keytool failed"; }
    # PKCS12 uses one password for the store and the key.
    {
        echo "storePassword=$pass"
        echo "keyAlias=$ALIAS"
        echo "keyPassword=$pass"
    } > "$DIR/$PROPS"
    chmod 600 "$DIR/$JKS" "$DIR/$PROPS"
    # Only the public fingerprint is printed or kept in a readable place.
    printf '%s\n' "$pass" | keytool -list -v -keystore "$DIR/$JKS" -alias "$ALIAS" 2>/dev/null \
        | sed -n 's/^[[:space:]]*SHA256:[[:space:]]*//p' | tr -d ':' | tr 'A-F' 'a-f' | head -1 > "$DIR/cert-sha256.txt"
    pass=""
    chmod 644 "$DIR/cert-sha256.txt"
    echo "Created the Lodestone Companion signing key in $DIR (mode 700). Back that folder up somewhere safe."
    echo "Public certificate SHA-256: $(cat "$DIR/cert-sha256.txt")"
    echo "Next: install-local REPO, install-x, push-ci (see this script's header)."
}

cmd_install_local() {
    local repo="${1:-}"; [ -n "$repo" ] && [ -d "$repo/companion" ] || die "usage: install-local REPO (a Lodestone checkout)"
    have_key || die "no key in $DIR: run create first"
    umask 077
    mkdir -p "$repo/keystore"; chmod 700 "$repo/keystore"
    cp "$DIR/$JKS" "$DIR/$PROPS" "$repo/keystore/"
    chmod 600 "$repo/keystore/$JKS" "$repo/keystore/$PROPS"
    if [ -s "$DIR/cert-sha256.txt" ]; then cp "$DIR/cert-sha256.txt" "$repo/companion/SIGNING-CERT-SHA256"; chmod 644 "$repo/companion/SIGNING-CERT-SHA256"; fi
    echo "Installed the key into $repo/keystore/ (git ignores it) and the public fingerprint into companion/SIGNING-CERT-SHA256."
    echo "Commit companion/SIGNING-CERT-SHA256 so every build can check it signs with this key and no other."
}

cmd_install_x() {
    local host="${LODESTONE_BUILD_HOST:-}" xrepo="${LODESTONE_X_REPO:-}" run=0
    [ "${1:-}" = "--run" ] && run=1
    have_key || die "no key in $DIR: run create first"
    [ -n "$host" ] || die "set LODESTONE_BUILD_HOST to the build host's ssh name"
    [ -n "$xrepo" ] || die "set LODESTONE_X_REPO to the repository folder on X"
    local steps=(
        "ssh $host 'mkdir -p ~/Documents/lodestone-signing && chmod 700 ~/Documents/lodestone-signing'"
        "scp -p $DIR/$JKS $DIR/$PROPS $DIR/cert-sha256.txt $host:Documents/lodestone-signing/"
        "ssh $host 'chmod 600 ~/Documents/lodestone-signing/$JKS ~/Documents/lodestone-signing/$PROPS'"
        "bash ~/bin/xrun.sh 'mkdir -p $xrepo/keystore && chmod 700 $xrepo/keystore'   # then copy the two files in (xrun's own copy step)"
    )
    echo "These put the key on the build host (the offline build mounts it read-only) and under keystore/ in the X checkout (git ignores both):"
    printf '  %s\n' "${steps[@]}"
    if [ "$run" = 1 ]; then
        echo "Running them now (the key files are copied, never committed or pushed)."
        ssh "$host" 'mkdir -p ~/Documents/lodestone-signing && chmod 700 ~/Documents/lodestone-signing'
        scp -p "$DIR/$JKS" "$DIR/$PROPS" "$DIR/cert-sha256.txt" "$host:Documents/lodestone-signing/"
        ssh "$host" "chmod 600 ~/Documents/lodestone-signing/$JKS ~/Documents/lodestone-signing/$PROPS"
        echo "Build host done. The X copy needs the two files in $xrepo/keystore/: copy them with your usual X file step."
    else
        echo "Review them, then run them by hand, or rerun with: install-x --run"
    fi
}

cmd_push_ci() {
    command -v gh >/dev/null || die "gh is not installed"
    have_key || die "no key in $DIR: run create first"
    # base64 -w0 is one line; gh reads each secret from standard input, so nothing is on a command line or in output.
    base64 -w0 < "$DIR/$JKS" | gh secret set LODESTONE_KEYSTORE_B64 --repo "$SLUG" >/dev/null
    gh secret set LODESTONE_SIGNING_PROPERTIES --repo "$SLUG" < "$DIR/$PROPS" >/dev/null
    echo "Set LODESTONE_KEYSTORE_B64 and LODESTONE_SIGNING_PROPERTIES on $SLUG."
}

case "${1:-}" in
    create) cmd_create;;
    install-local) shift; cmd_install_local "$@";;
    install-x) shift; cmd_install_x "$@";;
    push-ci) cmd_push_ci;;
    *) sed -n '2,32p' "$0"; exit 2;;
esac
