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
 * every configuration descriptor and everything inside them. The configurations are walked in
 * order and merged by (interface, alt): the first AudioControl interface met in any
 * configuration is the one function, and a streaming alt that appears again has its format
 * fields accumulated; its endpoints are those of the last appearance that has an OUT isochronous
 * data endpoint, and its class-specific endpoint descriptor and `bSynchAddress` are the last
 * seen in any appearance.
 *
 * Descriptors are walked by their `bLength` fields; a descriptor shorter than the layout its
 * type requires is skipped, and a walk that meets a length of 0 or 1, or a descriptor running
 * past the end of the bytes, stops there. Skipped shapes are reported through [logger].
 *
 * Rules, for every device alike:
 * - The device has one function: the first AudioControl interface, whose later alts and whose
 *   successors are ignored; every AudioStreaming alt belongs to it. It is UAC2 when its AudioControl header's `bcdADC` is 0x0200 or more and UAC1
 *   otherwise, including when there is no header. AudioStreaming interfaces are read whether or
 *   not an AudioControl interface exists.
 * - AS_GENERAL is read from 4 bytes (`bTerminalLink`); for UAC2 `bmFormats` is read from 10 bytes
 *   and the channel byte from 11. A short descriptor is never rejected.
 * - Every `bFormatType` is read with the Type I layout (channels, subframe size, bit resolution,
 *   rate count); only `bmFormats` bit 31 marks raw data.
 * - A UAC1 rate list that is cut short keeps the complete rates before the cut; a discrete rate outside
 *   8000..6000000 Hz is dropped.
 * - The class-specific endpoint descriptor that counts is the last one in the alt.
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


private class FunctionBuilder {
    var controlInterface: Int = NO_CONTROL_INTERFACE
    var bcdAdc: Int? = null
    val entities = mutableListOf<AcEntity>()
    val streams = LinkedHashMap<Int, MutableList<AltBuilder>>()

    /** UAC2 when the header's `bcdADC` is 0x0200 or more; UAC1 otherwise, including without a header. */
    val version: UacVersion
        get() = if ((bcdAdc ?: 0) >= 0x0200) UacVersion.UAC2 else UacVersion.UAC1
}

private class AltBuilder(val interfaceNumber: Int, val altSetting: Int, val version: UacVersion) {
    var general: AsGeneral? = null

    /** The last AS_GENERAL channel byte in 1..16; it persists across later descriptors of the alt. */
    var channelHint = 0

    // Format Type fields accumulate across every FORMAT_TYPE descriptor of the alt: a field is
    // overwritten when a later descriptor carries a valid value and kept otherwise.
    var formatSeen = false
    var formatRejected: String? = null
    var formatType = 0
    var channels = 0
    var channelsAssumed = false
    var subslot = 0
    var bits = 0
    val discreteRates = LinkedHashSet<Int>()
    var continuous: Pair<Int, Int>? = null
    /** The endpoints of each appearance of this (interface, alt), in descriptor order. */
    val groups = mutableListOf(mutableListOf<Endpoint>())
    val endpoints: MutableList<Endpoint> get() = groups.last()

    /** The last class-specific endpoint descriptor of subtype EP_GENERAL in the alt. */
    var classEndpoint: ClassEndpoint? = null

    /** `bSynchAddress` of the last qualifying UAC1 endpoint (see [EndpointPairing]). */
    var synchAddress: Int? = null
}

private class ScopeAltBuilder(val interfaceNumber: Int, val altSetting: Int) {
    val endpoints = mutableListOf<Endpoint>()
    var channels = 0
    var subslotBytes = 0
}

private class ScopeBuilder {
    val functionRanges = mutableListOf<IntRange>()
    val controlInterfaces = LinkedHashSet<Int>()
    val alts = LinkedHashMap<Pair<Int, Int>, ScopeAltBuilder>()

    fun build(): ConfigurationScope = ConfigurationScope(
        functionRanges = functionRanges.toList(),
        controlInterfaces = controlInterfaces.toSet(),
        streamingAlts = alts.values.map {
            ScopeAlt(it.interfaceNumber, it.altSetting, it.endpoints.toList(), it.channels, it.subslotBytes)
        },
    )
}

private class ConfigurationParser(private val raw: ByteArray, private val logger: UacLogger) {
    private val function = FunctionBuilder()
    private var controlParsed = false
    private var anything = false
    private var device: DeviceIdentity? = null

    /** `bcdADC` of the last AudioControl header met anywhere, in any AudioControl interface. */
    private var lastHeaderBcd: Int? = null

    private var interfaceNumber = -1
    private var interfaceClass = -1
    private var interfaceSubclass = -1
    private var controlFunction: FunctionBuilder? = null
    private var alt: AltBuilder? = null

    /** One builder per configuration descriptor; the first is made on demand when none was met. */
    private val scopes = mutableListOf<ScopeBuilder>()
    private var altNumber = -1

    private fun scope(): ScopeBuilder = scopes.lastOrNull() ?: ScopeBuilder().also { scopes.add(it) }

    fun parse(): UacConfiguration {
        var offset = 0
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
                DT_CONFIGURATION -> scopes.add(ScopeBuilder())
                DT_INTERFACE_ASSOCIATION -> onAssociation(offset, length)
                DT_INTERFACE -> onInterface(offset, length)
                DT_CS_INTERFACE -> onClassInterface(offset, length)
                DT_ENDPOINT -> {
                    onScopeEndpoint(offset, length)
                    onEndpoint(offset, length)
                }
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
            scope().functionRanges.add(first until first + raw.u8(offset + 3))
        }
    }

    /** Isochronous endpoints of the AudioStreaming alt in force, for the configuration's scope. */
    private fun onScopeEndpoint(offset: Int, length: Int) {
        if (length < 7 || interfaceClass != CLASS_AUDIO || interfaceSubclass != SUBCLASS_STREAMING) return
        if ((raw.u8(offset + 3) and 0x03) != Endpoint.TRANSFER_ISOCHRONOUS) return
        scope().alts[interfaceNumber to altNumber]?.endpoints?.add(endpointAt(offset, length))
    }

    /** Frame fields of the alt in force, read for a UAC2 function only. */
    private fun onScopeFrame(subtype: Int, offset: Int, length: Int) {
        if (interfaceSubclass != SUBCLASS_STREAMING || function.version != UacVersion.UAC2) return
        val builder = scope().alts[interfaceNumber to altNumber] ?: return
        if (subtype == AS_GENERAL && length >= 16 && raw.u8(offset + 10) in 1..16) {
            builder.channels = raw.u8(offset + 10)
        } else if (subtype == AS_FORMAT_TYPE && length >= 6 && raw.u8(offset + 3) == 1 && raw.u8(offset + 4) in 1..8) {
            builder.subslotBytes = raw.u8(offset + 4)
        }
    }

    private fun endpointAt(offset: Int, length: Int): Endpoint {
        val audioForm = length >= 9
        return Endpoint(
            address = raw.u8(offset + 2),
            bLength = length,
            bmAttributes = raw.u8(offset + 3),
            wMaxPacketSizeRaw = raw.u16(offset + 4),
            bInterval = raw.u8(offset + 6),
            bRefresh = if (audioForm) raw.u8(offset + 7) else null,
            bSynchAddress = if (audioForm) raw.u8(offset + 8) else null,
            classSpecific = null,
        )
    }

    private fun onInterface(offset: Int, length: Int) {
        if (length < 9) return
        interfaceNumber = raw.u8(offset + 2)
        val altSetting = raw.u8(offset + 3)
        interfaceClass = raw.u8(offset + 5)
        interfaceSubclass = raw.u8(offset + 6)
        altNumber = altSetting
        controlFunction = null
        alt = null
        if (interfaceClass != CLASS_AUDIO) return
        when (interfaceSubclass) {
            SUBCLASS_CONTROL -> scope().controlInterfaces.add(interfaceNumber)
            SUBCLASS_STREAMING -> scope().alts.getOrPut(interfaceNumber to altSetting) {
                ScopeAltBuilder(interfaceNumber, altSetting)
            }
        }
        when (interfaceSubclass) {
            SUBCLASS_CONTROL -> {
                // The first AudioControl interface is the device's one function; its later alts
                // and every later AudioControl interface are ignored.
                if (!controlParsed) {
                    controlParsed = true
                    function.controlInterface = interfaceNumber
                    controlFunction = function
                } else {
                    logger.log(UacLogger.DEBUG, "ignored further AudioControl interface $interfaceNumber alt $altSetting")
                }
            }
            SUBCLASS_STREAMING -> {
                val alts = function.streams.getOrPut(interfaceNumber) { mutableListOf() }
                val existing = alts.firstOrNull { it.altSetting == altSetting }
                val builder = if (existing != null) {
                    // The same (interface, alt) in another configuration: a new set of endpoints, and
                    // the channel hint starts over.
                    existing.groups.add(mutableListOf())
                    existing.channelHint = 0
                    existing
                } else {
                    AltBuilder(interfaceNumber, altSetting, function.version).also { alts.add(it) }
                }
                alt = builder
                anything = true
            }
        }
    }

    private fun onEndpoint(offset: Int, length: Int) {
        val current = alt ?: return
        if (length < 7) {
            logger.log(UacLogger.WARN, "skipped endpoint descriptor at $offset: bLength $length")
            return
        }
        val audioForm = length >= 9
        val endpoint = endpointAt(offset, length)
        current.endpoints.add(endpoint)
        // A UAC1 asynchronous OUT data endpoint can name its feedback endpoint (UAC1 Table 4-20
        // bSynchAddress), once an AudioControl header has been read.
        val synch = endpoint.bSynchAddress
        val header = lastHeaderBcd
        if (header != null && header < 0x0200 && audioForm && !endpoint.isIn &&
            endpoint.isIsochronous && endpoint.syncType == SyncType.ASYNCHRONOUS && synch != null && synch != 0
        ) {
            current.synchAddress = synch
        }
    }

    private fun onClassEndpoint(offset: Int, length: Int) {
        val current = alt ?: return
        if (length < 4 || raw.u8(offset + 2) != EP_GENERAL) return
        val attributes = raw.u8(offset + 3)
        current.classEndpoint = if (current.version == UacVersion.UAC1) {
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
                samplingFrequencyControl = (attributes and 0x01) != 0,
                maxPacketsOnly = (attributes and 0x80) != 0,
                pitchControl = presence(controls),
                dataOverrunControl = presence(controls shr 2),
                dataUnderrunControl = presence(controls shr 4),
                lockDelayUnits = if (length >= 6) raw.u8(offset + 5) else 0,
                lockDelay = if (length >= 8) raw.u16(offset + 6) else 0,
            )
        }
    }

    // ---- class-specific interface descriptors --------------------------------------------------

    private fun onClassInterface(offset: Int, length: Int) {
        if (length < 3 || interfaceClass != CLASS_AUDIO) return
        val subtype = raw.u8(offset + 2)
        onScopeFrame(subtype, offset, length)
        if (interfaceSubclass == SUBCLASS_CONTROL && subtype == AC_HEADER && length >= 5) lastHeaderBcd = raw.u16(offset + 3)
        when (interfaceSubclass) {
            SUBCLASS_CONTROL -> controlFunction?.let { onAudioControl(it, subtype, offset, length) }
            SUBCLASS_STREAMING -> alt?.let { onAudioStreaming(it, subtype, offset, length) }
        }
    }

    private fun onAudioControl(function: FunctionBuilder, subtype: Int, offset: Int, length: Int) {
        if (subtype == AC_HEADER) {
            if (length < 5) return
            function.bcdAdc = raw.u16(offset + 3)
            return
        }
        val entity = parseEntity(function.version, subtype, offset, length)
        if (entity != null) {
            // A later descriptor with the same identifier and kind replaces the earlier one in place.
            val existing = function.entities.indexOfFirst { it.id == entity.id && it::class == entity::class }
            if (existing >= 0) function.entities[existing] = entity else function.entities.add(entity)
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
                if (length < 8) null
                else OutputTerminal(
                    id, raw.u16(offset + 4), raw.u8(offset + 6), raw.u8(offset + 7),
                    if (uac2 && length >= 9) raw.u8(offset + 8) else null,
                )
            AC_FEATURE_UNIT -> parseFeatureUnit(version, id, offset, length)
            AC_MIXER_UNIT, AC_SELECTOR_UNIT -> pins(offset, length, pinCountAt = 4)?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_07 ->
                (if (uac2) single(offset, length, 6) else pins(offset, length, 6))?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_08 -> pins(offset, length, 6)?.let { SignalUnit(id, subtype, it) }
            AC_UNIT_09 -> if (uac2) pins(offset, length, 6)?.let { SignalUnit(id, subtype, it) } else null
            AC_SAMPLE_RATE_CONVERTER -> if (uac2) single(offset, length, 4)?.let { SignalUnit(id, subtype, it) } else null
            AC_CLOCK_SOURCE -> {
                // Registered from 4 bytes in either release; the attribute and control bytes are
                // read only when present, and an absent control byte means absent controls.
                val attributes = if (length >= 5) raw.u8(offset + 4) else null
                val controls = if (length >= 6) raw.u8(offset + 5) else 0
                ClockSource(
                    id = id,
                    type = attributes?.let { ClockType.entries[it and 0x03] },
                    syncedToSof = attributes != null && (attributes and 0x04) != 0,
                    frequencyControl = presence(controls),
                    validityControl = presence(controls shr 2),
                    associatedTerminal = if (length >= 7) raw.u8(offset + 6) else null,
                )
            }
            AC_CLOCK_SELECTOR -> {
                val sources = if (uac2) pins(offset, length, 4) else null
                if (sources == null) null
                else {
                    val controlAt = 5 + sources.size
                    ClockSelector(id, sources, if (length > controlAt) presence(raw.u8(offset + controlAt)) else ControlPresence.ABSENT)
                }
            }
            AC_CLOCK_MULTIPLIER ->
                if (length < 5) null
                else {
                    val controls = if (length >= 6) raw.u8(offset + 5) else 0
                    ClockMultiplier(
                        id = id,
                        sourceId = raw.u8(offset + 4),
                        numeratorControl = presence(controls),
                        denominatorControl = presence(controls shr 2),
                    )
                }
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
     * Feature Unit. UAC1 (Table 4-7): `bControlSize` at byte 5, then control runs of that size
     * (master first), then `iFeature`; the bytes between the header and `iFeature` must be a whole
     * number of runs and hold at least the master run, else the unit is not read. UAC2
     * (Table 4-13): four-byte bitmaps from byte 5, then `iFeature`; the length minus 6 must be a
     * multiple of 4 and the length at least 10, else the unit is not read.
     */
    private fun parseFeatureUnit(version: UacVersion, id: Int, offset: Int, length: Int): FeatureUnit? {
        if (length < 6) return null
        val sourceId = raw.u8(offset + 4)
        if (version == UacVersion.UAC1) {
            if (length < 7) return null
            val size = raw.u8(offset + 5)
            if (size < 1 || (length - 7) % size != 0 || length - 7 < size) return null
            val runs = (length - 7) / size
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
        if (length < 10 || (length - 6) % 4 != 0) return null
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
        when (subtype) {
            AS_GENERAL -> if (length >= 4) {
                val parsed = parseGeneral(current.version, offset, length)
                current.general = mergeGeneral(current.general, parsed)
                ((parsed as? AsGeneral.Uac2)?.channels)?.takeIf { it in 1..16 }?.let { current.channelHint = it }
            }
            AS_FORMAT_TYPE -> parseFormat(current, offset, length)
        }
    }

    /**
     * AS_GENERAL is read from 4 bytes (`bTerminalLink`). Later fields are read when present: UAC1
     * (Table 4-19) `bDelay` from 5 and `wFormatTag` from 7; UAC2 (Table 4-27) `bmControls` from
     * 5, `bFormatType` from 6, `bmFormats` from 10, `bNrChannels` from 11 and `bmChannelConfig`
     * from 15.
     */
    private fun parseGeneral(version: UacVersion, offset: Int, length: Int): AsGeneral =
        if (version == UacVersion.UAC1) {
            AsGeneral.Uac1(
                terminalLink = raw.u8(offset + 3),
                delay = if (length >= 5) raw.u8(offset + 4) else null,
                formatTag = if (length >= 7) raw.u16(offset + 5) else null,
            )
        } else {
            AsGeneral.Uac2(
                terminalLink = raw.u8(offset + 3),
                controls = if (length >= 5) raw.u8(offset + 4) else null,
                formatType = if (length >= 6) raw.u8(offset + 5) else null,
                bmFormats = if (length >= 10) raw.u32(offset + 6) else null,
                channels = if (length >= 11) raw.u8(offset + 10) else null,
                channelConfig = if (length >= 15) raw.u32(offset + 11) else null,
            )
        }

    /**
     * A later AS_GENERAL keeps what an earlier one carried for every field the later one is too
     * short to hold; `bTerminalLink` always comes from the later one.
     */
    private fun mergeGeneral(old: AsGeneral?, new: AsGeneral): AsGeneral = when {
        old is AsGeneral.Uac1 && new is AsGeneral.Uac1 ->
            new.copy(delay = new.delay ?: old.delay, formatTag = new.formatTag ?: old.formatTag)
        old is AsGeneral.Uac2 && new is AsGeneral.Uac2 -> new.copy(
            controls = new.controls ?: old.controls,
            formatType = new.formatType ?: old.formatType,
            bmFormats = new.bmFormats ?: old.bmFormats,
            channels = new.channels ?: old.channels,
            channelConfig = new.channelConfig ?: old.channelConfig,
        )
        else -> new
    }

    /**
     * Every `bFormatType` is read with the Type I layout, and the alt's format fields accumulate
     * across its FORMAT_TYPE descriptors.
     *
     * UAC1 (Format Type I, Table 2-1 of the Data Formats release): 8 bytes hold `bFormatType`, the
     * channel count (1..16), the subframe size (1..8), the bit resolution (8..32) and the rate count;
     * `bFormatType` is kept even when a later field is out of range, and the three fields are kept
     * only when all three are in range. A count of 0 is a continuous range, read when the
     * descriptor has 14 bytes. A discrete list adds every complete 3-byte rate that fits in the
     * descriptor and lies in 8000..6000000 Hz.
     *
     * UAC2 (Table 2-2): 6 bytes hold `bFormatType`, the subslot size (1..8) and the bit resolution
     * (8..32), each kept as read until a check fails. The channel count is the last AS_GENERAL
     * `bNrChannels` in 1..16 seen earlier in the alt, otherwise 2 with `channelsAssumed` set when
     * none was known.
     */
    private fun parseFormat(current: AltBuilder, offset: Int, length: Int) {
        current.formatSeen = true
        if (current.version == UacVersion.UAC2) {
            if (length < 6) {
                current.formatRejected = UnsupportedCodes.FORMAT_TRUNCATED
                return
            }
            current.formatType = raw.u8(offset + 3)
            current.subslot = raw.u8(offset + 4)
            current.bits = raw.u8(offset + 5)
            if (current.subslot !in 1..8 || current.bits !in 8..32) {
                current.formatRejected = UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE
                return
            }
            if (current.channelHint in 1..16) {
                current.channels = current.channelHint
            } else if (current.channels == 0) {
                current.channels = ASSUMED_CHANNELS
                current.channelsAssumed = true
            }
            return
        }
        if (length < 8) {
            current.formatRejected = UnsupportedCodes.FORMAT_TRUNCATED
            return
        }
        current.formatType = raw.u8(offset + 3)
        val channels = raw.u8(offset + 4)
        val subslot = raw.u8(offset + 5)
        val bits = raw.u8(offset + 6)
        if (channels !in 1..16 || subslot !in 1..8 || bits !in 8..32) {
            current.formatRejected = UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE
            return
        }
        current.channels = channels
        current.subslot = subslot
        current.bits = bits
        val count = raw.u8(offset + 7)
        if (count == 0) {
            if (length >= 14) current.continuous = raw.u24(offset + 8) to raw.u24(offset + 11)
        } else {
            for (i in 0 until count) {
                val at = offset + 8 + 3 * i
                if (at + 3 > offset + length) break
                val rate = raw.u24(at)
                if (rate in RATE_BAND) current.discreteRates.add(rate)
            }
        }
    }

    private fun formatOf(builder: AltBuilder, general: AsGeneral?): AltFormat? {
        if (!builder.formatSeen) return null
        if (builder.formatType == 0 && builder.subslot == 0 && builder.bits == 0 && builder.channels == 0) {
            return AltFormat.Unsupported(builder.formatRejected ?: UnsupportedCodes.FORMAT_TRUNCATED)
        }
        // bmFormats bit 31 makes the alt raw data wherever AS_GENERAL sits in it.
        val rawBit = (general as? AsGeneral.Uac2)?.rawData ?: false
        val formatType = if (rawBit) FORMAT_TYPE_RAW_DATA else builder.formatType
        val rates: SampleRates? = if (builder.version == UacVersion.UAC2) {
            null
        } else {
            SampleRates(builder.discreteRates.toList(), builder.continuous?.let { (min, max) -> min..max })
        }
        return AltFormat.Typed(
            formatType = formatType,
            channels = builder.channels,
            channelsAssumed = builder.channelsAssumed,
            subslotBytes = builder.subslot,
            bitResolution = builder.bits,
            rates = rates,
            rawData = formatType == FORMAT_TYPE_RAW_DATA,
        )
    }

    // ---- assembly -----------------------------------------------------------------------------

    private fun build(): UacConfiguration {
        val result = if (!controlParsed && !anything) {
            null
        } else {
            AudioFunction(
                controlInterface = function.controlInterface,
                version = function.version,
                bcdAdc = function.bcdAdc ?: 0,
                entities = function.entities.toList(),
                streams = function.streams.map { (number, alts) -> StreamInterface(number, alts.map(::finish)) },
            )
        }
        return UacConfiguration(device, result, scopes.map { it.build() })
    }

    private fun finish(builder: AltBuilder): StreamAlt {
        val general = builder.general
        val format = formatOf(builder, general)
        // The endpoints of the last appearance with a playback data endpoint; failing that, the last
        // appearance that has any.
        val chosen = builder.groups.lastOrNull { group -> group.any { it.isIsochronous && !it.isIn && it.usageType != Endpoint.USAGE_FEEDBACK } }
            ?: builder.groups.lastOrNull { it.isNotEmpty() }
            ?: emptyList()
        var path = EndpointPairing.resolve(chosen, builder.synchAddress)
        var endpoints = chosen.toList()
        val classEndpoint = builder.classEndpoint
        if (path is EndpointPath.Streaming && classEndpoint != null) {
            val data = path.data
            val withClass = data.copy(classSpecific = classEndpoint)
            endpoints = endpoints.map { if (it === data) withClass else it }
            path = path.copy(data = withClass)
        }
        return StreamAlt(
            altSetting = builder.altSetting,
            terminalLink = general?.terminalLink,
            general = general,
            format = format,
            endpoints = endpoints,
            path = path,
        )
    }
}

private const val NO_CONTROL_INTERFACE = -1
private const val ASSUMED_CHANNELS = 2
private const val FORMAT_TYPE_RAW_DATA = 0x06
private val RATE_BAND = 8_000..6_000_000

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
