package app.bulkupload

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class LimitKind(val reason: String) {
    /** The Google Cloud project's quota. Documented to reset at midnight Pacific time. */
    PROJECT("המכסה היומית של גוגל הסתיימה."),

    /** YouTube's own cap on the channel. YouTube only says to try again in 24 hours. */
    CHANNEL("הערוץ הגיע למגבלת ההעלאות היומית של יוטיוב."),
}

data class Limit(val kind: LimitKind, val until: Instant) {
    /** e.g. "ההגבלה מסתיימת מחר ב-10:00 (בעוד 5 שעות ו-12 דקות)" */
    fun describe(now: Instant, zone: ZoneId): String {
        if (!until.isAfter(now)) return "ההגבלה היומית אמורה להיות כבר מאחורינו. אפשר לנסות להעלות שוב."
        val end = until.atZone(zone)
        val day = when (ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), end.toLocalDate())) {
            0L -> "היום"
            1L -> "מחר"
            else -> "ב-" + end.format(DateTimeFormatter.ofPattern("d.M"))
        }
        val time = end.format(DateTimeFormatter.ofPattern("HH:mm"))
        // Rounded up, so that it never says 0 minutes while the limit still holds.
        val minutes = Duration.between(now, until).plusSeconds(59).toMinutes()
        val left = listOfNotNull(hours(minutes / 60), minutes(minutes % 60)).joinToString(" ו-")
            .replace("ו-דקה", "ודקה")
        return when (kind) {
            LimitKind.PROJECT -> "ההגבלה מסתיימת $day ב-$time (בעוד $left)."
            LimitKind.CHANNEL -> "לפי הערכה, ההגבלה תסתיים עד $day ב-$time (בעוד $left). יוטיוב לא מוסר שעה מדויקת."
        }
    }

    private fun hours(n: Long) = when (n) { 0L -> null; 1L -> "שעה"; 2L -> "שעתיים"; else -> "$n שעות" }
    private fun minutes(n: Long) = when (n) { 0L -> null; 1L -> "דקה"; else -> "$n דקות" }

    companion object {
        fun starting(kind: LimitKind, now: Instant) = Limit(
            kind,
            when (kind) {
                LimitKind.PROJECT -> ZoneId.of("America/Los_Angeles").let { pacific ->
                    now.atZone(pacific).toLocalDate().plusDays(1).atStartOfDay(pacific).toInstant()
                }
                LimitKind.CHANNEL -> now.plus(24, ChronoUnit.HOURS)
            },
        )
    }
}
