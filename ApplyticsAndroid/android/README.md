# Applytics for Android

The same numbers as the Mac app, on your phone: downloads + re-downloads,
proceeds and in-app purchases, impressions, conversion and sessions, for all
apps or one app, over 7 / 14 / 30 days. Tap or drag on a chart to see a day.

## Get the app

1. Commit the `android` folder and `.github/workflows/android.yml` to your fork.
   GitHub builds the app automatically (Actions → **Android app**, ~5 minutes).
2. Open the finished run and download **Applytics-android** under Artifacts.
   It's a zip with `app-debug.apk` inside.
3. Copy `app-debug.apk` to the phone (Google Drive, email, USB…) and open it.
   Android asks to allow installing apps from that source the first time.

New versions install over the old one and keep your settings.

## Set up

On first start, fill in the same values as the Mac app:
Key ID, Issuer ID, Vendor Number, the Sales `.p8` key (Choose .p8 file… or
paste it), and optionally the Analytics request ID
(`82f930e7-ec1f-4c9c-b5f5-235f9d21e0e8`). They're stored encrypted on the phone.
