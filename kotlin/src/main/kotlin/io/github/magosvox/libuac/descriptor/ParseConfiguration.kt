// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.diagnostics.UacLogger

/**
 * Reads the audio structure from raw descriptor bytes: an optional device descriptor followed by
 * one configuration descriptor and everything inside it. Later configurations are not read
 * ([UacConfiguration.hasFurtherConfigurations]).
 *
 * Descriptors are walked by their `bLength` fields; a descriptor shorter than the layout its
 * type requires is skipped, and a walk that meets a length of 0 or 1, or a descriptor running
 * past the end of the bytes, stops there. Skipped and unsupported shapes are reported through
 * [logger] and, where the model has a place for them, through an explicit `Unsupported` value.
 *
 * Layouts follow USB Audio Class 1.0 (AudioControl §4.3, AudioStreaming §4.5-4.6) and USB Audio
 * Class 2.0 (§4.7-4.10). The Format Type I and III descriptors are read as the Linux driver
 * reads them (v7.3-rc7): the UAC1 layout from `include/uapi/linux/usb/audio.h` lines 510-535 and
 * `sound/usb/format.c` lines 207-262, the UAC2 layout from `audio.h` lines 552-562 and
 * `format.c` lines 56-58.
 */
public fun parseConfiguration(raw: ByteArray, logger: UacLogger = UacLogger.NONE): UacConfiguration =
    ConfigurationParser(raw, logger).parse()

private const val DT_DEVICE = 0x01
private const val DT_CONFIGURATION = 0x02
private const val DT_INTERFACE = 0x04
private const val DT_ENDPOINT = 0x05
private const val DT_INTERFACE_ASSOCIATION = 0x0B
private const val DT_CS_INTERFACE = 0x24
private const val DT_CS_ENDPOINT = 0x25

private const val CLASS_AUDIO = 0x01
private const val SUBCLASS_CONTROL = 0x01
private const val SUBCLASS_STREAMING = 0x02

private const val AC_HEADER = 0x01
private const val AC_INPUT_TERMINAL = 0x02
private const val AC_OUTPUT_TERMINAL = 0x03
private const val AC_MIXER_UNIT = 0x04
private const val AC_SELECTOR_UNIT = 0x05
private const val AC_FEATURE_UNIT = 0x06
private const val AC_UNIT_07 = 0x07
private const val AC_UNIT_08 = 0x08
private const val AC_UNIT_09 = 0x09
private const val AC_CLOCK_SOURCE = 0x0A
private const val AC_CLOCK_SELECTOR = 0x0B
private const val AC_CLOCK_MULTIPLIER = 0x0C
private const val AC_SAMPLE_RATE_CONVERTER = 0x0D

private const val AS_GENERAL = 0x01
private const val AS_FORMAT_TYPE = 0x02
private const val EP_GENERAL = 0x01

private class FunctionBuilder(val controlInterface: Int, val iadRange: IntRange?) {
    var bcdAdc: Int? = null
    var version: UacVersion? = null
    var memberInterfaces: List<Int> = emptyList()
    val entities = mutableListOf<AcEntity>()
    val streams = LinkedHashMap<Int, MutableList<AltBuilder>>()
}

private class AltBuilder(val interfaceNumber: Int, val altSetting: Int) {
    var general: AsGeneral? = null
    var generalTruncated = false
    var formatOffset = -1
    var formatLength = 0
    val endpoints = mutableListOf<Endpoint>()

    /** The first class-specific endpoint descriptor met after `n` endpoints (0 = before the first). */
    val classEndpointAfter = HashMap<Int, ClassEndpoint>()
}

private class ConfigurationParser(private val raw: ByteArray, private val logger: UacLogger) {
    private val functions = mutableListOf<FunctionBuilder>()
    private val unsupported = mutableListOf<UnsupportedInterface>()
    private val iadRanges = mutableListOf<IntRange>()
    private var device: DeviceIdentity? = null
    private var hasFurther = false

    private var interfaceNumber = -1
    private var interfaceClass = -1
    private var interfaceSubclass = -1
    private var controlFunction: FunctionBuilder? = null
    private var alt: AltBuilder? = null
    private var altVersion: UacVersion? = null

    fun parse(): UacConfiguration {
        var offset = 0
        var seenConfiguration = false
        if (raw.size >= 18 && raw.u8(0) >= 18 && raw.u8(1) == DT_DEVICE) {
            device = DeviceIdentity(
                bcdUsb = raw.u16(2),
                vendorId = raw.u16(8),
                productId = raw.u16(10),
                bcdDevice = raw.u16(12),
            )
            offset = raw.u8(0)
        }
        while (offset + 1 < raw.size) {
            val length = raw.u8(offset)
            if (length < 2 || offset + length > raw.size) break
            when (raw.u8(offset + 1)) {
                DT_CONFIGURATION -> {
                    if (seenConfiguration) {
                        hasFurther = true
                        break
                    }
                    seenConfiguration = true
                }
                DT_INTERFACE_ASSOCIATION -> onAssociation(offset, length)
                DT_INTERFACE -> onInterface(offset, length)
                DT_CS_INTERFACE -> onClassInterface(offset, length)
                DT_ENDPOINT -> onEndpoint(offset, length)
                DT_CS_ENDPOINT -> onClassEndpoint(offset, length)
            }
            offset += length
        }
        return build()
    }

    // ---- standard descriptors ----------------------------------------------------------------

    private fun onAssociation(offset: Int, length: Int) {
        if (length >= 8 && raw.u8(offset + 4) == CLASS_AUDIO) {
            val first = raw.u8(offset + 2)
            iadRanges.add(first until first + raw.u8(offset + 3))
        }
    }

    private fun onInterface(offset: Int, length: Int) {
        if (length < 9) return
        interfaceNumber = raw.u8(offset + 2)
        val altSetting = raw.u8(offset + 3)
        interfaceClass = raw.u8(offset + 5)
        interfaceSubclass = raw.u8(offset + 6)
        controlFunction = null
        alt = null
        altVersion = null
        if (interfaceClass != CLASS_AUDIO) return
        when (interfaceSubclass) {
            SUBCLASS_CONTROL -> {
                // Only the first alt of an AudioControl interface (alt 0) opens a function; a
                // later alt of the same interface repeats it.
                if (functions.none { it.controlInterface == interfaceNumber }) {
                    val range = iadRanges.lastOrNull { interfaceNumber in it }
                    controlFunction = FunctionBuilder(interfaceNumber, range).also { functions.add(it) }
                }
            }
            SUBCLASS_STREAMING -> {
                val owner = ownerOf(interfaceNumber)
                if (owner == null) {
                    if (unsupported.none { it.interfaceNumber == interfaceNumber }) {
                        unsupported.add(UnsupportedInterface(interfaceNumber, UnsupportedCodes.ORPHAN_STREAM_INTERFACE))
                    }
                } else if (owner.version != null) {
                    val builder = AltBuilder(interfaceNumber, altSetting)
                    owner.streams.getOrPut(interfaceNumber) { mutableListOf() }.add(builder)
                    alt = builder
                    altVersion = owner.version
                }
            }
        }
    }

    /**
     * The function that owns a streaming interface: the one whose UAC1 header lists it
     * (`baInterfaceNr`, Table 4-2), else the one sharing its interface association, else the
     * nearest AudioControl interface before it.
     */
    private fun ownerOf(streamInterface: Int): FunctionBuilder? =
        functions.firstOrNull { streamInterface in it.memberInterfaces }
            ?: functions.lastOrNull { it.iadRange != null && streamInterface in it.iadRange }
            ?: functions.lastOrNull()

    private fun onEndpoint(offset: Int, length: Int) {
        val current = alt ?: return
        if (length < 7) {
            logger.log(UacLogger.WARN, "skipped endpoint descriptor at $offset: bLength $length")
            return
        }
        val audioForm = length >= 9
        current.endpoints.add(
            Endpoint(
                address = raw.u8(offset + 2),
                bLength = length,
                bmAttributes = raw.u8(offset + 3),
                wMaxPacketSizeRaw = raw.u16(offset + 4),
                bInterval = raw.u8(offset + 6),
                bRefresh = if (audioForm) raw.u8(offset + 7) else null,
                bSynchAddress = if (audioForm) raw.u8(offset + 8) else null,
                classSpecific = null,
            ),
        )
    }

    private fun onClassEndpoint(offset: Int, length: Int) {
        val current = alt ?: return
        val version = altVersion ?: return
        if (length < 4 || raw.u8(offset + 2) != EP_GENERAL) return
        val attributes = raw.u8(offset + 3)
        val classSpecific = if (version == UacVersion.UAC1) {
            ClassEndpoint(
                bmAttributes = attributes,
                samplingFrequencyControl = (attributes and 0x01) != 0,
                maxPacketsOnly = (attributes and 0x80) != 0,
                pitchControl = if ((attributes and 0x02) != 0) ControlPresence.PRESENT else ControlPresence.ABSENT,
                dataOverrunControl = ControlPresence.ABSENT,
                dataUnderrunControl = ControlPresence.ABSENT,
                lockDelayUnits = if (length >= 5) raw.u8(offset + 4) else 0,
                lockDelay = if (length >= 7) raw.u16(offset + 5) else 0,
            )
        } else {
            val controls = if (length >= 5) raw.u8(offset + 4) else 0
            ClassEndpoint(
                bmAttributes = attributes,
                samplingFrequencyControl = false,
                maxPacketsOnly = (attributes and 0x80) != 0,
                pitchControl = presence(controls),
                dataOverrunControl = presence(controls shr 2),
                dataUnderrunControl = presence(controls shr 4),
                lockDelayUnits = if (length >= 6) raw.u8(offset + 5) else 0,
                lockDelay = if (length >= 8) raw.u16(offset + 6) else 0,
            )
        }
        current.classEndpointAfter.putIfAbsent(current.endpoints.size, classSpecific)
    }

    // ---- class-specific interface descriptors --------------------------------------------------

    private fun onClassInterface(offset: Int, length: Int) {
        if (length < 3 || interfaceClass != CLASS_AUDIO) return
        val subtype = raw.u8(offset + 2)
        when (interfaceSubclass) {
            SUBCLASS_CONTROL -> controlFunction?.let { onAudioControl(it, subtype, offset, length) }
            SUBCLASS_STREAMING -> alt?.let { onAudioStreaming(it, subtype, offset, length) }
        }
    }

    private fun onAudioControl(function: FunctionBuilder, subtype: Int, offset: Int, length: Int) {
        if (subtype == AC_HEADER) {
            if (length < 5) return
            val adc = raw.u16(offset + 3)
            function.bcdAdc = adc
            function.version = when (adc shr 8) {
                1 -> UacVersion.UAC1
                2 -> UacVersion.UAC2
                else -> null
            }
            if (function.version == UacVersion.UAC1 && length >= 8) {
                val count = raw.u8(offset + 7)
                if (length >= 8 + count) function.memberInterfaces = (0 until count).map { raw.u8(offset + 8 + it) }
            }
            return
        }
        val version = function.version ?: return
        val entity = parseEntity(version, subtype, offset, length)
        if (entity != null) {
            function.entities.add(entity)
        } else {
            logger.log(UacLogger.DEBUG, "skipped AudioControl descriptor subtype $subtype at $offset: bLength $length")
        }
    }

    private fun parseEntity(version: UacVersion, subtype: Int, offset: Int, length: Int): AcEntity? {
        val uac2 = version == UacVersion.UAC2
        if (length < 4) return null
        val id = raw.u8(offset + 3)
        return when (subtype) {
            AC_INPUT_TERMINAL ->
                if (length < 8) null
                else InputTerminal(id, raw.u16(offset + 4), raw.u8(offset + 6), if (uac2) raw.u8(offset + 7) else null)
            AC_OUTPUT_TERMINAL ->
                if (length < (if (uac2) 9 else 8)) null
                else OutputTerminal(
                    id, raw.u16(offset + 4), raw.u8(offset + 6), raw.u8(offset + 7),
                    if (uac2) raw.u8(offset + 8) else null,
                )
            AC_FEATURE_UNIT -> parseFeatureUnit(version, id, offset, length)
            AC_MIXER_UNIT, AC_SELECTOR_UNIT -> pins(offset, length, pinCountAt = 4)?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_07 ->
                (if (uac2) single(offset, length, 6) else pins(offset, length, 6))?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_08 -> pins(offset, length, 6)?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_09 -> if (uac2) pins(offset, length, 6)?.let { SignalUnit(id, subtype, it) } else null
            AC_SAMPLE_RATE_CONVERTER -> if (uac2) single(offset, length, 4)?.let { SignalUnit(id, subtype, it) } else null
            AC_CLOCK_SOURCE ->
                if (!uac2 || length < 6) null
                else ClockSource(
                    id = id,
                    type = ClockType.entries[raw.u8(offset + 4) and 0x03],
                    syncedToSof = (raw.u8(offset + 4) and 0x04) != 0,
                    frequencyControl = presence(raw.u8(offset + 5)),
                    validityControl = presence(raw.u8(offset + 5) shr 2),
                    associatedTerminal = if (length >= 7) raw.u8(offset + 6) else null,
                )
            AC_CLOCK_SELECTOR -> {
                val sources = if (uac2) pins(offset, length, 4) else null
                if (sources == null) null
                else {
                    val controlAt = 5 + sources.size
                    ClockSelector(id, sources, if (length > controlAt) presence(raw.u8(offset + controlAt)) else ControlPresence.ABSENT)
                }
            }
            AC_CLOCK_MULTIPLIER ->
                if (!uac2 || length < 6) null
                else ClockMultiplier(
                    id = id,
                    sourceId = raw.u8(offset + 4),
                    numeratorControl = presence(raw.u8(offset + 5)),
                    denominatorControl = presence(raw.u8(offset + 5) shr 2),
                )
            else -> null
        }
    }

    private fun single(offset: Int, length: Int, at: Int): List<Int>? =
        if (length > at) listOf(raw.u8(offset + at)) else null

    /** `bNrInPins` at [pinCountAt], then that many one-byte source identifiers. */
    private fun pins(offset: Int, length: Int, pinCountAt: Int): List<Int>? {
        if (length <= pinCountAt) return null
        val count = raw.u8(offset + pinCountAt)
        if (length < pinCountAt + 1 + count) return null
        return (0 until count).map { raw.u8(offset + pinCountAt + 1 + it) }
    }

    /**
     * Feature Unit. A length that is not an exact multiple of the control size is read as the
     * driver reads it, dropping the remainder. UAC1 (Table 4-7): `bControlSize` at byte 5, then `ch + 1` control runs of that
     * size, then `iFeature`. UAC2 (Table 4-13): `ch + 1` four-byte bitmaps from byte 5, then
     * `iFeature`; there is no size field.
     */
    private fun parseFeatureUnit(version: UacVersion, id: Int, offset: Int, length: Int): FeatureUnit? {
        val sourceId = raw.u8(offset + 4)
        if (version == UacVersion.UAC1) {
            if (length < 8) return null
            val size = raw.u8(offset + 5)
            // The run count is the integer quotient, as the driver computes it (mixer.c line 2170).
            val runs = if (size < 1) 0 else (length - 7) / size
            if (runs < 1) return null
            val channels = (0 until runs).map { run ->
                val base = offset + 6 + run * size
                // Controls D0..D9 (Table 4-7) fit in the first two bytes of a run.
                val bits = raw.u8(base) or (if (size >= 2) raw.u8(base + 1) shl 8 else 0)
                val controls = FeatureUnitControl.entries
                    .filter { it.inUac1 && ((bits shr (it.selector - 1)) and 1) != 0 }
                    .associateWith { ControlPresence.PRESENT }
                ChannelControls(run, controls)
            }
            return FeatureUnit(id, sourceId, channels)
        }
        // Integer quotient, as the driver computes it (mixer.c line 2175).
        if (length < 10) return null
        val channels = (0 until (length - 6) / 4).map { index ->
            val block = raw.u32(offset + 5 + index * 4)
            val controls = FeatureUnitControl.entries
                .mapNotNull { control ->
                    val presence = presence((block shr ((control.selector - 1) * 2)).toInt())
                    if (presence == ControlPresence.ABSENT) null else control to presence
                }
                .toMap()
            ChannelControls(index, controls)
        }
        return FeatureUnit(id, sourceId, channels)
    }

    private fun onAudioStreaming(current: AltBuilder, subtype: Int, offset: Int, length: Int) {
        val version = altVersion ?: return
        when (subtype) {
            AS_GENERAL -> {
                current.general = parseGeneral(version, offset, length)
                current.generalTruncated = current.general == null
            }
            AS_FORMAT_TYPE -> {
                current.formatOffset = offset
                current.formatLength = length
            }
        }
    }

    /**
     * UAC1 (Table 4-19) needs 7 bytes. UAC2 (Table 4-27) is read from 10 bytes, which cover
     * `bmFormats`; `bNrChannels` needs 11 and `bmChannelConfig` 15.
     */
    private fun parseGeneral(version: UacVersion, offset: Int, length: Int): AsGeneral? =
        if (version == UacVersion.UAC1) {
            if (length < 7) null else AsGeneral.Uac1(raw.u8(offset + 3), raw.u8(offset + 4), raw.u16(offset + 5))
        } else {
            if (length < 10) null
            else AsGeneral.Uac2(
                terminalLink = raw.u8(offset + 3),
                controls = raw.u8(offset + 4),
                formatType = raw.u8(offset + 5),
                bmFormats = raw.u32(offset + 6),
                channels = if (length >= 11) raw.u8(offset + 10) else null,
                channelConfig = if (length >= 15) raw.u32(offset + 11) else null,
            )
        }

    /**
     * Format Type I and III share one layout in both releases: the Linux driver reads both with
     * the Type I reader (`sound/usb/format.c` lines 867-868). Every other `bFormatType` is
     * reported, never read with that layout. A UAC1 discrete rate of 0 is skipped, and a list of
     * only zeros is out of range (format.c lines 230-257).
     */
    private fun parseFormat(version: UacVersion, general: AsGeneral?, offset: Int, length: Int): AltFormat {
        if (length < 4) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED)
        val formatType = raw.u8(offset + 3)
        val kind = when (formatType) {
            1 -> FormatKind.TYPE_I
            3 -> FormatKind.TYPE_III
            else -> return AltFormat.Unsupported(UnsupportedCodes.formatType(formatType))
        }
        val rawData = (general as? AsGeneral.Uac2)?.rawData ?: false
        if (version == UacVersion.UAC2) {
            if (length < 6) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED)
            val subslot = raw.u8(offset + 4)
            val bits = raw.u8(offset + 5)
            if (subslot !in 1..8 || bits !in 8..32) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE)
            val channels = (general as? AsGeneral.Uac2)?.channels?.takeIf { it > 0 }
            return AltFormat.Typed(kind, channels, subslot, bits, rates = null, rawData = rawData)
        }
        if (length < 8) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED)
        val channels = raw.u8(offset + 4)
        val subslot = raw.u8(offset + 5)
        val bits = raw.u8(offset + 6)
        val count = raw.u8(offset + 7)
        if (channels !in 1..16 || subslot !in 1..8 || bits !in 8..32) {
            return AltFormat.Unsupported(UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE)
        }
        val rates: SampleRates = if (count == 0) {
            if (length < 14) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED)
            SampleRates.Continuous(raw.u24(offset + 8), raw.u24(offset + 11))
        } else {
            if (length < 8 + 3 * count) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED)
            val listed = (0 until count).map { raw.u24(offset + 8 + 3 * it) }.filter { it != 0 }
            if (listed.isEmpty()) return AltFormat.Unsupported(UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE)
            SampleRates.Discrete(listed)
        }
        return AltFormat.Typed(kind, channels, subslot, bits, rates, rawData)
    }

    // ---- assembly -----------------------------------------------------------------------------

    private fun build(): UacConfiguration {
        val result = mutableListOf<AudioFunction>()
        for (function in functions) {
            val version = function.version
            if (version == null) {
                unsupported.add(UnsupportedInterface(function.controlInterface, UnsupportedCodes.ADC_VERSION))
                continue
            }
            result.add(
                AudioFunction(
                    controlInterface = function.controlInterface,
                    version = version,
                    bcdAdc = function.bcdAdc ?: 0,
                    entities = function.entities.toList(),
                    streams = markSiblingImplicitFeedback(
                        version,
                        function.streams.map { (number, alts) ->
                            StreamInterface(number, alts.map { finish(it, version) })
                        },
                    ),
                ),
            )
        }
        return UacConfiguration(device, result, unsupported.toList(), hasFurther)
    }

    private fun finish(builder: AltBuilder, version: UacVersion): StreamAlt {
        val format: AltFormat? = when {
            builder.generalTruncated -> AltFormat.Unsupported(UnsupportedCodes.AS_GENERAL_TRUNCATED)
            builder.formatOffset >= 0 -> parseFormat(version, builder.general, builder.formatOffset, builder.formatLength)
            else -> null
        }
        // The class-specific endpoint descriptor belongs to the data endpoint, found where the
        // driver looks: after the first endpoint, else after the second, else before the first.
        val classSpecific = builder.classEndpointAfter[1]
            ?: builder.classEndpointAfter[2]?.takeIf { builder.endpoints.size >= 2 }
            ?: builder.classEndpointAfter[0]
        val endpoints = builder.endpoints.mapIndexed { index, endpoint ->
            if (index == 0) endpoint.copy(classSpecific = classSpecific) else endpoint
        }
        return StreamAlt(
            altSetting = builder.altSetting,
            terminalLink = builder.general?.terminalLink,
            general = builder.general,
            format = format,
            endpoints = endpoints,
            path = EndpointPairing.resolve(version, endpoints),
        )
    }

    /**
     * An asynchronous UAC2 playback alt with a single endpoint takes its feedback from the
     * isochronous IN endpoint of the next interface's alt of the same number when that endpoint
     * declares usage type 10 (`sound/usb/implicit.c` lines 112-131 and 326-335). The library does
     * not support implicit feedback, so such an alt reports it instead of "asynchronous without
     * feedback".
     */
    private fun markSiblingImplicitFeedback(version: UacVersion, streams: List<StreamInterface>): List<StreamInterface> {
        if (version != UacVersion.UAC2) return streams
        fun sibling(interfaceNumber: Int, altSetting: Int): Endpoint? =
            streams.firstOrNull { it.interfaceNumber == interfaceNumber + 1 }
                ?.alts?.firstOrNull { it.altSetting == altSetting }
                ?.endpoints?.firstOrNull()
        return streams.map { stream ->
            stream.copy(
                alts = stream.alts.map { alt ->
                    val path = alt.path
                    val other = if (path is EndpointPath.Streaming && path.direction == StreamDirection.PLAYBACK &&
                        AltFlag.AsyncWithoutFeedback in path.flags && alt.endpoints.size == 1
                    ) {
                        sibling(stream.interfaceNumber, alt.altSetting)
                    } else {
                        null
                    }
                    if (path is EndpointPath.Streaming && other != null && other.isIsochronous && other.isIn &&
                        other.usageType == Endpoint.USAGE_IMPLICIT_FEEDBACK
                    ) {
                        alt.copy(
                            path = path.copy(
                                feedback = Feedback.Unsupported(UnsupportedCodes.IMPLICIT_FEEDBACK),
                                flags = path.flags - AltFlag.AsyncWithoutFeedback,
                            ),
                        )
                    } else {
                        alt
                    }
                },
            )
        }
    }
}

/** The two-bit control field: `01` read only, `11` host programmable; `00` and `10` are absent. */
internal fun presence(bits: Int): ControlPresence = when (bits and 0x03) {
    0x01 -> ControlPresence.READ_ONLY
    0x03 -> ControlPresence.HOST_PROGRAMMABLE
    else -> ControlPresence.ABSENT
}

internal fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF

internal fun ByteArray.u16(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)

internal fun ByteArray.u24(offset: Int): Int = u16(offset) or (u8(offset + 2) shl 16)

internal fun ByteArray.u32(offset: Int): Long = u24(offset).toLong() or (u8(offset + 3).toLong() shl 24)
