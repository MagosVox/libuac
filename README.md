<!-- SPDX-License-Identifier: MPL-2.0 -->
<!-- Copyright (C) 2026 MagosVox -->

# libuac

A USB Audio Class (UAC1 and UAC2) host library for playback. It has three parts:

- a **control plane** in pure Kotlin on the JVM: it parses configuration descriptors, plans a playback stream, sets the clock and sampling rate, and sets Feature Unit volume (there is no mute and no volume read);
- a **transport** in C++17 on Linux usbfs: it selects the alternate setting and runs isochronous OUT, including explicit-feedback pacing and DoP packing;
- an **Android adapter**: a `UsbControlPort` over `UsbDeviceConnection`, and a JNI join that gives the transport a ring of audio frames written from Kotlin.

Its sequences, waits and refusals are the ones set out below, and they are the same for every device. **There is no quirk table, by design:** no device list, no VID/PID branch, no per-device default. Every sequence runs the same for every device. A device that Linux serves only through a quirk entry is a declared gap.

License: MPL-2.0 (see `LICENSE`). The Gradle wrapper files are Apache-2.0 (see `NOTICE`).

Origin: this library grew out of the USB audio code of [Vox Machina](https://github.com/MagosVox/VoxMachina). That app does not depend on it.

## Modules

| Directory | What | Depends on |
|---|---|---|
| `kotlin/` | Descriptor model and parser, playback planner, bus geometry, clock and rate configurators, volume controller, the `UsbControlPort` interface. Plain JVM, no Android, no coroutines. | nothing |
| `native/` | `uac_stream.h` and its implementation. One public header. Built with CMake. | Linux `usbdevice_fs.h` |
| `android/library/` | `AndroidUsbControlPort`, `UacStream` (the JNI join and source ring). | `kotlin/`, `native/` |
| `android/example/` | A small app: pick the DAC, request permission, play a generated tone, show the counters. | `android/library/` |

## What it supports

| Data endpoint | Support |
|---|---|
| Asynchronous with an explicit feedback endpoint | paced by the device's feedback |
| Asynchronous without a feedback endpoint | paced at the nominal rate |
| Adaptive, synchronous | paced at the nominal rate |
| Implicit feedback (usage type 2) | not refused; the alt's IN endpoint (the capture endpoint) is planned as the feedback endpoint of an asynchronous data endpoint, and the stream reads it as feedback |

Also supported: Type I PCM (the packing table: 2-byte subslots with at most 16 bits, 3 with 24, 4 with 24 or 32), UAC2 raw-data alts (native DSD), DoP over a 3-byte PCM alt, full and high speed.

There is no capture: the transport sends playback traffic only, and no capture-side traffic. The bus speed is not an input: the planner infers it, and returns it as `plan.speed`. A `bcdUSB` of 0x0300 or more is inferred as high speed; SuperSpeed is not modeled. Every Format Type descriptor is read as Type I, and the packing table covers subslot sizes only (2 bytes with at most 16 bits, 3 bytes with 24, 4 bytes with 24 or 32); an alt outside it is refused. The stream plays two channels: `UacStream.open` throws `IllegalArgumentException` (from `ConfigMapping.validate`) for a plan with another channel count. The C transport itself does not check the channel count.

## Quick start (Android)

Add `:android:library` to your build. It brings `:kotlin` along. This is the order `android/example/` runs; copy it from there.

```kotlin
// 1. One port per connection, one session over it. `connection` is an open UsbDeviceConnection
//    (permission already granted).
val port = AndroidUsbControlPort(device, connection)
val session = PortSession(port)

// 2. Parse and plan. The plan infers the bus speed (plan.speed). For UAC2, read the clock's rate range
//    first and plan again with it.
val config = parseConfiguration(connection.rawDescriptors, session.logger)
val request = PlaybackRequest(rateHz = 96_000, channels = 2, sourceBitDepth = 24)
var plan = (planPlayback(config, request, FidelityPolicy.BIT_PERFECT) as PlaybackPlanResult.Planned).plan
var rateRangeKnown = true
var range: RateRange? = null
(plan.clock as? Uac2ClockPlan)?.let { clock ->
    range = Uac2ClockConfigurator.readRateRange(session, clock)
    rateRangeKnown = range is RateRange.Ranges
    plan = (planPlayback(config, request, FidelityPolicy.BIT_PERFECT, range) as PlaybackPlanResult.Planned).plan
}
val scanRateHz: Int? = scanBaseline(config, range)   // once per connection, on attach
// 3. Claim, wait 60 ms, set the clock (UAC2), open, start. `scanRateHz` is the connection's scan
//    baseline. Null means the device cannot be planned: refuse the stream (this sketch skips that check).
check(port.claimInterface(plan.interfaceNumber, force = true))
Thread.sleep(60)
val clock = plan.clock
var discoveryPermitted = false
if (clock is Uac2ClockPlan) {
    val outcome = Uac2ClockConfigurator.configurePreOpen(
        session, clock, baselineRateHz = scanRateHz,   // null only for native DSD; a null scan refuses the stream
        rateRangeKnown = rateRangeKnown,
    )
    check(outcome.readyToOpen)
    discoveryPermitted = outcome.feedbackDiscoveryPermitted
}
val stream = UacStream.open(
    connection, plan, StreamPolicy(SilenceDomain.PCM, ringFrames = plan.sampleRateHz / 4), discoveryPermitted,
)
if (clock is Uac1ClockPlan) check(Uac1EndpointConfigurator.configurePostOpen(session, clock).readyToOpen)
// Preload the ring with 100 ms of the domain's silence, then audio: the worker waits for 50 ms in the ring.
check(stream.start() == UacStatus.OK)
Process.setThreadPriority(stream.workerTid, Process.THREAD_PRIORITY_URGENT_AUDIO)

// 4. Feed the ring from your own thread.
val taken = stream.write(buffer, offset = 0, frames = frameCount)   // returns how many frames fit

// 5. Pause keeps the bus clocked with idle fill; resume goes back to the source.
stream.pause(); stream.resume()

// 6. End of content: the source runs empty, stop plays out the queue then the tail, close, free.
//    A stream streams once. (A stop on request is stream.flush() first.)
while (stream.queuedFrames() > 0) Thread.sleep(10)
stream.stop(); stream.close(); stream.free()
port.releaseInterface(plan.interfaceNumber)
```

`android/example/` also shows volume, the counters, the DoP mode and the re-walk of the open after a transient refusal of the alternate select (`UacOpenException.attempts` and `timeoutSeen` carry what that decision needs).

### Quick start (JVM only)

The control plane has no Android dependency. Implement `UsbControlPort` over your host's USB API (a libusb binding, for example), then:

```kotlin
val config = parseConfiguration(rawDescriptors)               // the device's configuration bytes
val plan = (planPlayback(config, PlaybackRequest(rateHz = 48_000, channels = 2, sourceBitDepth = 24), FidelityPolicy.BIT_PERFECT)
    as PlaybackPlanResult.Planned).plan
val session = PortSession(myPort)
val function = checkNotNull(config.function)
val unit = function.volumeFeatureUnit()
val volume = VolumeController(session, function.version, function.controlInterface)
```

`plan` holds everything a transport needs: the inferred bus speed, interface, alternate setting, endpoint, sync type, feedback endpoint, packet rate and maximum packet size, and the clock plan.

### Quick start (native)

`native/include/libuac/uac_stream.h` is the only public header. Fill a `uac_stream_config` from the plan (the field meanings are documented in the header), supply `available` and `pull` callbacks for your source, then:

```c
uac_stream* s = NULL;
if (uac_stream_open(&config, usbfs_fd, &s) != UAC_OK) {
    /* uac_last_open_errno(), uac_last_open_attempts(), uac_last_open_timeout_seen() */
}
uac_stream_start(s);   /* once per open */
/* raise the thread priority of uac_stream_worker_tid(s) */
uac_stream_pause(s); uac_stream_resume(s);
/* ... source empty ... */
uac_stream_stop(s); uac_stream_close(s); uac_stream_free(s);   /* a stop on request is uac_stream_flush first */
```

Link the `libuac::uac` target (`add_subdirectory(native)`). The clock, rate and interface claim are done by the caller before `open`, in the order below.

### Call order

The configuration is fixed for the life of a stream. A rate or format change is stop, close, free, configure, open.

- UAC2: claim the AudioStreaming interface, wait 60 ms, set the clock and check `readyToOpen` (the Clock Valid poll is informational), open, start.
- UAC1: claim the AudioStreaming interface, wait 60 ms, open, set the endpoint sampling frequency, start.

The USB Audio specifications do not state an order. If the open is refused with a transient errno (EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC or ENOMEM) and no timeout was seen, the caller may wait 100 ms and then 300 ms and run the clock step and the open again.

Rate switching: scan the device once on attach with `scanBaseline` (the rate a stream falls back to; null means the device cannot be planned, so refuse the stream), keep a set of refused rates per connection, and for each stream except native DSD decide with `rateSwitchMode`. The requested rate is the source rate unless the mode is `BASELINE_LOCKED`, which requests the scan baseline; under `FidelityPolicy.WIDE` it is always the scan baseline. For a UAC2 stream in `UAC2_PROVISIONAL` mode, probe the clock with `Uac2ClockConfigurator.probeRate` before `configurePreOpen`; a refusal goes into the refused set and the stream is planned again at the baseline. Pass the baseline as `baselineRateHz`. Native DSD requests its own rate and passes no baseline. Volume goes through `VolumeController.setLevel`, whose result feeds `StallSuppressor.record`.

The transport does no control transfers. Clock selection, rate setting, volume and the interface claim belong to the caller; the Kotlin control plane does them through `UsbControlPort`.

### Lifecycle

`open -> start -> (pause -> resume)* -> stop -> close -> free`. A stream streams once: `start` runs once per open, and a `start` after `stop` is refused.

- `open` selects the alternate setting and sends no audio. It takes about 200 ms of settle delays: alternate 0 first, a 50 ms settle, up to five attempts to select the alternate, then a 150 ms settle. EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC and ENOMEM retry with waits of 5, 10, 20 and 40 ms (EINTR waits none); ETIMEDOUT retries once per open; every other errno stops at once.
- `start` starts the worker, which waits until the source holds 50 ms of audio at the nominal rate. The ring must hold more than that, or the worker never begins. Preload 100 ms of the domain's silence, then audio, before `start`. After that, a source with no frames gets idle fill: zero bytes for PCM, `0x69` (MSB) or `0x96` (LSB) for DSD, and for DoP a persistent two-frame pattern (markers `0x05` then `0xFA`, payload `0x69` or `0x96`).
- `flush` repositions the source: the ring is emptied under the transport's lock, the queued URBs play out, the DoP idle pattern is realigned, and the worker sends idle fill (`seekSilenceFrames`) until the ring holds more than 50 ms again. After it, write the new position and, for DoP, call `setDopMarker` once the source holds that position. `flush` can return `DRAIN`.
- `pause` keeps the bus clocked with idle fill and pulls nothing from the source; `resume` goes back to the source. DoP idle is realigned to the audio's next marker at `pause` and at `flush`, read from the wire phase (fixed when audio is packed at pull). `pause` waits for the queued URBs, as `stop` does.
- `stop` is the natural ending of content. It asks the worker for a 10 ms idle tail and waits up to 50 ms (counted in 1 ms parks, not measured) for it to be reaped, so a DoP receiver keeps lock through the end of the audio. Audio the source still holds keeps flowing during that wait; whatever is left beyond it is cut when the worker is joined, so for a natural end let the source run empty first. The natural path does not realign the DoP idle pattern; a stop on request (`flush` then `stop`) does. `close` never sends a tail (it is an abort). `stop` then ends the worker and plays out the queued URBs. A second `stop` after `DRAIN` returns `OK`, and the feedback URBs stay in flight after `stop` until `close`. The alternate stays selected. If the kernel does not return every URB, `stop`, `pause` or `flush` returns `DRAIN`; the slots are retained and `close` releases them.
- A stop on request, which should not play out the source, is `flush` and then `stop`: the queue is drained, the DoP idle pattern is realigned, and the tail is counted as `seekSilenceFrames`.
- `close` aborts: alternate 0, cancel, reap. `free` releases the handle.
- To end content cleanly: the source runs empty, `stop` plays out the queue and then the tail, `close`, `free`. `stop` ends idle fill after its tail, so a DoP receiver loses lock; a caller that wants lock held across a gap stays started with an empty source, or pauses.

### Threads and priority

- One stream per device file descriptor. This is not enforced.
- Preload the ring with 100 ms of the domain's silence (zero bytes for PCM; `0x69` or `0x96` DSD bytes for the DSD and DoP domains), then audio, before `start`. The worker waits for 50 ms in the ring.
- The port lock is held for the whole of one control exchange or one group (the volume pair), and it is unbounded: a caller that needs a bound on how long a control call waits for it applies its own. A bounded wait is the caller's to add.
- `open`, `start`, `pause`, `resume`, `flush`, `setDopMarker`, `stop`, `close` and `free` come from one control thread at a time, and all of them block.
- `counters()` may be called from any thread. It waits for `pause`, `flush`, `stop` or `close` if one is running.
- `write` is for one producer thread. The ring is single-producer, single-consumer.
- The worker is a native thread. It never enters the Java runtime and never calls back into the stream.
- The worker asks the system for nice -19 once and ignores the answer; an unprivileged process may be refused. **Raise the worker's priority after `start`** yourself: read `stream.workerTid` and apply it, for example with `Process.setThreadPriority(tid, Process.THREAD_PRIORITY_URGENT_AUDIO)`.
- Use no other reaper on the same connection while a stream lives. That includes an Android `UsbRequest`. usbfs keeps one completion queue per open file, and a second reaper would take this stream's completions.

### The source ring

`UacStream.write` copies frames into a direct `ByteBuffer` in native memory and publishes a frame count to the worker with release ordering. The worker's `available` and `pull` read the count with acquire ordering, copy out, and advance their own count. Both counts are atomics in native memory. There is no JNI call per URB and no Java on the worker.

One source frame is the wire frame, except in the DoP domains, where it is 2 DSD bytes per channel (every channel's earlier byte, then every channel's later byte), and the transport packs it.

### Silence domain

You set the `SilenceDomain` for every stream; there is no default, because the idle pattern depends on what the frames are: `PCM`, `DSD_MSB` and `DSD_LSB` (raw-data alts), or `DOP_MSB` and `DOP_LSB` (a 3-byte PCM alt).

### Counters

`stream.counters()` returns a `UacCounters` snapshot. Useful ones: `underrunEvents` and `underrunSilenceFrames` (idle URBs sent because the source was short and the stream was not paused), `pauseSilenceFrames` (idle fill sent while paused), `seekSilenceFrames` (after `flush`, and the tail of a stop on request), `gracefulDrainSilenceFrames` (the tail of `stop`), `deviceLost`, `submitFailures`, `isoFrameErrors`, and the feedback fields. **A `packetClamps` above 0 means the plan is wrong:** a packet was cut to the endpoint's maximum. Treat it as a failure of the plan, not as a tuning value.

## Hardware

This repository's code has not yet run on a device. It is covered by JVM tests with fake ports and synthetic descriptors and by host tests of the transport against a scripted usbfs. Neither replaces a device.

Differences that are declared: the DoP realign reads the wire phase at `pause` and `flush` (audio is packed at pull) where the app this library grew out of reads the tail of its reservoir; the 50 ms tail wait is counted in 1 ms parks, not wall-clock; and its reservoir low-water and volume-clamp counters belong to machinery this library does not have.

## Building

You need JDK 17, the Android SDK (platform 35), NDK 28.2.13676358 and CMake 3.22.1.

```
./gradlew :kotlin:test                   # control plane tests
./gradlew :android:example:assembleDebug # library, JNI, example APK
cmake -S native -B build/native -DLIBUAC_HOST_TESTS=ON   # transport host tests
```

The host transport tests need a `linux/usbdevice_fs.h` on the include path; `native/test/shim/` has a stand-in for hosts that lack one.

## Contributing

There is no quirk table and none will be added. A device that needs one is a bug report. A change in behavior needs the maintainer's decision, like any other change.
