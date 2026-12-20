#!/usr/bin/env bash
# Makes a release of the app: tests, a signed release APK in dist/, the version bump committed and
# tagged, and (if you say yes) a GitHub release with the APK attached.
#
# Usage:
#   scripts/release.sh <version>              e.g. 0.2.0: the whole release
#   scripts/release.sh --dry-run <version>    tests and the signed APK in dist/ only; no commit,
#                                             tag or GitHub release
#   scripts/release.sh --publish <version>    publish a release that is already tagged (for example
#                                             when gh was not logged in): pushes the tag and
#                                             creates the GitHub release, rebuilding the APK from
#                                             the tag if dist/ does not have it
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
# The release key, unlocked: KS, ALIAS and KEY_FP (its certificate's SHA-256).
KS=""
ALIAS=""
KEY_FP=""
load_key() {
    # load_key <expected certificate SHA-256, or empty>
    local expected_fp="$1"
    step "Signing key"
    if [ ! -f "$KEY_CONFIG" ] || [ ! -f "$(prop "$KEY_CONFIG" storeFile)" ]; then
        echo "  No release key is set up on this machine."
        ask "Set one up now?" || exit 1
        init_key
    fi
    KS="$(prop "$KEY_CONFIG" storeFile)"
    ALIAS="$(prop "$KEY_CONFIG" keyAlias)"
    ALIAS="${ALIAS:-$KEY_ALIAS_DEFAULT}"
    echo "  $KS (alias $ALIAS)"
    unlock_keystore "$KS" "$ALIAS"
    KEY_FP="$(keystore_cert_sha256 "$KS" "$ALIAS")"
    if [ -n "$expected_fp" ] && [ "$KEY_FP" != "$expected_fp" ]; then
        die "this keystore's certificate ($(colon_hex "$KEY_FP")) is not the one releases are signed with
       ($(colon_hex "$expected_fp"), android/release-signing-cert.txt)"
    fi
}

# Builds the signed release APK in the Android project given; sets BUILT_APK.
BUILT_APK=""
build_apk() {
    # build_apk <android dir> <version> <version code>
    step "Signed release APK"
    (cd "$1" && X3DLED_KEYSTORE="$KS" X3DLED_KEY_ALIAS="$ALIAS" ./gradlew --console=plain -q \
        :app:assembleRelease -Px3dled.versionName="$2" -Px3dled.versionCode="$3")
    BUILT_APK="$1/app/build/outputs/apk/release/app-release.apk"
    [ -f "$BUILT_APK" ] || die "no signed APK at $BUILT_APK"
}

# True when the APK is the release of this version: signed with the certificate given, the right
# package and version, not debuggable. Says what is wrong otherwise.
check_apk() {
    # check_apk <apk> <version> <version code> <certificate SHA-256>
    local apk="$1" version="$2" code="$3" fp="$4"
    local apksigner aapt badging apk_fp
    apksigner="$(find_build_tool apksigner)"
    aapt="$(find_build_tool aapt)"
    apk_fp="$("$apksigner" verify --print-certs "$apk" 2>/dev/null |
        sed -n 's/^Signer #1 certificate SHA-256 digest: *//p' | head -n 1 || true)"
    if [ "$apk_fp" != "$fp" ]; then
        echo "  $(basename "$apk") is not signed with the release key (${apk_fp:-no valid signature})"
        return 1
    fi
    badging="$("$aapt" dump badging "$apk")"
    if ! echo "$badging" | grep -q "^package: name='$APP_ID' versionCode='$code' versionName='$version'"; then
        echo "  $(basename "$apk") is not $APP_ID $version (code $code): $(echo "$badging" | head -n 1)"
        return 1
    fi
    if echo "$badging" | grep -q '^application-debuggable'; then
        echo "  $(basename "$apk") is debuggable"
        return 1
    fi
    echo "  $APP_ID $version (code $code), signed with $(colon_hex "$fp")"
}

# Copies the APK to dist/ with its checksum file.
copy_to_dist() {
    # copy_to_dist <apk> <version>
    mkdir -p "$DIST"
    local out="$DIST/x3dled-$2.apk"
    cp "$1" "$out"
    write_checksum "$out"
    echo "  $out ($(du -h "$out" | cut -f1))"
}

write_checksum() {
    echo "$(sha256_of "$1")  $(basename "$1")" >"$1.sha256"
}

# Drafts the release notes; the changes are the commits after the previous release tag.
write_notes() {
    # write_notes <version> <apk> <certificate SHA-256> <last commit of the release>
    local version="$1" apk="$2" fp="$3" end="$4"
    local notes="$DIST/release-notes-$version.md"
    local prev_tag changes
    prev_tag="$(git -C "$REPO_ROOT" describe --tags --abbrev=0 --match 'v[0-9]*' "$end" 2>/dev/null || true)"
    if [ -n "$prev_tag" ]; then
        changes="$(git -C "$REPO_ROOT" log --no-merges --format='- %s' "$prev_tag..$end" | grep -v '^- Release ' || true)"
        [ -n "$changes" ] || changes="- No changes since $prev_tag."
    else
        changes="- First release."
    fi
    cat >"$notes" <<NOTES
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

- APK SHA-256: \`$(sha256_of "$apk")\`
- Signing certificate SHA-256: \`$(colon_hex "$fp")\`
  (check with \`apksigner verify --print-certs x3dled-$version.apk\`)
NOTES
    echo "  Release notes: $notes"
}

# Why gh cannot publish right now, or nothing when it can.
gh_problem() {
    if ! command -v gh >/dev/null 2>&1; then
        echo "the GitHub CLI (gh) is not installed"
    elif ! gh auth status >/dev/null 2>&1; then
        echo "gh is not logged in (run 'gh auth login')"
    fi
}

# git with gh's GitHub login as its only credential helper, for the commands that talk to origin.
# The configured helper may not work: VS Code dev containers forward credentials from the editor,
# and that link can be down ("connection refused" on localhost) while gh is logged in. Remotes
# that are not https://github.com ignore the helper.
origin_git() {
    GIT_TERMINAL_PROMPT=0 git -c credential.helper= -c 'credential.helper=!gh auth git-credential' "$@"
}

# Pushes the release's tag (and the current branch, if it contains the tag) and creates the
# GitHub release with the APK and its checksum, after asking.
publish() {
    # publish <version>
    local version="$1"
    local tag="v$version"
    local out="$DIST/x3dled-$version.apk"
    local notes="$DIST/release-notes-$version.md"
    step "Publish on GitHub"
    local problem
    problem="$(gh_problem)"
    if [ -n "$problem" ]; then
        echo "  Not published: $problem."
        echo "  When that is fixed, publish with: scripts/release.sh --publish $version"
        return 1
    fi
    if gh release view "$tag" >/dev/null 2>&1; then
        echo "  GitHub already has a release $tag; nothing to do."
        return 0
    fi
    # The tag may already be on origin (an earlier publish that pushed but did not finish).
    local remote_tags remote_commit tag_commit
    remote_tags="$(origin_git ls-remote --tags origin)" || die "cannot reach origin to check for $tag"
    remote_commit="$(echo "$remote_tags" | awk -v r="refs/tags/$tag^{}" '$2 == r { print $1 }')"
    [ -n "$remote_commit" ] || remote_commit="$(echo "$remote_tags" | awk -v r="refs/tags/$tag" '$2 == r { print $1 }')"
    tag_commit="$(git rev-parse "$tag^{commit}")"
    local branch refs=()
    branch="$(git rev-parse --abbrev-ref HEAD)"
    if [ "$branch" != "HEAD" ] && git merge-base --is-ancestor "$tag" HEAD; then
        refs+=("$branch")
    fi
    if [ -z "$remote_commit" ]; then
        refs+=("$tag")
    elif [ "$remote_commit" = "$tag_commit" ]; then
        echo "  origin already has $tag."
    else
        die "origin has a different $tag (commit $remote_commit, here $tag_commit); sort that out by hand"
    fi
    if [ "${#refs[@]}" -gt 0 ]; then
        echo "  This pushes ${refs[*]} to origin ($(git remote get-url origin 2>/dev/null || echo '?')) and"
        echo "  creates the GitHub release $tag with the APK and its checksum."
    else
        echo "  This creates the GitHub release $tag with the APK and its checksum."
    fi
    echo "  Edit $notes first if you like."
    if ! ask "Publish now?"; then
        echo "  Not published. Later: scripts/release.sh --publish $version"
        echo "  To undo the release instead: git tag -d $tag, and drop its 'Release $version' commit."
        return 0
    fi
    [ "${#refs[@]}" -eq 0 ] || origin_git push origin "${refs[@]}"
    gh release create "$tag" "$out" "$out.sha256" --title "x-3d-led $version" \
        --notes-file "$notes" --verify-tag
    echo "  Published."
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
    if git rev-parse -q --verify "refs/tags/v$version" >/dev/null; then
        die "tag v$version already exists. If its GitHub release is missing, publish it with:
       scripts/release.sh --publish $version"
    fi
    if [ "$version" = "$cur_name" ]; then
        code="$cur_code"
    elif [ "$(printf '%s\n%s\n' "$cur_name" "$version" | sort -V | tail -n 1)" = "$version" ]; then
        code=$((cur_code + 1))
    else
        die "version $version is lower than the current $cur_name"
    fi
    echo "  $cur_name (code $cur_code) -> $version (code $code)"

    if [ "$dry" -eq 0 ]; then
        # The certificate file may be new from --init-key; the release commit adds it.
        [ -z "$(git status --porcelain -- . ':!android/release-signing-cert.txt')" ] || die "the working tree has uncommitted changes; commit or stash them first"
        local branch
        branch="$(git rev-parse --abbrev-ref HEAD)"
        if [ "$branch" != "main" ]; then
            ask "You are on '$branch', not main. Release from here anyway?" || exit 1
        fi
        local problem
        problem="$(gh_problem)"
        if [ -n "$problem" ]; then
            echo "  Note: $problem, so this release can be committed and tagged but not published."
            echo "  You can publish it later with: scripts/release.sh --publish $version"
            ask "Continue anyway?" || exit 1
        fi
    fi

    local expected_fp
    expected_fp="$(expected_cert_sha256 || true)"
    load_key "$expected_fp"
    [ -z "$expected_fp" ] && write_cert_file "$KEY_FP" && echo "  Wrote android/release-signing-cert.txt"

    if [ "$skip_tests" -eq 0 ]; then
        step "Tests and lint"
        (cd "$ANDROID_DIR" && ./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:lintDebug)
        echo "  Passed."
    fi

    build_apk "$ANDROID_DIR" "$version" "$code"
    step "Checking the APK"
    check_apk "$BUILT_APK" "$version" "$code" "$KEY_FP" || die "the built APK failed its check"
    copy_to_dist "$BUILT_APK" "$version"
    local out="$DIST/x3dled-$version.apk"
    write_notes "$version" "$out" "$KEY_FP" HEAD

    if [ "$dry" -eq 1 ]; then
        step "Dry run done"
        echo "  Nothing was committed or tagged. Install on a phone with:"
        echo "      adb install -r $out"
        return 0
    fi

    step "Commit and tag"
    cat >"$VERSION_FILE" <<VERSION
# The app version. scripts/release.sh updates this when it makes a release.
versionName=$version
versionCode=$code
VERSION
    git add "$VERSION_FILE" "$CERT_FILE"
    git commit -q -m "Release $version"
    git tag -a "v$version" -m "x-3d-led $version"
    echo "  Committed 'Release $version' and tagged v$version (not pushed)."

    publish "$version" || true
}

# Publishes a release that was already tagged: uses its APK in dist/ if that is the right one,
# else builds it again from the tag.
publish_tagged() {
    local version="$1"
    local tag="v$version"
    cd "$REPO_ROOT"
    git rev-parse -q --verify "refs/tags/$tag" >/dev/null ||
        die "there is no tag $tag; to make that release, run: scripts/release.sh $version"

    step "Release $tag"
    local name code fp
    name="$(git show "$tag:android/version.properties" 2>/dev/null | sed -n 's/^versionName=//p')"
    code="$(git show "$tag:android/version.properties" 2>/dev/null | sed -n 's/^versionCode=//p')"
    [ "$name" = "$version" ] || die "$tag has versionName '${name:-?}' in android/version.properties, not $version"
    fp="$(git show "$tag:android/release-signing-cert.txt" 2>/dev/null | sed -n 's/^SHA-256: *//p' | tr -d ':' | tr 'A-F' 'a-f')"
    [ -n "$fp" ] || die "$tag has no android/release-signing-cert.txt"
    echo "  $tag: $version (code $code), commit $(git rev-parse --short "$tag^{commit}")"

    local out="$DIST/x3dled-$version.apk"
    if [ -f "$out" ] && check_apk "$out" "$version" "$code" "$fp"; then
        echo "  Using $out"
        [ -f "$out.sha256" ] || write_checksum "$out"
    else
        echo "  No matching APK in dist/; building it from $tag."
        load_key "$fp"
        local tmp
        tmp="$(mktemp -d)"
        # shellcheck disable=SC2064
        trap "git -C '$REPO_ROOT' worktree remove --force '$tmp/src' >/dev/null 2>&1 || true; rm -rf '$tmp'" EXIT
        git worktree add -q --detach "$tmp/src" "$tag"
        [ -f "$ANDROID_DIR/local.properties" ] && cp "$ANDROID_DIR/local.properties" "$tmp/src/android/"
        build_apk "$tmp/src/android" "$version" "$code"
        step "Checking the APK"
        check_apk "$BUILT_APK" "$version" "$code" "$fp" || die "the APK built from $tag failed its check"
        copy_to_dist "$BUILT_APK" "$version"
    fi
    if [ -f "$DIST/release-notes-$version.md" ]; then
        echo "  Release notes: $DIST/release-notes-$version.md"
    else
        # The commits up to the tag, not those after it.
        write_notes "$version" "$out" "$fp" "$tag^"
    fi
    publish "$version"
}

# ---------------------------------------------------------------------------------------------
DRY=0
SKIP_TESTS=0
INIT_KEY=0
PUBLISH=0
VERSION=""
for arg in "$@"; do
    case "$arg" in
        --dry-run) DRY=1 ;;
        --skip-tests) SKIP_TESTS=1 ;;
        --init-key) INIT_KEY=1 ;;
        --publish) PUBLISH=1 ;;
        -h | --help)
            sed -n "2,$(grep -n '^# More: ' "$0" | head -n 1 | cut -d: -f1)p" "$0" | sed 's/^# \{0,1\}//'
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
if [ "$PUBLISH" -eq 1 ]; then
    [ "$DRY" -eq 0 ] || die "--publish and --dry-run do not go together"
    publish_tagged "$VERSION"
else
    release "$VERSION" "$DRY" "$SKIP_TESTS"
fi
