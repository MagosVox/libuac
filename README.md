<!-- SPDX-License-Identifier: MPL-2.0 -->
<!-- Copyright (C) 2026 MagosVox -->

# libuac

A USB Audio Class (UAC1 and UAC2) host library for playback. It has three parts:

- a **control plane** in pure Kotlin on the JVM: it parses configuration descriptors, plans a playback stream, sets the clock and sampling rate, and sets Feature Unit volume (there is no mute and no volume read);
- a **transport** in C++17 on Linux usbfs: it selects the alternate setting and runs isochronous OUT, including explicit-feedback pacing, answering from the device's capture stream, and DoP packing;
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
| Asynchronous without a feedback endpoint | paced at the nominal rate; on a UAC2 alt whose function has a capture interface that carries implicit feedback data, optionally answered from that capture stream (see Answering) |
| Adaptive, synchronous | paced at the nominal rate |
| Implicit feedback (usage type 2) | not refused; the alt's IN endpoint (the capture endpoint) is planned as the feedback endpoint of an asynchronous data endpoint, and the stream reads it as feedback |

Also supported: Type I PCM (the packing table: 2-byte subslots with at most 16 bits, 3 with 24, 4 with 24 or 32), UAC2 raw-data alts (native DSD), DoP over a 3-byte PCM alt, full and high speed.

The transport sends playback traffic, and, only when the caller arms the answering stage, isochronous IN submits on the capture interface of the same file descriptor; it never reads the capture payload, only the packet lengths. The bus speed is not an input: the planner infers it, and returns it as `plan.speed`. A `bcdUSB` of 0x0300 or more is inferred as high speed; SuperSpeed is not modeled. Every Format Type descriptor is read as Type I, and the packing table covers subslot sizes only (2 bytes with at most 16 bits, 3 bytes with 24, 4 bytes with 24 or 32); an alt outside it is refused. The stream plays two channels: `UacStream.open` throws `IllegalArgumentException` (from `ConfigMapping.validate`) for a plan with another channel count. The C transport itself does not check the channel count.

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
// Optional, UAC2 only: answer from the device's capture stream. The plan names it (`plan.answering`), and the
// caller claims its interface (forced) in the same walk over the device's interfaces as the playback claim
// (`android/example/` does this); a refused claim only means "not armed".
val captureAlt = (plan.answering as? AnsweringWitness.Source)?.let { source ->
    source.captureAltFor(plan.sampleRateHz, plan.packetRateHz)?.takeIf { port.claimInterface(source.captureInterface, force = true) }
}   // resolved once; null means not armed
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
    captureAlt = captureAlt,
)
if (clock is Uac1ClockPlan) check(Uac1EndpointConfigurator.configurePostOpen(session, clock).readyToOpen)
// Preload the ring with 100 ms of the domain's silence, then audio: the worker waits for 50 ms in the ring.
check(stream.start() == UacStatus.OK)
Process.setThreadPriority(stream.workerTid, Process.THREAD_PRIORITY_URGENT_AUDIO)

// 4. Feed the ring from your own thread. In the DoP domains `buffer` holds raw DSD bytes and `write` packs
//    them; `stream.setDopMarker(...)` goes before the write of a new position.
val taken = stream.write(buffer, offset = 0, frames = frameCount)   // returns how many frames fit

// 5. Pause keeps the bus clocked with idle fill; resume goes back to the source.
stream.pause(); stream.resume()

// 6. End of content: the source runs empty, ask for the idle tail, wait for it under your own deadline,
//    close, free. A stream streams once. (An end on request is stream.flush() first.)
while (stream.queuedFrames() > 0) Thread.sleep(10)
stream.requestTail()
val deadline = System.nanoTime() + 50_000_000L
while (!stream.tailComplete() && System.nanoTime() < deadline) Thread.sleep(1)
stream.close(); stream.free()
port.releaseInterface(plan.interfaceNumber)   // and the capture interface, if it was claimed
```

`android/example/` also shows volume, the counters, the DoP mode, the capture claim and the end of a stream with an idle tail under a 50 ms deadline, and the re-walk of the open after a transient refusal of the alternate select (`UacOpenException.attempts` and `timeoutSeen` carry what that decision needs).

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
/* DoP domains: write each block with uac_stream_pack_dop into the frames you publish to the source. */
uac_stream_start(s);   /* once per open */
/* raise the thread priority of uac_stream_worker_tid(s) */
uac_stream_pause(s); uac_stream_resume(s);
/* ... source empty ... */
/* End of content: uac_stream_request_tail(s); poll uac_stream_tail_complete(s) until your own deadline; then */
uac_stream_close(s); uac_stream_free(s);   /* an end on request is uac_stream_flush first; uac_stream_stop is the alternative */
```

Link the `libuac::uac` target (`add_subdirectory(native)`). The clock, rate and interface claim are done by the caller before `open`, in the order below.

### Call order

The configuration is fixed for the life of a stream. A rate or format change is stop, close, free, configure, open.

- UAC2: claim the AudioStreaming interface (and, to answer from the capture stream, the capture AudioStreaming interface), wait 60 ms, set the clock and check `readyToOpen` (the Clock Valid poll is informational), open, start.
- UAC1: claim the AudioStreaming interface, wait 60 ms, open, set the endpoint sampling frequency, start.
- DoP: set the marker (`setDopMarker`) first, then write the frames of that position. The marker applies to the next frame written.

The USB Audio specifications do not state an order. If the open is refused with a transient errno (EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC or ENOMEM) and no timeout was seen, the caller may wait 100 ms and then 300 ms and run the clock step and the open again.

Rate switching: scan the device once on attach with `scanBaseline` (the rate a stream falls back to; null means the device cannot be planned, so refuse the stream), keep a set of refused rates per connection, and for each stream except native DSD decide with `rateSwitchMode`. The requested rate is the source rate unless the mode is `BASELINE_LOCKED`, which requests the scan baseline; under `FidelityPolicy.WIDE` it is always the scan baseline. For a UAC2 stream in `UAC2_PROVISIONAL` mode, probe the clock with `Uac2ClockConfigurator.probeRate` before `configurePreOpen`; a refusal goes into the refused set and the stream is planned again at the baseline. Pass the baseline as `baselineRateHz`. Native DSD requests its own rate and passes no baseline. Volume goes through `VolumeController.setLevel`, whose result feeds `StallSuppressor.record`.

The transport does no control transfers. Clock selection, rate setting, volume and the interface claims belong to the caller; the Kotlin control plane does them through `UsbControlPort`.

### Lifecycle

`open -> start -> (pause -> resume)* -> stop -> close -> free`. A stream streams once: `start` runs once per open, and a `start` after `stop` is refused.

- `open` selects the alternate setting, submits the feedback URBs (explicit feedback, or the capture stream when answering is armed) and sends no audio. The feedback windows complete, unreaped, between `open` and `start`; the worker reaps them first. The open settings are in `StreamPolicy`: `forceAlt0Bounce` (default true) selects alternate 0 and settles 50 ms first, `setInterfaceAttempts` (default 5, held to 1..5 by `StreamPolicy`) bounds the attempts to select the alternate, and `postSelectDelayMs` (default 150, held to 0..500 by `StreamPolicy`, applied only above 0) is the wait after the select. The transport's own default for each is zero (no bounce, one attempt, no wait); `ConfigMapping` supplies the defaults above. EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC and ENOMEM retry with waits of 5, 10, 20 and 40 ms (EINTR waits none); ETIMEDOUT retries once per open; every other errno stops at once.
- `start` starts the worker, which waits until the source holds 50 ms of audio at the nominal rate. The ring must hold more than that, or the worker never begins. Preload 100 ms of the domain's silence, then audio, before `start`. After that, a source with no frames gets idle fill: zero bytes for PCM, `0x69` (MSB) or `0x96` (LSB) for DSD, and for DoP a persistent two-frame pattern (markers `0x05` then `0xFA`, payload `0x69` or `0x96`). If the worker thread cannot be created, `start` returns `THREAD` after tearing the open down as a failed open does (capture alternate 0, feedback URBs discarded, the playback alternate 0, the descriptor closed): the stream is then closed, and `close` and `free` do nothing more.
- `flush` repositions the source: the ring is emptied under the transport's lock, the queued URBs play out, the DoP idle pattern is realigned, and the worker sends idle fill (`seekSilenceFrames`) until the ring holds more than 50 ms again. After it, for DoP call `setDopMarker` first, then write the new position's frames. `flush` can return `DRAIN`. `setSilenceByte` sets the byte idle fill repeats while no idle pattern is set, and leaves the pattern's position alone; `setSilencePattern` replaces the idle pattern (an empty or null pattern clears it) and zeroes its position.
- `pause` sets the pause state, then keeps the bus clocked with idle fill and pulls nothing from the source; `resume` goes back to the source and then clears the pause state. The pause state decides only how idle fill is counted: as `pauseSilenceFrames` while it is set, else as an underrun, whether or not the pulling is paused. DoP idle is realigned to the marker phase of the next frame to be written at `pause` and at `flush`: it follows the frames written, whether or not they have been sent, so a pause with an odd number of frames still queued aligns the idle to the last frame written, not to the wire. `pause` waits for the queued URBs, as `stop` does.
- `stop` is the natural ending of content. It asks the worker for a 10 ms idle tail and waits up to 50 ms (counted in 1 ms parks, not measured) for it to be reaped, so a DoP receiver keeps lock through the end of the audio. Audio the source still holds keeps flowing during that wait; whatever is left beyond it is cut when the worker is joined, so for a natural end let the source run empty first. The natural path does not realign the DoP idle pattern; a stop on request (`flush` then `stop`) does. `close` never sends a tail (it is an abort). `stop` then ends the worker and plays out the queued URBs. A second `stop` after `DRAIN` returns `OK`, and the feedback URBs stay in flight after `stop` until `close`. The alternate stays selected. If the kernel does not return every URB, `stop`, `pause` or `flush` returns `DRAIN`; `close` moves any URB the kernel has not returned to the process-wide retained list (see below).
- An end on request, which should not play out the source, is `flush` first (then the recipe, or `stop`): the queue is drained, the DoP idle pattern is realigned, and the tail is counted as `seekSilenceFrames`.
- The way to end play: `requestTail` (10 ms of idle fill; a second request starts it over), poll `tailComplete` against your own deadline, then `close` and `free`. The example uses a 50 ms wall-clock deadline in 1 ms parks, and flushes first only when the end was requested, never on a natural end. `stop` is the alternative: it does the same wait itself, capped at 50 ms in 1 ms parks, then ends the worker and plays out the queue.
- `close` aborts: alternate 0 (on the capture interface too, when one is held), cancel, reap. It resets `answeringCause` to `OFF`. `free` releases the handle.
- A URB the kernel has not returned by `close` is not freed. It is kept in one process-wide list, and only a later reap on the same connection returns and frees it; if that connection closes first, it is never freed. Until it is reaped it counts toward the queue depth of every stream in the process, on any device, so each later open is throttled; a stream whose queue is full of such URBs sends nothing, and only a new process recovers. `pause`, `flush` and `stop` return `DRAIN` while one is unreaped. The in-flight readouts and counters of a stream that reaps a retained URB are skewed by it and can read negative. This list is the library's only process-wide state.
- To end content cleanly: the source runs empty, then the recipe above. The tail ends idle fill, so a DoP receiver loses lock; a caller that wants lock held across a gap stays started with an empty source, or pauses.

### Threads and priority

- One stream per device file descriptor. This is not enforced. The library also submits on the capture interface of that descriptor when answering is armed; the caller claims that interface and releases it after `close`.
- Preload the ring with 100 ms of the domain's silence (zero bytes for PCM; `0x69` or `0x96` DSD bytes for the DSD and DoP domains), then audio, before `start`. The worker waits for 50 ms in the ring.
- The port lock is held for the whole of one control exchange or one group (the volume pair), and it is unbounded: a caller that needs a bound on how long a control call waits for it applies its own. A bounded wait is the caller's to add.
- `open`, `start`, `pause`, `resume`, `flush`, `setSilenceByte`, `setSilencePattern`, `stop`, `close` and `free` come from one control thread at a time, and all of them block. `setDopMarker` is ordered with `write` under the write lock (it waits while `flush` or a `write` runs). `requestTail`, `tailComplete` and the four readouts take no stream lock and may be called from any thread.
- `counters()` may be called from any thread. It waits for `pause`, `flush`, `stop` or `close` if one is running.
- `write` is for one producer thread. The ring is single-producer, single-consumer.
- The worker is a native thread. It never enters the Java runtime and never calls back into the stream.
- The worker asks the system for nice -19 once and ignores the answer; an unprivileged process may be refused. **Raise the worker's priority after `start`** yourself: read `stream.workerTid` and apply it, for example with `Process.setThreadPriority(tid, Process.THREAD_PRIORITY_URGENT_AUDIO)`.
- Use no other reaper on the same connection while a stream lives. That includes an Android `UsbRequest`. usbfs keeps one completion queue per open file, and a second reaper would take this stream's completions.

### The source ring

`UacStream.write` copies frames into a direct `ByteBuffer` in native memory and publishes a frame count to the worker with release ordering. The worker's `available` and `pull` read the count with acquire ordering, copy out, and advance their own count. Both counts are atomics in native memory. There is no JNI call per URB and no Java on the worker.

One ring frame is the wire frame, in every domain. In the DoP domains `UacStream.write` takes raw DSD frames of 2 bytes per channel (every channel's earlier byte, then every channel's later byte; `writeFrameBytes`), packs them into 3-byte-per-channel DoP frames as it copies them into the ring, and advances the write-side marker by exactly the frames it publishes. `write` takes a `reverseBits` flag per call for LSB-first bytes (it defaults to true for `DOP_LSB`). The source the worker pulls from therefore holds packed frames. The producer's order is: `setDopMarker`, then `write`.

The readouts `pipelineBytes` (bytes queued in the kernel, idle fill included, 0 while the pulling is paused), `inflightSourceBytes` (source audio in those, idle fill excluded), `inflightUrbs` (idle included) and `completedSourceBytes` (source audio in URBs completed since open) are lock-free. The library owns no reservoir: a caller that tracks its own pipeline adds `queuedFrames()` times `sourceFrameBytes`.

### Silence domain

You set the `SilenceDomain` for every stream; there is no default, because the idle pattern depends on what the frames are: `PCM`, `DSD_MSB` and `DSD_LSB` (raw-data alts), or `DOP_MSB` and `DOP_LSB` (a 3-byte PCM alt).

### Answering from the capture stream

An asynchronous UAC2 playback alt with no feedback endpoint of its own can be paced by the device's capture stream: the IN data endpoint of a separate capture interface in the same function, marked as carrying implicit feedback data. The plan reports what the descriptors say in `plan.answering` (an `AnsweringWitness`): `Source` names the capture interface, the IN endpoint, the shared service interval and the partner's alts, or `Unmet` names the first of three conditions that did not hold (the function, the partner, the interval). A plan carries one only for a UAC2 alt with an asynchronous data endpoint and no feedback endpoint, and never together with `plan.feedback`. `Source.captureAltFor(sampleRateHz, packetRateHz)` picks the partner alt whose `wMaxPacketSize` holds the stream's capture window (the smallest that does), or returns null when none does.

To arm it, the caller claims the capture AudioStreaming interface (forced) and passes the resolved capture alt (`captureAltFor`) as `captureAlt` to `UacStream.open`. The library selects that alt once, with no retry, allocates capture URB slots, submits capture URBs at open, and turns each completed one into a rate sample from the length of its packets (the payload is never read). The samples go through the same band, smoothing and trust steps as explicit feedback, with smoothing seeded at the nominal rate. Anything else leaves the stream paced by the nominal rate. A claim that is refused only means the stream is not armed.

`UacCounters.answeringCause` says what happened (an `AnsweringCause`; the transport reports 0 to 4):

| Value | Cause | Meaning |
|---|---|---|
| 0 | `OFF` | no answering source, or not armed |
| 1 | `ARMED` | the stream follows the capture stream |
| 2 | `ALT_REFUSED` | the capture description was incomplete, or the capture alt select was refused |
| 3 | `ALLOC_FAILED` | the capture slots could not be allocated; the open continues |
| 4 | `SUBMIT_REFUSED` | a capture submit was refused: trust and smoothing are cleared and the stream is paced nominally for the rest of the open |

`CAPACITY_MISS` (no capture alt holds the window at this rate) and `CLAIM_REFUSED` (the capture claim was refused) are the caller's own outcomes; they show only while the transport reports `OFF`. While `answeringCause` is `ARMED`, `feedbackTrusted`, `feedbackRateQ16` and `feedbackDeviationPpm` read the capture-derived rate, and `feedbackActive` is 1. `close` resets the cause to `OFF`.

### Counters

`stream.counters()` returns a `UacCounters` snapshot. Useful ones: `underrunEvents` and `underrunSilenceFrames` (idle URBs sent because the source was short while the pause state is clear), `pauseSilenceFrames` (idle fill sent while the pause state is set), `seekSilenceFrames` (after `flush`, and the tail of a stop on request), `gracefulDrainSilenceFrames` (idle frames sent during the tail, from either `requestTail` or `stop`), `deviceLost`, `submitFailures`, `isoFrameErrors`, `answeringCause`, and the feedback fields. `pauseSilenceFrames` counts idle fill while the pause state is set, which `pause` sets before it pauses the pulling. **A `packetClamps` above 0 means the plan is wrong:** a packet was cut to the endpoint's maximum. Treat it as a failure of the plan, not as a tuning value.

## Hardware

This repository's code has not yet run on a device. It is covered by JVM tests with fake ports and synthetic descriptors and by host tests of the transport against a scripted usbfs. Neither replaces a device.

Differences that are declared: the seek flag is raised under the stream lock, immediately before the flush, so a worker iteration cannot clear it before the flush has run; `stop` is kept, with its tail wait counted in 1 ms parks rather than measured (the example's end uses `requestTail` and `tailComplete` under a wall-clock deadline instead); and the reservoir low-water and volume-clamp counters, the checksum and gain on wire bytes, and the rate proof from the feedback deviation belong to machinery this library does not have.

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
