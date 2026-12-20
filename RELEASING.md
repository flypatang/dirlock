# Releasing DirLock

A release is a signed APK attached to a GitHub Release. GitHub never holds the signing key:
CI checks the tag and prepares a draft, and the maintainer signs and publishes from their own
machine.

## The signing key

The release key is a PKCS12 keystore kept outside the repository, by default at
`~/keys/dirlock-release.p12` (alias `dirlock`) with its password in `~/keys/dirlock-release.password`.
Its certificate's SHA-256 digest is

```
E2:26:5A:1A:CB:A0:F3:2E:83:34:4C:95:32:B6:AA:15:04:9B:93:DD:E4:41:DF:B6:18:9F:3A:CB:D4:7A:79:86
```

Android installs an update only if it is signed with the same key as the installed app. If the
keystore or its password is lost, nobody can ship an update to existing installs: keep a backup
of both somewhere safe and separate from this machine.

The build reads the key only from the environment (`DIRLOCK_KEYSTORE`, `DIRLOCK_KEYSTORE_PASSWORD`,
optionally `DIRLOCK_KEY_ALIAS` and `DIRLOCK_KEY_PASSWORD`). Without `DIRLOCK_KEYSTORE`,
`assembleRelease` produces an unsigned APK.

## Cutting a release

1. In `gradle.properties`, set `dirlock.versionName` (MAJOR.MINOR.PATCH) and raise
   `dirlock.versionCode` by one. Commit and push to `main`; wait for CI to pass.
2. Tag that commit and push the tag:

   ```sh
   git tag -a v0.2.0 -m "DirLock 0.2.0"
   git push origin v0.2.0
   ```

   The Release workflow checks that the tag matches `dirlock.versionName`, runs the tests, builds
   the release variant unsigned and creates a draft release with generated notes.
3. Sign and publish from the machine that has the key:

   ```sh
   scripts/release.sh --dry-run    # optional: build, sign and verify only
   scripts/release.sh
   ```

   The script refuses to run unless the working tree is clean and `HEAD` is the tagged commit.
   It runs the tests, builds the signed APK, checks that the signer is the certificate above,
   uploads `dirlock-VERSION.apk` and its `.sha256` to the draft and publishes it.

## Verifying a download

```sh
sha256sum -c dirlock-0.1.0.apk.sha256
apksigner verify --print-certs dirlock-0.1.0.apk     # the digest must be the one above
```
