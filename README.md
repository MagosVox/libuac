# libuac

A small, dependency-free Kotlin library for the USB Audio Class control plane: it parses UAC1 and UAC2 configuration descriptors into a typed model, derives isochronous packet geometry, and issues the clock, rate and Feature Unit volume and mute requests, all over a transport interface you supply.

License: MPL-2.0. See `LICENSE`.

The Gradle wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) are from Gradle and are licensed under Apache-2.0.
