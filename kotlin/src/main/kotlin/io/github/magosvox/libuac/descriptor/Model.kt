// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

/**
 * The audio structure of one USB configuration, read from its raw descriptor bytes.
 *
 * Entity identifiers are unique only within one audio function, so every entity and every
 * streaming interface lives inside its [AudioFunction]; a composite device with several audio
 * functions yields several entries in [functions].
 */
public data class UacConfiguration(
    /** The device descriptor's identity fields, or null when the bytes do not start with one. */
    public val device: DeviceIdentity?,
    /** One entry per audio function whose class version is 1.00 or 2.00. */
    public val functions: List<AudioFunction>,
    /** Audio interfaces the library does not model, each with the reason. */
    public val unsupported: List<UnsupportedInterface>,
    /** True when the bytes held a second configuration descriptor; it was not read. */
    public val hasFurtherConfigurations: Boolean,
)

/**
 * The device descriptor fields, kept as data. Nothing in the library branches on them.
 * [bcdUsb] is the specification release the device claims; it is not the negotiated bus speed.
 */
public data class DeviceIdentity(
    public val bcdUsb: Int,
    public val vendorId: Int,
    public val productId: Int,
    public val bcdDevice: Int,
)

/** An audio interface that is described but not modelled. [code] is one of [UnsupportedCodes]. */
public data class UnsupportedInterface(
    public val interfaceNumber: Int,
    public val code: String,
)

/** The reasons the model reports instead of guessing. */
public object UnsupportedCodes {
    /** The AudioControl header names a class release other than 1.00 or 2.00. */
    public const val ADC_VERSION: String = "ADC_VERSION"

    /** An AudioStreaming interface that no AudioControl interface owns. */
    public const val ORPHAN_STREAM_INTERFACE: String = "ORPHAN_STREAM_INTERFACE"

    /** The paired endpoint carries implicit feedback (usage type 10). */
    public const val IMPLICIT_FEEDBACK: String = "IMPLICIT_FEEDBACK"

    /** The second endpoint of an asynchronous alt is not a valid feedback pipe. */
    public const val INVALID_SYNC_PIPE: String = "INVALID_SYNC_PIPE"

    /** The alt's first endpoint is not isochronous. */
    public const val DATA_ENDPOINT_NOT_ISOCHRONOUS: String = "DATA_ENDPOINT_NOT_ISOCHRONOUS"

    /** A Format Type field is outside the range the specifications allow. */
    public const val FORMAT_FIELD_OUT_OF_RANGE: String = "FORMAT_FIELD_OUT_OF_RANGE"

    /** A Format Type descriptor is shorter than its own count fields require. */
    public const val FORMAT_TRUNCATED: String = "FORMAT_TRUNCATED"

    /** The class-specific AS_GENERAL descriptor is too short to hold the fields the alt needs. */
    public const val AS_GENERAL_TRUNCATED: String = "AS_GENERAL_TRUNCATED"

    /** One service interval of the data endpoint would carry more than 3072 bytes. */
    public const val BYTES_PER_INTERVAL: String = "BYTES_PER_INTERVAL"

    /** The feedback endpoint's `bInterval` is outside 1..16. */
    public const val FEEDBACK_INTERVAL: String = "FEEDBACK_INTERVAL"

    /** A Format Type descriptor of a type the library does not read: `FORMAT_TYPE_<n>`. */
    public fun formatType(n: Int): String = "FORMAT_TYPE_$n"
}

/** The audio class release an [AudioFunction] follows. */
public enum class UacVersion { UAC1, UAC2 }

/** One audio function: an AudioControl interface, its entities and its AudioStreaming interfaces. */
public data class AudioFunction(
    public val controlInterface: Int,
    public val version: UacVersion,
    /** The header's `bcdADC` field. */
    public val bcdAdc: Int,
    public val entities: List<AcEntity>,
    public val streams: List<StreamInterface>,
)

// ---------------------------------------------------------------------------------------------
// AudioControl entities
// ---------------------------------------------------------------------------------------------

/** How a control is declared in a descriptor bitmap. */
public enum class ControlPresence {
    /** Not present. */
    ABSENT,

    /** UAC2 bit pair `01`: present, the host cannot change it. */
    READ_ONLY,

    /** UAC2 bit pair `11`: present and the host can change it. */
    HOST_PROGRAMMABLE,

    /** UAC1 set bit: present; UAC1 has no read-only distinction. */
    PRESENT,
}

/** An entity declared by a class-specific AudioControl descriptor. */
public sealed interface AcEntity {
    /** The unit, terminal or clock identifier (`bTerminalID`, `bUnitID` or `bClockID`). */
    public val id: Int
}

/** Input Terminal (UAC1 Table 4-3; UAC2 Table 4-9). */
public data class InputTerminal(
    override val id: Int,
    public val terminalType: Int,
    public val associatedTerminal: Int,
    /** UAC2 only: the clock entity the terminal is clocked by (`bCSourceID`). */
    public val clockSourceId: Int?,
) : AcEntity

/** Output Terminal (UAC1 Table 4-4; UAC2 Table 4-10). */
public data class OutputTerminal(
    override val id: Int,
    public val terminalType: Int,
    public val associatedTerminal: Int,
    public val sourceId: Int,
    /** UAC2 only: the clock entity the terminal is clocked by (`bCSourceID`). */
    public val clockSourceId: Int?,
) : AcEntity

/**
 * Feature Unit (UAC1 Table 4-7; UAC2 Table 4-13).
 * [channels] holds one entry per `bmaControls` element: index 0 is the master channel.
 */
public data class FeatureUnit(
    override val id: Int,
    public val sourceId: Int,
    public val channels: List<ChannelControls>,
) : AcEntity

/** The controls one channel of a [FeatureUnit] declares; absent controls are not stored. */
public data class ChannelControls(
    public val channelIndex: Int,
    public val controls: Map<FeatureUnitControl, ControlPresence>,
)

/**
 * The Feature Unit control selectors. UAC1 defines the first ten as single bits of
 * `bmaControls` (Table 4-7); UAC2 defines all fifteen as two-bit fields (Table 4-13).
 * [selector] is the control selector value, also the field position plus one.
 */
public enum class FeatureUnitControl(public val selector: Int, public val inUac1: Boolean) {
    MUTE(0x01, true),
    VOLUME(0x02, true),
    BASS(0x03, true),
    MID(0x04, true),
    TREBLE(0x05, true),
    GRAPHIC_EQUALIZER(0x06, true),
    AUTOMATIC_GAIN(0x07, true),
    DELAY(0x08, true),
    BASS_BOOST(0x09, true),
    LOUDNESS(0x0A, true),
    INPUT_GAIN(0x0B, false),
    INPUT_GAIN_PAD(0x0C, false),
    PHASE_INVERTER(0x0D, false),
    UNDERFLOW(0x0E, false),
    OVERFLOW(0x0F, false),
}

/**
 * A unit that only routes or processes signal: Mixer, Selector, Processing, Effect, Extension and
 * Sampling Rate Converter units. [sourceIds] are the entities feeding its input pins; they let
 * the library follow a signal path through the unit.
 */
public data class SignalUnit(
    override val id: Int,
    public val subtype: Int,
    public val sourceIds: List<Int>,
) : AcEntity

/** The clock kind of a [ClockSource] (UAC2 Table 4-6, `bmAttributes` D1..0). */
public enum class ClockType { EXTERNAL, INTERNAL_FIXED, INTERNAL_VARIABLE, INTERNAL_PROGRAMMABLE }

/** Clock Source (UAC2 Table 4-6). */
public data class ClockSource(
    override val id: Int,
    public val type: ClockType,
    public val syncedToSof: Boolean,
    public val frequencyControl: ControlPresence,
    public val validityControl: ControlPresence,
    public val associatedTerminal: Int?,
) : AcEntity

/** Clock Selector (UAC2 Table 4-7). [sourceIds] lists the input pins in order; pin numbers are 1-based. */
public data class ClockSelector(
    override val id: Int,
    public val sourceIds: List<Int>,
    public val selectorControl: ControlPresence,
) : AcEntity

/** Clock Multiplier (UAC2 Table 4-8). */
public data class ClockMultiplier(
    override val id: Int,
    public val sourceId: Int,
    public val numeratorControl: ControlPresence,
    public val denominatorControl: ControlPresence,
) : AcEntity

// ---------------------------------------------------------------------------------------------
// AudioStreaming
// ---------------------------------------------------------------------------------------------

/** One AudioStreaming interface with every alternate setting it declares, alt 0 included. */
public data class StreamInterface(
    public val interfaceNumber: Int,
    public val alts: List<StreamAlt>,
)

/** One alternate setting of an AudioStreaming interface. */
public data class StreamAlt(
    public val altSetting: Int,
    /** `bTerminalLink` of the class-specific AS_GENERAL descriptor, when present. */
    public val terminalLink: Int?,
    public val general: AsGeneral?,
    public val format: AltFormat?,
    /** Every endpoint of the alt in descriptor order, each with its class-specific descriptor. */
    public val endpoints: List<Endpoint>,
    public val path: EndpointPath,
) {
    /** True for an alt with no endpoint: the idle (zero-bandwidth) setting. */
    public val isIdle: Boolean get() = endpoints.isEmpty()
}

/** The class-specific AS_GENERAL descriptor. */
public sealed interface AsGeneral {
    public val terminalLink: Int

    /** UAC1 Table 4-19: `wFormatTag` is the format the alt carries. */
    public data class Uac1(
        override val terminalLink: Int,
        public val delay: Int,
        public val formatTag: Int,
    ) : AsGeneral

    /**
     * UAC2 Table 4-27. [bmFormats] is the format bitmap as an unsigned value; bit 31 selects raw
     * data (the container DSD travels in). The descriptor is accepted from 10 bytes: [channels]
     * (byte 10) is null when it is absent, and [channelConfig] (bytes 11-14) is null when it is
     * incomplete.
     */
    public data class Uac2(
        override val terminalLink: Int,
        public val controls: Int,
        public val formatType: Int,
        public val bmFormats: Long,
        public val channels: Int?,
        public val channelConfig: Long?,
    ) : AsGeneral {
        /** True when the alt carries Type I raw data. */
        public val rawData: Boolean get() = (bmFormats and RAW_DATA_BIT) != 0L

        public companion object {
            public const val RAW_DATA_BIT: Long = 0x8000_0000L
        }
    }
}

/** Format Type I and III share one layout; the others are reported, not parsed. */
public enum class FormatKind { TYPE_I, TYPE_III }

/** The sampling frequencies a UAC1 Format Type descriptor declares. */
public sealed interface SampleRates {
    /** `bSamFreqType` = n: n discrete rates. */
    public data class Discrete(public val rates: List<Int>) : SampleRates

    /** `bSamFreqType` = 0: any rate from [minHz] to [maxHz]. */
    public data class Continuous(public val minHz: Int, public val maxHz: Int) : SampleRates
}

/** The Format Type descriptor of an alt. */
public sealed interface AltFormat {
    /**
     * A Type I or Type III format. [channels] is null when the descriptors do not state it (a UAC2
     * alt without AS_GENERAL). [rates] is set only for UAC1; UAC2 rates come from the clock.
     * [rawData] is set when the alt carries Type I raw data (UAC2 `bmFormats` bit 31).
     */
    public data class Typed(
        public val kind: FormatKind,
        public val channels: Int?,
        public val subslotBytes: Int,
        public val bitResolution: Int,
        public val rates: SampleRates?,
        public val rawData: Boolean,
    ) : AltFormat

    /** A format the library does not read; [code] is one of [UnsupportedCodes]. */
    public data class Unsupported(public val code: String) : AltFormat
}

/** Endpoint synchronisation type (`bmAttributes` D3..2). */
public enum class SyncType { NONE, ASYNCHRONOUS, ADAPTIVE, SYNCHRONOUS }

/** Which way an endpoint carries audio, from the host's side. */
public enum class StreamDirection { PLAYBACK, CAPTURE }

/**
 * One standard endpoint descriptor, walked from its bytes. [classSpecific] is set on an alt's
 * first (data) endpoint only: it is the class-specific endpoint descriptor found where the Linux
 * driver looks for it (`sound/usb/stream.c` lines 585-620): after the first endpoint, else after
 * the second, else among the interface's descriptors before the first endpoint.
 *
 * [wMaxPacketSizeRaw] is the undecoded field. The bytes one service interval can carry depend on
 * the bus speed and are derived only by [io.github.magosvox.libuac.geometry.UsbGeometry].
 * [bRefresh] and [bSynchAddress] exist only in the 9-byte audio form of the descriptor.
 */
public data class Endpoint(
    public val address: Int,
    public val bLength: Int,
    public val bmAttributes: Int,
    public val wMaxPacketSizeRaw: Int,
    public val bInterval: Int,
    public val bRefresh: Int?,
    public val bSynchAddress: Int?,
    public val classSpecific: ClassEndpoint?,
) {
    /** Transfer type bits: 1 is isochronous. */
    public val transferType: Int get() = bmAttributes and 0x03

    public val isIsochronous: Boolean get() = transferType == TRANSFER_ISOCHRONOUS

    public val syncType: SyncType
        get() = when ((bmAttributes shr 2) and 0x03) {
            1 -> SyncType.ASYNCHRONOUS
            2 -> SyncType.ADAPTIVE
            3 -> SyncType.SYNCHRONOUS
            else -> SyncType.NONE
        }

    /** Usage type bits (`bmAttributes` D5..4): 0 data, 1 feedback, 2 implicit feedback. */
    public val usageType: Int get() = (bmAttributes shr 4) and 0x03

    public val isIn: Boolean get() = (address and 0x80) != 0

    public companion object {
        public const val TRANSFER_ISOCHRONOUS: Int = 1
        public const val USAGE_DATA: Int = 0
        public const val USAGE_FEEDBACK: Int = 1
        public const val USAGE_IMPLICIT_FEEDBACK: Int = 2
    }
}

/**
 * The class-specific AS isochronous audio data endpoint descriptor (UAC1 Table 4-21; UAC2
 * Table 4-34).
 *
 * [samplingFrequencyControl] is UAC1 `bmAttributes` D0 and is false for UAC2, which has no
 * endpoint sampling control. [maxPacketsOnly] is D7. [pitchControl] is UAC1 D1 or the UAC2
 * `bmControls` D1..0 pair; the overrun and underrun controls are UAC2 only. The lock delay
 * fields read 0 (units undefined) when the descriptor is too short to hold them.
 */
public data class ClassEndpoint(
    public val bmAttributes: Int,
    public val samplingFrequencyControl: Boolean,
    public val maxPacketsOnly: Boolean,
    public val pitchControl: ControlPresence,
    public val dataOverrunControl: ControlPresence,
    public val dataUnderrunControl: ControlPresence,
    public val lockDelayUnits: Int,
    public val lockDelay: Int,
)

/** What the alt's endpoints add up to. */
public sealed interface EndpointPath {
    /** The alt has no endpoint. */
    public data object Idle : EndpointPath

    /**
     * The alt streams over [data]. [feedback] and [flags] state how the data endpoint is paced.
     */
    public data class Streaming(
        public val data: Endpoint,
        public val direction: StreamDirection,
        public val feedback: Feedback,
        public val flags: Set<AltFlag>,
    ) : EndpointPath

    /** The alt's endpoints are not modelled; [code] is one of [UnsupportedCodes]. */
    public data class Unsupported(public val code: String) : EndpointPath
}

/** How an alt's data endpoint is paced. */
public sealed interface Feedback {
    /**
     * An asynchronous data endpoint paired with an explicit feedback endpoint. [bRefresh] is
     * present only for the 9-byte UAC1 form.
     */
    public data class Explicit(
        public val address: Int,
        public val wMaxPacketSizeRaw: Int,
        public val bInterval: Int,
        public val bRefresh: Int?,
    ) : Feedback

    /** No feedback endpoint: pacing is nominal. */
    public data object None : Feedback

    /** A feedback arrangement the library does not support; [code] is one of [UnsupportedCodes]. */
    public data class Unsupported(public val code: String) : Feedback
}

/** An observation about an alt that is not an error in the model but that a caller should know. */
public sealed interface AltFlag {
    /** An asynchronous data endpoint with no feedback endpoint. */
    public data object AsyncWithoutFeedback : AltFlag

    /** The descriptor breaks the class specification; [kind] says how. */
    public data class SpecViolation(public val kind: SpecViolationKind) : AltFlag
}

/** The specification violations the model names. */
public enum class SpecViolationKind {
    /** A data endpoint declares synchronisation type "none" (UAC2 Table 4-33 allows only async, adaptive or synchronous). */
    SYNC_NONE,

    /**
     * The paired feedback endpoint's attributes break the class specification: UAC2 requires
     * synchronisation type 00 and usage type 01 (Table 4-35), UAC1 reserves the synchronisation
     * bits (Table 4-22), and the endpoint must be an IN endpoint.
     */
    FEEDBACK_ATTRIBUTES,

    /** An OUT data endpoint declares usage type 10, which belongs to an IN endpoint (UAC2 Table 4-33). */
    DATA_ENDPOINT_USAGE,
}
