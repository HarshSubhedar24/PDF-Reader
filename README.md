




<img src="app/src/main/res/drawable-nodpi/stillread_logo.png" width="112" height="112" alt="StillRead logo, a white and turquoise folded-page emblem">

# StillRead

StillRead is an ad-free Android app for reading, scanning, and editing PDFs offline. Open a local document, capture a multipage scan, or turn printed pages into searchable PDFs. StillRead requires no account and requests no Internet permission.

## Features

- **Open PDFs** from the Android file picker, or choose **StillRead** in the **Open with** menu from another app.
- **Read comfortably** with scrolling, pinch-to-zoom, and a home screen that follows the system light or dark theme.
- **Find text** with the reader's **Search** button. Search highlights matches and lets you move between them.
- **Scan PDFs** using the camera or by importing images. Review, crop, reorder, retake, and mark up pages before saving or sharing.
- **Digitize printed text** offline with bundled Latin and Devanagari recognizers. Correct individual lines before saving a searchable PDF.
- **Export copies** as standard, searchable, or compressed PDFs, with optional password protection. Export digitized content to Word, Excel when a table is detected, or PowerPoint.
- **Read QR codes** locally. Preview the result and choose whether to copy it or open a web link.

## Compatibility

| Feature | Requirement |
| --- | --- |
| PDF viewing | Android 9 or later (API 28+) |
| In-document search | Android SDK Extension **S 13** or later and a PDF with selectable text. Image-only scans need an existing text layer. |
| Camera scanning | A camera and camera permission. Image import remains available without either. |
| Optional local assistant model | ARM64, at least 3 GB of RAM, and a compatible CPU MediaPipe `.task` file. |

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

## Scan and export

1. Tap **Scan PDF** below **Open PDF**. Swipe the mode strip to choose Document, Book, Receipt, Whiteboard, ID Card, Business Card, or Batch. Tap the preview to focus, use the shutter, or turn on auto-capture. The import button accepts multiple images from Android’s file picker.
2. Tap the thumbnail and page count to review the draft. Tap the filename to rename it. Swipe the page or use the thumbnails and arrows to navigate. The tool strip opens crop, filter previews, rotation, adjustments, eraser, markup, and retake. Use **Page actions** to reorder or delete captures.
3. Tap **Digitize** to recognize printed text. Open **Page actions** to review and correct a line or run recognition again on an individual page.
4. Choose **Save PDF** to select a destination in Android’s file picker, or **Share** to open Android’s share sheet. Use **Open in StillRead** to reopen a saved PDF.

The scanner keeps one active private draft with up to 100 pages and retains original captures for comparison. High-resolution processing uses a device-memory-based limit. For an existing PDF, use **PDF as page images** for image edits or area redaction. Use the editor under **Open PDF** when you need to preserve selectable text and links.

Redaction removes marked pixels and intersecting recognized lines from the exported copy. **Page actions** also offers text-line redaction after digitizing.

The document assistant finds and cites excerpts and assembles editable drafts. **Local model settings** can import a compatible CPU MediaPipe `.task` model on an ARM64 device with at least 3 GB of RAM. It shows the installed size and checks that the model runs before replacing an existing one. Model files are stored privately and the built-in excerpt and drafting tools are available without a model. Device verification used the 167 MB quantized CPU bundle. [SmolLM-135M-Instruct model files](https://huggingface.co/litert-community/SmolLM-135M-Instruct/tree/dc3dd0d)

Use the [Windows scanner companion](desktop/README.md) for WIA scanners or to combine existing desktop scan images into a PDF. Then transfer the file to the phone and open it with StillRead.

## Verification and limits

- A Motorola Edge 60 Pro passed camera capture, batch pause and resume, gallery import after camera permission denial, cancel-and-retry saving, and reopening through the original **Open PDF** flow. Canceling OCR on a 100-page draft preserved all pages.
- Independent readers verified English and Hindi PDF text extraction, password enforcement, and removal of redacted pixels and text in the test fixture. Word, Excel, and PowerPoint exports opened in independent readers.
- Printed OCR smoke tests covered Czech, Danish, Dutch, English, Finnish, French, German, Hindi, Hungarian, Italian, Norwegian, Polish, Portuguese, Romanian, Slovak, Spanish, Swedish, Turkish, and Vietnamese. The Norwegian, Romanian, and Spanish fixtures had minor character errors.
- Tablet, airplane-mode, and direct WIA scanner checks remain open. PDF/A-1b export, scanned handwriting recognition, and automatic stain, crease, glare, and finger cleanup are pending. Shadow correction and the manual eraser are available.

### Device verification build

```powershell
.\gradlew.bat -PstillreadIsolatedInstall :app:connectedDebugAndroidTest
```

This builds a separate Android application ID ending in `.verification`. The tests use fixture images and a private fixture draft in that installation.

## Project layout

StillRead is a single-module Android app written in Kotlin with XML Views, an AppCompat-based Material 3 theme, and AndroidX `PdfViewerFragment`.

| File | Purpose |
| --- | --- |
| [MainActivity.kt](app/src/main/java/com/personal/pdfreader/MainActivity.kt) | Handles the document picker, PDFs opened by other apps, and search controls |
| [ScanActivity.kt](app/src/main/java/com/personal/pdfreader/ScanActivity.kt) | Handles capture, import, page review, and saving or sharing scans |
| [desktop/](desktop/) | Contains the Windows scanner companion and its usage notes |
| [activity_main.xml](app/src/main/res/layout/activity_main.xml) | Defines the home screen and reader toolbar |
| [AndroidManifest.xml](app/src/main/AndroidManifest.xml) | Registers the launcher and PDF **Open with** entry |
| [app/build.gradle.kts](app/build.gradle.kts) | Defines the Android SDK configuration and dependencies |

## Roadmap

Recents, reopening at the last page read across app launches, and page bookmarks are planned. See [PLAN.md](PLAN.md) for their scope and device checks.
