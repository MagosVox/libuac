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
 * A device is read as one audio function: later AudioControl interfaces are ignored.
 */
public data class UacConfiguration(
    /** The device descriptor's identity fields, or null when the bytes do not start with one. */
    public val device: DeviceIdentity?,
    /**
     * The device's one audio function: the first AudioControl interface and every AudioStreaming
     * alt. Null when the bytes hold neither.
     */
    public val function: AudioFunction?,
    /**
     * One record per configuration descriptor, in order, read independently of [function]. The
     * merged [function] does not depend on it.
     */
    public val scopes: List<ConfigurationScope> = emptyList(),
)

/**
 * The audio structure of one configuration descriptor, read on its own and never merged with the
 * others: the interface ranges its audio Interface Association Descriptors cover, its AudioControl
 * interface numbers, and its AudioStreaming alts.
 */
public data class ConfigurationScope(
    /** Interface ranges of the Interface Association Descriptors of audio class with `bLength` 8 or more. */
    public val functionRanges: List<IntRange>,
    /** Distinct AudioControl interface numbers. */
    public val controlInterfaces: Set<Int>,
    /** Every AudioStreaming alt, alt 0 and endpoint-less alts included, in descriptor order. */
    public val streamingAlts: List<ScopeAlt>,
) {
    /** The alt at ([interfaceNumber], [altSetting]), or null when this configuration declares none. */
    public fun alt(interfaceNumber: Int, altSetting: Int): ScopeAlt? =
        streamingAlts.firstOrNull { it.interfaceNumber == interfaceNumber && it.altSetting == altSetting }
}

/**
 * One AudioStreaming alt of a [ConfigurationScope]. [endpoints] are its isochronous endpoints.
 * [channels] and [subslotBytes] are read only when the function is UAC2: [channels] is the last
 * AS_GENERAL `bNrChannels` of 1..16 (descriptor of 16 bytes or more), [subslotBytes] the last
 * Format Type I `bSubslotSize` of 1..8; each is 0 when no such descriptor was read.
 */
public data class ScopeAlt(
    public val interfaceNumber: Int,
    public val altSetting: Int,
    public val endpoints: List<Endpoint>,
    public val channels: Int,
    public val subslotBytes: Int,
) {
    /** Subslot size times channel count; 0 when either was not read. */
    public val frameBytes: Int get() = subslotBytes * channels
}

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

/** The reasons the model reports instead of guessing. */
public object UnsupportedCodes {
    /** The alt has endpoints but none is an OUT isochronous endpoint that is not a feedback endpoint. */
    public const val NO_OUT_DATA_ENDPOINT: String = "NO_OUT_DATA_ENDPOINT"

    /** A Format Type field is outside the range the specifications allow. */
    public const val FORMAT_FIELD_OUT_OF_RANGE: String = "FORMAT_FIELD_OUT_OF_RANGE"

    /** A Format Type descriptor is shorter than the fixed part of its layout. */
    public const val FORMAT_TRUNCATED: String = "FORMAT_TRUNCATED"
}

/** The audio class release an [AudioFunction] follows. */
public enum class UacVersion { UAC1, UAC2 }

/**
 * One audio function: an AudioControl interface, its entities and its AudioStreaming interfaces.
 * [version] is [UacVersion.UAC2] when the header's `bcdADC` is 0x0200 or more and [UacVersion.UAC1]
 * otherwise, including when there is no header.
 */
public data class AudioFunction(
    /** The first AudioControl interface number, or -1 when the configuration has none. */
    public val controlInterface: Int,
    public val version: UacVersion,
    /** The header's `bcdADC` field, 0 when there is no header. */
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

/**
 * Clock Source (UAC2 Table 4-6), registered from 4 bytes. [type] is null and [syncedToSof] false
 * below 5 bytes; both controls are [ControlPresence.ABSENT] below 6 bytes; [associatedTerminal] is
 * null below 7 bytes.
 */
public data class ClockSource(
    override val id: Int,
    public val type: ClockType?,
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

/** Clock Multiplier (UAC2 Table 4-8), registered from 5 bytes; both controls are absent below 6 bytes. */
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

/**
 * The class-specific AS_GENERAL descriptor. Every field after [terminalLink] is present only when
 * the descriptor is long enough to hold it; the descriptor is never rejected for being short.
 */
public sealed interface AsGeneral {
    /** `bTerminalLink`, read from 4 bytes. */
    public val terminalLink: Int

    /** UAC1 Table 4-19; [delay] needs 5 bytes and [formatTag] 7. */
    public data class Uac1(
        override val terminalLink: Int,
        public val delay: Int?,
        public val formatTag: Int?,
    ) : AsGeneral

    /**
     * UAC2 Table 4-27. [bmFormats] (bytes 6-9, an unsigned value) needs 10 bytes; bit 31 selects
     * raw data, the container DSD travels in. [channels] (byte 10) needs 11 bytes and
     * [channelConfig] (bytes 11-14) needs 15.
     */
    public data class Uac2(
        override val terminalLink: Int,
        public val controls: Int?,
        public val formatType: Int?,
        public val bmFormats: Long?,
        public val channels: Int?,
        public val channelConfig: Long?,
    ) : AsGeneral {
        /** True when the alt carries Type I raw data. */
        public val rawData: Boolean get() = bmFormats != null && (bmFormats and RAW_DATA_BIT) != 0L

        public companion object {
            public const val RAW_DATA_BIT: Long = 0x8000_0000L
        }
    }
}

/**
 * The sampling frequencies a UAC1 Format Type descriptor declares: the [discrete] rates it lists
 * (`bSamFreqType` = n, kept when inside 8000..6000000 Hz) and, when a descriptor of the alt gave
 * `bSamFreqType` = 0 with a range, that [continuous] range (any rate from first to last). An alt
 * with both declares the union.
 */
public data class SampleRates(
    public val discrete: List<Int>,
    public val continuous: IntRange?,
)

/** The Format Type descriptor of an alt. */
public sealed interface AltFormat {
    /**
     * A format read with the Type I layout, whatever its `bFormatType`: [formatType] is the raw
     * value and only [rawData] marks raw data. [channels] is the number of channels; for UAC2 it is
     * the AS_GENERAL channel byte when that byte, read before the Format Type descriptor of the
     * alt, is 1..16, and otherwise 2 with [channelsAssumed] set. [rates] is set only for UAC1; UAC2
     * rates come from the clock. [rawData] is set when the alt's AS_GENERAL `bmFormats` has bit
     * 31 set, wherever that descriptor sits in the alt.
     */
    public data class Typed(
        public val formatType: Int,
        public val channels: Int,
        public val channelsAssumed: Boolean,
        public val subslotBytes: Int,
        public val bitResolution: Int,
        public val rates: SampleRates?,
        public val rawData: Boolean,
    ) : AltFormat

    /** A format whose fixed fields are missing or out of range; [code] is one of [UnsupportedCodes]. */
    public data class Unsupported(public val code: String) : AltFormat
}

/** Endpoint synchronization type (`bmAttributes` D3..2). */
public enum class SyncType { NONE, ASYNCHRONOUS, ADAPTIVE, SYNCHRONOUS }

/**
 * One standard endpoint descriptor, walked from its bytes. [classSpecific] is set on an alt's
 * playback data endpoint only: it is the last class-specific endpoint descriptor of the alt,
 * wherever in the alt it sits.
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
 * [samplingFrequencyControl] is `bmAttributes` D0, read the same way for both releases (only UAC1
 * defines it; the UAC2 clock sets the rate). [maxPacketsOnly] is D7. [pitchControl] is UAC1 D1 or the UAC2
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
     * The alt plays over [data], the last OUT isochronous endpoint that is not a feedback
     * endpoint. [feedback] and [flags] state how it is paced.
     */
    public data class Streaming(
        public val data: Endpoint,
        public val feedback: Feedback,
        public val flags: Set<AltFlag>,
    ) : EndpointPath

    /** The alt has endpoints but no playback data endpoint; [code] is one of [UnsupportedCodes]. */
    public data class Unsupported(public val code: String) : EndpointPath
}

/**
 * The feedback endpoint of an alt: the last IN isochronous endpoint with usage type 1 or 2, unless
 * a UAC1 data endpoint names another IN isochronous endpoint of the alt in its `bSynchAddress`.
 */
public sealed interface Feedback {
    /** [bInterval] is at least 1; [bRefresh] is present only for the 9-byte UAC1 form. */
    public data class Explicit(
        public val address: Int,
        public val wMaxPacketSizeRaw: Int,
        public val bInterval: Int,
        public val bRefresh: Int?,
    ) : Feedback

    /** No feedback endpoint. */
    public data object None : Feedback
}

/** An observation about an alt that a caller may want to log. */
public sealed interface AltFlag {
    /** An asynchronous data endpoint with no feedback endpoint. */
    public data object AsyncWithoutFeedback : AltFlag

    /** A data endpoint declares synchronization type "none" (UAC2 Table 4-33 allows only asynchronous, adaptive or synchronous). */
    public data object SyncNone : AltFlag
}
