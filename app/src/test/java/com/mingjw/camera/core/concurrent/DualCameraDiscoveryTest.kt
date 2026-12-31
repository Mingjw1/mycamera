package com.mingjw.camera.core.concurrent

import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualCameraDiscoveryTest {

    private val back = CameraCharacteristics.LENS_FACING_BACK
    private val front = CameraCharacteristics.LENS_FACING_FRONT
    private val external = CameraCharacteristics.LENS_FACING_EXTERNAL

    @Test
    fun officialPairIsMarkedAndUsesBackAsPrimary() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1"),
            facingById = mapOf("0" to back, "1" to front),
            concurrentSets = setOf(setOf("0", "1")),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = true)),
            pairs
        )
    }

    @Test
    fun officialPairOrdersBackPrimaryEvenWhenFrontAppearsFirst() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("1", "0"),
            facingById = mapOf("1" to front, "0" to back),
            concurrentSets = setOf(setOf("1", "0")),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = true)),
            pairs
        )
    }

    @Test
    fun officialCrossFacingPairsAreSortedByCameraOrderAndDeduplicated() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1", "2", "3"),
            facingById = mapOf("0" to back, "1" to front, "2" to back, "3" to front),
            concurrentSets = setOf(
                setOf("2", "3"),
                setOf("0", "1"),
                setOf("0", "1", "2", "3"),
                setOf("2", "3")
            ),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(
                DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = true),
                DualCameraDiscovery.DualCameraPair("0", "3", isOfficialConcurrent = true),
                DualCameraDiscovery.DualCameraPair("2", "1", isOfficialConcurrent = true),
                DualCameraDiscovery.DualCameraPair("2", "3", isOfficialConcurrent = true)
            ),
            pairs
        )
    }

    @Test
    fun fallbackPicksFirstBackAndFirstFrontWhenNoOfficialSetExists() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("2", "0", "3", "1"),
            facingById = mapOf("2" to external, "0" to back, "3" to front, "1" to front),
            concurrentSets = emptySet(),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "3", isOfficialConcurrent = false)),
            pairs
        )
        assertFalse(pairs.single().isOfficialConcurrent)
    }

    @Test
    fun fallbackUsedWhenConcurrentSetsContainNoCrossFacingPair() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1", "2", "3"),
            facingById = mapOf("0" to back, "1" to back, "2" to front, "3" to front),
            concurrentSets = setOf(setOf("0", "1"), setOf("2", "3")),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "2", isOfficialConcurrent = false)),
            pairs
        )
    }

    @Test
    fun apiBelow30IgnoresConcurrentCameraIds() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1"),
            facingById = mapOf("0" to back, "1" to front),
            concurrentSets = setOf(setOf("0", "1")),
            sdkInt = Build.VERSION_CODES.Q
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = false)),
            pairs
        )
        assertFalse(pairs.single().isOfficialConcurrent)
    }

    @Test
    fun unknownIdsInsideConcurrentSetAreIgnored() {
        val pairs = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1"),
            facingById = mapOf("0" to back, "1" to front),
            concurrentSets = setOf(setOf("0", "99"), setOf("99", "1"), setOf("1", "0")),
            sdkInt = Build.VERSION_CODES.R
        )

        assertEquals(
            listOf(DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = true)),
            pairs
        )
    }

    @Test
    fun noPairReturnedWhenDeviceLacksBothFacingTypes() {
        val onlyBack = DualCameraDiscovery.recommendPairs(
            cameraIds = listOf("0", "1"),
            facingById = mapOf("0" to back, "1" to back),
            concurrentSets = setOf(setOf("0", "1")),
            sdkInt = Build.VERSION_CODES.R
        )
        val empty = DualCameraDiscovery.recommendPairs(
            cameraIds = emptyList(),
            facingById = emptyMap(),
            concurrentSets = emptySet(),
            sdkInt = Build.VERSION_CODES.R
        )

        assertTrue(onlyBack.isEmpty())
        assertTrue(empty.isEmpty())
    }

    @Test
    fun filterCompatibleSecondaryIdsExcludesSameFacingUnlessOfficial() {
        val allIds = listOf("0", "1", "2", "3")
        val facings = mapOf("0" to back, "1" to front, "2" to back, "3" to front)
        val officialPairs = listOf(
            DualCameraDiscovery.DualCameraPair("0", "1", isOfficialConcurrent = true)
        )

        // When primary is "0" (BACK): "1" is official, "3" is opposite facing, "2" (BACK) must be excluded
        val secondaryFor0 = DualCameraDiscovery.filterCompatibleSecondaryIds(
            selectedPrimaryId = "0",
            allCameraIds = allIds,
            facingById = facings,
            recommendedPairs = officialPairs
        )
        assertEquals(listOf("1", "3"), secondaryFor0)

        // When primary is "2" (BACK): "1" and "3" are opposite facing, "0" (BACK) must be excluded
        val secondaryFor2 = DualCameraDiscovery.filterCompatibleSecondaryIds(
            selectedPrimaryId = "2",
            allCameraIds = allIds,
            facingById = facings,
            recommendedPairs = officialPairs
        )
        assertEquals(listOf("1", "3"), secondaryFor2)

        // When primary is "1" (FRONT): "0" is official, "2" is opposite facing, "3" (FRONT) must be excluded
        val secondaryFor1 = DualCameraDiscovery.filterCompatibleSecondaryIds(
            selectedPrimaryId = "1",
            allCameraIds = allIds,
            facingById = facings,
            recommendedPairs = officialPairs
        )
        assertEquals(listOf("0", "2"), secondaryFor1)
    }

    @Test
    fun filterCompatibleSecondaryIdsIncludesSameFacingIfOfficial() {
        val allIds = listOf("0", "1", "2")
        val facings = mapOf("0" to back, "1" to front, "2" to back)
        // Assume vendor officially supports two back cameras (0 and 2)
        val officialPairs = listOf(
            DualCameraDiscovery.DualCameraPair("0", "2", isOfficialConcurrent = true)
        )

        val secondaryFor0 = DualCameraDiscovery.filterCompatibleSecondaryIds(
            selectedPrimaryId = "0",
            allCameraIds = allIds,
            facingById = facings,
            recommendedPairs = officialPairs
        )
        // "2" is official even though same facing, "1" is opposite facing
        assertEquals(listOf("2", "1"), secondaryFor0)
    }
}

