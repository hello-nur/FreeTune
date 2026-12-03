# FreeTune

A free, legal Android music player.

- **Radio**: 50,000+ live stations worldwide (Bangla, Hindi, Bollywood, pop, rock, lo-fi, EDM, jazz, classical, Islamic and more) from the open [radio-browser.info](https://www.radio-browser.info) directory.
- **Free Music**: free songs, albums and live concerts from the [Internet Archive](https://archive.org/details/audio) audio library.
- **My Music**: every music file stored on your phone.
- **Plays with the phone locked**: with play/pause/next/previous on the lock screen, in notifications, on Bluetooth headsets and car stereos. Pauses for calls and when headphones are unplugged.

## Get the APK

**Option A: GitHub (no computer software needed)**
1. Put this folder in a GitHub repository and push it to the `main` branch.
2. GitHub Actions builds the app automatically (about 5 minutes).
3. Open the repository's **Releases** page on your phone and download `FreeTune.apk`.

**Option B: Android Studio**
1. Open this folder in Android Studio.
2. Choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
3. The APK is in `app/build/outputs/apk/debug/`.

## Installing on your phone
1. Open `FreeTune.apk`. Android asks to allow installing from this source (your browser or file manager). Allow it.
2. On first launch, allow notifications so the lock-screen controls show up.
3. **If music stops after a while with the screen off** (common on Xiaomi, Realme, Oppo, Vivo, Samsung): go to Settings → Apps → FreeTune → Battery and choose **Unrestricted** / **No restrictions**.

## Updates (install over the old app, no uninstall)
Every build is signed with the same permanent key, stored as 4 GitHub secrets
(Settings → Secrets and variables → Actions):

| Secret | What it is |
|---|---|
| `KEYSTORE_BASE64` | The keystore file `freetune-release.jks`, base64-encoded |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | `freetune` |
| `KEY_PASSWORD` | Key password |

To update: change the code, push to `main`, then download the new APK from Releases and
open it. Android installs it over the old one and keeps your app data.

**Back up the keystore and passwords somewhere safe.** If they are lost, no future update can
install over the existing app.

## Notes
- Some radio stations go offline now and then. The app skips to the next one automatically.
