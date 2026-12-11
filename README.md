# ShopNotes

An Android app for taking notes during mystery shops without being obvious about it. It is meant to be used alongside Timestamp Camera. Two built-in widgets let you add notes and live photos to the active shop, each with its timestamp, without opening the app.

## Features

- **Quick note widget:** a small pop-up with one-tap buttons (Entered, Greeted, Ordered Food, Food Arrived…) and a text box. Each note is saved with the exact time under the active shop.
- **Snap widget:** takes a photo stamped with the time and location and adds it to the active shop.
- **Timings:** measures waits such as greeting, drinks, food and check, including a separate time for each food item (snacks, sides, main, salad, sandwich or a typed item).
- **Timestamp Camera photos:** photos named `TimePhoto_...` that were taken during a shop appear in that shop's timeline.
- **Private by design:** fingerprint/PIN lock, screenshots and the recent-apps preview are blocked, and the app has no internet permission. Your notes stay on your phone.
- **Export and backup:** share a shop as text with its photos, or back everything up to a zip file.

## Requirements

- Android 11 (API 30) or newer
- Timestamp Camera (optional, for camera photos)

## Building

You need JDK 17 and the Android SDK.

```
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. You can also run the **ShopNotes Android build** workflow from the Actions tab, which posts the APK on the `shopnotes-test` release.

## License

MIT. See [LICENSE](LICENSE).
