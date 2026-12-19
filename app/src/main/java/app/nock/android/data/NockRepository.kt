package app.nock.android.data

import app.nock.android.data.dao.ActiveEscalationDao
import app.nock.android.data.dao.GroupDao
import app.nock.android.data.dao.ReminderDao
import app.nock.android.data.entity.GroupEntity
import app.nock.android.data.entity.ReminderEntity
import app.nock.android.data.json.ChainJson
import app.nock.android.data.json.ScheduleJson
import app.nock.android.data.json.VibrationPatternJson
import app.nock.android.domain.model.EscalationChain
import app.nock.android.domain.model.Group
import app.nock.android.domain.model.Reminder
import app.nock.android.domain.model.Schedule
import app.nock.android.domain.model.VibrationPattern
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NockRepository @Inject constructor(
    private val groupDao: GroupDao,
    private val reminderDao: ReminderDao,
    private val activeDao: ActiveEscalationDao,
    private val settings: SettingsRepository
) {
    fun observeGroups(): Flow<List<Group>> = groupDao.observeAll().map { it.map(GroupEntity::toDomain) }
    fun observeReminders(): Flow<List<Reminder>> = reminderDao.observeAll().map { it.mapNotNull(ReminderEntity::toDomain) }
    fun observeRemindersByGroup(groupId: Long): Flow<List<Reminder>> =
        reminderDao.observeByGroup(groupId).map { it.mapNotNull(ReminderEntity::toDomain) }

    suspend fun getGroup(id: Long): Group? = groupDao.getById(id)?.toDomain()
    suspend fun getGroups(): List<Group> = groupDao.getAll().map(GroupEntity::toDomain)
    suspend fun getReminder(id: Long): Reminder? = reminderDao.getById(id)?.toDomain()
    suspend fun getAllReminders(): List<Reminder> = reminderDao.getAll().mapNotNull(ReminderEntity::toDomain)

    /**
     * Insert or update a group. An existing group keeps its list position unless
     * [sortIndex] is given, and always keeps its pause: a pause is changed only
     * through EscalationEngine.setGroupPause, which re-plans the group's armed
     * alarms along with it (writing it here would leave them out of step).
     */
    suspend fun upsertGroup(g: Group, sortIndex: Int? = null): Long {
        val existing = if (g.id != 0L) groupDao.getById(g.id) else null
        val entity = GroupEntity(
            id = g.id,
            name = g.name,
            color = g.color,
            icon = g.icon,
            overrideChainJson = g.overrideChain?.let { ChainJson.encode(it) },
            overrideRepeatIntervalMs = g.overrideChain?.repeatIntervalMs,
            pausedUntilMs = if (existing != null) existing.pausedUntilMs else g.pausedUntilMs,
            telegramSilentMirror = g.telegramSilentMirror,
            sortIndex = sortIndex ?: existing?.sortIndex ?: 0,
            seedKey = g.seedKey
        )
        return groupDao.upsert(entity)
    }

    suspend fun deleteGroup(g: Group) {
        groupDao.getById(g.id)?.let { groupDao.delete(it) }
    }

    suspend fun setGroupPause(id: Long, untilMs: Long?) = groupDao.setPause(id, untilMs)

    suspend fun saveReminder(
        id: Long,
        groupId: Long,
        name: String,
        schedule: Schedule,
        nextFireAt: Long?,
        lastCompletedAt: Long?,
        createdAt: Long = System.currentTimeMillis(),
        simpleVibration: Boolean = false,
        vibrationPattern: VibrationPattern? = null,
    ): Long {
        val (type, json) = scheduleAsRow(schedule)
        val entity = ReminderEntity(
            id = id,
            groupId = groupId,
            name = name,
            scheduleType = type,
            scheduleJson = json,
            nextFireAt = nextFireAt,
            lastCompletedAt = lastCompletedAt,
            createdAt = createdAt,
            simpleVibration = simpleVibration,
            vibrationPatternCsv = vibrationPattern?.let { VibrationPatternJson.encode(it) },
        )
        val rowId = reminderDao.insert(entity)
        // @Upsert returns the new rowid on the insert path but -1 on the update
        // path (editing an existing reminder, whose id already exists). For an
        // edit the id is already known, so fall back to it. Returning the raw -1
        // here let callers (saveReminderAndArm) look up the escalation/reminder by
        // a bogus id, so moving a reminder mid-escalation neither tore down the
        // old escalation nor re-armed the new time — the Today screen kept showing
        // the stale escalation.
        return if (id != 0L) id else rowId
    }

    suspend fun deleteReminder(r: Reminder) {
        reminderDao.getById(r.id)?.let { reminderDao.delete(it) }
    }

    suspend fun updateFireState(reminderId: Long, nextFire: Long?, lastCompleted: Long?) {
        reminderDao.updateFireState(reminderId, nextFire, lastCompleted)
    }

    suspend fun effectiveChain(g: Group): EscalationChain = g.overrideChain ?: settings.getStageChain()

    private fun scheduleAsRow(s: Schedule): Pair<String, String> {
        val type = when (s) {
            is Schedule.OneShot -> "ONESHOT"
            is Schedule.Daily -> "DAILY"
            is Schedule.Weekly -> "WEEKLY"
            is Schedule.Monthly -> "MONTHLY"
            is Schedule.IntervalFromStart -> "INTERVAL"
            is Schedule.OnUnlock -> "ON_UNLOCK"
            is Schedule.RoomAfter -> "ROOM_AFTER"
        }
        return type to ScheduleJson.encode(s)
    }
}
