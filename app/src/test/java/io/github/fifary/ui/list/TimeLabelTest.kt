package io.github.fifary.ui.list

import io.github.fifary.ui.S
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class TimeLabelTest {
    @Test fun yesterdayFollowsLocalDateAcrossDaylightSavingTime() {
        val zone = ZoneId.of("America/New_York")
        fun epoch(value: String) = ZonedDateTime.parse(value).toInstant().toEpochMilli()
        val now = epoch("2026-03-09T00:15:00-04:00")
        val at = epoch("2026-03-08T01:15:00-05:00")
        assertEquals(S("昨天") + " 01:15", timeLabel(at, now, zone))
    }
}
