<!-- SPDX-License-Identifier: MPL-2.0 -->
<!-- Copyright (C) 2026 MagosVox -->

# libuac

<p align="center"><strong>The USB transport of <a href="https://github.com/MagosVox/VoxMachina">Vox Machina</a>, the premier bit-perfect engine on Android for USB DACs, freed for any player.</strong></p>

<p align="center">UAC1 and UAC2. PCM, native DSD and DoP. Your app speaks to the DAC directly:
no mixer, no resampler, no system volume, no AudioTrack. Android is left at the door.</p>

<p align="center"><strong>Nothing is added. Nothing is taken. The bytes you write are the bytes the DAC receives.</strong></p>

For those who would build their own player. Bring the decoder and the face; libuac carries the rest to the silicon.

- **`kotlin/`**: the control plane. It parses descriptors, plans the stream, sets the clock, rate and Feature Unit volume, and switches rates. Plain JVM.
- **`native/`**: the isochronous OUT transport over Linux usbfs, in C++17. It covers explicit feedback, implicit feedback from a capture interface, and DoP. Its one public header is `native/include/libuac/uac_stream.h`.
- **`android/library/`**: `AndroidUsbControlPort` and `UacStream`, which joins the transport through JNI and a ring written from Kotlin.
- **`android/example/`**: a working caller. Read it first.

## Approach

The USB Audio Class specifications are the floor. On top of them, libuac reproduces the behaviour of the Vox Machina USB core. That behaviour improves on the specifications wherever they leave something unsaid or fall short in practice:
- the open order and its settle times;
- the bounded retry of the alternate select;
- the feedback trust rules;
- answering from a capture interface.

What that gives you:

- **Robust.** Every wait, retry and refusal is bounded and deliberate.
- **It simply works.** The same sequence runs for every device.
- **Proven in the field.** This is the behaviour Vox Machina plays with on real DACs, shipping on Google Play; [the Concordance](https://voxmachina.audio/dossiers/) lists the DACs listeners have brought to it.
- **No per-device quirk handling, by design.** There is no quirk table and none will be added. A device that Linux serves only through a quirk is a declared gap.

License MPL-2.0 (`LICENSE`). The Gradle wrapper is Apache-2.0 (`NOTICE`). The library grew out of the USB audio code of [Vox Machina](https://github.com/MagosVox/VoxMachina), which does not depend on it.

## Scope

- **Sync types:** async with explicit feedback, async answered from a capture interface (UAC2), async without feedback, adaptive, and synchronous. The last three are paced at the nominal rate.
- **Formats:** Type I PCM with 2-, 3- and 4-byte subslots, native DSD (UAC2 raw data), and DoP over a 3-byte alt.
- **Speeds:** full and high speed. SuperSpeed is not modelled.
- **Channels:** two only.
- **Control transfers:** the transport performs none. The caller does the claims, clock, rate and volume, through the Kotlin control plane.

## Use

`android/example/` runs the whole sequence:

1. Parse and plan. On UAC2, read the rate range and plan again.
2. Claim the interface, then wait 60 ms. To answer from a capture interface, also claim it, and pass `captureAltFor(...)` as `captureAlt`.
3. On UAC2, `configurePreOpen`.
4. Call `UacStream.open`.
5. On UAC1, `configurePostOpen`.
6. Preload 100 ms of silence, then call `start`.
7. Raise the worker's priority: `Process.setThreadPriority(stream.workerTid, THREAD_PRIORITY_URGENT_AUDIO)`.

To end:

- **End of content:** let the ring run empty, call `requestTail`, poll `tailComplete` against your own deadline, then `close` and `free`.
- **End on request:** call `flush` first.
- `stop` is the alternative to the tail recipe.

A stream streams once: a rate or format change means close, free, configure, open.

**Rate switching:**

- Call `scanBaseline` once per connection.
- Keep the set of refused rates.
- Decide with `rateSwitchMode`.
- For `UAC2_PROVISIONAL`, call `probeRate` before `configurePreOpen`.

A transient open refusal (`UacOpenException`) may be retried after 100 ms and then 300 ms.

## Rules

- **Threads:**
  - Control calls come from one thread at a time.
  - `write` comes from one producer thread.
  - `requestTail`, `tailComplete`, the readouts and `counters()` may come from any thread.
  - In DoP, call `setDopMarker` before the `write` of a new position.
- **One reaper per connection:** one stream per connection, and no other reaper on it (an Android `UsbRequest` counts as one).
- **Silence domain:** set `SilenceDomain` for every stream. There is no default.
- **Wedged URBs:** a URB the kernel never returns is not freed at `close`. From Linux 4.4 on, this cannot occur: SET_INTERFACE kills every URB on the interface first, and a stuck controller blocks that call rather than leaving a URB behind. The list exists only for a kernel that does otherwise.
  - It stays in one process-wide list until a later reap on the same connection returns it. If that connection closes first, it is never freed.
  - Until then it counts against the queue of every stream in the process.
  - `pause`, `flush` and `stop` return `DRAIN`, and readouts can go negative.
  - A full queue of these sends nothing, and only a new process clears it.
- **Plan check:** `packetClamps > 0` means the plan is wrong.

Field meanings, counters and `answeringCause` values are documented in `uac_stream.h` and the KDoc.

**Declared differences:**

- The seek flag is raised under the stream lock, immediately before the flush.
- `stop` counts its tail wait in 1 ms parks, not in measured time.

## Build

JDK 17, Android SDK 35, NDK 28.2.13676358, CMake 3.22.1.

```
./gradlew :kotlin:test
./gradlew :android:example:assembleDebug
cmake -S native -B build/native -DLIBUAC_HOST_TESTS=ON
```

The host tests need `linux/usbdevice_fs.h`. For hosts that lack it, `native/test/shim/` has a stand-in.

Contributing: a device that would need a quirk is a bug report. Any change in behaviour is the maintainer's decision.
