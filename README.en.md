# Spirit Horizon

[Français](README.md)

Spirit Horizon is an experimental dashboard for Mustang Mach‑E SYNC, based on [AARE](https://github.com/prototux/AARE). It brings together navigation, charging, battery status, weather, and music. The project is independent of Ford, Google, Apple, and the AARE team.

It was tested on a Mustang Mach‑E with SYNC and a Samsung Galaxy S23 Ultra. Compatibility and audio routing may vary by phone and head unit. This version runs on Android.

## Screenshots

| Charging on SYNC | Immersive guidance | Spirit map |
| --- | --- | --- |
| ![Nearby charging stations on SYNC](docs/screenshots/recharge-sync.png) | ![Junction sign and recommended lanes](docs/screenshots/guidage-immersion.jpg) | ![Map with a charging stop in Bonneville](docs/screenshots/carte-spirit.png) |
| Photo from a test in the Mach‑E | Development preview by Thor | V0.27 development preview |

## Build

Install the Android SDK and a JDK from version 17 to 21. Configure the SDK path in Android Studio or through `ANDROID_HOME`. Web assets are in `spirit-web/public`.

```sh
./build.sh :app:assembleDebug
node --test spirit-web/tests/*.test.mjs
```

The test APK is generated in `app/build/outputs/apk/debug/` and uses the local debug signing key.

TomTom and HERE are optional. To enable them, use your own API keys in the local Gradle configuration. See the [installation and testing guide in French](docs/INSTALLATION-SPIRIT.md).

## Audio on SYNC

The tested setup used [thedjchi’s Shizuku fork](https://github.com/thedjchi/Shizuku/releases), installed separately. Audio setup requirements depend on the head unit.

## Credits and license

The projection layer is based on [AARE by prototux](https://github.com/prototux/AARE). See the [upstream README](docs/AARE-UPSTREAM.md) and [GPL‑3.0 license](LICENSE). Spirit Horizon adds the dashboard, route-planning integrations, and adaptations tested on the Mach‑E. AI assisted development, and the project was tested on the hardware listed above.
