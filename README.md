




<img src="app/src/main/res/drawable-nodpi/stillread_logo.png" width="112" height="112" alt="StillRead logo, a white and turquoise folded-page emblem">

# StillRead

StillRead is an ad-free Android PDF reader for personal use. Open a PDF stored on your phone or tablet, read it offline, and find words or phrases without leaving the document.

## Features

- **Open PDFs** from the Android file picker, or choose **StillRead** in the **Open with** menu from another app.
- **Read comfortably** with scrolling, pinch-to-zoom, and a home screen that follows the system light or dark theme.
- **Find text** with the reader's **Search** button. Search highlights matches and lets you move between them.
- **Read privately** with per-file access from Android. StillRead has no ads, account, analytics, backend, Internet permission, or broad storage permission.

## Compatibility

| Feature | Requirement |
| --- | --- |
| PDF viewing | Android 9 or later (API 28+) |
| In-document search | Android SDK Extension **S 13** or later and a PDF with selectable text. Image-only scans need an existing text layer. |

## Build and run

Open the repository root in Android Studio. Use **JDK 25** for Gradle and install **Android SDK Platform 36 Extension 19** (`platforms;android-36-ext19`) and **Android SDK Build-Tools 36.0.0** in SDK Manager. For device installation, install **Android SDK Platform-Tools** as well.

1. Let Gradle sync finish. The first sync needs network access to download build dependencies.
2. Connect an Android device with USB debugging enabled, or pair it with Android Studio over Wi-Fi.
3. Select the **app** run configuration and your device, then click **Run**.

The project includes the Gradle wrapper. To build the debug APK and run lint from the repository root, use the command for your operating system.

**Windows (PowerShell)**

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

**macOS and Linux**

```sh
sh ./gradlew :app:assembleDebug :app:lintDebug
```

The debug-signed APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it on a connected device with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

To make a release APK for personal installation, use **Build → Generate Signed Bundle / APK** in Android Studio and select **APK**. Keep the signing key outside the repository. An in-place update must use the same signing key as the installed build. [Android app signing](https://developer.android.com/studio/publish/app-signing)

## Try it offline

1. Copy a PDF with selectable text to the device's **Downloads** folder and turn on airplane mode.
2. In StillRead, tap **Open PDF** and choose the file. Scroll, pinch to zoom, and rotate the device while reading.
3. On a device that supports search, tap **Search** and enter a phrase from the document. Use the arrows to move between matches.
4. Open the same PDF from a file manager and choose **StillRead** if Android shows **Open with**.

## Project layout

StillRead is a single-module Android app written in Kotlin with XML Views, an AppCompat-based Material 3 theme, and AndroidX `PdfViewerFragment`.

| File | Purpose |
| --- | --- |
| [MainActivity.kt](app/src/main/java/com/personal/pdfreader/MainActivity.kt) | Handles the document picker, PDFs opened by other apps, and search controls |
| [activity_main.xml](app/src/main/res/layout/activity_main.xml) | Defines the home screen and reader toolbar |
| [AndroidManifest.xml](app/src/main/AndroidManifest.xml) | Registers the launcher and PDF **Open with** entry |
| [app/build.gradle.kts](app/build.gradle.kts) | Defines the Android SDK configuration and dependencies |

## Roadmap

Recents, reopening at the last page read across app launches, and page bookmarks are planned. See [PLAN.md](PLAN.md) for their scope and device checks.
