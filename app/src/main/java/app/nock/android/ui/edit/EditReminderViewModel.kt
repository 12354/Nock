package app.nock.android.ui.edit

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.nock.android.R
import app.nock.android.data.NockRepository
import app.nock.android.data.dao.WifiRoomDao
import app.nock.android.data.entity.WifiRoomEntity
import app.nock.android.domain.escalation.EscalationEngine
import app.nock.android.domain.model.Group
import app.nock.android.domain.model.Schedule
import app.nock.android.domain.trip.TripAlarmInfo
import app.nock.android.domain.model.VibrationPattern
import app.nock.android.domain.model.VibrationPulse
import app.nock.android.history.AlarmHistoryLogger
import app.nock.android.notif.VibrationPlayer
import app.nock.android.trip.TripSyncManager
import app.nock.android.wifi.RoomCheckManager
import app.nock.android.voice.DeepSeekParseResult
import app.nock.android.voice.DeepSeekReminderParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import javax.inject.Inject

data class EditState(
    val reminderId: Long = 0,
    val name: String = "",
    val groupId: Long = 0,
    val scheduleType: ScheduleKind = ScheduleKind.ONESHOT,
    val oneShotMs: Long = System.currentTimeMillis() + 60 * 60_000L,
    val dailyTimesMinutes: List<Int> = listOf(8 * 60),
    val weeklyDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY),
    val weeklyTimesMinutes: List<Int> = listOf(8 * 60),
    val monthlyDay: Int = 1,
    val monthlyTimeMinutes: Int = 9 * 60,
    val intervalHours: Int = 8,
    val intervalStartMs: Long? = null,
    val groups: List<Group> = emptyList(),
    // Location and buffer are only meaningful — and only shown — for reminders
    // imported from the calendar; isCalendarReminder gates their visibility.
    val isCalendarReminder: Boolean = false,
    val location: String = "",
    // Per-reminder loud-alarm buffer in whole minutes: the alarm starts at
    // appointment − travel − buffer. Drives this trip's escalation chain alone.
    val bufferMin: Int = EditReminderViewModel.DEFAULT_TRIP_BUFFER_MIN,
    val tripInfo: TripAlarmInfo? = null,
    val nlInput: String = "",
    val nlThinking: Boolean = false,
    val nlError: String? = null,
    // Room-based reminders: the target room, the time of day the detection
    // window opens, and the can't-miss fallback (minutes after the start).
    val rooms: List<WifiRoomEntity> = emptyList(),
    val roomId: Long? = null,
    val roomAfterMinutes: Int = 22 * 60,
    val roomFallbackMin: Int = EditReminderViewModel.DEFAULT_ROOM_FALLBACK_MIN,
    // Dwell guard (minutes): fire only after the user has been in the room this
    // long, so passing through doesn't ring. 0 fires on first detection.
    val roomGraceMin: Int = EditReminderViewModel.DEFAULT_ROOM_GRACE_MIN,
    // Regular reminder: a single gentle vibration nudge with no escalation. When on,
    // the reminder fires [vibrationPattern] once and needs no acknowledgement — a
    // per-reminder option orthogonal to the schedule and the group's chain.
    val simpleVibration: Boolean = false,
    val vibrationPattern: List<VibrationPulse> = listOf(VibrationPulse.SHORT),
)

enum class ScheduleKind { ONESHOT, DAILY, WEEKLY, MONTHLY, INTERVAL, ON_UNLOCK, ROOM }

@HiltViewModel
class EditReminderViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repo: NockRepository,
    private val engine: EscalationEngine,
    private val deepSeekParser: DeepSeekReminderParser,
    private val history: AlarmHistoryLogger,
    private val tripSync: TripSyncManager,
    private val wifiRoomDao: WifiRoomDao,
    private val roomChecks: RoomCheckManager,
    private val vibrationPlayer: VibrationPlayer,
    savedState: SavedStateHandle
) : ViewModel() {

    private val _state = MutableStateFlow(EditState())
    val state: StateFlow<EditState> = _state.asStateFlow()

    // The reminder as it was loaded, and the editor state right after loading it:
    // what leaving the editor compares against to tell an edit from a look.
    private var loadedReminder: app.nock.android.domain.model.Reminder? = null
    private var loadedState: EditState? = null

    private var aiDebounceJob: Job? = null

    init {
        viewModelScope.launch {
            val groups = repo.getGroups()
            val rooms = wifiRoomDao.getRooms()
            _state.update {
                it.copy(
                    groups = groups,
                    groupId = groups.firstOrNull()?.id ?: 0L,
                    rooms = rooms,
                    roomId = it.roomId ?: rooms.firstOrNull()?.id
                )
            }
        }
    }

    /** Re-read the room list, e.g. after returning from the rooms screen. */
    fun refreshRooms() {
        viewModelScope.launch {
            val rooms = wifiRoomDao.getRooms()
            _state.update { st ->
                st.copy(
                    rooms = rooms,
                    roomId = st.roomId?.takeIf { id -> rooms.any { it.id == id } }
                        ?: rooms.firstOrNull()?.id
                )
            }
        }
    }

    fun load(reminderId: Long) {
        if (reminderId == 0L) return
        viewModelScope.launch {
            val r = repo.getReminder(reminderId) ?: return@launch
            val groups = repo.getGroups()
            // A non-null location means this reminder was imported from the calendar;
            // null means it's an ordinary reminder with no editable location.
            val tripLocation = tripSync.tripLocation(reminderId)
            val tripBuffer = tripSync.tripBufferMin(reminderId)
            val tripInfo = tripSync.tripAlarmInfo(reminderId)
            val kind = when (r.schedule) {
                is Schedule.OneShot -> ScheduleKind.ONESHOT
                is Schedule.Daily -> ScheduleKind.DAILY
                is Schedule.Weekly -> ScheduleKind.WEEKLY
                is Schedule.Monthly -> ScheduleKind.MONTHLY
                is Schedule.IntervalFromStart -> ScheduleKind.INTERVAL
                is Schedule.OnUnlock -> ScheduleKind.ON_UNLOCK
                is Schedule.RoomAfter -> ScheduleKind.ROOM
            }
            _state.update {
                it.copy(
                    reminderId = r.id,
                    name = r.name,
                    groupId = r.groupId,
                    scheduleType = kind,
                    oneShotMs = (r.schedule as? Schedule.OneShot)?.atEpochMs ?: it.oneShotMs,
                    dailyTimesMinutes = (r.schedule as? Schedule.Daily)?.timesOfDayMinutes ?: it.dailyTimesMinutes,
                    weeklyDays = (r.schedule as? Schedule.Weekly)?.daysOfWeek ?: it.weeklyDays,
                    weeklyTimesMinutes = (r.schedule as? Schedule.Weekly)?.timesOfDayMinutes ?: it.weeklyTimesMinutes,
                    monthlyDay = (r.schedule as? Schedule.Monthly)?.dayOfMonth ?: it.monthlyDay,
                    monthlyTimeMinutes = (r.schedule as? Schedule.Monthly)?.timeOfDayMinutes ?: it.monthlyTimeMinutes,
                    intervalHours = ((r.schedule as? Schedule.IntervalFromStart)?.intervalMs ?: (it.intervalHours * 3_600_000L)).let { (it / 3_600_000L).toInt().coerceAtLeast(1) },
                    intervalStartMs = (r.schedule as? Schedule.IntervalFromStart)?.startAtMs,
                    isCalendarReminder = tripLocation != null,
                    location = tripLocation.orEmpty(),
                    bufferMin = tripBuffer ?: DEFAULT_TRIP_BUFFER_MIN,
                    tripInfo = tripInfo,
                    groups = groups,
                    roomId = (r.schedule as? Schedule.RoomAfter)?.roomId ?: it.roomId,
                    roomAfterMinutes = (r.schedule as? Schedule.RoomAfter)?.afterMinutes
                        ?: it.roomAfterMinutes,
                    roomFallbackMin = (r.schedule as? Schedule.RoomAfter)
                        ?.let { s -> (s.fallbackMs / 60_000L).toInt() } ?: it.roomFallbackMin,
                    roomGraceMin = (r.schedule as? Schedule.RoomAfter)
                        ?.let { s -> (s.graceMs / 60_000L).toInt() } ?: it.roomGraceMin,
                    simpleVibration = r.simpleVibration,
                    vibrationPattern = r.vibrationPattern?.pulses ?: it.vibrationPattern,
                )
            }
            loadedReminder = r
            loadedState = _state.value
        }
    }

    fun updateName(s: String) = _state.update { it.copy(name = s) }
    fun updateLocation(s: String) = _state.update { it.copy(location = s) }
    fun updateBufferMin(min: Int) =
        _state.update { it.copy(bufferMin = min.coerceIn(MIN_TRIP_BUFFER_MIN, MAX_TRIP_BUFFER_MIN)) }
    fun updateGroup(id: Long) = _state.update { it.copy(groupId = id) }
    fun updateKind(k: ScheduleKind) = _state.update { it.copy(scheduleType = k) }
    fun updateOneShot(ms: Long) = _state.update { it.copy(oneShotMs = ms) }
    fun updateDailyTimes(times: List<Int>) = _state.update { it.copy(dailyTimesMinutes = times) }
    fun updateWeeklyDays(d: Set<DayOfWeek>) = _state.update { it.copy(weeklyDays = d) }
    fun updateWeeklyTimes(t: List<Int>) = _state.update { it.copy(weeklyTimesMinutes = t) }
    fun updateMonthlyDay(d: Int) = _state.update { it.copy(monthlyDay = d) }
    fun updateMonthlyTime(t: Int) = _state.update { it.copy(monthlyTimeMinutes = t) }
    fun updateIntervalHours(h: Int) = _state.update { it.copy(intervalHours = h) }
    fun updateIntervalStart(ms: Long?) = _state.update { it.copy(intervalStartMs = ms) }
    fun updateRoom(id: Long) = _state.update { it.copy(roomId = id) }
    fun updateRoomAfter(minutes: Int) = _state.update { it.copy(roomAfterMinutes = minutes) }
    fun updateRoomFallback(min: Int) =
        _state.update { it.copy(roomFallbackMin = min.coerceIn(MIN_ROOM_FALLBACK_MIN, MAX_ROOM_FALLBACK_MIN)) }
    fun updateRoomGrace(min: Int) =
        _state.update { it.copy(roomGraceMin = min.coerceIn(MIN_ROOM_GRACE_MIN, MAX_ROOM_GRACE_MIN)) }

    fun updateSimpleVibration(enabled: Boolean) = _state.update { it.copy(simpleVibration = enabled) }

    /** Append a short or long pulse to the pattern, up to the pattern size cap. */
    fun addVibrationPulse(pulse: VibrationPulse) = _state.update {
        if (it.vibrationPattern.size >= VibrationPattern.MAX_PULSES) it
        else it.copy(vibrationPattern = it.vibrationPattern + pulse)
    }

    /** Remove one pulse, keeping at least one so the pattern is never empty. */
    fun removeVibrationPulseAt(index: Int) = _state.update {
        if (it.vibrationPattern.size <= 1 || index !in it.vibrationPattern.indices) it
        else it.copy(vibrationPattern = it.vibrationPattern.toMutableList().also { p -> p.removeAt(index) })
    }

    /** Buzz the current pattern so the user can feel it before saving. */
    fun previewVibration() {
        val pattern = _state.value.vibrationPattern.takeIf { it.isNotEmpty() }?.let { VibrationPattern(it) }
            ?: VibrationPattern.DEFAULT
        vibrationPlayer.play(pattern)
    }

    fun updateNl(input: String) {
        _state.update {
            it.copy(
                nlInput = input,
                nlError = null,
            )
        }
        scheduleDeepSeek(input)
    }

    private fun scheduleDeepSeek(input: String) {
        aiDebounceJob?.cancel()
        if (input.trim().isEmpty()) return
        aiDebounceJob = viewModelScope.launch {
            delay(AI_DEBOUNCE_MS)
            val groups = _state.value.groups
            if (groups.isEmpty()) return@launch
            if (!deepSeekParser.isConfigured()) return@launch
            _state.update { it.copy(nlThinking = true) }
            val result = deepSeekParser.parse(input, groups)
            // Drop result if the user has typed more since we sent the request.
            if (_state.value.nlInput != input) return@launch
            when (result) {
                is DeepSeekParseResult.Ok -> applyDeepSeek(result)
                is DeepSeekParseResult.NotConfigured -> _state.update { it.copy(nlThinking = false) }
                is DeepSeekParseResult.Failed -> _state.update {
                    it.copy(nlThinking = false, nlError = result.message)
                }
            }
        }
    }

    private fun applyDeepSeek(r: DeepSeekParseResult.Ok) {
        _state.update { st ->
            // Never route a voice reminder into the calendar-import group (seedKey "trips",
            // shown as Appointments / Termine); it is populated from the device calendar.
            val newGroupId = r.groupHint?.let { hint ->
                st.groups.firstOrNull { it.name.equals(hint, ignoreCase = true) && it.seedKey != "trips" }?.id
            } ?: st.groupId
            val st2 = st.copy(
                groupId = newGroupId,
                name = r.name?.takeIf { it.isNotBlank() } ?: st.name,
                nlThinking = false,
                nlError = null,
            )
            applySchedule(st2, r.schedule)
        }
    }

    private fun applySchedule(st: EditState, s: Schedule?): EditState = when (s) {
        null -> st
        is Schedule.OneShot -> st.copy(scheduleType = ScheduleKind.ONESHOT, oneShotMs = s.atEpochMs)
        is Schedule.Daily -> st.copy(scheduleType = ScheduleKind.DAILY, dailyTimesMinutes = s.timesOfDayMinutes)
        is Schedule.Weekly -> st.copy(
            scheduleType = ScheduleKind.WEEKLY,
            weeklyDays = s.daysOfWeek,
            weeklyTimesMinutes = s.timesOfDayMinutes
        )
        is Schedule.Monthly -> st.copy(
            scheduleType = ScheduleKind.MONTHLY,
            monthlyDay = s.dayOfMonth,
            monthlyTimeMinutes = s.timeOfDayMinutes
        )
        is Schedule.IntervalFromStart -> st.copy(
            scheduleType = ScheduleKind.INTERVAL,
            intervalHours = (s.intervalMs / 3_600_000L).toInt().coerceAtLeast(1),
            intervalStartMs = s.startAtMs
        )
        is Schedule.OnUnlock -> st.copy(scheduleType = ScheduleKind.ON_UNLOCK)
        is Schedule.RoomAfter -> st.copy(
            scheduleType = ScheduleKind.ROOM,
            roomId = s.roomId,
            roomAfterMinutes = s.afterMinutes,
            roomFallbackMin = (s.fallbackMs / 60_000L).toInt()
        )
    }

    /**
     * Deletes the reminder being edited (no-op for a new, unsaved one). Returns
     * the deleted row so the caller can offer an undo, or null when there was
     * nothing to delete.
     */
    suspend fun delete(): app.nock.android.domain.model.Reminder? {
        val id = _state.value.reminderId
        if (id == 0L) return null
        // Snapshot before deleting so undo can re-insert the exact same row.
        val snapshot = repo.getReminder(id)
        // Cancel-then-delete as one mutex-guarded step so a concurrent alarm fire
        // can't re-arm the reminder between the cancel and the delete.
        engine.deleteReminderAndCancel(id)
        // Deleting a RoomAfter reminder may make the room-check alarm pointless
        // (or move the next window); recompute it.
        roomChecks.rearm()
        return snapshot
    }

    /**
     * Save used when leaving the editor via back/close (the editor saves on
     * exit, like the group editor). Skips a brand-new reminder the user never
     * touched — opening "+" and backing straight out must not create a junk
     * "Reminder" row.
     */
    suspend fun saveOnExit(): Boolean {
        val s = _state.value
        if (s.reminderId == 0L && s.name.isBlank() && s.nlInput.isBlank()) return false
        // Opening an existing reminder and backing out without changing anything
        // is not an edit: don't save it (a save re-arms, re-records history and
        // re-checks rooms for nothing).
        if (s.reminderId != 0L && !hasChanges(s)) return false
        return save()
    }

    /** Whether [s] differs from the reminder as loaded in anything a save would persist. */
    private fun hasChanges(s: EditState): Boolean {
        val r = loadedReminder ?: return true
        val loaded = loadedState ?: return true
        if (r.id != s.reminderId) return true
        val name = s.name.ifBlank { ctx.getString(R.string.default_reminder_name) }
        return name != r.name ||
            s.groupId != r.groupId ||
            buildSchedule(s) != r.schedule ||
            s.simpleVibration != r.simpleVibration ||
            vibrationPatternFor(s) != r.vibrationPattern ||
            (s.isCalendarReminder && (s.bufferMin != loaded.bufferMin || s.location.trim() != loaded.location.trim()))
    }

    // Persist the arranged pattern only for a regular reminder; an escalating
    // one keeps a null pattern so toggling the mode is lossless on the row.
    private fun vibrationPatternFor(s: EditState): VibrationPattern? = if (s.simpleVibration) {
        s.vibrationPattern.takeIf { it.isNotEmpty() }?.let { VibrationPattern(it) } ?: VibrationPattern.DEFAULT
    } else null

    /**
     * Persists the edit. Returns false (without saving) when the state can't
     * form a valid schedule — currently only a ROOM reminder with no room,
     * which the editor surfaces by showing the create-a-room hint.
     */
    suspend fun save(): Boolean {
        val s = _state.value
        val schedule = buildSchedule(s) ?: return false
        val now = System.currentTimeMillis()
        val existing = if (s.reminderId != 0L) repo.getReminder(s.reminderId) else null
        // Recompute the next fire from the schedule, carrying the existing
        // completion history. A fixed-anchor IntervalFromStart ignores it (its
        // grid is derived from the start date), but an anchorless legacy interval
        // row still needs it: passing null there would re-step the cadence from
        // `now` on every edit, so merely renaming or regrouping the reminder would
        // shift its fire time. A new reminder (existing == null) has no history.
        val nextFire = schedule.nextFireFrom(now, existing?.lastCompletedAt)
        val name = s.name.ifBlank { ctx.getString(R.string.default_reminder_name) }
        // Persist + (re-)arm as one mutex-guarded step. Doing saveReminder outside
        // the engine lock (as before) let a concurrent alarm fire observe the new
        // trigger against the old escalation row, or slip between the cancel and the
        // re-arm. saveReminderAndArm closes that window. With the schedule unchanged
        // it keeps the occurrence already armed (and its live escalation) instead
        // of the nextFire derived here.
        val pattern = vibrationPatternFor(s)
        engine.saveReminderAndArm(
            id = s.reminderId,
            groupId = s.groupId,
            name = name,
            schedule = schedule,
            nextFireAt = nextFire,
            lastCompletedAt = existing?.lastCompletedAt,
            createdAt = existing?.createdAt ?: now,
            simpleVibration = s.simpleVibration,
            vibrationPattern = pattern,
        )
        // A saved/edited RoomAfter reminder changes when the next room check is
        // due (and the first ever one starts the self-re-arming check chain).
        roomChecks.rearm()
        recordHistory(existing, name, schedule, nextFire, s.groupId, s.groups)
        // For a calendar-imported reminder, persist an edited buffer and location.
        // The buffer re-arms locally (no network). A changed location needs a fresh
        // traffic-aware leave-by, so kick the recompute off the save path rather than
        // blocking the screen from closing — it re-arms using the just-saved buffer.
        if (s.isCalendarReminder && s.reminderId != 0L) {
            tripSync.setTripBufferMin(s.reminderId, s.bufferMin)
            val locationChanged = tripSync.setTripLocation(s.reminderId, s.location.trim())
            if (locationChanged) viewModelScope.launch { tripSync.recompute(s.reminderId) }
        }
        return true
    }

    private fun recordHistory(
        existing: app.nock.android.domain.model.Reminder?,
        name: String,
        schedule: Schedule,
        nextFire: Long?,
        groupId: Long,
        groups: List<Group>,
    ) {
        val groupName = groups.firstOrNull { it.id == groupId }?.name
        if (existing == null) {
            history.created(name, groupName, schedule, nextFire)
            return
        }
        val changes = buildList {
            if (existing.name != name) add("name \"${existing.name}\" → \"$name\"")
            if (existing.groupId != groupId) {
                val oldGroup = groups.firstOrNull { it.id == existing.groupId }?.name
                    ?: existing.groupId.toString()
                add("group ${oldGroup} → ${groupName ?: groupId}")
            }
            if (existing.schedule != schedule) {
                add("schedule ${history.describeSchedule(existing.schedule)} → ${history.describeSchedule(schedule)}")
            }
        }
        history.modified(name, changes)
    }

    private fun buildSchedule(s: EditState): Schedule? = when (s.scheduleType) {
        ScheduleKind.ONESHOT -> Schedule.OneShot(s.oneShotMs)
        ScheduleKind.DAILY -> Schedule.Daily(s.dailyTimesMinutes)
        ScheduleKind.WEEKLY -> Schedule.Weekly(s.weeklyDays, s.weeklyTimesMinutes)
        ScheduleKind.MONTHLY -> Schedule.Monthly(s.monthlyDay, s.monthlyTimeMinutes)
        ScheduleKind.INTERVAL -> {
            val interval = s.intervalHours * 3_600_000L
            // The cadence is anchored on a fixed start date. When the user didn't
            // pick one, anchor the grid at the first fire (now + interval) so the
            // schedule has a concrete origin and never drifts with completions.
            val legacy = loadedReminder?.schedule as? Schedule.IntervalFromStart
            if (s.intervalStartMs == null && legacy != null && legacy.startAtMs == null &&
                legacy.intervalMs == interval
            ) {
                // An anchorless legacy interval left as it was stays as it was:
                // anchoring it at "now + interval" on every save would move it.
                legacy
            } else {
                val anchor = s.intervalStartMs ?: (System.currentTimeMillis() + interval)
                Schedule.IntervalFromStart(interval, anchor)
            }
        }
        // An unlock reminder that stays one keeps its arming time: re-arming it on
        // every save would make it a different schedule (dropping an escalation
        // already running since the last unlock) for a mere rename.
        ScheduleKind.ON_UNLOCK -> loadedReminder?.schedule as? Schedule.OnUnlock
            ?: Schedule.OnUnlock(System.currentTimeMillis())
        ScheduleKind.ROOM -> s.roomId?.let {
            Schedule.RoomAfter(it, s.roomAfterMinutes, s.roomFallbackMin * 60_000L, s.roomGraceMin * 60_000L)
        }
    }

    companion object {
        private const val AI_DEBOUNCE_MS = 800L

        // Per-reminder trip buffer bounds (minutes), shared with the editor's slider.
        const val MIN_TRIP_BUFFER_MIN = 5
        const val MAX_TRIP_BUFFER_MIN = 120
        const val DEFAULT_TRIP_BUFFER_MIN = 30

        // Fallback deadline bounds for room reminders (minutes after start).
        const val MIN_ROOM_FALLBACK_MIN = 5
        const val MAX_ROOM_FALLBACK_MIN = MAX_TRIP_BUFFER_MIN
        const val DEFAULT_ROOM_FALLBACK_MIN = 60

        // Dwell guard bounds for room reminders (minutes in the room before
        // ringing). 0 disables the wait and fires on first detection.
        const val MIN_ROOM_GRACE_MIN = 0
        const val MAX_ROOM_GRACE_MIN = 30
        const val DEFAULT_ROOM_GRACE_MIN = 5
    }
}
