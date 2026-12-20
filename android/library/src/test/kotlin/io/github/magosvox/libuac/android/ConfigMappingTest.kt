// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.geometry.UsbSpeed
import io.github.magosvox.libuac.plan.PlannedFeedback
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConfigMappingTest {
    private fun index(name: String): Int = NativeSources.configFieldNames.indexOf(name).also { assertTrue(it >= 0, "no $name in CfgField") }

    @Test
    fun fieldOrderMatchesTheJniEnum() {
        assertEquals(
            listOf(
                "kPacketRateHz", "kBytesPerInterval", "kInterfaceNumber", "kAltSetting", "kEndpointAddress", "kSync",
                "kFeedbackEndpointAddress", "kFeedbackMaxPacketBytes", "kFeedbackSizeHint", "kFeedbackDiscoveryPermitted",
                "kSampleRateHz", "kChannels", "kSubslotBytes", "kFrameBytes",
                "kDomain", "kMaxInflightMs",
            ),
            NativeSources.configFieldNames,
        )
        assertEquals(NativeSources.configFieldNames.size, ConfigMapping.FIELD_COUNT)
    }

    @Test
    fun everyPlanFieldLandsAtItsNativePosition() {
        val plan = TestPlans.plan(rawData = true)
        val policy = StreamPolicy(SilenceDomain.DSD_LSB, ringFrames = 24000, maxInflightMs = 37)
        ConfigMapping.validate(plan, policy)
        val f = ConfigMapping.fields(plan, policy, true)

        assertEquals(ConfigMapping.FIELD_COUNT, f.size)
        assertEquals(8000, f[index("kPacketRateHz")])
        assertEquals(1234, f[index("kBytesPerInterval")])
        assertEquals(7, f[index("kInterfaceNumber")])
        assertEquals(5, f[index("kAltSetting")])
        assertEquals(0x0B, f[index("kEndpointAddress")])
        assertEquals(1, f[index("kSync")])
        assertEquals(0x86, f[index("kFeedbackEndpointAddress")])
        assertEquals(4, f[index("kFeedbackMaxPacketBytes")])
        assertEquals(3, f[index("kFeedbackSizeHint")])
        assertEquals(1, f[index("kFeedbackDiscoveryPermitted")])
        assertEquals(96000, f[index("kSampleRateHz")])
        assertEquals(2, f[index("kChannels")])
        assertEquals(4, f[index("kSubslotBytes")])
        assertEquals(8, f[index("kFrameBytes")])
        assertEquals(NativeSources.enumerators.getValue("UAC_DOMAIN_DSD_LSB"), f[index("kDomain")])
        assertEquals(37, f[index("kMaxInflightMs")])
    }

    @Test
    fun fullSpeedPlanWithoutFeedbackSendsZeroFeedbackFields() {
        val plan = TestPlans.plan(speed = UsbSpeed.FULL, sync = SyncType.ADAPTIVE, feedback = null)
        val policy = StreamPolicy(SilenceDomain.PCM, ringFrames = 100)
        ConfigMapping.validate(plan, policy)
        val f = ConfigMapping.fields(plan, policy, false)
        assertEquals(NativeSources.enumerators.getValue("UAC_SYNC_ADAPTIVE"), f[index("kSync")])
        assertEquals(0, f[index("kFeedbackEndpointAddress")])
        assertEquals(0, f[index("kFeedbackMaxPacketBytes")])
        assertEquals(0, f[index("kFeedbackSizeHint")])
        assertEquals(0, f[index("kFeedbackDiscoveryPermitted")])
        assertEquals(0, f[index("kDomain")])
        assertEquals(StreamPolicy.DEFAULT_MAX_INFLIGHT_MS, f[index("kMaxInflightMs")])
    }

    @Test
    fun theDomainHasNoDefault() {
        // maxInflightMs may be left out; domain may not. The compiler-generated default constructor takes a
        // bit mask, one bit per parameter that has a default: only bit 2 (maxInflightMs) may be set.
        val ctor = StreamPolicy::class.java.declaredConstructors.single { it.parameterTypes.size == 5 }
        val withDefaultedInflight = ctor.newInstance(SilenceDomain.PCM, 10, 0, 1 shl 2, null) as StreamPolicy
        assertEquals(StreamPolicy.DEFAULT_MAX_INFLIGHT_MS, withDefaultedInflight.maxInflightMs)
        val params = StreamPolicy::class.constructors.first().parameters
        val byName = params.associateBy { it.name }
        assertTrue(byName.getValue("domain").isOptional.not(), "domain must be required")
        assertTrue(byName.getValue("ringFrames").isOptional.not(), "ringFrames must be required")
        assertTrue(byName.getValue("maxInflightMs").isOptional)
    }

    @Test
    fun pcmDomainOnARawDataPlanIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            ConfigMapping.validate(TestPlans.plan(rawData = true), StreamPolicy(SilenceDomain.PCM, 100))
        }
    }

    @Test
    fun dsdDomainsOnANonRawPlanAreRefused() {
        for (domain in listOf(SilenceDomain.DSD_MSB, SilenceDomain.DSD_LSB)) {
            assertFailsWith<IllegalArgumentException>(domain.name) {
                ConfigMapping.validate(TestPlans.plan(rawData = false), StreamPolicy(domain, 100))
            }
        }
    }

    @Test
    fun dsdDomainsOnARawPlanAreAccepted() {
        for (domain in listOf(SilenceDomain.DSD_MSB, SilenceDomain.DSD_LSB)) {
            ConfigMapping.validate(TestPlans.plan(rawData = true), StreamPolicy(domain, 100))
        }
    }

    @Test
    fun dopNeedsAThreeByteSubslotPcmPlan() {
        // DoP travels in a PCM alt (not the raw-data container) and uses S24_3LE: uac_stream.h, uac_domain.
        for (domain in listOf(SilenceDomain.DOP_MSB, SilenceDomain.DOP_LSB)) {
            ConfigMapping.validate(TestPlans.plan(rawData = false, subslotBytes = 3), StreamPolicy(domain, 100))
            assertFailsWith<IllegalArgumentException>("$domain on a raw plan") {
                ConfigMapping.validate(TestPlans.plan(rawData = true, subslotBytes = 3), StreamPolicy(domain, 100))
            }
            assertFailsWith<IllegalArgumentException>("$domain on a 4-byte subslot") {
                ConfigMapping.validate(TestPlans.plan(rawData = false, subslotBytes = 4), StreamPolicy(domain, 100))
            }
        }
    }

    @Test
    fun dopSourceFramesAreTwoDsdBytesPerChannel() {
        val plan = TestPlans.plan(subslotBytes = 3, channels = 2)
        assertEquals(4, ConfigMapping.sourceFrameBytes(plan, SilenceDomain.DOP_MSB))
        assertEquals(4, ConfigMapping.sourceFrameBytes(plan, SilenceDomain.DOP_LSB))
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan, SilenceDomain.PCM))
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan, SilenceDomain.DSD_MSB))
    }

    @Test
    fun maxInflightMsIsClampedToOneToOneHundredAndNeverRefused() {
        val plan = TestPlans.plan()
        val at = index("kMaxInflightMs")
        val expected = mapOf(Int.MIN_VALUE to 1, -1 to 1, 0 to 1, 1 to 1, 37 to 37, 100 to 100, 101 to 100, 500 to 100, Int.MAX_VALUE to 100)
        for ((given, clamped) in expected) {
            val policy = StreamPolicy(SilenceDomain.PCM, 100, given)
            ConfigMapping.validate(plan, policy)  // no refusal
            assertEquals(clamped, ConfigMapping.fields(plan, policy, true)[at], "maxInflightMs $given")
        }
    }

    @Test
    fun channelsOtherThanTwoAreRefused_TwoIsAccepted() {
        // The transport plays two channels and refuses any other count; the DoP three-byte subslot rule stays.
        for (channels in listOf(0, 1, 3, 4, 6, 8)) {
            assertFailsWith<IllegalArgumentException>("PCM, $channels channels") {
                ConfigMapping.validate(TestPlans.plan(channels = channels), StreamPolicy(SilenceDomain.PCM, 100))
            }
            assertFailsWith<IllegalArgumentException>("DoP, $channels channels") {
                ConfigMapping.validate(
                    TestPlans.plan(rawData = false, subslotBytes = 3, channels = channels),
                    StreamPolicy(SilenceDomain.DOP_MSB, 100),
                )
            }
            assertFailsWith<IllegalArgumentException>("DSD, $channels channels") {
                ConfigMapping.validate(TestPlans.plan(rawData = true, channels = channels), StreamPolicy(SilenceDomain.DSD_MSB, 100))
            }
        }
        ConfigMapping.validate(TestPlans.plan(channels = 2), StreamPolicy(SilenceDomain.PCM, 100))
        ConfigMapping.validate(TestPlans.plan(rawData = false, subslotBytes = 3, channels = 2), StreamPolicy(SilenceDomain.DOP_LSB, 100))
        ConfigMapping.validate(TestPlans.plan(rawData = true, channels = 2), StreamPolicy(SilenceDomain.DSD_LSB, 100))
        // The subslot rule is still checked on a two-channel DoP plan.
        assertFailsWith<IllegalArgumentException> {
            ConfigMapping.validate(TestPlans.plan(rawData = false, subslotBytes = 4, channels = 2), StreamPolicy(SilenceDomain.DOP_MSB, 100))
        }
    }

    @Test
    fun theRingBoundsAreStillRefused() {
        val plan = TestPlans.plan()
        for (frames in listOf(0, -5)) {
            assertFailsWith<IllegalArgumentException>("ringFrames $frames") {
                ConfigMapping.validate(plan, StreamPolicy(SilenceDomain.PCM, frames))
            }
        }
        // 8 bytes per frame: a ring of 2^31 / 8 + 1 frames holds more than Int.MAX_VALUE bytes.
        assertFailsWith<IllegalArgumentException> {
            ConfigMapping.validate(plan, StreamPolicy(SilenceDomain.PCM, Int.MAX_VALUE / 8 + 1))
        }
    }

    @Test
    fun discoveryIsPassedAsOneOnlyWhenPermitted() {
        val plan = TestPlans.plan()
        val policy = StreamPolicy(SilenceDomain.PCM, 100)
        val at = index("kFeedbackDiscoveryPermitted")
        assertEquals(1, ConfigMapping.fields(plan, policy, true)[at])
        assertEquals(0, ConfigMapping.fields(plan, policy, false)[at])
    }

    @Test
    fun theFeedbackFieldsFollowThePlanNotTheDiscoveryPermission() {
        val plan = TestPlans.plan()
        val policy = StreamPolicy(SilenceDomain.PCM, 100)
        for (permitted in listOf(true, false)) {
            val f = ConfigMapping.fields(plan, policy, permitted)
            assertEquals(0x86, f[index("kFeedbackEndpointAddress")])
            assertEquals(4, f[index("kFeedbackMaxPacketBytes")])
            assertEquals(3, f[index("kFeedbackSizeHint")])
        }
    }

    @Test
    fun theSpeedIsNotPartOfTheNativeConfiguration() {
        // The transport reads the packet rate; the bus speed class is inferred by the caller and never sent.
        assertTrue("kSpeed" !in NativeSources.configFieldNames)
        assertTrue(NativeSources.enumerators.keys.none { it.startsWith("UAC_SPEED") })
        assertTrue(!Regex("""\bint\s+speed\s*;""").containsMatchIn(NativeSources.header))
        for (speed in UsbSpeed.entries) {
            val plan = TestPlans.plan(speed = speed)
            val policy = StreamPolicy(SilenceDomain.PCM, ringFrames = 100)
            assertEquals(ConfigMapping.FIELD_COUNT, ConfigMapping.fields(plan, policy, true).size)
            // The same plan on either speed class maps to the same array: nothing carries the speed.
            assertEquals(
                ConfigMapping.fields(TestPlans.plan(speed = UsbSpeed.HIGH), policy, true).toList(),
                ConfigMapping.fields(plan, policy, true).toList(),
            )
        }
    }

    @Test
    fun theOpenDiagnosticsAreCarriedOnTheOpenException() {
        val refused = UacOpenException(UacStatus.SET_INTERFACE, openErrno = 16, attempts = 5, timeoutSeen = true)
        assertEquals(16, refused.openErrno)
        assertEquals(5, refused.attempts)
        assertTrue(refused.timeoutSeen)
        val other = UacOpenException(UacStatus.CONFIG, openErrno = 0)
        assertEquals(0, other.attempts)
        assertTrue(!other.timeoutSeen)
        assertTrue(NativeSources.header.contains("uac_last_open_attempts"))
        assertTrue(NativeSources.header.contains("uac_last_open_timeout_seen"))
    }

    @Test
    fun syncTypesMapToTheirHeaderEnumerators() {
        val e = NativeSources.enumerators
        assertEquals(e.getValue("UAC_SYNC_NONE"), ConfigMapping.sync(SyncType.NONE))
        assertEquals(e.getValue("UAC_SYNC_ASYNC"), ConfigMapping.sync(SyncType.ASYNCHRONOUS))
        assertEquals(e.getValue("UAC_SYNC_ADAPTIVE"), ConfigMapping.sync(SyncType.ADAPTIVE))
        assertEquals(e.getValue("UAC_SYNC_SYNCHRONOUS"), ConfigMapping.sync(SyncType.SYNCHRONOUS))
    }

    @Test
    fun domainsMapToTheirHeaderEnumerators() {
        val e = NativeSources.enumerators
        for (domain in SilenceDomain.entries) {
            assertEquals(e.getValue("UAC_DOMAIN_${domain.name}"), ConfigMapping.domain(domain), domain.name)
        }
        assertEquals(5, SilenceDomain.entries.size)
    }

    @Test
    fun statusCodesFollowTheHeader() {
        val e = NativeSources.enumerators
        assertEquals(UacStatus.OK, UacStatus.fromCode(e.getValue("UAC_OK")))
        assertEquals(UacStatus.CONFIG, UacStatus.fromCode(e.getValue("UAC_ERR_CONFIG")))
        assertEquals(UacStatus.STATE, UacStatus.fromCode(e.getValue("UAC_ERR_STATE")))
        assertEquals(UacStatus.DUP, UacStatus.fromCode(e.getValue("UAC_ERR_DUP")))
        assertEquals(UacStatus.SET_INTERFACE, UacStatus.fromCode(e.getValue("UAC_ERR_SET_INTERFACE")))
        assertEquals(UacStatus.ALLOC, UacStatus.fromCode(e.getValue("UAC_ERR_ALLOC")))
        assertEquals(UacStatus.THREAD, UacStatus.fromCode(e.getValue("UAC_ERR_THREAD")))
        assertEquals(UacStatus.DRAIN, UacStatus.fromCode(e.getValue("UAC_ERR_DRAIN")))
        assertEquals(UacStatus.UNKNOWN, UacStatus.fromCode(8))
        assertEquals(UacStatus.UNKNOWN, UacStatus.fromCode(-1))
    }
}
