# Releasing — `x-3d-led`

How a release is made: a signed APK attached to a GitHub release. Everything is done by
`scripts/release.sh`.

## Quick reference

```bash
scripts/release.sh --init-key              # once per project: create the signing key
scripts/release.sh --dry-run 0.2.0         # tests + signed APK in dist/, nothing committed
scripts/release.sh 0.2.0                   # the release: tests, APK, commit + tag, publish
scripts/release.sh --publish 0.2.0         # publish a release that is tagged but not on GitHub
```

## What a release does

1. **Version.** The version is in [`android/version.properties`](../android/version.properties)
   (`versionName`, `versionCode`). A release takes a new `versionName` (`1.2.3`, not lower than
   the current one) and adds 1 to `versionCode`. Android uses `versionCode` to decide what is an
   update.
2. **Checks.** The working tree must be clean and the tag `v<version>` must not exist. Releasing
   from a branch other than `main` asks first. If `gh` is missing or not logged in, it says the
   release can be tagged but not published, and asks whether to go on.
3. **Signing key.** It reads the keystore's location from `android/keystore.properties`, asks for
   the password (or takes `X3DLED_KEYSTORE_PASSWORD`), and checks the key is the one in
   [`android/release-signing-cert.txt`](../android/release-signing-cert.txt).
4. **Tests.** `:core:test`, `:app:testDebugUnitTest` and `:app:lintDebug` (`--skip-tests` skips
   them).
5. **APK.** `:app:assembleRelease` with the new version, signed with the release key. The APK's
   signature, package name, version and that it is not debuggable are checked. It is copied to
   `dist/x3dled-<version>.apk` with a `.sha256` file, and release notes are drafted in
   `dist/release-notes-<version>.md`: install steps, a flashing-lights warning, the commits since
   the last release, and the checksums.
6. **Commit and tag.** `android/version.properties` (and the certificate file on the first
   release) are committed as `Release <version>` and tagged `v<version>`. Nothing is pushed yet.
7. **Publish** (asks first). Pushes the branch and the tag, and creates the GitHub release with
   the APK and its checksum (`gh release create`). This needs the GitHub CLI logged in
   (`gh auth login`); the push uses `gh`'s login too, not git's configured credential helper
   (in a VS Code dev container that helper goes through the editor and can be down). If you say no, or `gh` cannot publish, the release stays tagged locally:
   publish it later with `--publish` (below), or undo it with `git tag -d v<version>` and by
   dropping its `Release <version>` commit.

`dist/` is gitignored. A dry run does steps 1–5 and leaves the repository unchanged.

## Publishing a release that is already tagged

`scripts/release.sh --publish <version>` finishes a release whose tag exists but which is not on
GitHub yet, for example because `gh` was not logged in. It:

1. Reads the version code and the release certificate from the tag (`android/version.properties`,
   `android/release-signing-cert.txt` at `v<version>`).
2. Uses `dist/x3dled-<version>.apk` if it is that release: signed with that certificate, the
   right package and version, not debuggable. Otherwise (`dist/` cleaned, another machine) it
   builds the APK again from the tag in a temporary git worktree, signed with the release key,
   and checks it the same way.
3. Keeps `dist/release-notes-<version>.md` if it is there (with your edits), else drafts it.
4. Asks, then pushes the tag (unless origin already has it on the same commit; a different
   commit under that tag on origin stops it) and the current branch if it contains the tag, and
   creates the GitHub release. If GitHub already has the release, it does nothing.

## Signing

Android only installs an update if it is signed with the same key as the installed app. Every
release must therefore be signed with **one key, forever**. If the key is lost, people have to
uninstall the app (losing their scanned trees) to install a release signed with a new key.

- `scripts/release.sh --init-key` creates the key: RSA 4096, valid for about 27 years, in a
  PKCS12 keystore with one password, at a place you choose outside the repository. The
  certificate carries a name you choose; anyone can read it from the APK.
- **`android/keystore.properties`** (gitignored, local to each machine) says where the keystore
  is:
  ```properties
  storeFile=/absolute/path/to/x3dled-release.jks
  keyAlias=x3dled
  ```
  To release from another machine, copy the keystore there and write this file by hand.
- **`android/release-signing-cert.txt`** (committed) holds the certificate's SHA-256. The script
  refuses to release with any other key. People can check a downloaded APK against it with
  `apksigner verify --print-certs`.
- The password is never stored by the script.
- Gradle signs only when `X3DLED_KEYSTORE` is set (with `X3DLED_KEYSTORE_PASSWORD` and
  `X3DLED_KEY_ALIAS`); the script sets them. A plain `./gradlew :app:assembleRelease` builds an
  unsigned APK.

## Backing up the key

Two things must never be lost, and must never be published:

| What | Where it is | How to back it up |
|---|---|---|
| The keystore (`.jks`) | Where you chose at `--init-key` (`storeFile` in `android/keystore.properties`) | Copies in at least two places that are not this computer, for example as an attachment in your password manager and on a USB stick kept somewhere safe. The file is encrypted with the password, but treat it as secret anyway. |
| The keystore password | Only in your head, until you save it | Your password manager, next to the keystore attachment. |

Everything else can be recreated: `android/keystore.properties` is two lines (above), and
`android/release-signing-cert.txt` is in the repository.

Check a backup by opening it: `keytool -list -keystore <backup copy>.jks` asks for the password
and lists the `x3dled` key with its SHA-256, which should match
`android/release-signing-cert.txt`.

If the key is ever lost: restore it from a backup and point `storeFile` at it. Only if no backup
exists, `--init-key` makes a new one after you confirm, and the next release has to tell people
to uninstall the old app first.

If the key may have been stolen (the keystore and its password together), anyone could sign an
"update" of the app. Make a new key, publish a release signed with it, and tell people to
uninstall and reinstall from GitHub.

## Debug and release builds on one phone

Debug builds have the application ID `com.reneclaus.x3dled.debug` and the name "x-3d-led debug";
releases are `com.reneclaus.x3dled`. They install side by side, each with its own trees. Debug
builds are signed with the SDK's debug key, so a debug build can never update a release or the
other way round.

Raw scan recordings are a debug-build feature, so `adb run-as` commands in the other docs use
`com.reneclaus.x3dled.debug`.

## Not done yet

- The release build is not minified (`isMinifyEnabled = false`). Turning on R8 would make the APK
  smaller, but needs keep rules for the serialized classes and testing on a phone.
- No Google Play or F-Droid listing.
