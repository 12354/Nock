package app.nock.android.domain.escalation

import app.nock.android.alarm.AlarmScheduler
import app.nock.android.data.NockRepository
import app.nock.android.data.SettingsRepository
import app.nock.android.data.dao.CalendarTripDao
import app.nock.android.data.entity.ActiveEscalationEntity
import app.nock.android.data.json.ChainJson
import app.nock.android.domain.model.EscalationChain
import app.nock.android.domain.model.Group
import app.nock.android.domain.model.Reminder
import app.nock.android.domain.model.Schedule
import app.nock.android.domain.model.StageConfig
import app.nock.android.domain.model.StageType
import app.nock.android.history.AlarmHistoryLogger
import app.nock.android.notif.NotificationPresenter
import app.nock.android.telegram.TelegramResult
import app.nock.android.telegram.TelegramSender
import io.mockk.coEvery
import io.mockk.mockk
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Convenience epoch-millis builder mirroring ScheduleTest.ms() for readable dates. */
fun epochMs(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0): Long =
    LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

const val MIN = 60_000L

/** Fixed "current time" used as the baseline wall clock in most tests. */
val NOW: Long = epochMs(2026, 5, 30, 9, 0)

/**
 * The chain most engine tests run on, declared here with explicit offsets so the
 * tests document the exact timing they exercise. NOT the production default
 * (DefaultChain.CHAIN, whose stages all sit at or before the trigger): this one
 * has a single lead-in stage and the rest after the trigger, which exercises both
 * sides. Tests whose behaviour depends on the production shape use
 * DefaultChain.CHAIN explicitly.
 *   SILENT      @ -10 min (pre-trigger)
 *   TELEGRAM    @  +5 min
 *   ALARM_VIBRATE @ +8 min
 *   ALARM       @ +10 min (last)
 *   repeat       = 10 min
 */
val TEST_CHAIN = EscalationChain(
    stages = listOf(
        StageConfig(StageType.SILENT, -10 * MIN),
        StageConfig(StageType.TELEGRAM, 5 * MIN),
        StageConfig(StageType.ALARM_VIBRATE, 8 * MIN),
        StageConfig(StageType.ALARM, 10 * MIN),
    ),
    repeatIntervalMs = 10 * MIN
)

const val GROUP_ID = 7L
const val REMINDER_ID = 42L

fun group(
    id: Long = GROUP_ID,
    overrideChain: EscalationChain? = null,
    pausedUntilMs: Long? = null,
    telegramSilentMirror: Boolean = false,
): Group = Group(
    id = id,
    name = "Group $id",
    color = 0,
    icon = "bell",
    overrideChain = overrideChain,
    pausedUntilMs = pausedUntilMs,
    telegramSilentMirror = telegramSilentMirror,
)

fun reminder(
    id: Long = REMINDER_ID,
    groupId: Long = GROUP_ID,
    schedule: Schedule = Schedule.Daily(listOf(9 * 60)),
    nextFireAt: Long? = null,
    lastCompletedAt: Long? = null,
    createdAt: Long = NOW,
    simpleVibration: Boolean = false,
    vibrationPattern: app.nock.android.domain.model.VibrationPattern? = null,
): Reminder = Reminder(
    id = id,
    groupId = groupId,
    name = "Reminder $id",
    schedule = schedule,
    nextFireAt = nextFireAt,
    lastCompletedAt = lastCompletedAt,
    createdAt = createdAt,
    simpleVibration = simpleVibration,
    vibrationPattern = vibrationPattern,
)

/** Build an active-escalation row already serialized with [chain]. */
fun activeEntity(
    id: Long = 1L,
    reminderId: Long = REMINDER_ID,
    startedAtMs: Long = NOW,
    nextStageIndex: Int,
    nextFireAtMs: Long,
    chain: EscalationChain = TEST_CHAIN,
    sentTelegramMessageIdsCsv: String = "",
): ActiveEscalationEntity = ActiveEscalationEntity(
    id = id,
    reminderId = reminderId,
    startedAtMs = startedAtMs,
    nextStageIndex = nextStageIndex,
    nextFireAtMs = nextFireAtMs,
    chainSnapshotJson = ChainJson.encode(chain),
    repeatIntervalMs = chain.repeatIntervalMs,
    sentTelegramMessageIdsCsv = sentTelegramMessageIdsCsv,
)

/**
 * Wires an [EscalationEngine] with relaxed MockK mocks for the final-class
 * collaborators, a real in-memory DAO, and a [FakeTimeSource]. Returns the
 * engine plus the handles tests assert against.
 */
class EngineHarness(now: Long = NOW) {
    val clock = FakeTimeSource(now)
    val dao = FakeActiveEscalationDao()
    val pendingDeletionDao = FakePendingTelegramDeletionDao()
    val repo: NockRepository = mockk(relaxed = true)
    val settings: SettingsRepository = mockk(relaxed = true)
    val scheduler: AlarmScheduler = mockk(relaxed = true)
    val notifier: NotificationPresenter = mockk(relaxed = true)
    val telegram: TelegramSender = mockk(relaxed = true)
    val history: AlarmHistoryLogger = mockk(relaxed = true)
    val calendarTripDao: CalendarTripDao = mockk(relaxed = true)
    val bluetoothPause = FakeBluetoothPauseGate()

    val engine = app.nock.android.domain.escalation.EscalationEngine(
        repo, dao, settings, scheduler, notifier, telegram, clock, history, pendingDeletionDao,
        calendarTripDao, bluetoothPause
    )

    init {
        // Sensible defaults; individual tests override as needed.
        coEvery { settings.getStageChain() } returns TEST_CHAIN
        // "Pause all" off unless a test turns it on.
        coEvery { settings.getGlobalPauseUntil() } returns null
        coEvery { repo.effectiveChain(any()) } returns TEST_CHAIN
        // Non-trip reminders by default: no trip row, so the group chain is used.
        coEvery { calendarTripDao.getByReminderId(any()) } returns null
        coEvery { telegram.send(any(), any()) } returns TelegramResult(ok = true, messageId = null)
        coEvery { telegram.deleteMessage(any()) } returns true
    }

    /** Stub a single reminder + its group lookup. */
    fun stubReminderAndGroup(reminder: Reminder, group: Group) {
        coEvery { repo.getReminder(reminder.id) } returns reminder
        coEvery { repo.getGroup(group.id) } returns group
    }
}
