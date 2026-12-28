package com.mingjw.camera.core.physical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuxCameraManagerTest {

    private val myPkg = "com.mingjw.camera"
    private val fallback = "com.android.camera,com.mingjw.camera"

    @Test
    fun propertyConstantsMatchVendorKeys() {
        assertEquals("vendor.camera.aux.packagelist", AuxCameraManager.PROP_VENDOR_CAMERA_AUX_PACKAGELIST)
        assertEquals("persist.vendor.camera.aux.packagelist", AuxCameraManager.PROP_PERSIST_VENDOR_CAMERA_AUX_PACKAGELIST)
        assertEquals("camera.aux.packagelist", AuxCameraManager.PROP_CAMERA_AUX_PACKAGELIST)
        assertEquals(91, AuxCameraManager.MAX_PROP_LENGTH)
        assertEquals(fallback, AuxCameraManager.FALLBACK_PROP_VALUE)
    }

    @Test
    fun existingPackageIsIdempotent() {
        val current = "com.android.camera,com.mingjw.camera,org.codeaurora.snapcam"

        val result = AuxCameraManager.computeSafePropValue(current, myPkg)

        assertEquals(current, result)
        assertEquals(1, result.split(",").count { it == myPkg })
     }

    @Test
    fun shortListIsAppendedInOriginalOrder() {
        val current = "com.android.camera,org.codeaurora.snapcam"

        val result = AuxCameraManager.computeSafePropValue(current, myPkg)

        assertEquals("com.android.camera,org.codeaurora.snapcam,com.mingjw.camera", result)
        assertTrue(result.length <= AuxCameraManager.MAX_PROP_LENGTH)
    }

    @Test
    fun blankListReturnsCurrentPackage() {
        assertEquals(myPkg, AuxCameraManager.computeSafePropValue("", myPkg))
        assertEquals(myPkg, AuxCameraManager.computeSafePropValue("   ", myPkg))
    }

    @Test
    fun whitespaceAndDuplicateTokensAreNormalized() {
        val current = " com.android.camera , com.android.camera , org.codeaurora.snapcam "

        val result = AuxCameraManager.computeSafePropValue(current, myPkg)

        assertEquals("com.android.camera,org.codeaurora.snapcam,com.mingjw.camera", result)
    }

    @Test
    fun longListWithRedundantThirdPartyPackagesTriggersSmartPrune() {
        val redundant = "com.vendor.redundant.camera." + "x".repeat(58)
        val current = "com.android.camera,org.codeaurora.snapcam,$redundant"

        assertTrue((current + "," + myPkg).length > AuxCameraManager.MAX_PROP_LENGTH)

        val result = AuxCameraManager.computeSafePropValue(current, myPkg)

        assertEquals("com.android.camera,org.codeaurora.snapcam,com.mingjw.camera", result)
        assertTrue(result.length <= AuxCameraManager.MAX_PROP_LENGTH)
        assertTrue(result.contains("android.camera"))
        assertTrue(result.contains("snapcam"))
        assertTrue(result.contains(myPkg))
        assertFalse(result.contains("com.vendor.redundant"))
    }

    @Test
    fun extremeLongSystemPackagesFallBackToMinimalMode() {
        val longSnapcam = "org.codeaurora.snapcam." + "s".repeat(45)
        val longAndroidCamera = "com.android.camera." + "a".repeat(40)
        val current = "$longSnapcam,$longAndroidCamera"
        assertTrue(current.length > AuxCameraManager.MAX_PROP_LENGTH)

        val result = AuxCameraManager.computeSafePropValue(current, myPkg)

        assertEquals(fallback, result)
        assertTrue("minimal fallback must remain below the 37-char safety envelope", result.length <= 37)
        assertTrue(result.length <= AuxCameraManager.MAX_PROP_LENGTH)
        assertTrue(result.contains("android.camera"))
        assertTrue(result.contains(myPkg))
    }

    @Test
    fun allInputCombinationsRemainWithinMaxLength() {
        val huge = "com.vendor." + "z".repeat(400)
        val repeated = List(40) { "com.android.camera" }.joinToString(",")
        val cases = listOf(
            "" to myPkg,
            "   " to myPkg,
            "com.android.camera" to myPkg,
            "com.android.camera,com.mingjw.camera" to myPkg,
            "com.android.camera,com.mingjw.camera,org.codeaurora.snapcam" to myPkg,
            "com.android.camera," + "x".repeat(73) to myPkg,
            "com.android.camera," + "x".repeat(74) to myPkg,
            "com.android.camera," + "x".repeat(5000) to myPkg,
            repeated + ",com.mingjw.camera" to myPkg,
            "com.mingjw.camera," + huge to myPkg,
            "com.android.camera,$huge,com.mingjw.camera" to myPkg,
            "bad;rm -rf /,com.mingjw.camera" to myPkg,
            "com.android.camera,foo'bar" to myPkg,
            "com.android.camera" to "com.example.camera",
            "com.android.camera" to "x".repeat(200),
            "" to "",
            "com.android.camera" to "bad package;reboot",
            "com.android.camera" to "包名"
        )

        for ((current, pkg) in cases) {
            val result = AuxCameraManager.computeSafePropValue(current, pkg)
            assertTrue(
                "result length ${result.length} for current='${current.take(30)}' pkg='${pkg.take(30)}'",
                result.length <= AuxCameraManager.MAX_PROP_LENGTH
            )
            assertTrue("result must not be blank", result.isNotBlank())
            assertTrue(
                "result must contain only safe property characters: $result",
                Regex("^[A-Za-z0-9._,-]+$").matches(result)
            )
        }
    }

    @Test
    fun fallbackConstantItselfIsSafe() {
        assertEquals(fallback, AuxCameraManager.FALLBACK_PROP_VALUE)
        assertTrue(AuxCameraManager.FALLBACK_PROP_VALUE.length <= AuxCameraManager.MAX_PROP_LENGTH)
        assertTrue(Regex("^[A-Za-z0-9._,-]+$").matches(AuxCameraManager.FALLBACK_PROP_VALUE))
    }

    @Test
    fun auxPropPlanProducesSafeValuesForEveryKey() {
        val plans = AuxCameraManager.getAuxPropPlan(myPkg)
        assertEquals(3, plans.size)
        for (plan in plans) {
            assertTrue(AuxCameraManager.AUX_PROP_KEYS.contains(plan.key))
            assertTrue(plan.safeValue.length <= AuxCameraManager.MAX_PROP_LENGTH)
        }
    }
}