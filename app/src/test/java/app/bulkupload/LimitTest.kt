package app.bulkupload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class LimitTest {
    private val israel = ZoneId.of("Asia/Jerusalem")
    private fun at(s: String) = Instant.parse(s)

    @Test fun projectQuotaEndsAtPacificMidnight() {
        assertEquals(at("2027-01-02T08:00:00Z"), Limit.starting(LimitKind.PROJECT, at("2027-01-01T12:00:00Z")).until)
        // still the previous day in California
        assertEquals(at("2027-01-01T08:00:00Z"), Limit.starting(LimitKind.PROJECT, at("2027-01-01T07:59:00Z")).until)
        // summer time, and the 23-hour day it starts on
        assertEquals(at("2027-07-02T07:00:00Z"), Limit.starting(LimitKind.PROJECT, at("2027-07-01T12:00:00Z")).until)
        assertEquals(at("2027-03-15T07:00:00Z"), Limit.starting(LimitKind.PROJECT, at("2027-03-14T08:30:00Z")).until)
    }

    @Test fun showsLocalTimeAndWhatIsLeft() {
        val limit = Limit(LimitKind.PROJECT, at("2027-01-02T08:00:00Z"))
        fun left(now: String) = limit.describe(at(now), israel)
        assertEquals("ההגבלה מסתיימת מחר ב-10:00 (בעוד 20 שעות).", left("2027-01-01T12:00:00Z"))
        assertEquals("ההגבלה מסתיימת היום ב-10:00 (בעוד שעתיים ו-5 דקות).", left("2027-01-02T05:55:00Z"))
        assertEquals("ההגבלה מסתיימת היום ב-10:00 (בעוד שעה ודקה).", left("2027-01-02T06:59:00Z"))
        assertEquals("ההגבלה מסתיימת היום ב-10:00 (בעוד דקה).", left("2027-01-02T07:59:50Z"))
        assertTrue(left("2027-01-02T08:00:00Z").contains("אפשר לנסות להעלות שוב"))
    }

    @Test fun channelLimitIsPresentedAsAnEstimate() {
        val now = at("2027-01-01T12:00:00Z")
        val limit = Limit.starting(LimitKind.CHANNEL, now)
        assertEquals(at("2027-01-02T12:00:00Z"), limit.until)
        assertTrue(limit.describe(now, israel).contains("לפי הערכה"))
    }
}
