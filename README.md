# Restu Rider (Android)

The delivery riders' Android app. It is a thin native shell (Capacitor) around the rider
pages of the live site, so it always shows the current site layout: website deploys
reach the app without shipping a new APK.

- Opens `https://www.restu.sbs/delivery` (see `capacitor.config.json`).
- Pages outside the rider area stay out of the app: the site checks for `RestuRiderApp`
  in the user agent (`restu_fe/components/layout/RiderAppGate.js`) and shows non-rider
  accounts a notice instead of the shop.
- Google Maps directions and phone calls open in the Maps app and the dialer.
- New-request chime plays without a tap (`MainActivity.java`).
- No connection: `www/offline.html`, which reloads by itself when the network returns.

## Install on a phone

1. On the Android phone, open
   **https://github.com/mnu4513/delivery_app/releases/latest/download/restu-rider.apk**
2. Open the downloaded file. Android asks once to allow installs from your browser:
   allow it, then tap **Install**.
3. Open **Restu Rider** and sign in with a rider account (for example `rider@mail.com`).

The release APK is a debug-signed test build. Installing a newer one over it works as
long as it is built on the same machine (same debug key).

## Build

Needs Node 24+, JDK 21 and the Android SDK.

```bash
npm install
npx cap sync android
cd android && ./gradlew assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
```

Release builds need a signing key: `./gradlew assembleRelease` after adding a
`signingConfigs` block in `android/app/build.gradle` (keep the keystore out of git).

Icons and splash screens come from `assets/`; regenerate with
`npx capacitor-assets generate --android --iconBackgroundColor '#1f1b16' --splashBackgroundColor '#f9f5ee' --splashBackgroundColorDark '#13110f'`.

## Known limit

Alerts arrive over the site's live socket, so they only reach a rider while the app is
open (or recently backgrounded). Alerts with the screen off need push notifications
(Firebase Cloud Messaging), which needs a Firebase project for the app.
