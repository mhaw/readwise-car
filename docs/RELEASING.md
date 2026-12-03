# Releasing Readwise Car

## Versioning

The version comes from the git tag. Pushing `v1.4.2` builds `versionName = "1.4.2"` and
`versionCode = 10402` (`major*10000 + minor*100 + patch`). Local and untagged builds use the
fallback `1.3.0` in `app/build.gradle.kts`. Minor and patch must stay below 100.

## One-time: signing key

Keep the keystore **outside** the repo and back it up (1Password etc). Losing it means users
must uninstall to get updates.

```sh
keytool -genkeypair -v -keystore ~/keys/readwise-car.jks -alias readwise-car \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -i ~/keys/readwise-car.jks | gh secret set KEYSTORE_BASE64
gh secret set KEYSTORE_PASSWORD   # prompts; paste the store password
gh secret set KEY_ALIAS --body readwise-car
gh secret set KEY_PASSWORD        # prompts; same as store password unless you chose otherwise
gh secret list                    # should show all four
```

## Cutting a release

```sh
git tag v1.3.0 && git push origin v1.3.0
gh run watch                      # follow the build
gh release view v1.3.0            # confirm readwise-car-1.3.0.apk is attached
```

## Verifying the APK before installing

```sh
mkdir -p ~/Downloads/rwc && cd ~/Downloads/rwc
gh release download v1.3.0 -R mhaw/readwise-car
APKSIGNER=$(ls -d ~/Library/Android/sdk/build-tools/*/ | tail -1)apksigner
$APKSIGNER verify --print-certs readwise-car-1.3.0.apk     # signer CN should be yours, not "Android Debug"
$(dirname $APKSIGNER)/aapt dump badging readwise-car-1.3.0.apk | head -1   # versionCode/versionName
```

## Installing on the Pixel

A release-signed APK cannot replace a debug-signed install (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).
The first time only, uninstall the debug build. This clears the token, Kokoro model and cache.

```sh
adb uninstall io.github.mhaw.readwisecar     # first release only
adb install readwise-car-1.3.0.apk
adb install -r readwise-car-1.3.1.apk        # later updates keep data
```

Then in the phone app: enter the token, download Kokoro, Sync Now, check the queue preview.

## Headless car tests

`ReadwiseMediaServiceTest` connects to the media service the way Android Auto does and checks the
browse tree, the metadata the center display and cluster show, custom actions, and playback.
Gradle boots a windowless emulator for it:

```sh
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  ./gradlew pixel6Api35DebugAndroidTest -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect
```

Results and per-test logcat land in `app/build/outputs/androidTest-results/managedDevice/`.
The tests replace the article database, so they skip themselves on any device with a Readwise
token saved. CI runs them on pull requests and manual runs (`gh workflow run build.yml`).

## Android Auto / XC40 checklist

- [ ] App appears in the AA launcher (center display)
- [ ] Browse: Ready-to-Listen queue and folders populate; titles/source names readable
- [ ] Start an article: audio begins within a few seconds (first chunk is small)
- [ ] Now-playing on center display: title, source, artwork, progress bar
- [ ] Driver cluster: shows title/source (cluster shows metadata only, no queue)
- [ ] Steering-wheel next/prev and play/pause
- [ ] Custom actions: speed, archive
- [ ] Voice: "Hey Google, play <title> on Readwise Car"
- [ ] Disconnect/reconnect mid-article: resumes at the same chunk
- [ ] Phone Reader app shows updated reading progress after a sync

## Capturing logs from the car

The phone is plugged into the car, so use wireless adb (same Wi-Fi or phone hotspot with the Mac on it):

```sh
adb tcpip 5555                      # while still on USB
adb connect <phone-ip>:5555         # Settings > About phone > Status > IP address
```

Or Android 11+ wireless debugging: Developer options > Wireless debugging > Pair device, then
`adb pair <ip>:<port>` and `adb connect <ip>:<port>`.

Capture a session to a file, then reproduce the issue:

```sh
adb logcat -c
adb logcat -v threadtime > ~/Desktop/rwc-$(date +%H%M).log
```

Afterwards, filter it:

```sh
grep -E "readwisecar|ReadwiseMedia|ExoPlayer|MediaSession|CarMedia|gearhead|Tts|Kokoro|sherpa" rwc-*.log
```

`gearhead` is the Android Auto app's log tag. Look there for browse/connect problems.
For the media session state the car sees:

```sh
adb shell dumpsys media_session | grep -A30 readwisecar
```

No wireless option? Android Auto's Desktop Head Unit (DHU, in SDK Manager > SDK Tools) runs on
the Mac over USB and reproduces most browse/metadata issues without the car.
