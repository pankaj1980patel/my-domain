package com.mydomain.android.core

import com.mydomain.android.BootGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootGuardTest {
    @Test fun newBootRunsOnce() {
        assertTrue(BootGuard.isNewBoot(Long.MIN_VALUE, 7))
        assertFalse(BootGuard.isNewBoot(7, 7))
        assertTrue(BootGuard.isNewBoot(7, 8))
    }
}
