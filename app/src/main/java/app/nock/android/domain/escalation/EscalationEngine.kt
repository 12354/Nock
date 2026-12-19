package app.nock.android.domain.escalation

import app.nock.android.alarm.AlarmScheduler
import app.nock.android.alarm.AlarmService
import app.nock.android.bluetooth.BluetoothPauseGate
import app.nock.android.data.NockRepository
import app.nock.android.data.SettingsRepository
import app.nock.android.data.dao.ActiveEscalationDao
import app.nock.android.data.dao.CalendarTripDao
import app.nock.android.data.dao.PendingTelegramDeletionDao
import app.nock.android.data.entity.ActiveEscalationEntity
import app.nock.android.data.entity.PendingTelegramDeletionEntity
import app.nock.android.data.json.ChainJson
import app.nock.android.domain.model.EscalationChain
import app.nock.android.domain.model.Group
import app.nock.android.domain.model.Reminder
import app.nock.android.domain.model.Schedule
import app.nock.android.domain.model.StageConfig
import app.nock.android.domain.model.StageType
import app.nock.android.domain.model.VibrationPattern
import app.nock.android.domain.time.TimeSource
import app.nock.android.domain.trip.TripChain
import app.nock.android.history.AlarmHistoryLogger
import app.nock.android.notif.NotificationPresenter
import app.nock.android.telegram.TelegramSender
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

@Singleton
class EscalationEngine @Inject constructor(
    private val repo: NockRepository,
    private val activeDao: ActiveEscalationDao,
    private val settings: SettingsRepository,
    private val scheduler: AlarmScheduler,
    private val notifier: NotificationPresenter,
    private val telegram: TelegramSender,
    private val time: TimeSource,
    private val history: AlarmHistoryLogger,
    private val pendingDeletionDao: PendingTelegramDeletionDao,
    private val calendarTripDao: CalendarTripDao,
    private val bluetoothPause: BluetoothPauseGate,
) {
    // All escalation-state mutations are serialized through this mutex. The
    // engine is driven by independent BroadcastReceivers (alarm delivery, Done/
    // Snooze actions, unlock, boot/time-change) whose coroutines run on a shared
    // multi-threaded Dispatchers.Default scope, so without this they interleave.
    // The race that motivated it: a loud stage re-arms itself every repeat
    // interval at the TAIL of onAlarmFired (update row + scheduleStage). If Done
    // ran concurrently — cancelling the alarm and deleting the row in the window
    // between onAlarmFired's getById guard and that tail — the tail would arm a
    // fresh loud setAlarmClock alarm for a row that no longer exists. That orphan
    // fires one interval later and EscalationReceiver eagerly launches the
    // full-screen takeover for it, ringing an already-completed reminder. Holding
    // this across each operation restores the row↔alarm bijection under
    // concurrency: onAlarmFired either runs fully before Done (Done then tears the
    // re-armed repeat down) or fully after it (finds the row gone, self-heals,
    // schedules nothing).
    //
    // The best-effort Telegram deletion flush (a network call that can block for
    // tens of seconds) is deliberately kept OUTSIDE the lock so a slow flush can
    // never delay a Done/Snooze. The deletion ids are enqueued durably under the
    // lock; draining that queue afterwards is order-independent.
    private val mutex = Mutex()

    suspend fun scheduleNextFireForReminder(reminderId: Long): Long? {
        val next = mutex.withLock {
            val reminder = repo.getReminder(reminderId) ?: return@withLock null
            val n = reminder.schedule.nextFireFrom(time.nowMs(), reminder.lastCompletedAt)
            repo.updateFireState(reminderId, n, reminder.lastCompletedAt)
            cancelActiveLocked(reminderId)
            if (n != null) {
                startEscalationAtLocked(reminder.copy(nextFireAt = n), n)
            }
            n
        }
        flushPendingTelegramDeletions()
        return next
    }

    /**
     * The escalation chain to arm [reminder] with. Calendar-imported trips carry a
     * per-reminder loud-alarm buffer (edited in the reminder editor), so their chain
     * is built from that buffer rather than the shared Trips-group default — this is
     * what makes the buffer truly per-reminder. The chain is snapshotted at arm time
     * (chainSnapshotJson), so each trip keeps the lead time it was armed with.
     * Every non-trip reminder uses its group's effective chain unchanged.
     */
    private suspend fun effectiveChainFor(reminder: Reminder, group: Group): EscalationChain {
        val base = repo.effectiveChain(group)
        // A regular reminder skips the group's escalation entirely: its "chain" is a
        // single VIBRATE stage fired at the scheduled time (offset 0), after which
        // onAlarmFired plays the custom pattern once and auto-completes. This wins
        // over the trip special-case below — a regular reminder never escalates,
        // whatever group it lives in. The repeat interval is carried but unused (the
        // stage never repeats), so keep the group's for a valid chain.
        if (reminder.simpleVibration) {
            return EscalationChain(
                stages = listOf(StageConfig(StageType.VIBRATE, 0L)),
                repeatIntervalMs = base.repeatIntervalMs,
            )
        }
        if (group.seedKey == TRIPS_SEED_KEY) {
            calendarTripDao.getByReminderId(reminder.id)?.let { trip ->
                return TripChain.build(trip.bufferMs, base.repeatIntervalMs)
            }
        }
        return base
    }

    suspend fun startEscalationAt(reminder: Reminder, scheduledAtMs: Long) {
        mutex.withLock { startEscalationAtLocked(reminder, scheduledAtMs) }
        flushPendingTelegramDeletions()
    }

    private suspend fun startEscalationAtLocked(reminder: Reminder, scheduledAtMs: Long) {
        // Re-arming for this reminder (e.g. it was moved to a new time) must
        // first tear down any escalation already armed for it. upsert() below
        // REPLACEs the row on the unique reminderId index, but AlarmManager keys
        // its alarms by escalation id — a surviving prior alarm would keep firing
        // for the OLD time even though its backing row was replaced. Cancel and
        // delete the old escalation explicitly so the move actually moves every
        // already-scheduled alarm. (Callers that pre-cancel see a harmless no-op.)
        //
        // The teardown must undo EVERY side effect the abandoned chain already
        // produced for the old occurrence, exactly as snooze()/cancelActive()/
        // done() do — otherwise a move leaves stale state validating for a time
        // the reminder no longer fires at:
        //   - any status-bar notification a fired SILENT/VIBRATE/NOTIFICATION/
        //     TELEGRAM stage already posted (keyed by the old escalation id) would
        //     linger for an occurrence pushed to another day, and
        //   - any Telegram messages the chain sent would be stranded in the chat.
        // cancelActiveLocked does all of this (cancel the alarm, dismiss the
        // posted notification, stop a live ring, queue the sent Telegram ids for
        // deletion, drop the row); the caller flushes the deletion queue after
        // releasing the lock so the new occurrence starts clean.
        cancelActiveLocked(reminder.id)
        val group = repo.getGroup(reminder.groupId) ?: return
        val chain = effectiveChainFor(reminder, group)
        val now = time.nowMs()

        if (reminder.schedule is Schedule.OnUnlock) {
            // OnUnlock reminders use the unlock event itself as the moment the
            // escalation BEGINS, not as a deadline to warn before. Treating it as
            // a deadline would put every pre-trigger stage (and, with the default
            // chain, the loud at-trigger ALARM) in the past, collapsing the chain
            // to the loud alarm a second after unlock. So anchor the timeline the
            // way an overdue boot replay does: the chain's first stage fires at
            // the unlock and the rest follow at their usual spacing (with the
            // default chain: VIBRATE now, TELEGRAM +5, ALARM_VIBRATE +8, ALARM
            // +10 min). startedAtMs is synthetic here; the drift check leaves it
            // alone because an OnUnlock trigger is never in the future.
            val startedAt = scheduledAtMs - chain.stage(0).offsetMs
            armNewLocked(reminder.id, group, chain, startedAt, 0, max(scheduledAtMs, now + 1_000L), now)
            return
        }

        val (firstIdx, firstFire) = firstStageFrom(chain, scheduledAtMs, now)
        armNewLocked(reminder.id, group, chain, scheduledAtMs, firstIdx, firstFire, now)
    }

    /**
     * Where a chain whose timeline is anchored at [startedAtMs] starts when it is
     * (re-)planned at [now]: the index of the first stage to fire, and when.
     */
    private fun firstStageFrom(chain: EscalationChain, startedAtMs: Long, now: Long): Pair<Int, Long> {
        val idx = if (startedAtMs > now) {
            // The trigger is still in the future. Pre-trigger stages with a
            // negative offset may nonetheless already be in the past when the
            // reminder is due sooner than a stage's lead time (e.g. SILENT @
            // -10min on a reminder only 2min away, or any stage when a reminder
            // is moved far into the future and back). Start at the first stage
            // that hasn't passed so none of them — and no Telegram — fire the
            // instant the reminder is saved.
            chain.firstPendingStage(startedAtMs, now)
        } else {
            // The trigger time is already here or overdue (late OS delivery,
            // boot replay, etc.): jump straight to the latest stage that is
            // already due so we show the right one instead of a stale-but-queued
            // earlier stage.
            chain.stageDueAt(startedAtMs, now)
        }
        return idx to max(startedAtMs + chain.stage(idx).offsetMs, now + 1_000L)
    }

    /**
     * Persist and arm a fresh escalation row for [reminderId].
     *
     * A running pause (the group's own or "pause all") HOLDS the occurrence rather
     * than skipping it: the row is written and armed exactly as usual — so nothing
     * is lost and nothing has to remember to arm it later — but not to fire before
     * the pause ends. When it fires then, onAlarmFiredLocked rings whatever stage
     * the timeline has reached by that point; lifting the pause early releases it
     * (see [setGroupPause] / [setGlobalPause]). Without this, a reminder saved,
     * moved or completed during a timed pause had no row at all and simply never
     * rang again once the pause ran out on its own.
     */
    private suspend fun armNewLocked(
        reminderId: Long,
        group: Group,
        chain: EscalationChain,
        startedAtMs: Long,
        stageIndex: Int,
        fireAtMs: Long,
        now: Long,
    ): Long {
        val at = heldForPause(group, fireAtMs, now)
        val ent = ActiveEscalationEntity(
            id = 0,
            reminderId = reminderId,
            startedAtMs = startedAtMs,
            nextStageIndex = stageIndex,
            nextFireAtMs = at,
            chainSnapshotJson = ChainJson.encode(chain),
            repeatIntervalMs = chain.repeatIntervalMs
        )
        val id = activeDao.upsert(ent)
        scheduler.scheduleStage(id, at, dueTypeAt(chain, startedAtMs, stageIndex, at))
        return id
    }

    suspend fun startEscalationFromBoot(reminder: Reminder) {
        mutex.withLock { startEscalationFromBootLocked(reminder) }
    }

    private suspend fun startEscalationFromBootLocked(reminder: Reminder) {
        // A replay is a fresh escalation anchored at the replay moment: first
        // stage now, the rest at their usual spacing. (cancelActiveLocked first so
        // a row armed meanwhile can't be orphaned by the upsert's REPLACE.)
        cancelActiveLocked(reminder.id)
        val group = repo.getGroup(reminder.groupId) ?: return
        val chain = effectiveChainFor(reminder, group)
        val now = time.nowMs()
        val syntheticStart = now - chain.stage(0).offsetMs
        armNewLocked(reminder.id, group, chain, syntheticStart, 0, now + 1_000L, now)
        history.replayedOverdue(reminder.name, reminder.nextFireAt, now)
    }

    suspend fun onAlarmFired(escalationId: Long) {
        // Handle the stage and arm the next one under the lock, then perform any
        // Telegram send OUTSIDE it. The send is a network call that can block for
        // tens of seconds on a bad connection; holding the lock across it would
        // delay a concurrent Done/Snooze of a ringing alarm, and draining the
        // (also network-bound) deletion queue first would delay the ring itself.
        // So the lock does only fast, local work; everything network-bound runs
        // after it.
        val pendingSend = mutex.withLock { onAlarmFiredLocked(escalationId) }
        if (pendingSend != null) {
            val messageId = telegram.send(pendingSend.reminder, silent = pendingSend.silent).messageId
            if (messageId != null) recordSentTelegramMessage(escalationId, messageId)
        }
        // Retry any pending Telegram deletions (transient failures, a previous
        // Done/Snooze whose process died mid-call) and drain anything this fire's
        // orphan/drift teardown enqueued.
        flushPendingTelegramDeletions()
    }

    /** What [onAlarmFiredLocked] decided still needs sending to Telegram, performed
     *  by the caller after releasing the lock. */
    private data class PendingTelegramSend(val reminder: Reminder, val silent: Boolean)

    /**
     * Append a just-sent message id to the escalation's sent-ids list so a later
     * Done/Snooze/Cancel can delete it. If the escalation was torn down (Done/
     * Snooze/Cancel) while we were sending — so the row is gone and its teardown
     * already queued the ids it could see, but not this one — queue this id for
     * deletion directly so the message still gets cleaned up rather than stranded.
     */
    private suspend fun recordSentTelegramMessage(escalationId: Long, messageId: Long) {
        mutex.withLock {
            val row = activeDao.getById(escalationId)
            if (row != null) {
                activeDao.update(
                    row.copy(sentTelegramMessageIdsCsv = appendMessageId(row.sentTelegramMessageIdsCsv, messageId))
                )
            } else {
                pendingDeletionDao.insert(PendingTelegramDeletionEntity(messageId))
            }
        }
    }

    private suspend fun onAlarmFiredLocked(escalationId: Long): PendingTelegramSend? {
        val esc = activeDao.getById(escalationId) ?: run {
            // No backing row, yet the OS still delivered this alarm. That means it
            // was orphaned in AlarmManager — e.g. a group deleted before the
            // cancel-on-delete fix cascade-removed the escalation row but not the
            // alarm it had scheduled. We can't enumerate those stale OS alarms to
            // cancel them up front, but the OS hands each one back to us here at
            // least once, so self-heal on delivery: tear down any notification or
            // ringing alarm that may have been left stuck for this id. We do NOT
            // reschedule, so the orphan lapses for good after this fire.
            notifier.cancel(escalationId)
            if (AlarmService.ringingEscalationId == escalationId) {
                notifier.stopAlarm()
            }
            return null
        }
        val reminder = repo.getReminder(esc.reminderId) ?: run {
            // The reminder this chain belonged to is gone (deleted out-of-band —
            // e.g. a sync removing it — leaving an orphan escalation). Drop the
            // orphan row, but first clean up the Telegram messages it already
            // sent, exactly as every other teardown path does; otherwise those
            // messages are stranded in the chat forever. Queue durably, delete
            // the row, then the caller flushes the best-effort network deletes.
            enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)
            activeDao.delete(esc)
            return null
        }
        // The reminder's group is gone (data corruption — FK cascade should have
        // removed the reminder too). Tear the orphan down the same way as a missing
        // reminder, rather than returning and leaving a row whose consumed alarm
        // re-fires on every boot replay.
        val group = repo.getGroup(reminder.groupId) ?: run {
            enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)
            activeDao.delete(esc)
            return null
        }
        // Part of a collected alarm (see resumeAfterBluetoothPause): the lead rings
        // for it, so a stray alarm of its own (e.g. a boot replay) must not. If the
        // lead is somehow gone without handing over, fall back to firing alone.
        bluetoothPause.leadOf(esc.id)?.let { leadId ->
            if (activeDao.getById(leadId) != null) return null
            bluetoothPause.uncollect(esc.id)
        }

        val chain = chainOf(esc)

        val now = time.nowMs()

        // The group (or everything, via the global pause) is paused. Don't ring;
        // hold the next fire until the pause ends and re-evaluate then (if the
        // pause has been extended again, this repeats; if it has been lifted, the
        // stage due at that point rings). Pausing therefore suppresses the alarm
        // without losing it. nextStageIndex is left untouched so the same stage is
        // reconsidered when the pause lifts; lifting it early releases the hold
        // (see setGroupPause / setGlobalPause). Armed with the type of the stage
        // that will be due THEN — a long pause turns a gentle pending stage into a
        // loud catch-up, which must get a setAlarmClock alarm and the takeover.
        val pausedUntil = pausedUntil(group, now)
        if (pausedUntil != null) {
            val resumeAt = max(pausedUntil, now + 1_000L)
            activeDao.update(esc.copy(nextFireAtMs = resumeAt))
            scheduler.scheduleStage(esc.id, resumeAt, dueTypeAt(chain, esc.startedAtMs, esc.nextStageIndex, resumeAt))
            return null
        }

        // The reminder may have been moved after this chain was armed. The active
        // row records the occurrence it fires for in startedAtMs; the reminder's
        // authoritative trigger is nextFireAt, which is rewritten whenever the
        // reminder is edited/moved. If the reminder now points at a *different*
        // still-upcoming occurrence, this queued alarm is for the wrong time AND
        // date — re-arm from the reminder's current trigger instead of firing the
        // stale stage (which would ring on the old schedule and re-send Telegram).
        //
        // This holds even when the old chain had ALREADY started escalating and the
        // user had snoozed it: moving the alarm must fix the live escalation too, or
        // the snoozed chain keeps re-ringing on the old schedule (every repeat
        // interval) for an occurrence the user has since pushed to another day. So
        // the drift is detected purely from the trigger moving to a different
        // upcoming occurrence — not from whether startedAtMs is still in the future.
        //
        // The two legitimate non-moved shapes are left alone by the conditions:
        //   - a normal in-progress chain (whether still pre-trigger or already
        //     firing) has startedAtMs == nextFireAt, so the drift magnitude is ~0;
        //   - an overdue boot replay's synthetic startedAt deliberately sits in the
        //     future while nextFireAt stays in the PAST, so `trigger > now` is false.
        val trigger = reminder.nextFireAt
        if (trigger != null && trigger > now &&
            kotlin.math.abs(trigger - esc.startedAtMs) > SANITY_TOLERANCE_MS
        ) {
            // startEscalationAtLocked tears this stale escalation down first —
            // cancelling its alarm and queuing any Telegram it already sent for
            // deletion — then arms the chain for the reminder's current trigger.
            startEscalationAtLocked(reminder, trigger)
            return null
        }

        // Last-second sanity check before we escalate. The escalation row records
        // nextFireAtMs — the chain-derived instant the next stage is actually due
        // — and an exact alarm should only ever deliver at or after it. If `now`
        // is meaningfully earlier, the wall clock and the chain disagree: the
        // clock moved backwards (NTP / timezone / manual change), a stale
        // PendingIntent re-fired, or the reminder was pushed further out. Firing
        // here would run the stage (and send a Telegram) ahead of schedule, so
        // instead re-arm the alarm for the real time and bail — correcting the
        // state rather than mis-firing it.
        if (now < esc.nextFireAtMs - SANITY_TOLERANCE_MS) {
            scheduler.scheduleStage(
                esc.id, esc.nextFireAtMs, dueTypeAt(chain, esc.startedAtMs, esc.nextStageIndex, esc.nextFireAtMs)
            )
            return null
        }

        // The stage to fire is the latest one due at `now`, never behind the
        // stored cursor. This catches up correctly when the OS delivers an
        // alarm late (Doze, system busy, boot replay, etc.) — instead of
        // showing whatever earlier stage was queued, we jump to the stage
        // the user should currently be seeing based on elapsed time.
        val storedIdx = esc.nextStageIndex.coerceIn(0, chain.lastIndex)
        val dueIdx = chain.stageDueAt(esc.startedAtMs, now)
        val idx = max(storedIdx, dueIdx).coerceAtMost(chain.lastIndex)
        val stage = chain.stage(idx)

        // A Bluetooth device the user picked (e.g. the car) is connected: hold the
        // alarm instead of distracting the driver. Nothing is shown or sent and the
        // cursor stays put; the escalation is re-armed for a periodic recheck and
        // remembered so the disconnect can bring it forward (resumeAfterBluetoothPause).
        // When it does fire, the stage-due-at-now catch-up above picks the stage
        // the timeline has reached by then — like a snooze, the pause buys silence
        // but never delays the escalation. Re-armed with the due stage's own type so
        // a held loud stage still rings as a setAlarmClock alarm afterwards.
        if (bluetoothPause.isActive()) {
            val recheckAt = now + BLUETOOTH_RECHECK_MS
            activeDao.update(esc.copy(nextFireAtMs = recheckAt))
            scheduler.scheduleStage(esc.id, recheckAt, dueTypeAt(chain, esc.startedAtMs, esc.nextStageIndex, recheckAt))
            bluetoothPause.markDeferred(esc.id, recheckAt)
            return null
        }

        // Regular reminder: a single gentle vibration nudge, no escalation. Play the
        // configured pattern once, post a dismissable heads-up, then auto-complete —
        // no Done, no repeat, no next stage. Recurring schedules roll forward exactly
        // as they do on Done; one-time ones retire. Its chain is a single stage, so
        // it can never reach the loud stages or the last-stage repeat above.
        // A collected alarm presents every reminder riding along with it under one
        // title — on the notification, the takeover and the Telegram message.
        val shown = collectedTitleLocked(esc.id)?.let { reminder.copy(name = it) } ?: reminder

        if (reminder.simpleVibration) {
            val pattern = reminder.vibrationPattern ?: VibrationPattern.DEFAULT
            notifier.showRegular(shown, group, escalationId, pattern)
            history.fired(reminder.name, stage.type, esc.startedAtMs, esc.nextFireAtMs, now)
            // Only single-vibration reminders lead a collection with no escalating
            // member (CollectedAlarm.pickLead), so they all auto-complete together.
            val followers = bluetoothPause.followersOf(esc.id)
            bluetoothPause.uncollect(esc.id)
            activeDao.delete(esc)
            advanceAfterCompletionLocked(reminder, now)
            followers.forEach { doneLocked(it) }
            return null
        }
        // Single-vibration reminders riding along need no acknowledgement: they
        // were named in this collected alarm's title, which is their nudge, so
        // they auto-complete now exactly as they would have firing alone.
        bluetoothPause.followersOf(esc.id).forEach { followerId ->
            val follower = activeDao.getById(followerId) ?: return@forEach
            if (repo.getReminder(follower.reminderId)?.simpleVibration == true) doneLocked(followerId)
        }

        // Local, fast notification work happens under the lock; the (slow,
        // killable) Telegram send is deferred to the caller via the returned
        // PendingTelegramSend so it runs outside the lock.
        var pendingSend: PendingTelegramSend? = null
        when (stage.type) {
            StageType.SILENT -> {
                notifier.showSilent(shown, group, escalationId)
                if (group.telegramSilentMirror) pendingSend = PendingTelegramSend(shown, silent = true)
            }
            StageType.VIBRATE -> {
                notifier.showVibrate(shown, group, escalationId)
                if (group.telegramSilentMirror) pendingSend = PendingTelegramSend(shown, silent = true)
            }
            StageType.TELEGRAM -> {
                notifier.showTelegram(shown, group, escalationId)
                pendingSend = PendingTelegramSend(shown, silent = false)
            }
            StageType.NOTIFICATION -> notifier.showPreAlarm(shown, group, escalationId)
            StageType.ALARM_VIBRATE -> notifier.showAlarmVibrate(shown, group, escalationId)
            StageType.ALARM -> notifier.showAlarm(shown, group, escalationId)
        }
        history.fired(reminder.name, stage.type, esc.startedAtMs, esc.nextFireAtMs, now)

        // Arm the next stage (or the repeat) and persist it BEFORE the caller does
        // any Telegram send. The send runs outside the lock and can block or be
        // killed; doing the durable chain progression first means a hung/killed
        // send can never strand the escalation at a fired stage that never
        // advances. The just-sent message id is appended later by
        // recordSentTelegramMessage, so the existing csv is preserved here.
        val isLast = idx == chain.lastIndex
        if (isLast) {
            val nextAt = now + chain.repeatIntervalMs
            activeDao.update(esc.copy(nextStageIndex = idx, nextFireAtMs = nextAt))
            scheduler.scheduleStage(esc.id, nextAt, stage.type)
        } else {
            val nextIdx = idx + 1
            val nextStage = chain.stage(nextIdx)
            val nextAt = max(esc.startedAtMs + nextStage.offsetMs, now + 1_000L)
            activeDao.update(esc.copy(nextStageIndex = nextIdx, nextFireAtMs = nextAt))
            scheduler.scheduleStage(esc.id, nextAt, dueTypeAt(chain, esc.startedAtMs, nextIdx, nextAt))
        }
        return pendingSend
    }

    suspend fun done(escalationId: Long) {
        mutex.withLock { doneLocked(escalationId) }
        flushPendingTelegramDeletions()
    }

    private suspend fun doneLocked(escalationId: Long) {
        val esc = activeDao.getById(escalationId) ?: return clearOrphanLocked(escalationId)
        // Done completes only THIS reminder, even inside a collected alarm — they
        // are usually separate to-dos. If it led one, the next reminder in it takes
        // over (and fires now); if it rode along, it just leaves.
        handOverCollectionLocked(esc.id)
        scheduler.cancel(esc.id)
        notifier.cancel(esc.id)
        // Only silence the ringing alarm if it's THIS escalation's. Done'ing a
        // different reminder (e.g. from its pre-alarm notification) must not stop
        // an unrelated alarm that's currently ringing.
        if (AlarmService.ringingEscalationId == esc.id) notifier.stopAlarm()

        // Durably queue the sent-message ids for deletion BEFORE we drop the row
        // that holds them, so the ids can't be lost if the delete network call
        // fails or the process dies. The queue is drained by the public wrapper
        // (outside the lock) and retried on every later alarm tick / boot until
        // Telegram confirms each deletion.
        enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)

        // Commit all durable state — drop the active row and arm the next
        // occurrence — while still holding the lock, BEFORE the public wrapper's
        // best-effort Telegram flush. This action is delivered to a
        // BroadcastReceiver whose process is only kept alive by the alarm
        // foreground service we just stopped (plus a short goAsync window).
        // flushPendingTelegramDeletions is a network call that can block for tens
        // of seconds on a bad connection (15s connect + 20s read, per message); if
        // it ran first and the process was killed mid-call we would have already
        // cancelled the alarm but never removed the row or re-armed the chain,
        // leaving the reminder stuck at a past fire time that never rings again.
        // Keeping the network work strictly after the durable state (and outside
        // the lock) means it can't corrupt the escalation state — and the durable
        // queue above means a killed flush merely defers the deletion.
        val reminder = repo.getReminder(esc.reminderId)
        activeDao.delete(esc)
        if (reminder != null) {
            history.done(reminder.name)
            advanceAfterCompletionLocked(reminder, time.nowMs())
        }
    }

    /**
     * Advance a just-completed reminder to its next occurrence, under the engine
     * lock. One-time schedules have no future occurrence once done, so the row is
     * dropped instead of left as a "spent" reminder (see [Schedule.isOneTime]); a
     * recurring one is rolled forward and re-armed.
     *
     * The search is anchored at the occurrence's own scheduled time, never just
     * [now]: when completion lands during the pre-trigger window — e.g. a SILENT
     * stage fires 10 min before the due time and the user acknowledges at 07:39 for
     * a 07:40 reminder — nextFireFrom(now) would return the SAME occurrence and
     * re-arm the chain being dismissed (whose pre-trigger stage is already in the
     * past, so it jumps straight to the loud stage). Anchoring at the scheduled time
     * always moves to the next occurrence.
     *
     * Shared by Done, the Today-screen complete, and the regular-reminder
     * auto-complete so all three retire/advance identically.
     */
    private suspend fun advanceAfterCompletionLocked(reminder: Reminder, now: Long) {
        if (reminder.schedule.isOneTime) {
            repo.deleteReminder(reminder)
            return
        }
        val searchFrom = max(now, reminder.nextFireAt ?: now)
        val next = reminder.schedule.nextFireFrom(searchFrom, now)
        repo.updateFireState(reminder.id, next, now)
        if (next != null) {
            startEscalationAtLocked(reminder.copy(lastCompletedAt = now, nextFireAt = next), next)
        }
    }

    suspend fun snooze(escalationId: Long) {
        mutex.withLock { snoozeLocked(escalationId) }
        flushPendingTelegramDeletions()
    }

    /**
     * Done/Snooze arrived for an escalation whose row no longer exists (torn down
     * by a sync import, a concurrent edit, …) while its alarm may still be ringing
     * or its notification still posted. There is nothing left to complete or
     * snooze, but the user pressed the button to make it stop: make sure it does,
     * rather than leaving a ring nothing can silence.
     */
    private fun clearOrphanLocked(escalationId: Long) {
        scheduler.cancel(escalationId)
        notifier.cancel(escalationId)
        if (AlarmService.ringingEscalationId == escalationId) notifier.stopAlarm()
    }

    private suspend fun snoozeLocked(escalationId: Long) {
        val esc = activeDao.getById(escalationId) ?: return clearOrphanLocked(escalationId)
        val chain = chainOf(esc)
        notifier.cancelStageVisuals(esc.id)
        // Only silence the ringing alarm if it's THIS escalation's (a snooze tapped
        // on a different reminder's pre-alarm notification must not stop an
        // unrelated ringing alarm).
        if (AlarmService.ringingEscalationId == esc.id) notifier.stopAlarm()

        // Durably queue the sent-message ids BEFORE the row's csv is cleared
        // below, so a failed/interrupted delete can't lose them — the queue is
        // drained by the public wrapper (outside the lock) and retried on every
        // later alarm tick / boot.
        enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)

        // Snooze buys one repeat interval of silence, then RESUMES the chain on its
        // unchanged timeline — it never delays the escalation. Delaying it (pushing
        // every later stage out by the snooze) would let the user keep snoozing the
        // gentle stages and bury the loud alarm forever; this app exists to prevent
        // exactly that. So we only mute: the next fire is pushed to one interval from
        // now, but startedAtMs (the timeline) is untouched, so the loud alarm still
        // arrives on its original schedule and repeated snoozes can't keep deferring
        // the escalation.
        //
        // What fires when the silence ends is the latest stage that came due during
        // the muted window — "continue with the last escalation that would have
        // happened in the snooze time" — computed off the original timeline. The
        // intermediate stages it skipped over stay skipped (they were the silence).
        // This can never go below the stage already showing: stageDueAt at the (later)
        // resume time is >= stageDueAt now, which is the stage currently displayed.
        val now = time.nowMs()
        val snoozeUntil = now + chain.repeatIntervalMs
        val resumeStage = chain.stageDueAt(esc.startedAtMs, snoozeUntil).coerceIn(0, chain.lastIndex)
        // Persist the snoozed state while holding the lock (before the best-effort
        // Telegram flush) so it survives the process being killed mid-flush, as done().
        // The resume stage's own type is what we arm with, so the loud stage still gets
        // a setAlarmClock-backed alarm rather than a deferrable one.
        // A pause running right now (a stage posted before it began can still be
        // snoozed) holds the resume until it ends, like every other arm.
        val reminder = repo.getReminder(esc.reminderId)
        val group = reminder?.let { repo.getGroup(it.groupId) }
        val resumeAt = group?.let { heldForPause(it, snoozeUntil, now) } ?: snoozeUntil
        val updated = esc.copy(
            nextStageIndex = resumeStage,
            nextFireAtMs = resumeAt,
            sentTelegramMessageIdsCsv = ""
        )
        activeDao.update(updated)
        scheduler.scheduleStage(updated.id, resumeAt, dueTypeAt(chain, esc.startedAtMs, resumeStage, resumeAt))
        reminder?.let { history.snoozed(it.name, resumeAt) }
    }

    // Deleting a group cascade-deletes its reminders and their active_escalations
    // rows (FK ON DELETE CASCADE), but a row deletion does NOT cancel the alarm
    // AlarmManager already holds for it — that alarm keeps its status-bar icon and
    // still fires (or, if a reminder was mid-escalation, keeps ringing through the
    // foreground service) for a reminder that now exists in no list. Tear every
    // in-flight escalation down explicitly before the group is removed, exactly as
    // the single-reminder delete paths do. Must run BEFORE repo.deleteGroup: once
    // the cascade fires, the reminders are gone and these rows can't be found.
    suspend fun cancelActiveForGroup(groupId: Long) {
        mutex.withLock {
            repo.getAllReminders()
                .filter { it.groupId == groupId }
                .forEach { cancelActiveLocked(it.id) }
        }
        flushPendingTelegramDeletions()
    }

    /**
     * A selected Bluetooth device just connected. Silence anything ringing right
     * now; its row keeps its next fire (the repeat or the next stage), which
     * onAlarmFiredLocked then holds for as long as the device stays connected.
     * Its posted notification is left in the shade — silent, and still offering
     * Done.
     */
    suspend fun onBluetoothPauseStarted() {
        mutex.withLock {
            if (!bluetoothPause.isActive()) return@withLock
            val ringingId = AlarmService.ringingEscalationId ?: return@withLock
            if (activeDao.getById(ringingId) == null) return@withLock
            notifier.stopAlarm()
        }
    }

    /**
     * The Bluetooth pause may have ended (a selected device disconnected,
     * Bluetooth was turned off, or the selection changed). If no selected device
     * is still connected, bring every held escalation forward so it fires now;
     * onAlarmFired then rings the stage due by now. An escalation whose row has
     * changed since it was held (Done, snoozed, re-armed by an edit) is left on
     * its own schedule — the stored recheck time no longer matching tells us so.
     */
    suspend fun resumeAfterBluetoothPause() {
        mutex.withLock {
            if (bluetoothPause.isActive()) return@withLock
            val now = time.nowMs()
            val released = bluetoothPause.takeDeferred().mapNotNull { (escalationId, recheckAt) ->
                val esc = activeDao.getById(escalationId) ?: return@mapNotNull null
                if (esc.nextFireAtMs != recheckAt) return@mapNotNull null
                val reminder = repo.getReminder(esc.reminderId) ?: return@mapNotNull null
                val chain = chainOf(esc)
                // A held stage was already due, so this is "now"; never earlier
                // than the cursor's own due time, which would ring it early.
                val storedIdx = esc.nextStageIndex.coerceIn(0, chain.lastIndex)
                val fireAt = max(now + 1_000L, esc.startedAtMs + chain.stage(storedIdx).offsetMs)
                // Its group is (now) paused as well: that pause keeps holding it,
                // on its own rather than in the collected alarm, which must not
                // wait for it.
                val group = repo.getGroup(reminder.groupId)
                val heldAt = group?.let { heldForPause(it, fireAt, now) } ?: fireAt
                if (heldAt != fireAt) {
                    activeDao.update(esc.copy(nextFireAtMs = heldAt))
                    scheduler.scheduleStage(esc.id, heldAt, dueTypeAt(chain, esc.startedAtMs, storedIdx, heldAt))
                    return@mapNotNull null
                }
                val dueType = chain.stage(
                    max(storedIdx, chain.stageDueAt(esc.startedAtMs, fireAt)).coerceAtMost(chain.lastIndex)
                ).type
                Released(esc, fireAt, CollectedAlarm.Candidate(
                    escalationId = esc.id,
                    name = reminder.name,
                    dueStage = dueType,
                    startedAtMs = esc.startedAtMs,
                    simpleVibration = reminder.simpleVibration,
                ))
            }
            if (released.isEmpty()) return@withLock

            // Everything held during the drive comes due at once. Rather than a
            // burst of alarms one after another, release ONE collected alarm: the
            // lead rings (as loud as the most urgent reminder) under a title naming
            // them all, and the others ride along silently until its Done.
            val lead = released.first {
                it.candidate == CollectedAlarm.pickLead(released.map { r -> r.candidate })
            }
            released.filter { it !== lead }.forEach { follower ->
                scheduler.cancel(follower.esc.id)
                notifier.cancel(follower.esc.id)
            }
            if (released.size > 1) {
                bluetoothPause.collect(lead.esc.id, released.filter { it !== lead }.map { it.esc.id })
            }
            activeDao.update(lead.esc.copy(nextFireAtMs = lead.fireAt))
            scheduler.scheduleStage(lead.esc.id, lead.fireAt, lead.candidate.dueStage)
        }
    }

    private data class Released(
        val esc: ActiveEscalationEntity,
        val fireAt: Long,
        val candidate: CollectedAlarm.Candidate,
    )

    /**
     * The collected alarm's title for [escalationId] when it leads one (its own
     * name plus every reminder riding along), else null.
     */
    private suspend fun collectedTitleLocked(escalationId: Long): String? {
        val followers = bluetoothPause.followersOf(escalationId)
        if (followers.isEmpty()) return null
        val lead = activeDao.getById(escalationId) ?: return null
        val leadName = repo.getReminder(lead.reminderId)?.name ?: return null
        val names = followers.sorted().mapNotNull { id ->
            activeDao.getById(id)?.let { repo.getReminder(it.reminderId)?.name }
        }
        return CollectedAlarm.title(leadName, names).takeIf { names.isNotEmpty() }
    }

    /**
     * [escalationId] is being torn down other than by Done (moved, edited,
     * deleted). If it leads a collected alarm, the reminders riding along must not
     * be stranded: the first surviving one takes over as lead and fires now, the
     * rest stay collected under it. If it is a follower, it simply leaves.
     */
    private suspend fun handOverCollectionLocked(escalationId: Long): Long? {
        val followers = bluetoothPause.followersOf(escalationId)
        bluetoothPause.uncollect(escalationId)
        val alive = followers.sorted().mapNotNull { activeDao.getById(it) }
        val newLead = alive.firstOrNull() ?: return null
        if (alive.size > 1) bluetoothPause.collect(newLead.id, alive.drop(1).map { it.id })
        val chain = chainOf(newLead)
        val now = time.nowMs()
        val group = repo.getReminder(newLead.reminderId)?.let { repo.getGroup(it.groupId) }
        val fireAt = group?.let { heldForPause(it, now + 1_000L, now) } ?: (now + 1_000L)
        activeDao.update(newLead.copy(nextFireAtMs = fireAt))
        scheduler.scheduleStage(newLead.id, fireAt, dueTypeAt(chain, newLead.startedAtMs, newLead.nextStageIndex, fireAt))
        return newLead.id
    }

    /** One reminder in a collected alarm, as the alarm screen lists it. */
    data class CollectedItem(val escalationId: Long, val reminderId: Long, val name: String, val group: Group?)

    /**
     * The reminders a collected alarm led by [leadId] stands for — the lead first,
     * then the rest in order. Empty when [leadId] leads no collection.
     */
    suspend fun collectedItems(leadId: Long): List<CollectedItem> = mutex.withLock {
        val followers = bluetoothPause.followersOf(leadId)
        if (followers.isEmpty()) return@withLock emptyList()
        (listOf(leadId) + followers.sorted()).mapNotNull { id ->
            val esc = activeDao.getById(id) ?: return@mapNotNull null
            val reminder = repo.getReminder(esc.reminderId) ?: return@mapNotNull null
            CollectedItem(id, reminder.id, reminder.name, repo.getGroup(reminder.groupId))
        }
    }

    /**
     * Done for ONE reminder of a collected alarm (the alarm screen's per-row
     * button). Returns the escalation now leading what's left, or null when
     * nothing is left.
     */
    suspend fun doneInCollection(escalationId: Long): Long? {
        val next = mutex.withLock {
            val members = collectionMembersLocked(escalationId)
            doneLocked(escalationId)
            remainingLeadLocked(members - escalationId)
        }
        flushPendingTelegramDeletions()
        return next
    }

    /**
     * Snooze ONE reminder of a collected alarm: it leaves the collection and
     * snoozes on its own, the others stay collected (the next one taking over as
     * lead if needed). Snoozing the whole collection is plain [snooze] on its lead.
     * Returns the escalation now leading what's left, or null.
     */
    suspend fun snoozeInCollection(escalationId: Long): Long? {
        val next = mutex.withLock {
            val members = collectionMembersLocked(escalationId)
            snoozeLocked(escalationId)
            handOverCollectionLocked(escalationId)
            remainingLeadLocked(members - escalationId)
        }
        flushPendingTelegramDeletions()
        return next
    }

    /** Every escalation in the collection [escalationId] belongs to, lead first. */
    private fun collectionMembersLocked(escalationId: Long): List<Long> {
        val lead = bluetoothPause.leadOf(escalationId) ?: escalationId
        return listOf(lead) + bluetoothPause.followersOf(lead).sorted()
    }

    /** Of the surviving [members], the one now leading (not riding along with another). */
    private suspend fun remainingLeadLocked(members: List<Long>): Long? =
        members.firstOrNull { activeDao.getById(it) != null && bluetoothPause.leadOf(it) == null }

    /**
     * When the pause covering [group] ends: the later of the group's own pause and
     * the global "pause all", counting only those still running at [now]. Null
     * when neither is active. Both are plain "pause until" windows, so the engine
     * treats them identically — the global one just applies to every group.
     */
    private suspend fun pausedUntil(group: Group, now: Long): Long? {
        val own = group.pausedUntilMs?.takeIf { it > now }
        val global = settings.getGlobalPauseUntil()?.takeIf { it > now }
        return listOfNotNull(own, global).maxOrNull()
    }

    private suspend fun isPaused(group: Group, now: Long): Boolean = pausedUntil(group, now) != null

    /** Whether [reminder]'s stages are currently being held by a pause. */
    suspend fun isReminderPaused(reminder: Reminder): Boolean {
        val group = repo.getGroup(reminder.groupId) ?: return false
        return isPaused(group, time.nowMs())
    }

    /**
     * [fireAtMs], or the end of the pause covering [group] (its own or "pause
     * all") when that runs later. The one place a pause turns into a hold.
     */
    private suspend fun heldForPause(group: Group, fireAtMs: Long, now: Long): Long =
        pausedUntil(group, now)?.let { max(fireAtMs, it) } ?: fireAtMs

    /**
     * Pause [groupId] until [untilMs] (null lifts its pause) and re-plan its armed
     * escalations accordingly — the single entry point for changing a group's
     * pause, so the alarms always match it:
     *  - pausing (or extending a pause) holds every escalation that would fire
     *    before the pause ends at its end, so nothing rings or wakes the screen
     *    meanwhile, and nothing is lost;
     *  - lifting it early (or shortening it) releases what the old pause was
     *    holding: each fires at its own time again, or right away with the stage
     *    due by now if that time has passed while it was held.
     * Escalations the pause never touched (due after it ends, snoozed beyond it)
     * keep their schedule.
     */
    suspend fun setGroupPause(groupId: Long, untilMs: Long?) {
        mutex.withLock {
            val group = repo.getGroup(groupId) ?: return@withLock
            val now = time.nowMs()
            val before = pausedUntil(group, now)
            repo.setGroupPause(groupId, untilMs)
            replanPauseLocked(group.copy(pausedUntilMs = untilMs), before, now)
        }
        flushPendingTelegramDeletions()
    }

    /** [setGroupPause] for the global "pause all", applied to every group. */
    suspend fun setGlobalPause(untilMs: Long?) {
        mutex.withLock {
            val now = time.nowMs()
            val groups = repo.getGroups()
            val before = groups.associate { it.id to pausedUntil(it, now) }
            settings.setGlobalPauseUntil(untilMs)
            groups.forEach { replanPauseLocked(it, before[it.id], now) }
        }
        flushPendingTelegramDeletions()
    }

    /**
     * Move [group]'s escalations from the pause that ended at [before] (null: none
     * was running) to the one now in force. An escalation sitting exactly at the
     * old pause end is one that pause was holding (onAlarmFiredLocked and
     * armNewLocked park held escalations there), so it is released to its natural
     * time first; everything due before the new pause end is then held at it.
     */
    private suspend fun replanPauseLocked(group: Group, before: Long?, now: Long) {
        val after = pausedUntil(group, now)
        if (after == before) return
        repo.getAllReminders()
            .filter { it.groupId == group.id }
            .forEach { reminder ->
                val esc = activeDao.getByReminderId(reminder.id)
                if (esc == null) {
                    armUnarmedLocked(reminder, now)
                    return@forEach
                }
                replanRowForPauseLocked(esc, before, after, now)
            }
    }

    /** [replanPauseLocked] for one escalation, moving from the pause ending [before] to the one ending [after]. */
    private suspend fun replanRowForPauseLocked(esc: ActiveEscalationEntity, before: Long?, after: Long?, now: Long) {
        // Riding along with a collected alarm: its lead's alarm covers it.
        if (isRidingAlongLocked(esc.id)) return
        // Pausing silences whatever of it is ringing right now.
        if (after != null && AlarmService.ringingEscalationId == esc.id) notifier.stopAlarm()
        val chain = chainOf(esc)
        val cursor = esc.nextStageIndex.coerceIn(0, chain.lastIndex)
        val heldByOldPause = before != null && esc.nextFireAtMs == before
        val base = if (heldByOldPause) {
            max(now + 1_000L, esc.startedAtMs + chain.stage(cursor).offsetMs)
        } else {
            esc.nextFireAtMs
        }
        val fireAt = if (after != null) max(base, after) else base
        if (fireAt == esc.nextFireAtMs) return
        activeDao.update(esc.copy(nextFireAtMs = fireAt))
        scheduler.scheduleStage(esc.id, fireAt, dueTypeAt(chain, esc.startedAtMs, cursor, fireAt))
    }

    /**
     * Arm a time-based reminder that has no escalation row at all (e.g. one left
     * unarmed by an older version that skipped arming during a pause): its stored
     * occurrence if that is still ahead, else an overdue replay.
     */
    private suspend fun armUnarmedLocked(reminder: Reminder, now: Long) {
        if (reminder.schedule is Schedule.OnUnlock) return
        val trigger = reminder.nextFireAt ?: return
        if (trigger < now) startEscalationFromBootLocked(reminder) else startEscalationAtLocked(reminder, trigger)
    }

    // Editing a group's chain/timing only writes the group row; the escalations
    // already armed for its reminders keep the chain they snapshotted when armed,
    // so a changed chain wouldn't take effect until each reminder next fires (or a
    // reboot). Re-arm them now so the edit applies immediately — including chains
    // already in flight: a user who changes the schedule does not expect the old
    // one to keep firing.
    //
    // Only escalations whose chain actually changed are touched, and each keeps
    // its occurrence and progress (see rechainLocked): re-arming from scratch
    // would turn a snoozed or held alarm into a loud ring a second later, jump an
    // overdue boot replay straight to the loud stage, and delete the Telegram
    // messages it already sent — on every save of the group editor.
    suspend fun rearmGroup(groupId: Long) {
        mutex.withLock { rearmGroupLocked(groupId) }
        flushPendingTelegramDeletions()
    }

    private suspend fun rearmGroupLocked(groupId: Long) {
        val group = repo.getGroup(groupId) ?: return
        val now = time.nowMs()
        repo.getAllReminders()
            .filter { it.groupId == groupId }
            .forEach { reminder ->
                val esc = activeDao.getByReminderId(reminder.id)
                if (esc == null) {
                    armUnarmedLocked(reminder, now)
                    return@forEach
                }
                if (isRidingAlongLocked(esc.id)) return@forEach
                rechainLocked(reminder, group, esc, now)
            }
    }

    /**
     * Switch [esc] in place to [reminder]'s current effective chain (no-op when it
     * is unchanged), keeping its occurrence: the timeline (startedAtMs), the row
     * id, the Telegram messages sent and any notification shown all stay. The next
     * stage is re-planned on the new chain; once the escalation is in flight
     * (its first stage has come due), never earlier than it was already going to
     * fire, so a snooze, a pause hold or a Bluetooth hold stays in force and
     * nothing that just rang rings again right away.
     */
    private suspend fun rechainLocked(reminder: Reminder, group: Group, esc: ActiveEscalationEntity, now: Long) {
        val chain = effectiveChainFor(reminder, group)
        val old = runCatching { ChainJson.decode(esc.chainSnapshotJson) }.getOrNull()
        if (old == chain) return
        var (idx, fireAt) = firstStageFrom(chain, esc.startedAtMs, now)
        val inFlight = old == null || now >= esc.startedAtMs + old.stage(0).offsetMs
        if (inFlight && fireAt < esc.nextFireAtMs) {
            fireAt = esc.nextFireAtMs
            idx = max(idx, chain.stageDueAt(esc.startedAtMs, fireAt)).coerceAtMost(chain.lastIndex)
        }
        fireAt = heldForPause(group, fireAt, now)
        activeDao.update(
            esc.copy(
                nextStageIndex = idx,
                nextFireAtMs = fireAt,
                chainSnapshotJson = ChainJson.encode(chain),
                repeatIntervalMs = chain.repeatIntervalMs,
            )
        )
        scheduler.scheduleStage(esc.id, fireAt, dueTypeAt(chain, esc.startedAtMs, idx, fireAt))
    }

    // The global stage chain is the effective chain for every group that has no
    // override, so editing it has to re-arm those groups' reminders exactly as
    // editing a group's own chain does. Groups carrying an override are unaffected
    // by a global change and are left alone.
    suspend fun rearmDefaultChainGroups() {
        mutex.withLock {
            repo.getGroups()
                .filter { it.overrideChain == null }
                .forEach { rearmGroupLocked(it.id) }
        }
        flushPendingTelegramDeletions()
    }

    /** The chain [esc] was armed with (the current default if its snapshot is unreadable). */
    private suspend fun chainOf(esc: ActiveEscalationEntity): EscalationChain =
        runCatching { ChainJson.decode(esc.chainSnapshotJson) }.getOrNull() ?: settings.getStageChain()

    /**
     * The type of the stage a chain on [startedAtMs] rings when it fires at
     * [atMs]: the latest stage due by then, never behind [cursor] — exactly what
     * onAlarmFiredLocked will pick. Every arm uses it, so an alarm that will ring
     * a loud stage is always scheduled as one (setAlarmClock, takeover) even when
     * the cursor still points at a gentler stage.
     */
    private fun dueTypeAt(chain: EscalationChain, startedAtMs: Long, cursor: Int, atMs: Long): StageType {
        val idx = max(cursor.coerceIn(0, chain.lastIndex), chain.stageDueAt(startedAtMs, atMs))
        return chain.stage(idx.coerceAtMost(chain.lastIndex)).type
    }

    /** Whether [escalationId] rides along with a live collected alarm (its lead's alarm covers it). */
    private suspend fun isRidingAlongLocked(escalationId: Long): Boolean =
        bluetoothPause.leadOf(escalationId)?.let { activeDao.getById(it) } != null

    suspend fun cancelActive(reminderId: Long) {
        mutex.withLock { cancelActiveLocked(reminderId) }
        flushPendingTelegramDeletions()
    }

    private suspend fun cancelActiveLocked(reminderId: Long) {
        val esc = activeDao.getByReminderId(reminderId) ?: return
        handOverCollectionLocked(esc.id)
        scheduler.cancel(esc.id)
        notifier.cancel(esc.id)
        // If this reminder is the one currently ringing, tear down the alarm
        // service too. Moving (edit/save) or removing a reminder mid-alarm
        // otherwise leaves the sound, vibration and full-screen alarm running
        // with no backing escalation — and the foreground-service notification
        // can't be dismissed by notifier.cancel() alone. Guarded so cancelling
        // a different reminder doesn't silence whatever is actually ringing.
        if (AlarmService.ringingEscalationId == esc.id) {
            notifier.stopAlarm()
        }
        // Queue durably before the row holding the ids is dropped; the caller
        // flushes the queue after releasing the lock.
        enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)
        activeDao.delete(esc)
    }

    private fun appendMessageId(csv: String, messageId: Long): String =
        if (csv.isEmpty()) messageId.toString() else "$csv,$messageId"

    /** Persist each id in [csv] into the durable pending-deletion queue. */
    private suspend fun enqueueTelegramDeletions(csv: String) {
        if (csv.isEmpty()) return
        csv.split(',').forEach { token ->
            token.toLongOrNull()?.let { pendingDeletionDao.insert(PendingTelegramDeletionEntity(it)) }
        }
    }

    /**
     * Best-effort drain of the durable pending-deletion queue. An id is removed
     * only once [TelegramSender.deleteMessage] reports the deletion is resolved
     * (succeeded, or permanently un-deletable); transient failures stay queued
     * and are retried on the next alarm tick / boot.
     *
     * Intentionally NOT guarded by [mutex]: it touches only the independent
     * pending-deletion table (never escalation rows) and performs blocking
     * network I/O, so holding the lock across it would let a slow flush delay an
     * incoming Done/Snooze. Callers run it after releasing the lock.
     */
    private suspend fun flushPendingTelegramDeletions() {
        pendingDeletionDao.getAll().forEach { pending ->
            if (telegram.deleteMessage(pending.messageId)) {
                pendingDeletionDao.delete(pending.messageId)
            }
        }
    }

    /**
     * Triggered by RoomCheckManager when the user is detected in a RoomAfter
     * reminder's target room during its active window. Returns true when the
     * reminder actually fired.
     *
     * Consumes today's occurrence: the chain armed for the fallback deadline
     * is torn down and nextFireAt is rewritten to the detection moment, so
     * later checks today see the window as spent (isInWindow needs now <
     * nextFireAt) and done() advances to tomorrow's deadline (the schedule
     * skips a window whose start precedes lastCompletedAt).
     *
     * The chain is anchored at the detection moment exactly like an overdue
     * boot replay — first stage now, the rest at their usual spacing — so the
     * group's escalation runs forward from detection instead of collapsing
     * straight to the loud stage. The engine's drift check leaves this
     * re-anchored chain alone because the rewritten trigger is never in the
     * future.
     */
    suspend fun fireRoomReminder(reminderId: Long): Boolean {
        val fired = mutex.withLock {
            val reminder = repo.getReminder(reminderId) ?: return@withLock false
            val schedule = reminder.schedule as? Schedule.RoomAfter ?: return@withLock false
            val deadline = reminder.nextFireAt ?: return@withLock false
            val now = time.nowMs()
            // Only fire inside the open window. A late-delivered or stale
            // detection (the window already consumed, or not yet started)
            // must not ring; the deadline case is owned by the armed chain.
            if (now >= deadline || now < deadline - schedule.fallbackMs) return@withLock false
            val group = repo.getGroup(reminder.groupId) ?: return@withLock false
            if (isPaused(group, now)) return@withLock false

            // Tear down the chain armed for the fallback deadline, undoing any
            // lead-in side effects it already produced — a posted stage
            // notification, a live ring, sent Telegram messages (mirrors the move
            // path via cancelActiveLocked).
            cancelActiveLocked(reminder.id)

            repo.updateFireState(reminder.id, now, reminder.lastCompletedAt)

            val chain = effectiveChainFor(reminder, group)
            val syntheticStart = now - chain.stage(0).offsetMs
            armNewLocked(reminder.id, group, chain, syntheticStart, 0, now + 1_000L, now)
            true
        }
        flushPendingTelegramDeletions()
        return fired
    }

    // Triggered by UnlockReceiver. Fires any armed OnUnlock reminders by
    // starting their escalation chain "now". Skips reminders that are
    // already actively escalating so a re-unlock during the escalation
    // window doesn't spawn a second chain for the same reminder, and those in a
    // paused group: they stay armed and fire on the first unlock after the pause
    // (holding this unlock's chain to the pause end would ring it there already
    // escalated to its loud stage).
    suspend fun fireUnlockReminders() {
        mutex.withLock {
            val now = time.nowMs()
            repo.getAllReminders().forEach { reminder ->
                if (reminder.schedule !is Schedule.OnUnlock) return@forEach
                if (reminder.nextFireAt == null) return@forEach
                if (activeDao.getByReminderId(reminder.id) != null) return@forEach
                val group = repo.getGroup(reminder.groupId) ?: return@forEach
                if (isPaused(group, now)) return@forEach
                startEscalationAtLocked(reminder, now)
            }
        }
        flushPendingTelegramDeletions()
    }

    /**
     * Re-arm AlarmManager from the persisted escalation/reminder state. Called on
     * boot, package replace, process start, and clock/timezone changes.
     *
     * [recomputeWallClock] is set for a timezone or manual time-of-day change — a
     * stored absolute fire time then represents a *different* local time than the
     * user intended, so reminders that haven't started firing are re-derived from
     * their schedule in the current zone. On a plain boot the stored absolute
     * times are still correct, so they're re-armed as-is.
     */
    suspend fun rescheduleAll(recomputeWallClock: Boolean = false) {
        // Boot / time-change is also a good moment to retry any deletions that
        // never completed before the device restarted.
        flushPendingTelegramDeletions()
        mutex.withLock { rescheduleAllLocked(recomputeWallClock) }
    }

    private suspend fun rescheduleAllLocked(recomputeWallClock: Boolean = false) {
        activeDao.getAll().forEach { esc ->
            // An unreadable snapshot still gets its alarm back (on the current
            // default chain, as onAlarmFired would fire it) rather than being
            // skipped and left without one for good.
            val chain = chainOf(esc)
            // Riding along with a collected alarm: its lead's alarm covers it.
            if (isRidingAlongLocked(esc.id)) return@forEach
            val now = time.nowMs()
            val reminder = repo.getReminder(esc.reminderId)
            // A wall-clock change shifts what local time-of-day a stored fire
            // time means. For an escalation that hasn't reached its trigger yet,
            // re-derive its reminder's next occurrence in the current zone and
            // re-arm, so a daily 09:00 alarm still rings at 09:00 local. An
            // escalation past its trigger is left on its stored time so a TZ
            // change can't silently cancel a live ring.
            //
            // Only a chain armed for the reminder's own scheduled occurrence
            // (startedAtMs == nextFireAt) is re-derived. An overdue boot replay or
            // a room detection re-anchors its chain at a synthetic start that can
            // sit in the future; it stands for an occurrence that is already
            // happening, which re-deriving would silently drop.
            if (recomputeWallClock && reminder != null && now < esc.startedAtMs &&
                reminder.schedule !is Schedule.OnUnlock && reminder.nextFireAt == esc.startedAtMs
            ) {
                val next = nextOccurrence(reminder, chain, now)
                if (next != null && kotlin.math.abs(next - esc.startedAtMs) > SANITY_TOLERANCE_MS) {
                    repo.updateFireState(reminder.id, next, reminder.lastCompletedAt)
                    startEscalationAtLocked(reminder.copy(nextFireAt = next), next)
                    return@forEach
                }
            }
            // A running pause holds whatever would fire before it ends (an import
            // can bring one in; a boot during one must not ring held alarms).
            val group = reminder?.let { repo.getGroup(it.groupId) }
            val fireAt = group?.let { heldForPause(it, esc.nextFireAtMs, now) } ?: esc.nextFireAtMs
            if (fireAt != esc.nextFireAtMs) activeDao.update(esc.copy(nextFireAtMs = fireAt))
            scheduler.scheduleStage(esc.id, fireAt, dueTypeAt(chain, esc.startedAtMs, esc.nextStageIndex, fireAt))
        }
        repo.getAllReminders().forEach { reminder ->
            // OnUnlock reminders are event-triggered, never time-triggered;
            // boot/time changes must not fire them.
            if (reminder.schedule is Schedule.OnUnlock) return@forEach
            val active = activeDao.getByReminderId(reminder.id)
            if (active != null) return@forEach
            val now = time.nowMs()
            // Nothing left to fire (e.g. a completed one-time reminder).
            reminder.schedule.nextFireFrom(now, reminder.lastCompletedAt) ?: return@forEach
            val stored = reminder.nextFireAt
            when {
                stored != null && stored < now -> startEscalationFromBootLocked(reminder)
                // The stored occurrence is still ahead and still means the same
                // instant: keep it. Re-deriving it from the schedule could pick an
                // occurrence the user already completed early (a daily schedule
                // ignores lastCompletedAt).
                stored != null && !recomputeWallClock -> startEscalationAtLocked(reminder, stored)
                else -> {
                    val group = repo.getGroup(reminder.groupId) ?: return@forEach
                    val next = nextOccurrence(reminder, effectiveChainFor(reminder, group), now)
                        ?: return@forEach
                    repo.updateFireState(reminder.id, next, reminder.lastCompletedAt)
                    startEscalationAtLocked(reminder.copy(nextFireAt = next), next)
                }
            }
        }
    }

    /**
     * [reminder]'s next occurrence after [now] in the current zone, skipping any
     * occurrence the user already completed during its lead-up (Done on an early
     * stage of [chain]). Done on 08:55's VIBRATE for a 09:00 daily reminder already
     * moved it to tomorrow; re-deriving "the next 09:00 after now" at 08:56 must
     * not bring today's back.
     */
    private fun nextOccurrence(reminder: Reminder, chain: EscalationChain, now: Long): Long? {
        val last = reminder.lastCompletedAt
        val lead = -kotlin.math.min(0L, chain.stage(0).offsetMs)
        val from = if (last != null) max(now, last + lead) else now
        return reminder.schedule.nextFireFrom(from, last)
    }

    // ---- Compound operations for callers OUTSIDE the engine ----------------
    // These run under the same [mutex] as the engine's own fire/dismiss paths so
    // that code which mutates the reminders/escalations tables from elsewhere
    // (snapshot import, calendar-trip sync, the edit/done/delete ViewModels) can
    // no longer interleave with onAlarmFired/done/snooze and orphan an alarm or
    // tear the row↔alarm bijection. Each uses the lock-free *Locked cores and
    // flushes the Telegram deletion queue afterwards, like the engine's own
    // public entry points.

    /**
     * Atomically apply a wholesale data replacement (e.g. a Drive snapshot
     * import's clear+repopulate transaction) and re-arm every surviving reminder.
     * [mutateDb] runs under the engine lock so no concurrent fire can read a row,
     * then have its backing data wiped, and then re-arm an alarm for the deleted
     * id. rescheduleAllLocked rebuilds the bijection from whatever [mutateDb] left.
     */
    suspend fun replaceAllAndRearm(mutateDb: suspend () -> Unit) {
        mutex.withLock {
            val before = activeDao.getAll()
            mutateDb()
            // The replacement can wipe escalation rows wholesale (an import clears
            // the table), and with each the only record of what it armed, posted,
            // sent and is ringing. Undo all of that for every row that did not
            // survive, exactly as cancelActiveLocked does for one: otherwise an
            // alarm left ringing has no row for Done/Snooze to act on, its
            // notification is stuck, its Telegram messages are stranded, and its
            // AlarmManager alarm fires as an orphan.
            before.filter { activeDao.getById(it.id) == null }.forEach { esc ->
                bluetoothPause.uncollect(esc.id)
                scheduler.cancel(esc.id)
                notifier.cancel(esc.id)
                if (AlarmService.ringingEscalationId == esc.id) notifier.stopAlarm()
                enqueueTelegramDeletions(esc.sentTelegramMessageIdsCsv)
            }
            rescheduleAllLocked()
        }
        flushPendingTelegramDeletions()
    }

    /**
     * Persist a reminder and (re-)arm its escalation as one atomic step — the
     * editor's Save. Replaces the non-atomic saveReminder + cancelActive +
     * startEscalationAt sequence the ViewModel used to do across the lock.
     */
    suspend fun saveReminderAndArm(
        id: Long,
        groupId: Long,
        name: String,
        schedule: Schedule,
        nextFireAt: Long?,
        lastCompletedAt: Long?,
        createdAt: Long,
        simpleVibration: Boolean = false,
        vibrationPattern: VibrationPattern? = null,
    ): Long {
        val savedId = mutex.withLock {
            // An edit that leaves the schedule alone — a rename, a regroup, toggling
            // the vibration mode, or just backing out of the editor — must not move
            // the reminder off the occurrence it is armed for. The caller derives
            // nextFireAt afresh from the schedule, which is the wrong occurrence
            // whenever one is in progress: an escalation already past its trigger
            // (today's would be skipped for tomorrow's), one the user completed
            // early (a daily schedule ignores lastCompletedAt, so today's completed
            // one would come back), or a snoozed one-shot (its snooze would be
            // dropped and it would ring right away). So while it has a live
            // escalation, keep its stored occurrence and that escalation as it is,
            // only switching it to the (possibly changed) chain.
            val prev = if (id != 0L) repo.getReminder(id) else null
            val live = if (id != 0L) activeDao.getByReminderId(id) else null
            val keepOccurrence = prev != null && live != null && prev.schedule == schedule &&
                prev.nextFireAt != null
            val trigger = if (keepOccurrence) prev!!.nextFireAt else nextFireAt
            val rowId = repo.saveReminder(
                id, groupId, name, schedule, trigger, lastCompletedAt, createdAt,
                simpleVibration, vibrationPattern,
            )
            // For an edit the id is already known: @Upsert returns the new rowid only
            // on the insert path and -1 when it updates an existing row, so never trust
            // the return for a known id. Trusting it left edits keyed by -1 — the old
            // escalation was neither found (cancelActiveLocked(-1) is a no-op) nor was
            // the reminder re-armed (getReminder(-1) is null), so moving a reminder
            // mid-escalation left the stale escalation showing on the Today screen.
            val sid = if (id != 0L) id else rowId
            val saved = repo.getReminder(sid)
            val group = saved?.let { repo.getGroup(it.groupId) }
            if (keepOccurrence && saved != null && group != null) {
                val now = time.nowMs()
                var row = live!!
                // Moved to another group: the old group's pause no longer holds it
                // and the new group's does.
                if (prev!!.groupId != saved.groupId) {
                    val before = repo.getGroup(prev.groupId)?.let { pausedUntil(it, now) }
                    replanRowForPauseLocked(row, before, pausedUntil(group, now), now)
                    row = activeDao.getById(row.id) ?: row
                }
                rechainLocked(saved, group, row, now)
            } else {
                // Tear down any escalation armed for the prior version of this
                // reminder before arming the new one (REPLACE-on-reminderId would
                // orphan its alarm).
                cancelActiveLocked(sid)
                // OnUnlock reminders are armed in the DB and fire on
                // ACTION_USER_PRESENT, not on save, so they get no time-based
                // escalation here.
                if (trigger != null && schedule !is Schedule.OnUnlock && saved != null) {
                    startEscalationAtLocked(saved, trigger)
                }
            }
            sid
        }
        flushPendingTelegramDeletions()
        return savedId
    }

    /**
     * Complete a reminder regardless of whether it is currently escalating — the
     * Today screen's Done. If an escalation is live this is exactly [done];
     * otherwise it advances/retires the reminder the same way done() does for a
     * recurring/one-time schedule, all under the lock.
     */
    suspend fun completeReminder(reminderId: Long) {
        mutex.withLock {
            val active = activeDao.getByReminderId(reminderId)
            if (active != null) {
                doneLocked(active.id)
                return@withLock
            }
            val reminder = repo.getReminder(reminderId) ?: return@withLock
            history.done(reminder.name)
            advanceAfterCompletionLocked(reminder, time.nowMs())
        }
        flushPendingTelegramDeletions()
    }

    /** Cancel any escalation and delete the reminder as one atomic step. */
    suspend fun deleteReminderAndCancel(reminderId: Long) {
        mutex.withLock {
            cancelActiveLocked(reminderId)
            repo.getReminder(reminderId)?.let { repo.deleteReminder(it) }
        }
        flushPendingTelegramDeletions()
    }

    /**
     * Re-insert a previously deleted reminder and re-arm it — the undo for
     * [deleteReminderAndCancel]. The captured row carries its original id, so the
     * @Upsert restores it in place rather than minting a new one.
     */
    suspend fun restoreReminder(reminder: Reminder) {
        saveReminderAndArm(
            id = reminder.id,
            groupId = reminder.groupId,
            name = reminder.name,
            schedule = reminder.schedule,
            nextFireAt = reminder.nextFireAt,
            lastCompletedAt = reminder.lastCompletedAt,
            createdAt = reminder.createdAt,
            simpleVibration = reminder.simpleVibration,
            vibrationPattern = reminder.vibrationPattern,
        )
    }

    /**
     * Run [block] under the engine lock with access to the lock-free arm/cancel
     * cores. For callers (calendar-trip sync) that must interleave their own
     * cross-table writes (the trip row) with a reminder save + (re-)arm and need
     * the whole sequence atomic w.r.t. the engine and snapshot import.
     */
    suspend fun <T> runExclusive(block: suspend Exclusive.() -> T): T {
        val result = mutex.withLock { exclusive.block() }
        flushPendingTelegramDeletions()
        return result
    }

    /** Lock-held facade exposing only the safe-to-call-under-lock primitives. */
    inner class Exclusive internal constructor() {
        suspend fun arm(reminder: Reminder, scheduledAtMs: Long) =
            startEscalationAtLocked(reminder, scheduledAtMs)

        suspend fun cancel(reminderId: Long) = cancelActiveLocked(reminderId)
    }

    private val exclusive = Exclusive()

    companion object {
        // Slack allowed between an alarm's delivery and the stage's due time
        // before we treat the early fire as a clock/state inconsistency. Exact
        // alarms are floored a second out when scheduled, so legitimate jitter
        // stays well under this; anything earlier is a real disagreement.
        private const val SANITY_TOLERANCE_MS = 1_000L

        // How often a held (Bluetooth-paused) escalation wakes to re-check the
        // pause. The disconnect broadcast normally resumes it right away; this
        // bounds the delay if that broadcast is missed.
        internal const val BLUETOOTH_RECHECK_MS = 5 * 60_000L

        // Seed key of the on-demand calendar-import ("Appointments") group whose
        // reminders carry a per-reminder trip buffer. Matches TripSyncManager.
        private const val TRIPS_SEED_KEY = "trips"
    }
}
