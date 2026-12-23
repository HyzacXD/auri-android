# Releasing Auri

The major steps for every release, in order. Run everything from the repository root after `source scripts/env.sh`.

## 1. Decide what it is

| | Alpha | Beta or full release |
| :-- | :-- | :-- |
| For | trying one thing out | everybody |
| Version name | `1.0.0-beta2-alpha3` | `1.1.0-beta1`, `1.1.0` |
| Who is told | those on the Dev channel | a beta: those on Dev; a full release: everybody |
| Tests | those for what changed | the whole suite |

The tag decides who gets the message. Only plain numbers without `--prerelease` (`v1.0.0`, `v1.1`) reach the Main channel, the default. Anything else, such as `v1.1.0-beta1`, goes to Dev.

## 2. Get the code ready

- [ ] `app/build.gradle.kts`: raise `versionCode` by 1, **every time**. Without it phones neither see nor install the update.
- [ ] Same place: `versionName`.
- [ ] README, `docs/DEVIATIONS.md` and `THIRD_PARTY_NOTICES.md` still true? New library, font or model: add its licence.
- [ ] New permission, or something new that goes online: say so in the README and in the release notes.

## 3. Test

One heavy thing at a time: stop Gradle (`gradle --stop`) before starting the emulator, and never build while it runs.

```bash
gradle --offline :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
emu_test com.auri.camera.ui.CameraScreenInstrumentedTest     # a class, class#method, or a comma-separated list
```

- [ ] Unit tests pass.
- [ ] Emulator tests for what changed pass. Only ever on the emulator, never on a connected phone.

## 4. Build the release

```bash
gradle --offline :app:assembleRelease -Pauri.phoneOnly
cp app/build/outputs/apk/release/app-release.apk Auri-<version>.apk
apksigner verify --print-certs Auri-<version>.apk            # in $ANDROID_HOME/build-tools/<version>/
```

- [ ] Signed with the **release key**, not "Android Debug". With any other key it does not install over the old version.
- [ ] The Snapdragon APK as well, from the same source: add `-Pauri.snapdragon` and name it `Auri-<version>-snapdragon.apk`. Without it, Snapdragon users lose the neural processor with the update. Never publish Qualcomm's libraries on their own, only inside the app.
- [ ] Smoke test of the *release* variant on the emulator, because shrinking can break what works in debug. The phone APK does not run there, so build once more without `-Pauri.phoneOnly`, then:

```bash
scripts/smoke.sh app/build/outputs/apk/release/app-release.apk
```

## 5. Before pushing

- [ ] `git status`: nothing unexpected. Never commit the signing key, passwords, `local.properties`, private notes or APKs.
- [ ] Push only to `main`. **Never push `old-main`, `archive/*` or `lane/*` to `origin`**: their history is private.

```bash
git fetch origin && git rebase origin/main                   # the update.json bot commits there too
git push origin HEAD:main
```

## 6. Publish

```bash
gh release create v<version> Auri-<version>.apk Auri-<version>-snapdragon.apk --target main --prerelease --title "Auri <version>" --notes-file notes.md
```

- [ ] Leave out `--prerelease` only for a full release.
- [ ] Attach the APK in the same command. A release without an APK is not announced.
- [ ] Notes in plain words: what is new, what to try, what is not tested.

## 7. Check that it arrived

- [ ] The "update.json" workflow is green: `gh run list --workflow update-json.yml`. It tells the app about the release.
- [ ] `update.json` on `main` shows the new version. If not: `gh workflow run update-json.yml`.
- [ ] Download the APK from the release page and install it **over** the previous version on a phone: photos and settings stay.
- [ ] The previous version offers the new one after a restart (GitHub may need about 5 minutes).

## If a release is broken

Do not reuse its number. Delete the release on GitHub (`update.json` then goes back by itself), fix it, and publish with a higher `versionCode`. Phones never install a lower one, so whoever has the broken version needs the newer one.
