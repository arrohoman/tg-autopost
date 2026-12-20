package autopost.core.domain

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupsTest {
    private val start = Instant.parse("2026-11-01T03:00:00Z")

    private fun daily(days: Long, hour: Long = 0, kind: BackupKind = BackupKind.DAILY): BackupFile {
        val at = start.plus(Duration.ofDays(days)).plus(Duration.ofHours(hour))
        return BackupFile(BackupRotation.fileName(at, kind), kind, at)
    }

    @Test
    fun `seven daily, four weekly and three pre-update backups are kept`() {
        val all = (0L until 60L).map { daily(it) } + (0L until 5L).map { daily(it * 10, 1, BackupKind.PRE_UPDATE) }
        val kept = BackupRotation.keep(all)
        val days = (53L until 60L).map { daily(it).name }
        assertTrue(kept.containsAll(days), "the last 7 days")
        val updates = listOf(20L, 30L, 40L).map { daily(it, 1, BackupKind.PRE_UPDATE).name }
        assertTrue(kept.containsAll(updates))
        assertFalse(daily(0, 1, BackupKind.PRE_UPDATE).name in kept)
        assertEquals(7 + 2 + 3, kept.size, "of the 4 weekly backups, the newest 2 weeks fall inside the last 7 days")
    }

    @Test
    fun `only the newest backup of a day counts as that day's`() {
        val morning = daily(0)
        val evening = daily(0, 12)
        assertEquals(setOf(evening.name), BackupRotation.keep(listOf(morning, evening)))
    }

    @Test
    fun `names carry the time and the reason, and parse back`() {
        val name = BackupRotation.fileName(start, BackupKind.PRE_UPDATE)
        assertEquals("autopost-20261101-030000-pre-update.apbk", name)
        assertEquals(BackupFile(name, BackupKind.PRE_UPDATE, start), BackupRotation.parse(name))
        assertNull(BackupRotation.parse("notes.txt"))
    }

    @Test
    fun `a daily backup is due after a day and a test restore after a month`() {
        assertTrue(BackupRotation.dailyDue(null, start))
        assertFalse(BackupRotation.dailyDue(start, start.plus(Duration.ofHours(23))))
        assertTrue(BackupRotation.dailyDue(start, start.plus(Duration.ofDays(1))))
        assertFalse(BackupRotation.testRestoreDue(start, start.plus(Duration.ofDays(29))))
        assertTrue(BackupRotation.testRestoreDue(start, start.plus(Duration.ofDays(30))))
    }

    @Test
    fun `a backup password is long and not only letters`() {
        assertFalse(BackupPasswords.isStrongEnough("short1".toCharArray()))
        assertFalse(BackupPasswords.isStrongEnough("onlylettershere".toCharArray()))
        assertTrue(BackupPasswords.isStrongEnough("winter-coins-2026".toCharArray()))
    }

    @Test
    fun `posting stays off until every checklist item passes`() {
        val all = ChecklistFacts(true, true, true, true, true, true, true, true, true, true)
        assertTrue(FirstRunChecklist.complete(all))
        assertEquals(ChecklistItem.entries.toSet(), FirstRunChecklist.status(all).keys)
        assertFalse(FirstRunChecklist.complete(all.copy(backupsReady = false)))
        assertFalse(FirstRunChecklist.complete(all.copy(termsAccepted = false)))
        assertEquals(
            listOf(ChecklistItem.HELPER),
            FirstRunChecklist.status(all.copy(helperPresent = false)).filterValues {
                !it
            }.keys.toList(),
        )
    }
}
