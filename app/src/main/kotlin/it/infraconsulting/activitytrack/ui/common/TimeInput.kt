/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.common

import it.infraconsulting.activitytrack.domain.time.atMinute
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/* ISO date (yyyy-mm-dd) or null. */
fun parseDate(s: String): LocalDate? =
	try {
		LocalDate.parse(s.trim())
	} catch (e: DateTimeParseException) {
		null
	}

/*
 * Local [startMin]..[endMin] on [date] as UTC epoch ms; an end before the
 * start falls on the next day (night segments, e.g. 22:00-01:30), midnight to
 * midnight is the whole day. Any other pair of equal times is an empty range,
 * which the repository refuses: taken as the next day it made 24 hours.
 */
fun localRange(date: LocalDate, startMin: Int, endMin: Int, zone: ZoneId): Pair<Long, Long> {
	val endDay = if (endMin < startMin || (startMin == 0 && endMin == 0)) date.plusDays(1) else date
	return date.atMinute(startMin, zone).toEpochMilli() to endDay.atMinute(endMin, zone).toEpochMilli()
}

/*
 * The range typed over a recorded [startMs]..[endMs]. The fields show whole
 * minutes and no end day, so what the user left alone keeps its recorded
 * instant (its seconds, its day): opened and saved, a segment stays as it is,
 * even one within a minute or longer than a day. A new date alone moves it whole.
 */
fun editedRange(startMs: Long, endMs: Long, date: LocalDate, startMin: Int, endMin: Int, zone: ZoneId): Pair<Long, Long> {
	val start = Instant.ofEpochMilli(startMs).atZone(zone)
	val end = Instant.ofEpochMilli(endMs).atZone(zone)
	val sameDate = date == start.toLocalDate()
	val sameStart = startMin == start.hour * 60 + start.minute
	val sameEnd = endMin == end.hour * 60 + end.minute
	if (sameStart && sameEnd) {
		if (sameDate)
			return startMs to endMs
		val days = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate())
		return date.atTime(start.toLocalTime()).atZone(zone).toInstant().toEpochMilli() to
			date.plusDays(days).atTime(end.toLocalTime()).atZone(zone).toInstant().toEpochMilli()
	}
	val (from, to) = localRange(date, startMin, endMin, zone)
	val newStart = if (sameDate && sameStart) startMs else from
	return newStart to (if (sameDate && sameEnd && endMs > newStart) endMs else to)
}

/* The start typed over a recorded [startMs]: the same date and minute keep its instant. */
fun editedStart(startMs: Long, date: LocalDate, startMin: Int, zone: ZoneId): Long {
	val start = Instant.ofEpochMilli(startMs).atZone(zone)
	return if (date == start.toLocalDate() && startMin == start.hour * 60 + start.minute) startMs else date.atMinute(startMin, zone).toEpochMilli()
}

/* "HH:MM" of [ms] in [zone]. */
fun clockOf(ms: Long, zone: ZoneId): String {
	val t = Instant.ofEpochMilli(ms).atZone(zone).toLocalTime()
	return formatMin(t.hour * 60 + t.minute)
}

/* Duration in ms as H:MM. */
fun hmOf(ms: Long): String {
	/* a start a little ahead of the clock (another device, a moved time) reads 0:00, never "-1:-9" */
	val min = maxOf(0L, ms) / 60_000
	return "%d:%02d".format(min / 60, min % 60)
}
