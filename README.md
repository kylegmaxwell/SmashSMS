# SmashSMS

Background SMS/notification spam filter for Android using **Shizuku**, allowing you to keep **Google Messages** as your default RCS app while automatically deleting matching spam threads from the system Telephony database.

## Overview

- **Contact Safety:** Skips saved contacts via `ContactsContract.PhoneLookup`.
- **Spam Matching:** Filters non-contact messages against case-insensitive political/cold-text regex rules (`SpamDetector`).
- **Background Deletion:** Awaits Telephony persistence (`ContentObserver`), then deletes matching SMS/MMS rows via Shizuku (`content delete`).
- **Notification Gatekeeper:** Dismisses matching Google Messages notifications (`NotificationListenerService`) silently—falling back to full Telephony SMS/MMS inspection when needed—and plays the default notification sound/vibration (respecting ringer mode and DND) only for clean messages.
- **Quarantine & Decision Logs:** Saves filtered messages in a local Room database viewable in the app, and keeps the last 10 filter decision logs for manifest export.
- **Retroactive Catch-Up:** Scan the last 24 hours of SMS, MMS, and active notifications from the **Setup** tab to catch spam received before setup.

## Requirements

- Android 14+ (`minSdk = 34`)
- [Shizuku](https://shizuku.rikka.app/) running on the device *(optional: without Shizuku, SmashSMS still dismisses spam notifications and quarantines matches, without auto-deleting from Google Messages)*

## Setup

1. Clone and install:
   ```bash
   git clone https://github.com/kylegmaxwell/SmashSMS.git
   cd SmashSMS
   ./gradlew app:installDebug
   ```
2. Start **Shizuku** (on Windows with USB debugging enabled, you can run the helper script and then unplug USB while keeping Wireless debugging off):
   ```powershell
   .\scripts\start-shizuku.ps1
   ```
   *(Or start Shizuku via Wireless Debugging or root.)*
3. Open **SmashSMS** and complete the cards on the **Setup** tab:
   - **SMS & Contacts Access** (`RECEIVE_SMS`, `READ_SMS`, `READ_CONTACTS`)
   - **Notification Listener** (enable **SmashSMS Spam Filter** in system settings; on sideloaded Android 14+ builds, enable *Allow restricted settings* in App Info first if grayed out)
   - **Shizuku Access** (tap **Authorize**)
   - **Silence Google Messages** (recommended: set Google Messages' *Incoming messages* channel to **Silent** so SmashSMS controls sound/vibration and spam never chimes)
   - **Filter Recent Messages** (optional: tap **Scan Last 24 Hours** to catch recent spam received before setup)

## Tests

```bash
./gradlew app:testDebugUnitTest
```
