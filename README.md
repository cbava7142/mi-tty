# MI-TTY

MI-TTY is a Kotlin and Jetpack Compose terminal-style Android application for nearby Bluetooth chat. It is licensed under the MIT License.

## Build

Use JDK 17 and Android SDK platform/build tools 34:

```sh
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the same test and build tasks for pushes to `main` and uploads the APK as a workflow artifact.

## Privacy and platform notes

The app declares no internet or network-state permission. Preferences (policy acceptance, local handle, theme, biometric-guard setting) are stored with AndroidX DataStore; chat content is held in an in-memory Compose state list and cleared when a chat ends or the activity is destroyed. Clearing references is not a guaranteed physical overwrite of memory.

Nearby discovery advertises the MI-TTY Bluetooth service UUID and makes the chosen handle and device model readable from the GATT metadata characteristic. Android Bluetooth may expose a rotating device address as part of discovery. Direct chat uses insecure RFCOMM without a pairing PIN prompt and does not provide end-to-end encryption. RSSI-derived distance is a rough estimate, not a measurement.

Only the AndroidX libraries needed for Compose, DataStore, and biometric prompts are used. No Play Services, Firebase, analytics, account service, or cloud backend is included.
