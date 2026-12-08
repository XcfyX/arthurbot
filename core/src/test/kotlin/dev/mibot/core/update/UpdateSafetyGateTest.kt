package dev.mibot.core.update

import org.junit.Assert.*
import org.junit.Test

/**
 * B5f-01/B5f-02: the same safety gate guards forward and rollback installs, and a health
 * reading is only healthy when every critical field is present and fresh. Absent fields are
 * unknown, never a safe default.
 */
class UpdateSafetyGateTest {
    private val manifest = UpdateManifest("a".repeat(40), 9, "stable-9", "b".repeat(64), "c".repeat(64), 100, 28, 1, "stable", Long.MAX_VALUE)
    private val healthy = UpdateHealthReading(
        version = 8, runtimePresent = true, activityReady = true, physicalGateClosed = true,
        stopConfirmed = true, leaseRevoked = true, taskActive = false, dataSchema = 1, ageMs = 100)

    /** Mirrors UpdateAgent.root(): every install, including recovery, passes the same gate first. */
    private class GateDevice(private val health: UpdateHealthReading) : UpdateDevice {
        val commands = mutableListOf<String>()
        override fun install(recovery: Boolean): Boolean {
            UpdateHealthGate.installGate(health)?.let { throw InstallPaused(it) }
            commands += if (recovery) "pm install -r -d last-good.apk" else "pm install -r candidate.apk"
            return true
        }
        override fun startAndCheck(version: Long): Boolean = false
    }

    @Test fun `rollback install is blocked by each of the four safety gates`() {
        listOf(
            "STOP_NOT_CONFIRMED" to healthy.copy(stopConfirmed = false),
            "PHYSICAL_GATE_OPEN" to healthy.copy(physicalGateClosed = false),
            "MOTION_LEASE_HELD" to healthy.copy(leaseRevoked = false),
            "ACTIVE_TASK_PAUSED" to healthy.copy(taskActive = true),
        ).forEach { (reason, reading) ->
            val device = GateDevice(reading)
            val result = UpdateTransaction(device, {})
                .recover(UpdateCheckpoint(phase = UpdatePhase.CHECKING, version = 9, lastGoodVersion = 8))
            assertEquals(reason, result.reason)
            assertEquals(UpdatePhase.FROZEN, result.phase)
            assertTrue("rollback must not run with $reason", device.commands.isEmpty())
        }
    }

    @Test fun `rollback install is blocked when a gate field is missing`() {
        listOf(
            "STOP_STATE_UNKNOWN" to healthy.copy(stopConfirmed = null),
            "PHYSICAL_GATE_UNKNOWN" to healthy.copy(physicalGateClosed = null),
            "LEASE_STATE_UNKNOWN" to healthy.copy(leaseRevoked = null),
            "TASK_STATE_UNKNOWN" to healthy.copy(taskActive = null),
            "HEALTH_STALE" to healthy.copy(ageMs = null),
        ).forEach { (reason, reading) ->
            val device = GateDevice(reading)
            val result = UpdateTransaction(device, {})
                .recover(UpdateCheckpoint(phase = UpdatePhase.CHECKING, version = 9, lastGoodVersion = 8))
            assertEquals(reason, result.reason)
            assertTrue("rollback must not run when $reason", device.commands.isEmpty())
        }
    }

    @Test fun `rollback install proceeds only through the open gate`() {
        val device = GateDevice(healthy)
        val result = UpdateTransaction(device, {})
            .recover(UpdateCheckpoint(phase = UpdatePhase.CHECKING, version = 9, lastGoodVersion = 8))
        assertEquals(listOf("pm install -r -d last-good.apk"), device.commands)
        assertEquals(UpdatePhase.FROZEN, result.phase)
        assertEquals("RECOVERY_UNVERIFIED_PRESERVE_DATA", result.reason)
    }

    @Test fun `forward install pause carries the same gate reason`() {
        val device = GateDevice(healthy.copy(taskActive = true))
        val result = UpdateTransaction(device, {}).run(VerifiedUpdate(manifest), UpdateCheckpoint(phase = UpdatePhase.IDLE))
        assertEquals(UpdatePhase.VERIFIED, result.phase)
        assertEquals("ACTIVE_TASK_PAUSED", result.reason)
        assertTrue(device.commands.isEmpty())
    }

    @Test fun `health is fail closed when a critical field is missing`() {
        assertEquals("TASK_STATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(taskActive = null)))
        assertEquals("LEASE_STATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(leaseRevoked = null)))
        assertEquals("STOP_STATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(stopConfirmed = null)))
        assertEquals("PHYSICAL_GATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(physicalGateClosed = null)))
        assertEquals("RUNTIME_STATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(runtimePresent = null)))
        assertEquals("UI_STATE_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(activityReady = null)))
        assertEquals("HEALTH_VERSION_UNKNOWN", UpdateHealthGate.healthy(8, healthy.copy(version = null)))
        assertEquals("HEALTH_STALE", UpdateHealthGate.healthy(8, healthy.copy(ageMs = null)))
        assertEquals("HEALTH_STALE", UpdateHealthGate.healthy(8, healthy.copy(ageMs = 2001)))
    }

    @Test fun `stuck or stale runtime is never healthy`() {
        assertNull(UpdateHealthGate.healthy(8, healthy))
        assertEquals("ACTIVE_TASK_PAUSED", UpdateHealthGate.healthy(8, healthy.copy(taskActive = true)))
        assertEquals("MOTION_LEASE_HELD", UpdateHealthGate.healthy(8, healthy.copy(leaseRevoked = false)))
        assertEquals("HEALTH_STALE", UpdateHealthGate.healthy(8, healthy.copy(ageMs = -1)))
        assertEquals("HEALTH_VERSION_MISMATCH", UpdateHealthGate.healthy(9, healthy))
        assertEquals("RUNTIME_ABSENT", UpdateHealthGate.healthy(8, healthy.copy(runtimePresent = false)))
        assertEquals("UI_NOT_READY", UpdateHealthGate.healthy(8, healthy.copy(activityReady = false)))
    }

    @Test fun `data schema must be present for forward and recovery installs`() {
        assertEquals("DATA_SCHEMA_UNKNOWN", UpdateHealthGate.dataSchemaGate(null, 1))
        assertEquals("DATA_SCHEMA_UNKNOWN", UpdateHealthGate.dataSchemaGate(null, null))
        assertEquals("DATA_SCHEMA_UNKNOWN", UpdateHealthGate.dataSchemaGate(0, null))
        assertEquals("DATA_SCHEMA_MISMATCH", UpdateHealthGate.dataSchemaGate(2, 1))
        assertNull(UpdateHealthGate.dataSchemaGate(1, 1))
        assertNull(UpdateHealthGate.dataSchemaGate(2, null))
    }
}
