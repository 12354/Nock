package app.nock.android.domain.escalation

import app.nock.android.domain.model.StageType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "pause all" switch: a global pause-until that the engine applies to every
 * group exactly as it applies a group's own pause.
 */
class EscalationEngineGlobalPauseTest {

    @Test fun global_pause_holds_a_new_arm_until_it_ends() = runTest {
        // Arming during the pause must not be skipped — nothing would arm it when
        // the pause runs out on its own. It is armed, held to the pause end, and
        // armed as the stage that will be due then (the loud catch-up).
        val h = EngineHarness(now = NOW)
        val r = reminder()
        h.stubReminderAndGroup(r, group())
        val until = NOW + 60 * MIN
        coEvery { h.settings.getGlobalPauseUntil() } returns until

        h.engine.startEscalationAt(r, NOW + 30 * MIN)

        val row = h.dao.rows.values.single()
        assertEquals(NOW + 30 * MIN, row.startedAtMs)
        assertEquals(0, row.nextStageIndex)
        assertEquals(until, row.nextFireAtMs)
        verify { h.scheduler.scheduleStage(row.id, until, StageType.ALARM) }
    }

    @Test fun expired_global_pause_arms_normally() = runTest {
        val h = EngineHarness(now = NOW)
        val r = reminder()
        h.stubReminderAndGroup(r, group())
        coEvery { h.settings.getGlobalPauseUntil() } returns NOW

        h.engine.startEscalationAt(r, NOW + 30 * MIN)

        assertEquals(1, h.dao.rows.size)
    }

    @Test fun armed_stage_is_held_until_the_global_pause_ends() = runTest {
        val h = EngineHarness(now = NOW)
        val r = reminder(nextFireAt = NOW)
        h.stubReminderAndGroup(r, group())
        val until = NOW + 45 * MIN
        coEvery { h.settings.getGlobalPauseUntil() } returns until
        val esc = activeEntity(id = 3L, nextStageIndex = 1, nextFireAtMs = NOW)
        h.dao.upsert(esc)

        h.engine.onAlarmFired(3L)

        val row = h.dao.rows.getValue(3L)
        assertEquals(until, row.nextFireAtMs)
        assertEquals(1, row.nextStageIndex)
        // By the pause end the timeline has reached the loud stage: armed as one
        // (setAlarmClock + takeover), not as the gentle TELEGRAM the cursor names.
        verify { h.scheduler.scheduleStage(3L, until, StageType.ALARM) }
        coVerify(exactly = 0) { h.notifier.showTelegram(any(), any(), any()) }
    }

    @Test fun held_stage_waits_for_the_later_of_group_and_global_pause() = runTest {
        val h = EngineHarness(now = NOW)
        val r = reminder(nextFireAt = NOW)
        val groupUntil = NOW + 90 * MIN
        h.stubReminderAndGroup(r, group(pausedUntilMs = groupUntil))
        coEvery { h.settings.getGlobalPauseUntil() } returns NOW + 30 * MIN
        h.dao.upsert(activeEntity(id = 3L, nextStageIndex = 1, nextFireAtMs = NOW))

        h.engine.onAlarmFired(3L)

        assertEquals(groupUntil, h.dao.rows.getValue(3L).nextFireAtMs)
    }

    @Test fun isReminderPaused_reflects_global_pause() = runTest {
        val h = EngineHarness(now = NOW)
        val r = reminder()
        h.stubReminderAndGroup(r, group())
        assertFalse(h.engine.isReminderPaused(r))

        coEvery { h.settings.getGlobalPauseUntil() } returns NOW + MIN
        assertTrue(h.engine.isReminderPaused(r))
    }

    /** Back "pause all" with a real value so setGlobalPause's write is read back. */
    private fun EngineHarness.statefulGlobalPause(initial: Long?) {
        var stored = initial
        coEvery { settings.getGlobalPauseUntil() } answers { stored }
        coEvery { settings.setGlobalPauseUntil(any()) } answers { stored = firstArg() }
    }

    @Test fun pausing_all_holds_alarms_due_before_it_ends() = runTest {
        val h = EngineHarness(now = NOW)
        h.statefulGlobalPause(null)
        val g = group()
        val soon = reminder(id = 11L, nextFireAt = NOW + 30 * MIN)
        val later = reminder(id = 12L, nextFireAt = NOW + 3 * 60 * MIN)
        coEvery { h.repo.getGroups() } returns listOf(g)
        coEvery { h.repo.getGroup(GROUP_ID) } returns g
        coEvery { h.repo.getAllReminders() } returns listOf(soon, later)
        h.dao.upsert(activeEntity(id = 1L, reminderId = 11L, startedAtMs = NOW + 30 * MIN, nextStageIndex = 0, nextFireAtMs = NOW + 20 * MIN))
        h.dao.upsert(activeEntity(id = 2L, reminderId = 12L, startedAtMs = NOW + 180 * MIN, nextStageIndex = 0, nextFireAtMs = NOW + 170 * MIN))
        val until = NOW + 60 * MIN

        h.engine.setGlobalPause(until)

        assertEquals(until, h.dao.rows.getValue(1L).nextFireAtMs)
        verify { h.scheduler.scheduleStage(1L, until, StageType.ALARM) }
        // Due after the pause anyway: untouched.
        assertEquals(NOW + 170 * MIN, h.dao.rows.getValue(2L).nextFireAtMs)
        verify(exactly = 0) { h.scheduler.scheduleStage(2L, any(), any()) }
    }

    @Test fun lifting_pause_all_releases_held_alarms_but_not_a_group_paused_on_its_own() = runTest {
        val h = EngineHarness(now = NOW)
        val globalUntil = NOW + 60 * MIN
        h.statefulGlobalPause(globalUntil)
        val free = group(id = 1L)
        val ownUntil = NOW + 120 * MIN
        val held = group(id = 2L, pausedUntilMs = ownUntil)
        val r1 = reminder(id = 11L, groupId = 1L, nextFireAt = NOW + 30 * MIN)
        val r2 = reminder(id = 12L, groupId = 2L, nextFireAt = NOW + 30 * MIN)
        coEvery { h.repo.getGroups() } returns listOf(free, held)
        coEvery { h.repo.getGroup(1L) } returns free
        coEvery { h.repo.getGroup(2L) } returns held
        coEvery { h.repo.getAllReminders() } returns listOf(r1, r2)
        // Both armed while paused: held at their pause ends.
        h.engine.startEscalationAt(r1, NOW + 30 * MIN)
        h.engine.startEscalationAt(r2, NOW + 30 * MIN)
        val row1 = h.dao.getByReminderId(11L)!!
        val row2 = h.dao.getByReminderId(12L)!!
        assertEquals(globalUntil, row1.nextFireAtMs)
        assertEquals(ownUntil, row2.nextFireAtMs)

        h.engine.setGlobalPause(null)

        // Released to its own time (the SILENT lead-in at trigger − 10 min).
        assertEquals(NOW + 20 * MIN, h.dao.rows.getValue(row1.id).nextFireAtMs)
        verify { h.scheduler.scheduleStage(row1.id, NOW + 20 * MIN, StageType.SILENT) }
        // Still under its own pause.
        assertEquals(ownUntil, h.dao.rows.getValue(row2.id).nextFireAtMs)
    }

    @Test fun lifting_pause_all_late_rings_the_stage_due_now() = runTest {
        // Held past its own times: released right away, armed as the stage the
        // timeline has reached by now.
        val h = EngineHarness(now = NOW)
        h.statefulGlobalPause(NOW + 60 * MIN)
        val g = group()
        val r = reminder(nextFireAt = NOW - 30 * MIN)
        coEvery { h.repo.getGroups() } returns listOf(g)
        coEvery { h.repo.getGroup(GROUP_ID) } returns g
        coEvery { h.repo.getAllReminders() } returns listOf(r)
        h.dao.upsert(activeEntity(id = 4L, startedAtMs = NOW - 30 * MIN, nextStageIndex = 1, nextFireAtMs = NOW + 60 * MIN))

        h.engine.setGlobalPause(null)

        assertEquals(NOW + 1_000L, h.dao.rows.getValue(4L).nextFireAtMs)
        verify { h.scheduler.scheduleStage(4L, NOW + 1_000L, StageType.ALARM) }
    }
}
