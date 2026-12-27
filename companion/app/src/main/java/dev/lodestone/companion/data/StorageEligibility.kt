// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

/** One measurement of the app's private storage. [availableBytes] is null when the platform will not say. */
data class StorageReading(val availableBytes: Long?, val atMs: Long)

/**
 * The bytes one full same-radio backup and one restore of it need on the phone. A settings snapshot is recorded only
 * to prove it is never used as the backup: it is not part of [requiredRestoreBytes].
 */
data class RestoreBudget(
    /** A full same-radio backup. Null or non-positive means the size is unknown, which fails closed. */
    val fullBackupBytes: Long?,
    /** Working space a restore needs while it runs; never inferred from the settings snapshot. */
    val restoreWorkspaceBytes: Long,
    /** A settings snapshot's size. Never counted as a full backup. */
    val settingsSnapshotBytes: Long = 0L,
) {
    init {
        require(restoreWorkspaceBytes >= 0L) { "restore workspace cannot be negative" }
        require(settingsSnapshotBytes >= 0L) { "settings snapshot size cannot be negative" }
    }
}

/** Why a backup-plus-restore can or cannot proceed. Every non-Eligible value fails closed. */
enum class RestoreEligibility {
    Eligible,
    /** No readable measurement, no known full-backup size, or an overflowing budget. */
    UnknownSpace,
    /** Measured free space is below the required total. */
    NotEnoughSpace,
    /** The measurement is missing, failed, from the future, or older than the recheck bound. */
    StaleReading,
    /** The recorded backup identity is not the connected radio. */
    IdentityMismatch,
    /** No verified restore path is recorded. */
    RestorePathUnverified,
    /** Independent recovery is not recorded as available. */
    RecoveryNotIndependent,
    /** The person has not consented to the restore. */
    ConsentMissing,
}

/** Reads the phone's app-private storage. Null when the platform will not report a number. */
fun interface StorageProbe {
    fun availableAppPrivateBytes(): Long?
}

/** How old a storage reading may be before an attempted update requires a fresh one. */
const val STORAGE_RECHECK_MAX_AGE_MS = 5_000L

/** True when [reading] is missing, unreadable, from the future or older than [maxAgeMs]. */
fun needsStorageRecheck(
    reading: StorageReading?,
    nowMs: Long,
    maxAgeMs: Long = STORAGE_RECHECK_MAX_AGE_MS,
): Boolean =
    reading == null || reading.availableBytes == null || reading.atMs > nowMs || nowMs - reading.atMs > maxAgeMs

/**
 * Full backup + restore workspace, added with checked arithmetic. The settings snapshot is ignored.
 * Null when a needed size is unknown or invalid, or when the sum would overflow: those fail closed.
 */
fun requiredRestoreBytes(budget: RestoreBudget): Long? {
    val backup = budget.fullBackupBytes ?: return null
    if (backup <= 0L) return null
    var sum = 0L
    for (value in longArrayOf(backup, budget.restoreWorkspaceBytes)) {
        if (value < 0L || sum > Long.MAX_VALUE - value) return null
        sum += value
    }
    return sum
}

/**
 * Decide whether a full same-radio backup plus its restore can fit on the phone, fail closed when anything needed is
 * unknown, stale or short, and require the connected radio's identity, a verified restore path,
 * independent recovery and consent. Nothing here measures, writes or flashes anything by itself.
 */
fun restoreEligibility(
    reading: StorageReading,
    budget: RestoreBudget,
    nowMs: Long,
    recheckMaxAgeMs: Long = STORAGE_RECHECK_MAX_AGE_MS,
    sameRadioIdentity: Boolean,
    restorePathVerified: Boolean,
    recoveryIndependent: Boolean,
    consent: Boolean,
): RestoreEligibility {
    val available = reading.availableBytes ?: return RestoreEligibility.UnknownSpace
    if (needsStorageRecheck(reading, nowMs, recheckMaxAgeMs)) return RestoreEligibility.StaleReading
    val required = requiredRestoreBytes(budget) ?: return RestoreEligibility.UnknownSpace
    if (available < required) return RestoreEligibility.NotEnoughSpace
    if (!sameRadioIdentity) return RestoreEligibility.IdentityMismatch
    if (!restorePathVerified) return RestoreEligibility.RestorePathUnverified
    if (!recoveryIndependent) return RestoreEligibility.RecoveryNotIndependent
    if (!consent) return RestoreEligibility.ConsentMissing
    return RestoreEligibility.Eligible
}

/** The measured reading, the budget and the decision, for showing and sharing. */
data class StorageVerdict(
    val reading: StorageReading,
    val budget: RestoreBudget,
    val requiredBytes: Long?,
    val eligibility: RestoreEligibility,
)

/** Measure once and decide, keeping the numbers that were used. */
fun evaluateStorage(
    reading: StorageReading,
    budget: RestoreBudget,
    nowMs: Long,
    recheckMaxAgeMs: Long = STORAGE_RECHECK_MAX_AGE_MS,
    sameRadioIdentity: Boolean,
    restorePathVerified: Boolean,
    recoveryIndependent: Boolean,
    consent: Boolean,
): StorageVerdict = StorageVerdict(
    reading = reading,
    budget = budget,
    requiredBytes = requiredRestoreBytes(budget),
    eligibility = restoreEligibility(
        reading, budget, nowMs, recheckMaxAgeMs, sameRadioIdentity,
        restorePathVerified, recoveryIndependent, consent,
    ),
)

/** One redactable line for the shared bench report. Numbers and verdict only, no identifiers. */
fun storageReportLine(firmware: String, build: String, v: StorageVerdict): String {
    val free = v.reading.availableBytes?.toString() ?: "unknown"
    val required = v.requiredBytes?.toString() ?: "unknown"
    val verdict = v.eligibility.name.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
    return "LODESTONE PHONE STORAGE fw=$firmware build=$build free=$free required=$required " +
        "verdict=$verdict settings_snapshot_bytes=${v.budget.settingsSnapshotBytes}"
}
