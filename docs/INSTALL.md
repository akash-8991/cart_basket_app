# Install SmartCart on an Android phone or tablet

**Download:** <https://github.com/akash-8991/cart_basket_app/releases/latest/download/SmartCart-preview.apk>
(all versions: [Releases](https://github.com/akash-8991/cart_basket_app/releases))

This is the **phone preview**: SmartCart runs entirely on your phone or tablet, with built-in sample data. It needs no
account anywhere and no server, and nothing you type is sent off the device. Android 8.0 or newer.

## Install

1. On the phone or tablet, open the download link above in Chrome (or open the newest release and tap
   **SmartCart-preview.apk**).
2. When the download finishes, tap it. If Android says installing from this source isn't allowed, tap **Settings**,
   turn on **Allow from this source** for Chrome, go back and tap **Install**.
3. If Google Play Protect warns about an unknown app, tap **More details → Install anyway**. The preview isn't
   from the Play Store, so Play Protect doesn't recognise it.
4. Open **SmartCart** and tap **Create account**. Any user ID, name, email and password work: the account exists
   only on this device.

## What to try

- **Home:** monthly spending, orders and suggestions (sample figures).
- **Chat** in Grocery, Food or Travel: say what you need, answer its question, and get a cart.
- **Compare prices** across apps, then approve the cart: you see every step and can stop at any time.
- **Settings:** connected apps, privacy (prepare and save your data, delete history), devices, notifications,
  activity, help and the emergency stop.
- **Recover account** on the sign-in screen, with the name and email you gave at sign-up.
- **Settings → Developer: mock scenarios** switches what each screen shows: errors, empty states, a slow or
  offline network, a failed comparison and so on.

### Watch the agent build a cart (optional)

1. Also install **SmartCart-TestStore.apk** from the same release. It is a small practice shop made for this.
2. In SmartCart open **Settings → Developer** and turn on **Blinkit runs in SmartCart Test Store**.
3. When SmartCart asks, open Android's **Settings → Accessibility → SmartCart** and turn it on. SmartCart can read
   and act only inside the Test Store, never in other apps.
4. Compare a grocery list and approve the cart. SmartCart reads the prices and builds the cart in the Test Store
   while you watch. It stops for sign-ins, OTPs, CAPTCHAs and payments, which always stay with you.

## Good to know

- **It's a preview, not a Play Store release.** Prices, carts and chat replies are samples, and it doesn't use
  your real shopping apps yet.
- **Updating:** each preview is signed differently, so uninstall the older SmartCart first (long-press the icon →
  **App info → Uninstall**), then install the new one. Anything you did in the older one is removed with it.
- **"App not installed" or "package conflicts":** another SmartCart build is installed (for example one built on a
  developer's Mac). Uninstall it and try again.
- **Tablets** work the same way, in portrait and landscape.
- **Uninstall:** long-press the icon → **App info → Uninstall**. Uninstall SmartCart Test Store the same way.

## For developers

- Publish a new preview by pushing a tag: `git tag preview-v0.2.0 && git push origin preview-v0.2.0`. The
  *Phone preview APK* workflow (`.github/workflows/preview-apk.yml`) tests, builds, checks (signature, secret scan,
  no server address built in) and publishes the release.
- To try the app against the real server on your Mac instead of sample data, see `tools/phone-server.sh` (same
  Wi-Fi, debug builds only, D-046).
