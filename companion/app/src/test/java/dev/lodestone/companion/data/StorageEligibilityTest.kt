// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone storage and restore eligibility for cable recovery. Everything here is pure:
 * the phone measure is injected, the budget is explicit, and a settings snapshot is never a full backup.
 */
class StorageEligibilityTest {
    private val now = 10_000L
    private val reading = StorageReading(availableBytes = 1_000L, atMs = now)

    private fun budget(
        full: Long? = 500L,
        workspace: Long = 200L,
        snapshot: Long = 0L,
    ) = RestoreBudget(full, workspace, snapshot)

    private fun eligibility(
        reading: StorageReading = this.reading,
        budget: RestoreBudget = budget(),
        identity: Boolean = true,
        path: Boolean = true,
        recovery: Boolean = true,
        consent: Boolean = true,
    ) = restoreEligibility(
        reading, budget, now, STORAGE_RECHECK_MAX_AGE_MS, identity, path, recovery, consent,
    )

    @Test fun unknownAvailableSpaceFailsClosed() {
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(reading = reading.copy(availableBytes = null)))
    }

    @Test fun missingFullBackupSizeFailsClosed() {
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(budget = budget(full = null)))
    }

    @Test fun aZeroOrNegativeFullBackupSizeFailsClosed() {
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(budget = budget(full = 0L)))
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(budget = budget(full = -1L)))
    }

    @Test fun aSettingsSnapshotIsNeverCountedAsAFullBackup() {
        // 500 + 200 = 700 needed; a huge snapshot must not change that, and no snapshot may stand in for full.
        val withSnapshot = budget(snapshot = 1_000_000L)
        assertEquals(700L, requiredRestoreBytes(withSnapshot))
        assertEquals(RestoreEligibility.Eligible, eligibility(reading = reading, budget = withSnapshot))
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(budget = budget(full = null, snapshot = 1_000L)))
    }

    @Test fun shortSpaceFailsClosedAtTheExactBoundary() {
        assertEquals(RestoreEligibility.NotEnoughSpace, eligibility(reading = reading.copy(availableBytes = 699L)))
        assertEquals(RestoreEligibility.Eligible, eligibility(reading = reading.copy(availableBytes = 700L)))
    }

    @Test fun checkedAdditionOverflowsFailClosed() {
        assertEquals(null, requiredRestoreBytes(budget(full = Long.MAX_VALUE, workspace = 1L)))
        assertEquals(RestoreEligibility.UnknownSpace, eligibility(budget = budget(full = Long.MAX_VALUE, workspace = 1L)))
    }

    @Test fun staleOrFutureReadingFailsClosed() {
        assertEquals(RestoreEligibility.StaleReading, eligibility(reading = reading.copy(atMs = now - STORAGE_RECHECK_MAX_AGE_MS - 1)))
        assertEquals(RestoreEligibility.StaleReading, eligibility(reading = reading.copy(atMs = now + 1)))
        assertTrue(needsStorageRecheck(null, now))
        assertTrue(needsStorageRecheck(reading.copy(availableBytes = null), now))
        assertFalse(needsStorageRecheck(reading, now))
    }

    @Test fun identityRestorePathRecoveryAndConsentAreEachRequired() {
        assertEquals(RestoreEligibility.IdentityMismatch, eligibility(identity = false))
        assertEquals(RestoreEligibility.RestorePathUnverified, eligibility(path = false))
        assertEquals(RestoreEligibility.RecoveryNotIndependent, eligibility(recovery = false))
        assertEquals(RestoreEligibility.ConsentMissing, eligibility(consent = false))
    }

    @Test fun eligibleOnlyWhenEveryGatePasses() {
        assertEquals(RestoreEligibility.Eligible, eligibility())
        // A failing gate after a passing space check must still fail closed.
        assertEquals(RestoreEligibility.ConsentMissing, eligibility(reading = reading.copy(availableBytes = 700L), consent = false))
    }

    @Test fun storageReportLineCarriesFirmwareFreeRequiredAndVerdict() {
        val v = evaluateStorage(reading, budget(), now, sameRadioIdentity = true,
            restorePathVerified = true, recoveryIndependent = true, consent = true)
        val line = storageReportLine("1.2.3", "tx", v)
        assertTrue(line, line.contains("fw=1.2.3"))
        assertTrue(line, line.contains("free=1000"))
        assertTrue(line, line.contains("required=700"))
        assertTrue(line, line.contains("verdict=eligible"))
        assertTrue(line, line.contains("settings_snapshot_bytes=0"))
    }

    @Test fun storageProbeIsNullWhenThePlatformWillNotSay() {
        val probe = StorageProbe { null }
        assertEquals(null, probe.availableAppPrivateBytes())
    }
}
