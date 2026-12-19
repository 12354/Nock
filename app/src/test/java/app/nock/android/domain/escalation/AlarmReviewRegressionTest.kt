package app.nock.android.domain.escalation

import app.nock.android.alarm.AlarmService
import app.nock.android.domain.model.DefaultChain
import app.nock.android.domain.model.Reminder
import app.nock.android.domain.model.Schedule
import app.nock.android.domain.model.StageType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.TimeZone

/**
 * Regression tests for an alarm-correctness review. Each scenario used to lose,
 * skip, re-ring or mis-type an alarm; the comment on each says how.
 */
class AlarmReviewRegressionTest {

    private val day = 24 * 60 * MIN
    private var savedZone: TimeZone? = null

    @Before fun utc() {
        savedZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After fun restore() {
        savedZone?.let { TimeZone.setDefault(it) }
        val field = AlarmService::class.java.getDeclaredField("ringingEscalationId")
        field.isAccessible = true
        field.set(null, null)
    }

    /**
     * Back the reminder row with real state, as Room would: saveReminder and
     * updateFireState write it, getReminder reads it back. Returns the accessor.
     */
    private fun EngineHarness.storedReminder(initial: Reminder): () -> Reminder? {
        var stored: Reminder? = initial
        coEvery { repo.getReminder(initial.id) } answers { stored }
        coEvery { repo.getAllReminders() } answers { listOfNotNull(stored) }
        coEvery { repo.getGroups() } answers { listOf(group()) }
        coEvery { repo.saveReminder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            stored = stored!!.copy(
                groupId = arg(1), name = arg(2), schedule = arg(3), nextFireAt = arg(4), lastCompletedAt = arg(5),
            )
            -1L
        }
        coEvery { repo.updateFireState(initial.id, any(), any()) } answers {
            stored = stored?.copy(nextFireAt = arg(1), lastCompletedAt = arg(2))
        }
        coEvery { repo.deleteReminder(any()) } answers { stored = null }
        return { stored }
    }

    // --- OnUnlock with the production chain ---------------------------------

    @Test fun onUnlock_with_production_default_chain_starts_gently() = runTest {
        // Was: every DefaultChain stage sits at or before the trigger, so the unlock
        // armed the loud ALARM one second later.
        val h = EngineHarness(now = NOW)
        coEvery { h.repo.effectiveChain(any()) } returns DefaultChain.CHAIN
        val r = reminder(schedule = Schedule.OnUnlock(NOW), nextFireAt = NOW)
        h.stubReminderAndGroup(r, group())
        coEvery { h.repo.getAllReminders() } returns listOf(r)

        h.engine.fireUnlockReminders()

        val row = h.dao.rows.values.single()
        assertEquals(StageType.VIBRATE, DefaultChain.CHAIN.stage(row.nextStageIndex).type)
        verify { h.scheduler.scheduleStage(row.id, NOW + 1_000L, StageType.VIBRATE) }
        verify(exactly = 0) { h.scheduler.scheduleStage(any(), any(), StageType.ALARM) }
    }

    // --- Timed pauses -------------------------------------------------------

    @Test fun completing_during_a_timed_pause_rings_the_next_occurrence_after_it() = runTest {
        // Was: the next occurrence got no row and no alarm (arming was skipped
        // while paused) and nothing re-armed it when the pause ran out on its own.
        val h = EngineHarness(now = NOW) // 09:00
        val until = NOW + 2 * day // paused for two days
        val r = reminder(schedule = Schedule.Daily(listOf(9 * 60 + 30)), nextFireAt = NOW + 30 * MIN)
        val stored = h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group(pausedUntilMs = until)
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW + 30 * MIN, nextStageIndex = 0, nextFireAtMs = NOW + 20 * MIN))

        h.engine.completeReminder(r.id)

        // Tomorrow's 09:30 is armed, held until the pause ends.
        val row = h.dao.rows.values.single()
        assertEquals(NOW + 30 * MIN + day, row.startedAtMs)
        assertEquals(until, row.nextFireAtMs)
        assertEquals(NOW + 30 * MIN + day, stored()!!.nextFireAt)

        // The pause runs out by itself: the held alarm fires and rings.
        h.clock.set(until)
        h.engine.onAlarmFired(row.id)
        verify { h.notifier.showAlarm(any(), any(), row.id) }
    }

    @Test fun pause_hold_arms_the_loud_catch_up_as_loud() = runTest {
        // Was: held with the cursor's type (SILENT), so the ALARM due at the pause
        // end went out as a non-loud alarm without the takeover.
        val h = EngineHarness(now = NOW - 10 * MIN) // 08:50, SILENT (-10) due
        val r = reminder(nextFireAt = NOW)
        h.stubReminderAndGroup(r, group(pausedUntilMs = NOW + 60 * MIN))
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW, nextStageIndex = 0, nextFireAtMs = NOW - 10 * MIN))

        h.engine.onAlarmFired(5L)

        verify { h.scheduler.scheduleStage(5L, NOW + 60 * MIN, StageType.ALARM) }
    }

    @Test fun pausing_a_group_holds_its_alarms_so_nothing_fires_during_the_pause() = runTest {
        // Was: pausing only wrote the group row; armed loud alarms still fired
        // during the pause and the receiver flashed the takeover for them.
        val h = EngineHarness(now = NOW)
        val r = reminder(nextFireAt = NOW + 30 * MIN)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW + 30 * MIN, nextStageIndex = 0, nextFireAtMs = NOW + 20 * MIN))
        val until = NOW + 3 * 60 * MIN

        h.engine.setGroupPause(GROUP_ID, until)

        coVerify { h.repo.setGroupPause(GROUP_ID, until) }
        assertEquals(until, h.dao.rows.getValue(5L).nextFireAtMs)
        verify { h.scheduler.scheduleStage(5L, until, StageType.ALARM) }
    }

    @Test fun unpausing_early_restores_the_original_time() = runTest {
        val h = EngineHarness(now = NOW)
        val until = NOW + 3 * 60 * MIN
        val r = reminder(nextFireAt = NOW + 30 * MIN)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group(pausedUntilMs = until)
        h.engine.startEscalationAt(r, NOW + 30 * MIN)
        val id = h.dao.rows.values.single().id
        assertEquals(until, h.dao.rows.getValue(id).nextFireAtMs)

        h.engine.setGroupPause(GROUP_ID, null)

        assertEquals(NOW + 20 * MIN, h.dao.rows.getValue(id).nextFireAtMs)
        verify { h.scheduler.scheduleStage(id, NOW + 20 * MIN, StageType.SILENT) }
    }

    // --- Editor re-saves ----------------------------------------------------

    @Test fun editor_resave_during_escalation_keeps_todays_occurrence() = runTest {
        // Was: the editor saves on back, deriving nextFire from "now" — tomorrow,
        // once today's trigger has passed — so backing out of a reminder whose
        // alarm was snoozed silently dropped today's occurrence.
        val h = EngineHarness(now = NOW + 15 * MIN) // 09:15, 09:00 alarm snoozed
        val r = reminder(schedule = Schedule.Daily(listOf(9 * 60)), nextFireAt = NOW)
        val stored = h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        val live = activeEntity(id = 5L, startedAtMs = NOW, nextStageIndex = 3, nextFireAtMs = NOW + 20 * MIN)
        h.dao.upsert(live)

        // Exactly what EditReminderViewModel.save() computes and passes.
        val nextFire = r.schedule.nextFireFrom(h.clock.now, r.lastCompletedAt)!!
        h.engine.saveReminderAndArm(r.id, r.groupId, "Renamed", r.schedule, nextFire, r.lastCompletedAt, r.createdAt)

        assertEquals(live, h.dao.rows.values.single())
        assertEquals(NOW, stored()!!.nextFireAt)
        assertEquals("Renamed", stored()!!.name)
        verify(exactly = 0) { h.scheduler.cancel(any()) }
    }

    @Test fun editor_resave_after_early_done_does_not_bring_the_completed_occurrence_back() = runTest {
        // Was: Done in the lead-up advanced to tomorrow; backing out of the editor
        // then re-derived "the next 09:10 after now" — today's, just completed.
        val trigger = NOW + 10 * MIN // 09:10 daily
        val h = EngineHarness(now = NOW) // 09:00, SILENT (-10) just fired
        val r = reminder(schedule = Schedule.Daily(listOf(9 * 60 + 10)), nextFireAt = trigger)
        val stored = h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = trigger, nextStageIndex = 1, nextFireAtMs = trigger + 5 * MIN))

        h.engine.done(5L)
        assertEquals(trigger + day, h.dao.rows.values.single().startedAtMs)

        h.clock.set(NOW + 2 * MIN)
        val s = stored()!!
        val nextFire = s.schedule.nextFireFrom(h.clock.now, s.lastCompletedAt)!!
        h.engine.saveReminderAndArm(r.id, r.groupId, r.name, r.schedule, nextFire, s.lastCompletedAt, r.createdAt)

        assertEquals(trigger + day, h.dao.rows.values.single().startedAtMs)
        assertEquals(trigger + day, stored()!!.nextFireAt)
    }

    @Test fun editor_resave_of_a_snoozed_one_shot_keeps_the_snooze() = runTest {
        val at = NOW - 5 * MIN
        val h = EngineHarness(now = NOW)
        val r = reminder(schedule = Schedule.OneShot(at), nextFireAt = at)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        val live = activeEntity(id = 5L, startedAtMs = at, nextStageIndex = 3, nextFireAtMs = NOW + 9 * MIN)
        h.dao.upsert(live)

        h.engine.saveReminderAndArm(r.id, r.groupId, r.name, r.schedule, at, null, r.createdAt)

        assertEquals(live, h.dao.rows.values.single())
    }

    @Test fun editor_save_with_a_new_time_still_moves_the_escalation() = runTest {
        val h = EngineHarness(now = NOW + 15 * MIN)
        val r = reminder(schedule = Schedule.Daily(listOf(9 * 60)), nextFireAt = NOW)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW, nextStageIndex = 3, nextFireAtMs = NOW + 20 * MIN))

        val moved = Schedule.Daily(listOf(11 * 60))
        val nextFire = moved.nextFireFrom(h.clock.now, null)!!
        h.engine.saveReminderAndArm(r.id, r.groupId, r.name, moved, nextFire, null, r.createdAt)

        verify { h.scheduler.cancel(5L) }
        assertNull(h.dao.rows[5L])
        assertEquals(NOW + 2 * 60 * MIN, h.dao.rows.values.single().startedAtMs)
    }

    @Test fun regrouping_out_of_a_paused_group_releases_the_hold() = runTest {
        val h = EngineHarness(now = NOW)
        val until = NOW + 3 * 60 * MIN
        val r = reminder(nextFireAt = NOW + 30 * MIN)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group(pausedUntilMs = until)
        coEvery { h.repo.getGroup(8L) } returns group(id = 8L)
        h.engine.startEscalationAt(r, NOW + 30 * MIN)
        val id = h.dao.rows.values.single().id
        assertEquals(until, h.dao.rows.getValue(id).nextFireAtMs)

        h.engine.saveReminderAndArm(r.id, 8L, r.name, r.schedule, NOW + 30 * MIN, null, r.createdAt)

        assertEquals(NOW + 20 * MIN, h.dao.rows.getValue(id).nextFireAtMs)
    }

    // --- Wall-clock changes ---------------------------------------------------

    @Test fun time_change_after_early_done_keeps_tomorrow() = runTest {
        // Was: TIME_SET / TIMEZONE_CHANGED re-derived the next 09:10 from now —
        // today's, which the user had just completed — and re-armed it.
        val trigger = NOW + 10 * MIN
        val h = EngineHarness(now = NOW)
        val r = reminder(schedule = Schedule.Daily(listOf(9 * 60 + 10)), nextFireAt = trigger)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = trigger, nextStageIndex = 1, nextFireAtMs = trigger + 5 * MIN))
        h.engine.done(5L)

        h.clock.set(NOW + 2 * MIN)
        h.engine.rescheduleAll(recomputeWallClock = true)

        assertEquals(trigger + day, h.dao.rows.values.single().startedAtMs)
    }

    @Test fun time_change_soon_after_a_boot_replay_keeps_the_replay() = runTest {
        // Was: the replay's synthetic start sits in the future, so a TIME_SET
        // within the first stage's lead time re-derived the reminder to tomorrow
        // and dropped the missed occurrence being replayed.
        val h = EngineHarness(now = NOW) // 09:00 boot; 08:00 daily missed while off
        val r = reminder(schedule = Schedule.Daily(listOf(8 * 60)), nextFireAt = NOW - 60 * MIN)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()

        h.engine.rescheduleAll() // BOOT_COMPLETED
        val replay = h.dao.rows.values.single()
        assertEquals(NOW + 10 * MIN, replay.startedAtMs)

        h.clock.set(NOW + 2 * MIN)
        h.engine.rescheduleAll(recomputeWallClock = true) // NTP correction -> TIME_SET

        assertEquals(replay, h.dao.rows.values.single())
    }

    @Test fun time_change_still_moves_a_chain_that_has_not_started() = runTest {
        // The recompute itself must keep working for ordinary upcoming chains.
        val h = EngineHarness(now = NOW)
        val r = reminder(schedule = Schedule.Daily(listOf(10 * 60)), nextFireAt = NOW + 2 * 60 * MIN)
        h.storedReminder(r)
        coEvery { h.repo.getGroup(GROUP_ID) } returns group()
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW + 2 * 60 * MIN, nextStageIndex = 0, nextFireAtMs = NOW + 110 * MIN))

        h.engine.rescheduleAll(recomputeWallClock = true)

        assertEquals(NOW + 60 * MIN, h.dao.rows.values.single().startedAtMs)
    }

    // --- Group editor back-out ---------------------------------------------

    @Test fun group_editor_back_out_leaves_a_snoozed_alarm_snoozed() = runTest {
        // Was: every group-editor exit re-armed every reminder from its trigger,
        // so a snoozed loud alarm rang again one second later.
        val h = EngineHarness(now = NOW + 12 * MIN) // ALARM (+10) rang at 09:10
        val r = reminder(nextFireAt = NOW)
        h.stubReminderAndGroup(r, group())
        coEvery { h.repo.getAllReminders() } returns listOf(r)
        h.dao.upsert(activeEntity(id = 5L, startedAtMs = NOW, nextStageIndex = 3, nextFireAtMs = NOW + 20 * MIN))

        h.engine.snooze(5L)
        val snoozed = h.dao.rows.values.single()
        assertEquals(NOW + 22 * MIN, snoozed.nextFireAtMs)

        h.engine.rearmGroup(GROUP_ID)

        assertEquals(snoozed, h.dao.rows.values.single())
    }

    // --- Sync import ----------------------------------------------------------

    @Test fun import_tears_down_the_escalations_it_wipes() = runTest {
        // Was: the import cleared active_escalations without cancelling anything,
        // leaving a ringing alarm no Done could stop and its Telegram stranded.
        val h = EngineHarness(now = NOW)
        coEvery { h.repo.getAllReminders() } returns emptyList()
        h.dao.upsert(
            activeEntity(id = 5L, nextStageIndex = 3, nextFireAtMs = NOW + 10 * MIN, sentTelegramMessageIdsCsv = "41,42")
        )
        val field = AlarmService::class.java.getDeclaredField("ringingEscalationId")
        field.isAccessible = true
        field.set(null, 5L)

        h.engine.replaceAllAndRearm { h.dao.rows.clear() }

        verify { h.scheduler.cancel(5L) }
        verify { h.notifier.cancel(5L) }
        verify { h.notifier.stopAlarm() }
        coVerify { h.telegram.deleteMessage(41L) }
        coVerify { h.telegram.deleteMessage(42L) }
    }
}
