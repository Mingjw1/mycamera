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
}

