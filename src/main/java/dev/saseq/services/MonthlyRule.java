package dev.saseq.services;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Monthly repeats for scheduled messages: a day of the month ("monthly:15"), its last day
 * ("monthly:last"), or a weekday counted from the start or the end ("monthly:1st-mon",
 * "monthly:last-tue", "monthly:2nd-last-tue"). Pure date rules, so they can be tested alone.
 */
public final class MonthlyRule {

    private MonthlyRule() {}

    /** True when this repeat setting is a monthly one (as typed or as stored). */
    public static boolean isMonthly(String repeat) {
        return repeat != null && repeat.trim().toLowerCase().startsWith("monthly");
    }

    /**
     * Reads what a person typed ("monthly: last Tuesday", "monthly:2nd-last-tue", "monthly 15th")
     * and returns the stored form, such as {@code monthly:last-tue} or {@code monthly:15}.
     */
    public static String parse(String repeat) {
        String r = repeat.trim().toLowerCase().replaceFirst("^monthly", "")
                .replaceAll("[:,_]", " ").replace("-", " ").replaceAll("\\b(on|the|of|month|each|every|day|to)\\b", " ")
                .trim().replaceAll("\\s+", " ");
        IllegalArgumentException bad = new IllegalArgumentException("Monthly repeats look like monthly:15, monthly:last, "
                + "monthly:1st-mon, monthly:last-tue or monthly:2nd-last-tue");
        if (r.isEmpty()) {
            throw bad;
        }
        if (r.matches("\\d{1,2}(st|nd|rd|th)?")) {
            int day = Integer.parseInt(r.replaceAll("\\D", ""));
            if (day < 1 || day > 31) {
                throw bad;
            }
            return "monthly:" + day;
        }
        if (r.equals("last")) {
            return "monthly:last";
        }
        String[] words = r.split(" ");
        String dow = dow(words[words.length - 1]);
        if (dow == null || words.length < 2 || words.length > 3) {
            throw bad;
        }
        String ordinal = ordinal(words[0]);
        if (ordinal == null) {
            throw bad;
        }
        if (words.length == 3) {
            // "2nd last tue" / "second last tue": only the second-to-last form is offered
            if (!ordinal.equals("2nd") || !words[1].equals("last")) {
                throw bad;
            }
            return "monthly:2nd-last-" + dow;
        }
        return "monthly:" + ordinal + "-" + dow;
    }

    private static String ordinal(String w) {
        return switch (w) {
            case "1st", "first", "1" -> "1st";
            case "2nd", "second", "2" -> "2nd";
            case "3rd", "third", "3" -> "3rd";
            case "4th", "fourth", "4" -> "4th";
            case "5th", "fifth", "5" -> "5th";
            case "last" -> "last";
            default -> null;
        };
    }

    private static String dow(String w) {
        if (w.length() < 3) {
            return null;
        }
        for (DayOfWeek d : DayOfWeek.values()) {
            if (d.name().toLowerCase().startsWith(w.substring(0, 3))) {
                return d.name().substring(0, 3).toLowerCase();
            }
        }
        return null;
    }

    private static DayOfWeek day(String three) {
        for (DayOfWeek d : DayOfWeek.values()) {
            if (d.name().toLowerCase().startsWith(three)) {
                return d;
            }
        }
        throw new IllegalArgumentException("Unknown weekday " + three);
    }

    /** The date this stored rule falls on in the given month, or null when the month has none (a 5th Monday). */
    static LocalDate dateIn(String spec, YearMonth month) {
        String rule = spec.substring("monthly:".length());
        if (rule.matches("\\d+")) {
            return month.atDay(Math.min(Integer.parseInt(rule), month.lengthOfMonth()));
        }
        if (rule.equals("last")) {
            return month.atEndOfMonth();
        }
        int cut = rule.lastIndexOf('-');
        String ordinal = rule.substring(0, cut);
        DayOfWeek dow = day(rule.substring(cut + 1));
        if (ordinal.equals("last") || ordinal.equals("2nd-last")) {
            LocalDate d = month.atEndOfMonth();
            while (d.getDayOfWeek() != dow) {
                d = d.minusDays(1);
            }
            return ordinal.equals("last") ? d : d.minusDays(7);
        }
        int n = Integer.parseInt(ordinal.substring(0, 1));
        LocalDate d = month.atDay(1);
        while (d.getDayOfWeek() != dow) {
            d = d.plusDays(1);
        }
        d = d.plusWeeks(n - 1L);
        return YearMonth.from(d).equals(month) ? d : null;
    }

    /** The next moment after {@code afterMillis} on which this stored rule fires at {@code time} local. */
    public static long next(String spec, LocalTime time, ZoneId zone, long afterMillis) {
        YearMonth month = YearMonth.from(ZonedDateTime.ofInstant(Instant.ofEpochMilli(afterMillis), zone));
        for (int i = 0; i < 60; i++) {
            LocalDate date = dateIn(spec, month.plusMonths(i));
            if (date != null) {
                long at = ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli();
                if (at > afterMillis) {
                    return at;
                }
            }
        }
        throw new IllegalStateException("No next monthly occurrence found for " + spec);
    }
}
