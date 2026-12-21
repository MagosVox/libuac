// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.geometry.UsbSpeed
import io.github.magosvox.libuac.plan.AnsweringCondition
import io.github.magosvox.libuac.plan.AnsweringWitness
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
                "kPostSelectDelayMs", "kSetInterfaceAttempts", "kForceAlt0Bounce",
                "kCaptureInterfaceNumber", "kCaptureAltSetting", "kCaptureEndpointAddress",
                "kCaptureMaxPacketSize", "kCaptureBytesPerFrame", "kAnsweringPermitted",
            ),
            NativeSources.configFieldNames,
        )
        assertEquals(NativeSources.configFieldNames.size, ConfigMapping.FIELD_COUNT)
        assertEquals(25, ConfigMapping.FIELD_COUNT)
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
        assertEquals(150, f[index("kPostSelectDelayMs")])
        assertEquals(5, f[index("kSetInterfaceAttempts")])
        assertEquals(1, f[index("kForceAlt0Bounce")])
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
    fun theDomainAndTheRingHaveNoDefault() {
        val byName = StreamPolicy::class.constructors.first().parameters.associateBy { it.name }
        assertTrue(byName.getValue("domain").isOptional.not(), "domain must be required")
        assertTrue(byName.getValue("ringFrames").isOptional.not(), "ringFrames must be required")
        for (name in listOf("maxInflightMs", "postSelectDelayMs", "setInterfaceAttempts", "forceAlt0Bounce")) {
            assertTrue(byName.getValue(name).isOptional, name)
        }
        val defaulted = StreamPolicy(SilenceDomain.PCM, 10)
        assertEquals(StreamPolicy.DEFAULT_MAX_INFLIGHT_MS, defaulted.maxInflightMs)
        assertEquals(150, defaulted.postSelectDelayMs)
        assertEquals(5, defaulted.setInterfaceAttempts)
        assertEquals(true, defaulted.forceAlt0Bounce)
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
    fun dopSourceFramesAreTheWireFrame() {
        // The ring and the pull carry packed 3-byte frames in every domain: 3 bytes per channel in DoP.
        val plan = TestPlans.plan(subslotBytes = 3, channels = 2)
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan))
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan))
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan))
        assertEquals(6, ConfigMapping.sourceFrameBytes(plan))
        assertEquals(plan.frameBytes, ConfigMapping.sourceFrameBytes(plan))
    }

    @Test
    fun theWriteFrameIsTwoDsdBytesPerChannelInDopAndTheRingFrameElsewhere() {
        val dop = TestPlans.plan(subslotBytes = 3, channels = 2)
        assertEquals(4, ConfigMapping.writeFrameBytes(dop, SilenceDomain.DOP_MSB))
        assertEquals(4, ConfigMapping.writeFrameBytes(dop, SilenceDomain.DOP_LSB))
        assertEquals(6, ConfigMapping.writeFrameBytes(dop, SilenceDomain.PCM))
        assertEquals(8, ConfigMapping.writeFrameBytes(TestPlans.plan(rawData = true), SilenceDomain.DSD_LSB))
    }

    @Test
    fun theDopFrameBytesFieldAgreesWithTheSourceFrameBytes() {
        val plan = TestPlans.plan(rawData = false, subslotBytes = 3)
        val policy = StreamPolicy(SilenceDomain.DOP_LSB, ringFrames = 1000)
        ConfigMapping.validate(plan, policy)
        assertEquals(ConfigMapping.sourceFrameBytes(plan), ConfigMapping.fields(plan, policy, false)[index("kFrameBytes")])
    }

    @Test
    fun theRingBoundUsesTheWireFrameInDop() {
        val plan = TestPlans.plan(rawData = false, subslotBytes = 3)
        // 6 bytes per frame: 2^31 / 6 + 1 frames hold more than Int.MAX_VALUE bytes.
        assertFailsWith<IllegalArgumentException> {
            ConfigMapping.validate(plan, StreamPolicy(SilenceDomain.DOP_MSB, Int.MAX_VALUE / 6 + 1))
        }
        ConfigMapping.validate(plan, StreamPolicy(SilenceDomain.DOP_MSB, Int.MAX_VALUE / 6))
    }

    @Test
    fun theOpenSettingsCarryTheirDefaults() {
        val plan = TestPlans.plan()
        val f = ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100), true)
        assertEquals(150, f[index("kPostSelectDelayMs")])
        assertEquals(5, f[index("kSetInterfaceAttempts")])
        assertEquals(1, f[index("kForceAlt0Bounce")])
    }

    @Test
    fun theOpenSettingsOfThePolicyLandAsGiven() {
        val plan = TestPlans.plan()
        val policy = StreamPolicy(SilenceDomain.PCM, 100, postSelectDelayMs = 0, setInterfaceAttempts = 2, forceAlt0Bounce = false)
        val f = ConfigMapping.fields(plan, policy, true)
        assertEquals(listOf(0, 2, 0), listOf(f[index("kPostSelectDelayMs")], f[index("kSetInterfaceAttempts")], f[index("kForceAlt0Bounce")]))
        val other = ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100, postSelectDelayMs = 400, setInterfaceAttempts = 4, forceAlt0Bounce = true), true)
        assertEquals(listOf(400, 4, 1), listOf(other[index("kPostSelectDelayMs")], other[index("kSetInterfaceAttempts")], other[index("kForceAlt0Bounce")]))
    }

    @Test
    fun theDelayAndTheAttemptsAreCoercedToTheirRanges() {
        val plan = TestPlans.plan()
        val delays = mapOf(-5 to 0, 0 to 0, 500 to 500, 9999 to 500)
        for ((given, mapped) in delays) {
            val f = ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100, postSelectDelayMs = given), true)
            assertEquals(mapped, f[index("kPostSelectDelayMs")], "delay $given")
        }
        val attempts = mapOf(0 to 1, 1 to 1, 5 to 5, 9 to 5)
        for ((given, mapped) in attempts) {
            val f = ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100, setInterfaceAttempts = given), true)
            assertEquals(mapped, f[index("kSetInterfaceAttempts")], "attempts $given")
        }
    }

    @Test
    fun theOpenSettingsDoNotDependOnThePlan() {
        for (plan in listOf(TestPlans.plan(), TestPlans.plan(speed = UsbSpeed.FULL, sync = SyncType.ADAPTIVE, feedback = null), TestPlans.plan(rawData = true))) {
            val domain = if (plan.rawData) SilenceDomain.DSD_MSB else SilenceDomain.PCM
            val f = ConfigMapping.fields(plan, StreamPolicy(domain, 100), false)
            assertEquals(listOf(150, 5, 1), listOf(f[index("kPostSelectDelayMs")], f[index("kSetInterfaceAttempts")], f[index("kForceAlt0Bounce")]))
        }
    }

    private fun armingOf(f: IntArray): List<Int> = listOf(
        f[index("kCaptureInterfaceNumber")], f[index("kCaptureAltSetting")], f[index("kCaptureEndpointAddress")],
        f[index("kCaptureMaxPacketSize")], f[index("kCaptureBytesPerFrame")], f[index("kAnsweringPermitted")],
    )

    private fun source(vararg alts: AnsweringWitness.CaptureAlt) =
        AnsweringWitness.Source(captureInterface = 9, inEndpointAddress = 0x8A, bInterval = 1, alts = alts.toList())

    private val alt3 = AnsweringWitness.CaptureAlt(alt = 3, maxPacketBytes = 104, bytesPerFrame = 8)

    private fun armed(): io.github.magosvox.libuac.plan.PlaybackPlan = TestPlans.plan(feedback = null, answering = source(alt3))

    @Test
    fun aGivenCaptureAltArmsTheFields() {
        val plan = armed()
        val policy = StreamPolicy(SilenceDomain.PCM, 100)
        ConfigMapping.validate(plan, policy)
        val f = ConfigMapping.fields(plan, policy, true, alt3)
        assertEquals(listOf(9, 3, 0x8A, 104, 8, 1), armingOf(f))
        // The playback fields are untouched by the arming.
        assertEquals(0, f[index("kFeedbackEndpointAddress")])
        assertEquals(0x0B, f[index("kEndpointAddress")])
    }

    @Test
    fun theAltIsTakenAsGivenNotChosenAgain() {
        // The mapping does not pick among the source's alts: the caller resolved one.
        val plan = TestPlans.plan(
            feedback = null,
            answering = source(alt3, AnsweringWitness.CaptureAlt(alt = 2, maxPacketBytes = 104, bytesPerFrame = 8)),
        )
        val other = AnsweringWitness.CaptureAlt(alt = 7, maxPacketBytes = 512, bytesPerFrame = 6)
        assertEquals(listOf(9, 7, 0x8A, 512, 6, 1), armingOf(ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100), false, other)))
    }

    @Test
    fun noCaptureAltLeavesTheStageUnarmedWhateverThePlanCarries() {
        val policy = StreamPolicy(SilenceDomain.PCM, 100)
        assertUnarmed(ConfigMapping.fields(armed(), policy, true))
        assertUnarmed(ConfigMapping.fields(armed(), policy, true, null))
    }

    @Test
    fun aPlanWithNoAnsweringSourceIsNotArmedEvenWithAnAlt() {
        val policy = StreamPolicy(SilenceDomain.PCM, 100)
        assertUnarmed(ConfigMapping.fields(TestPlans.plan(), policy, true, alt3))
        assertUnarmed(ConfigMapping.fields(TestPlans.plan(feedback = null), policy, true, alt3))
    }

    @Test
    fun anUnmetWitnessIsNotArmed() {
        for (condition in AnsweringCondition.entries) {
            val plan = TestPlans.plan(feedback = null, answering = AnsweringWitness.Unmet(condition))
            assertUnarmed(ConfigMapping.fields(plan, StreamPolicy(SilenceDomain.PCM, 100), true, alt3))
        }
    }

    private fun assertUnarmed(f: IntArray) {
        assertEquals(listOf(-1, -1, -1, 0, 0, 0), armingOf(f))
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
