#!/usr/bin/env bash
# Makes a release of the app: tests, a signed release APK in dist/, the version bump committed and
# tagged, and (if you say yes) a GitHub release with the APK attached.
#
# Usage:
#   scripts/release.sh <version>              e.g. 0.2.0: the whole release
#   scripts/release.sh --dry-run <version>    tests and the signed APK in dist/ only; no commit,
#                                             tag or GitHub release
#   scripts/release.sh --init-key             only create the release signing key (done once)
#
# Options: --skip-tests (with a version) skips the unit tests and lint.
# The keystore password is asked for, or taken from X3DLED_KEYSTORE_PASSWORD. --init-key offers
# X3DLED_NEW_KEYSTORE (else ~/.x3dled-release/x3dled-release.jks) as the keystore's place.
#
# Files:
#   android/keystore.properties      where the keystore is and its key alias (local, gitignored)
#   android/release-signing-cert.txt the release certificate's SHA-256 (committed); an APK signed
#                                    with any other key is refused, since phones would not
#                                    accept it as an update
#   android/version.properties       versionName and versionCode (committed with each release)
# More: docs/RELEASING.md

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="$REPO_ROOT/android"
KEY_CONFIG="$ANDROID_DIR/keystore.properties"
CERT_FILE="$ANDROID_DIR/release-signing-cert.txt"
VERSION_FILE="$ANDROID_DIR/version.properties"
DIST="$REPO_ROOT/dist"
APP_ID="com.reneclaus.x3dled"
KEY_ALIAS_DEFAULT="x3dled"

die() {
    echo "ERROR: $*" >&2
    exit 1
}
step() { printf "\n==> %s\n" "$1"; }

# True when there is a terminal to ask on (a readable /dev/tty is not enough without one).
have_tty() { (: </dev/tty) 2>/dev/null; }

ask() {
    if ! have_tty; then
        echo "  (no terminal to ask on; answering no)"
        return 1
    fi
    local reply
    read -r -p "  $1 [y/N] " reply </dev/tty
    [[ "$reply" =~ ^[Yy]([Ee][Ss])?$ ]]
}

prop() {
    # prop <file> <key>: the value of key=value in a properties file
    sed -n "s/^$2=//p" "$1" | head -n 1
}

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d' ' -f1
    else
        shasum -a 256 "$1" | cut -d' ' -f1
    fi
}

# Formats a hex digest as AB:CD:... for people to compare.
colon_hex() { echo "$1" | tr 'a-f' 'A-F' | sed 's/../&:/g; s/:$//'; }

in_container() {
    [ -f /.dockerenv ] || [ -n "${REMOTE_CONTAINERS:-}" ] || [ -n "${CODESPACES:-}" ] ||
        grep -qE 'docker|containerd|kubepods' /proc/1/cgroup 2>/dev/null
}

find_build_tool() {
    # find_build_tool <name>: the tool from the newest installed Android build-tools
    local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [ -z "$sdk" ] && [ -f "$ANDROID_DIR/local.properties" ]; then
        sdk="$(prop "$ANDROID_DIR/local.properties" sdk.dir)"
    fi
    [ -n "$sdk" ] || die "Android SDK not found; run scripts/setup.sh"
    local dir
    dir="$(ls -d "$sdk"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1)"
    [ -n "$dir" ] && [ -x "$dir/$1" ] || die "$1 not found in $sdk/build-tools; run scripts/setup.sh"
    echo "$dir/$1"
}

command -v keytool >/dev/null 2>&1 || die "keytool not found; it comes with the JDK (run scripts/setup.sh)"

# Reads the keystore password (or takes X3DLED_KEYSTORE_PASSWORD) and checks it opens the keystore.
unlock_keystore() {
    local ks="$1" alias="$2"
    if [ -z "${X3DLED_KEYSTORE_PASSWORD:-}" ]; then
        have_tty || die "no terminal to ask for the keystore password; set X3DLED_KEYSTORE_PASSWORD"
        read -r -s -p "  Keystore password: " X3DLED_KEYSTORE_PASSWORD </dev/tty
        echo
    fi
    export X3DLED_KEYSTORE_PASSWORD
    keytool -list -keystore "$ks" -storepass:env X3DLED_KEYSTORE_PASSWORD -alias "$alias" >/dev/null 2>&1 ||
        die "the password does not open $ks (or it has no key '$alias')"
}

# The SHA-256 of the key's certificate, lowercase hex without colons.
keystore_cert_sha256() {
    keytool -list -v -keystore "$1" -storepass:env X3DLED_KEYSTORE_PASSWORD -alias "$2" |
        sed -n 's/^[[:space:]]*SHA256: *//p' | head -n 1 | tr -d ':' | tr 'A-F' 'a-f'
}

expected_cert_sha256() {
    [ -f "$CERT_FILE" ] && sed -n 's/^SHA-256: *//p' "$CERT_FILE" | tr -d ':' | tr 'A-F' 'a-f'
}

write_cert_file() {
    cat >"$CERT_FILE" <<EOF
# SHA-256 fingerprint of the certificate that release APKs of x-3d-led are signed with.
# Phones only install an update signed with the same key. scripts/release.sh refuses to make a
# release signed with any other key. Check a downloaded APK with:
#   apksigner verify --print-certs x3dled-<version>.apk
SHA-256: $(colon_hex "$1")
EOF
}

print_backup_reminder() {
    local ks="$1"
    cat <<EOF

  Back up the keystore now, and keep the password in a password manager:
      $ks
  Without both, you can never publish an update that installs over this release: phones only
  accept updates signed with the same key. See docs/RELEASING.md, "Backing up the key".
EOF
}

# ---------------------------------------------------------------------------------------------
init_key() {
    step "Release signing key"
    if [ -f "$KEY_CONFIG" ]; then
        local ks
        ks="$(prop "$KEY_CONFIG" storeFile)"
        if [ -f "$ks" ]; then
            echo "  Already set up: $ks (alias $(prop "$KEY_CONFIG" keyAlias))."
            return 0
        fi
        echo "  android/keystore.properties points to $ks, which does not exist."
        echo "  If you have a backup of the keystore, put it back there (or edit storeFile) and rerun."
        if [ -f "$CERT_FILE" ]; then
            cat <<EOF

  Releases signed with that key exist (android/release-signing-cert.txt). A new key means
  phones with the app installed cannot update to your next release without uninstalling first,
  which deletes their scanned trees.
EOF
            local reply=""
            have_tty && read -r -p "  Type 'new key' to create a new key anyway: " reply </dev/tty
            [ "$reply" = "new key" ] || die "keeping the missing key; restore it from your backup"
        elif ! ask "Create a new key instead?"; then
            exit 1
        fi
    fi

    local default_ks="${X3DLED_NEW_KEYSTORE:-$HOME/.x3dled-release/x3dled-release.jks}"
    echo "  The keystore holds the private key every release is signed with. Keep it outside the"
    echo "  repository, somewhere that survives reinstalls, and back it up."
    if in_container; then
        echo "  You are in a container: its home folder is usually lost when the container is"
        echo "  rebuilt. Pick a folder on a mounted disk."
    fi
    local ks=""
    if have_tty; then
        read -r -p "  Keystore file [$default_ks]: " ks </dev/tty
    fi
    ks="${ks:-$default_ks}"
    ks="${ks/#\~/$HOME}"
    case "$ks" in
        /*) ;;
        *) ks="$PWD/$ks" ;;
    esac
    case "$ks" in
        "$REPO_ROOT"/*) die "the keystore must not be inside the repository ($REPO_ROOT)" ;;
    esac
    [ -e "$ks" ] && die "$ks already exists; to use it, write android/keystore.properties (see docs/RELEASING.md)"

    local name=""
    local default_name
    default_name="$(git -C "$REPO_ROOT" config user.name || true)"
    echo "  The certificate carries a name that anyone can read from the APK."
    if have_tty; then
        read -r -p "  Name for the certificate [$default_name]: " name </dev/tty
    fi
    name="${name:-$default_name}"
    [ -n "$name" ] || die "a name is needed for the certificate"
    # Commas, plus signs and the like are special in a distinguished name.
    local cn
    cn="$(printf '%s' "$name" | sed 's/[,+=<>#;"\\]/\\&/g')"

    if [ -z "${X3DLED_KEYSTORE_PASSWORD:-}" ]; then
        have_tty || die "no terminal to ask for a password; set X3DLED_KEYSTORE_PASSWORD"
        echo "  Choose a strong password (at least 12 characters) and save it in your password manager."
        local p1 p2
        while true; do
            read -r -s -p "  New keystore password: " p1 </dev/tty
            echo
            read -r -s -p "  Repeat it: " p2 </dev/tty
            echo
            if [ "$p1" != "$p2" ]; then
                echo "  They differ; try again."
            elif [ "${#p1}" -lt 12 ]; then
                echo "  Too short; use at least 12 characters."
            else
                break
            fi
        done
        X3DLED_KEYSTORE_PASSWORD="$p1"
    fi
    export X3DLED_KEYSTORE_PASSWORD

    mkdir -p "$(dirname "$ks")"
    chmod 700 "$(dirname "$ks")" 2>/dev/null || true
    # RSA 4096, valid about 27 years (Google Play wants validity past 2033).
    keytool -genkeypair -keystore "$ks" -storetype PKCS12 -alias "$KEY_ALIAS_DEFAULT" \
        -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=$cn" \
        -storepass:env X3DLED_KEYSTORE_PASSWORD >/dev/null
    chmod 600 "$ks"

    cat >"$KEY_CONFIG" <<EOF
# Where the release keystore is (local to this machine; never commit this file or the keystore).
# Written by scripts/release.sh --init-key.
storeFile=$ks
keyAlias=$KEY_ALIAS_DEFAULT
EOF
    local fp
    fp="$(keystore_cert_sha256 "$ks" "$KEY_ALIAS_DEFAULT")"
    write_cert_file "$fp"
    echo "  Created $ks"
    echo "  Certificate SHA-256: $(colon_hex "$fp")"
    echo "  Wrote android/keystore.properties (local) and android/release-signing-cert.txt (to commit;"
    echo "  the next release commits it)."
    print_backup_reminder "$ks"
}

# ---------------------------------------------------------------------------------------------
release() {
    local version="$1" dry="$2" skip_tests="$3"
    [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "version must look like 1.2.3, not '$version'"
    cd "$REPO_ROOT"

    step "Version"
    local cur_name cur_code code
    cur_name="$(prop "$VERSION_FILE" versionName)"
    cur_code="$(prop "$VERSION_FILE" versionCode)"
    git rev-parse -q --verify "refs/tags/v$version" >/dev/null && die "tag v$version already exists"
    if [ "$version" = "$cur_name" ]; then
        code="$cur_code"
    elif [ "$(printf '%s\n%s\n' "$cur_name" "$version" | sort -V | tail -n 1)" = "$version" ]; then
        code=$((cur_code + 1))
    else
        die "version $version is lower than the current $cur_name"
    fi
    echo "  $cur_name (code $cur_code) -> $version (code $code)"

    local branch
    branch="$(git rev-parse --abbrev-ref HEAD)"
    if [ "$dry" -eq 0 ]; then
        # The certificate file may be new from --init-key; the release commit adds it.
        [ -z "$(git status --porcelain -- . ':!android/release-signing-cert.txt')" ] || die "the working tree has uncommitted changes; commit or stash them first"
        if [ "$branch" != "main" ]; then
            ask "You are on '$branch', not main. Release from here anyway?" || exit 1
        fi
    fi

    step "Signing key"
    if [ ! -f "$KEY_CONFIG" ] || [ ! -f "$(prop "$KEY_CONFIG" storeFile)" ]; then
        echo "  No release key is set up on this machine."
        ask "Set one up now?" || exit 1
        init_key
    fi
    local ks alias
    ks="$(prop "$KEY_CONFIG" storeFile)"
    alias="$(prop "$KEY_CONFIG" keyAlias)"
    alias="${alias:-$KEY_ALIAS_DEFAULT}"
    echo "  $ks (alias $alias)"
    unlock_keystore "$ks" "$alias"
    local key_fp expected_fp
    key_fp="$(keystore_cert_sha256 "$ks" "$alias")"
    expected_fp="$(expected_cert_sha256 || true)"
    if [ -n "$expected_fp" ] && [ "$key_fp" != "$expected_fp" ]; then
        die "this keystore's certificate ($(colon_hex "$key_fp")) is not the one releases are signed with
       ($(colon_hex "$expected_fp"), android/release-signing-cert.txt)"
    fi
    [ -z "$expected_fp" ] && write_cert_file "$key_fp" && echo "  Wrote android/release-signing-cert.txt"

    cd "$ANDROID_DIR"
    if [ "$skip_tests" -eq 0 ]; then
        step "Tests and lint"
        ./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:lintDebug
        echo "  Passed."
    fi

    step "Signed release APK"
    X3DLED_KEYSTORE="$ks" X3DLED_KEY_ALIAS="$alias" ./gradlew --console=plain -q :app:assembleRelease \
        -Px3dled.versionName="$version" -Px3dled.versionCode="$code"
    local apk="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
    [ -f "$apk" ] || die "no signed APK at $apk"

    step "Checking the APK"
    local apksigner aapt badging apk_fp
    apksigner="$(find_build_tool apksigner)"
    aapt="$(find_build_tool aapt)"
    apk_fp="$("$apksigner" verify --print-certs "$apk" |
        sed -n 's/^Signer #1 certificate SHA-256 digest: *//p' | head -n 1)"
    [ "$apk_fp" = "$key_fp" ] || die "the APK is signed with $apk_fp, not the release key"
    badging="$("$aapt" dump badging "$apk")"
    echo "$badging" | grep -q "^package: name='$APP_ID' versionCode='$code' versionName='$version'" ||
        die "unexpected package line: $(echo "$badging" | head -n 1)"
    echo "$badging" | grep -q '^application-debuggable' && die "the release APK is debuggable"
    echo "  $APP_ID $version (code $code), signed with $(colon_hex "$key_fp")"

    mkdir -p "$DIST"
    local out="$DIST/x3dled-$version.apk"
    cp "$apk" "$out"
    local apk_sha
    apk_sha="$(sha256_of "$out")"
    echo "$apk_sha  x3dled-$version.apk" >"$out.sha256"
    echo "  $out"
    echo "  $(du -h "$out" | cut -f1), SHA-256 $apk_sha"

    local notes="$DIST/release-notes-$version.md"
    local prev_tag changes
    prev_tag="$(git -C "$REPO_ROOT" describe --tags --abbrev=0 --match 'v[0-9]*' 2>/dev/null || true)"
    if [ -n "$prev_tag" ]; then
        changes="$(git -C "$REPO_ROOT" log --no-merges --format='- %s' "$prev_tag"..HEAD | grep -v '^- Release ' || true)"
        [ -n "$changes" ] || changes="- No changes since $prev_tag."
    else
        changes="- First release."
    fi
    cat >"$notes" <<EOF
> [!CAUTION]
> **Flashing lights.** Scanning makes the lights flash rapidly (30 times a second), and some
> animations strobe. See the warning in the [README](https://github.com/reneclaus/x-3d-led#readme).

## Install

1. On your Android phone (Android 8.0 or newer), download \`x3dled-$version.apk\` below.
2. Open it, and allow installing apps from this source when Android asks.

To update, install the new APK over the old one; your scanned trees are kept.

## Changes

$changes

## Verify the download (optional)

- APK SHA-256: \`$apk_sha\`
- Signing certificate SHA-256: \`$(colon_hex "$key_fp")\`
  (check with \`apksigner verify --print-certs x3dled-$version.apk\`)
EOF
    echo "  Release notes: $notes"

    if [ "$dry" -eq 1 ]; then
        step "Dry run done"
        echo "  Nothing was committed or tagged. Install on a phone with:"
        echo "      adb install -r $out"
        return 0
    fi

    step "Commit and tag"
    cd "$REPO_ROOT"
    cat >"$VERSION_FILE" <<EOF
# The app version. scripts/release.sh updates this when it makes a release.
versionName=$version
versionCode=$code
EOF
    git add "$VERSION_FILE" "$CERT_FILE"
    git commit -q -m "Release $version"
    git tag -a "v$version" -m "x-3d-led $version"
    echo "  Committed 'Release $version' and tagged v$version (not pushed)."

    step "Publish on GitHub"
    local remote_url
    remote_url="$(git remote get-url origin 2>/dev/null || true)"
    echo "  This pushes '$branch' and tag v$version to origin ($remote_url) and creates a GitHub"
    echo "  release with the APK and its checksum. Edit $notes first if you like."
    if ! ask "Publish now?"; then
        cat <<EOF
  Not published. Later:
      git push origin $branch v$version
      gh release create v$version "$out" "$out.sha256" --title "x-3d-led $version" --notes-file "$notes" --verify-tag
  To undo the release commit and tag instead:
      git tag -d v$version && git reset --hard HEAD~1
EOF
        return 0
    fi
    command -v gh >/dev/null 2>&1 || die "the GitHub CLI (gh) is not installed; publish with the commands in docs/RELEASING.md"
    gh auth status >/dev/null 2>&1 || die "gh is not logged in; run 'gh auth login' and rerun the commands in docs/RELEASING.md"
    git push origin "$branch" "v$version"
    gh release create "v$version" "$out" "$out.sha256" --title "x-3d-led $version" \
        --notes-file "$notes" --verify-tag
    echo "  Published."
}

# ---------------------------------------------------------------------------------------------
DRY=0
SKIP_TESTS=0
INIT_KEY=0
VERSION=""
for arg in "$@"; do
    case "$arg" in
        --dry-run) DRY=1 ;;
        --skip-tests) SKIP_TESTS=1 ;;
        --init-key) INIT_KEY=1 ;;
        -h | --help)
            sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        -*) die "unknown option $arg (try --help)" ;;
        *)
            [ -z "$VERSION" ] || die "only one version, please"
            VERSION="$arg"
            ;;
    esac
done

if [ "$INIT_KEY" -eq 1 ]; then
    [ -z "$VERSION" ] || die "--init-key takes no version"
    init_key
    exit 0
fi
[ -n "$VERSION" ] || die "give the version to release, e.g. scripts/release.sh 0.2.0 (try --help)"
release "$VERSION" "$DRY" "$SKIP_TESTS"
