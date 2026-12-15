# Publishing SRT Streamer on IzzyOnDroid and F-Droid

What is already done in this repository:

- **License.** GPL-3.0-or-later (`LICENSE`). Third-party notices are in
  `app/src/main/assets/third_party_notices.txt` and shown in the app.
- **Application id.** `eu.apps6120.srtstreamer`. Never change it after the first public release.
- **Release build.**
  - No dependency-metadata block; version-control info is included.
  - Reproducible when built clean.
- **Store listing.** `fastlane/metadata/android/en-US/` (title, descriptions, icon, screenshots,
  changelogs).
- **F-Droid recipe.** [`eu.apps6120.srtstreamer.yml`](eu.apps6120.srtstreamer.yml), in canonical
  form.
- **Checked locally with fdroidserver 2.4.6:**
  - `fdroid lint`: clean.
  - `fdroid rewritemeta`: makes no changes.
  - `fdroid scanner` on the source and on the release APK: no non-free code, no extra signing
    blocks.
  - The F-Droid-cleaned checkout builds, and is byte-identical to a local clean build.

## 1. Publish the source

1. Create a public repository (Codeberg, GitHub or GitLab) and push `master` with its full history.
2. Replace `REPO_URL` in `eu.apps6120.srtstreamer.yml` with the repository URL, without `.git`.
3. Tag the release commit and push the tag:

   ```sh
   git tag -a v0.1.0 -m "SRT Streamer 0.1.0"
   git push origin master v0.1.0
   ```

F-Droid's main repository expects about six months of public development before inclusion,
unless an exception applies. The clock starts when the repository is public.

## 2. Create the release signing key (once)

Keep the keystore and its passwords out of the repository, and back them up. If the key is lost,
users cannot update the installed app.

```sh
keytool -genkeypair -v -keystore ~/keys/srtstreamer-release.jks -alias srtstreamer \
  -keyalg RSA -keysize 4096 -validity 10000
```

Then create `keystore.properties` at the repository root (it is gitignored) and build:

```sh
./gradlew clean assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

Attach `app-release.apk` to a release named `v0.1.0` on the repository host.

## 3. IzzyOnDroid

Open an inclusion request at https://gitlab.com/IzzyOnDroid/repo/-/issues with:

- the repository URL;
- the license;
- a note that the APK is attached to tagged releases, and the store listing is in `fastlane/`.

IzzyOnDroid fetches new releases automatically from then on.

## 4. F-Droid

1. Fork https://gitlab.com/fdroid/fdroiddata.
2. Copy `eu.apps6120.srtstreamer.yml` to `metadata/` in the fork.
3. Open a merge request, and mention in its description:
   - Native code comes from srtdroid 1.10.1 on Maven Central (Apache-2.0). That AAR contains
     prebuilt `libsrtdroid.so` with SRT 1.5.7 (MPL-2.0) and OpenSSL 3.5.1 (Apache-2.0) linked
     in. Both are FLOSS, and the Inclusion Policy allows FLOSS binaries from trusted Maven
     repositories. The libraries are 16 KB page-aligned.
   - If a source build is preferred, srtdroid's CMake build (`srtdroid-core/src/main/cpp`,
     which fetches OpenSSL and SRT at pinned tags) can be built as a srclib.
   - There are no trackers, no Google Play Services, and no anti-features. The app connects
     only to servers the user enters.
4. Optional: to ship your own signature instead of F-Droid's, add `AllowedAPKSigningKeys` (the
   SHA-256 of your signing certificate) and `Binaries: REPO_URL/releases/download/v%v/app-release.apk`
   to the recipe. F-Droid then publishes your APK only when its own build of the tag matches it.

## Releasing a new version

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`.
3. Update `CHANGELOG.md`.
4. Commit, tag `v<versionName>`, push the tag, and attach the clean-built signed APK.

F-Droid picks up new tags by itself (`UpdateCheckMode: Tags`).
