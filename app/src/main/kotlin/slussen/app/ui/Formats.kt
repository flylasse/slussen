package slussen.app.ui

import slussen.core.port.BankAccountType
import slussen.pluginapi.value.Amount
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * How the screens show amounts, times and kinds. Every time is shown in the device's local time (UC-008 BR-008,
 * NFR-018): the [zone] is the device's, taken once by the composition root.
 */
class Formats(val zone: ZoneId) {
    private val time = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val dayAndTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
    private val dayOfYear = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)
    private val money = DecimalFormat("#,##0.00", DecimalFormatSymbols(Locale.ROOT))

    /** An amount in thousandths of the currency unit, with two decimals, a minus sign for an outflow. */
    fun amount(amount: Amount): String =
        money.format(BigDecimal.valueOf(amount.thousandths, 3).setScale(2, RoundingMode.HALF_EVEN)).replace("-", "−")

    /** A difference, with a plus sign when positive. */
    fun difference(amount: Amount): String = (if (amount.thousandths > 0) "+" else "") + amount(amount)

    fun time(instant: Instant): String = time.format(instant.atZone(zone))

    fun dateTime(instant: Instant): String = dateTime.format(instant.atZone(zone))

    fun date(instant: Instant): String = date.format(instant.atZone(zone))

    /**
     * A time as the balance and status lines show it (UX-08, `budget.html#household`): the time alone on the day of
     * [now], with the day while that is unambiguous ("10-13 18:40", see [dayAlone]), and with the whole date before that.
     */
    fun moment(instant: Instant, now: Instant): String {
        val at = instant.atZone(zone)
        val today = now.atZone(zone)
        return when {
            at.toLocalDate() == today.toLocalDate() -> time.format(at)
            dayAlone(at.toLocalDate(), today.toLocalDate()) -> dayAndTime.format(at)
            else -> dateTime.format(at)
        }
    }

    /** A date as the list of a Bank Account shows it: the day alone while that is unambiguous ("10-14", see [dayAlone]), the whole date otherwise. */
    fun day(date: LocalDate, today: LocalDate): String = if (dayAlone(date, today)) dayOfYear.format(date) else this.date.format(date)

    // UC-008 BR-014: Dates omit the year when unambiguous within the current or recent period and show the full year for older dates.
    /** In the year of [today], or less than a year before it, where each day of the year comes once: late December stays short in January. */
    private fun dayAlone(date: LocalDate, today: LocalDate): Boolean =
        date.year == today.year || (date.isBefore(today) && date.isAfter(today.minusYears(1)))

    /** A whole date ("2026-10-14"). */
    fun date(date: LocalDate): String = this.date.format(date)

    /** Today in the device's time zone. */
    fun today(now: Instant): LocalDate = now.atZone(zone).toLocalDate()

    fun megabytes(bytes: Long): String = String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))

    fun type(type: BankAccountType): String = type.text
}
