package com.example.mediacenter.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 快照年龄判定(与新版 HomeSnapshotStore.evaluate 同口径):10 分钟 stale、30 天硬上限、负年龄丢弃。 */
class HomeSnapshotEvaluateTest {

    private val snapshot = HomeSnapshot(provider = "bilibili")
    private val now = 1_700_000_000_000L
    private val minute = 60_000L
    private val day = 24 * 60 * minute

    @Test
    fun `新鲜快照不过期不stale`() {
        val loaded = HomeSnapshotStore.evaluate(now - minute, now, snapshot)
        assertNotNull(loaded)
        assertEquals(false, loaded!!.stale)
    }

    @Test
    fun `超过10分钟标记stale但仍展示`() {
        val loaded = HomeSnapshotStore.evaluate(now - 11 * minute, now, snapshot)
        assertNotNull(loaded)
        assertTrue(loaded!!.stale)
    }

    @Test
    fun `30天内仍可用_超过30天丢弃`() {
        assertNotNull(HomeSnapshotStore.evaluate(now - 29 * day, now, snapshot))
        assertNull(HomeSnapshotStore.evaluate(now - 31 * day, now, snapshot))
    }

    @Test
    fun `负年龄(时钟回拨)直接丢弃`() {
        assertNull(HomeSnapshotStore.evaluate(now + minute, now, snapshot))
    }
}
