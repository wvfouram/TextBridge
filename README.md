# TextBridge

Read and send your phone's texts (SMS, MMS, and RCS replies) from your Windows PC, only while both are on your home WiFi.

- `android/` - the phone app (Kotlin). Runs a small server on the phone when it is on your home WiFi.
- `windows/` - the PC app (.NET 8 + WebView2). Finds the phone on your network and shows the chat screen.
- The chat screen itself lives in `android/app/src/main/assets/web/`.

## Download
- PC: [TextBridge.exe](https://github.com/wvfouram/textbridge/raw/main/downloads/TextBridge.exe)
- Phone: [TextBridge.apk](https://github.com/wvfouram/textbridge/raw/main/downloads/TextBridge.apk)

## Build
- Phone: `cd android && gradle assembleRelease` (needs Android SDK 35 and your own signing key named `textbridge.keystore`).
- PC: `cd windows && dotnet publish -c Release -o out`

## RCS limits
Android gives no app access to RCS chats, so TextBridge copies new RCS messages from Google Messages alerts and replies through the alert's reply button. Older RCS history and RCS sent from the phone itself do not show.
