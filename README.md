# Nemo AI — Premium Android Assistant (GitHub Build)

A Kotlin + Jetpack Compose Android starter for an Urdu / English personal voice assistant. The interface uses a dark violet / electric-blue visual style and a dedicated full-screen settings center.

## Included in this package
- Premium dark-purple dashboard and redesigned full-screen settings UI.
- Editable AI name / wake phrase (default: Nimo).
- Editable mobile user's name; the AI prompt and wake response use this name.
- Optional offline preference passed to Android SpeechRecognizer (`EXTRA_PREFER_OFFLINE`). Actual offline availability depends on the installed recognition provider and language packs.
- Experimental foreground wake-word listener with an ongoing Android notification.
- Quick actions for alarm handoff, Wi-Fi panel, Bluetooth enable prompt, torch, brightness, volume, dialer, SMS composer, WhatsApp, YouTube and calculator.
- Optional OpenAI chat using the user's own API key.
- Small in-app credit: **Developer: Sadaqat Ali Qadri**.
- GitHub Actions workflow to build and upload a debug APK.

## Important limitations — please read
- **Owner-only offline speaker verification is NOT implemented yet.** The current listener detects the configured wake phrase; it does not identify whether the speaker is the phone owner. The settings page clearly marks this as not active. Do not treat the app as a biometric lock or security system.
- A true owner-only feature requires an on-device speaker-embedding / verification model, compatible model assets for Android ABIs, enrollment flow, threshold calibration and device testing. Those model assets and integration are not included in this package.
- The offline preference requests on-device speech recognition, but Android's installed speech provider may ignore it or lack an Urdu offline language pack.
- Wake-word listening is experimental. Android may restrict microphone foreground services, especially after force-stop, reboot, or battery optimization.
- Some system controls open Android settings panels or confirmation screens rather than silently changing protected settings. Calls and SMS remain user-confirmed through the dialer/composer.
- Cloud AI chat requires an internet connection and the user's own OpenAI API key. Keep the key private.

## GitHub build steps
1. Extract this ZIP.
2. Upload **all files and folders inside it** to the root of your existing `Nemo-Ai` repository (do not upload an extra parent folder).
3. Commit the changes to `main`.
4. Open the repository's **Actions** tab and select **Build Nemo AI APK**.
5. When the workflow succeeds, download the `Nemo-AI-debug-apk` artifact.

The project has not been built or device-tested in this environment. A successful GitHub Actions run is still required before treating the APK as verified. If it fails, share the full failing step and error log.

## Voice output preference
Nemo AI now prefers a soft feminine Urdu (Pakistan) Text-to-Speech voice when the Android device's installed TTS engine exposes a matching voice. It also offers a voice test button in Settings and a gentle speech-rate/pitch preference. Android devices do not all ship the same Urdu voices, and Android TTS does not provide a reliable standardized age/gender/accent guarantee; if no feminine Pakistani Urdu voice is installed, the app falls back to an available Urdu voice. Install an Urdu (Pakistan) voice in the device's Text-to-Speech settings for the best result. The app does not bundle a human voice recording.
