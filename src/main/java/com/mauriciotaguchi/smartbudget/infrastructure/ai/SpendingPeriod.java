package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Optional;

/** Calendar boundaries matching the UTC values stored in occurred_at. */
record SpendingPeriod(LocalDate startInclusive, LocalDate endExclusive) {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MM/uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    static Optional<SpendingPeriod> parse(String text, LocalDate today) {
        try {
            SpendingPeriod result = switch (text) {
                case "hoje" -> day(today);
                case "ontem" -> day(today.minusDays(1));
                case "este mes", "neste mes", "esse mes", "nesse mes", "mes atual", "no mes atual", "no mes" ->
                        month(YearMonth.from(today));
                case "mes passado", "no mes passado", "mes anterior", "no mes anterior" ->
                        month(YearMonth.from(today).minusMonths(1));
                default -> {
                    String date = text.replaceFirst("^(?:em |no dia |dia )", "");
                    if (date.matches("[0-9]{2}/[0-9]{2}/[0-9]{4}")) yield day(LocalDate.parse(date, DAY));
                    if (date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) yield day(LocalDate.parse(date));
                    String month = text.replaceFirst("^(?:em |no mes de )", "");
                    if (month.matches("[0-9]{2}/[0-9]{4}")) yield month(YearMonth.parse(month, MONTH));
                    if (month.matches("[0-9]{4}-[0-9]{2}")) yield month(YearMonth.parse(month));
                    yield null;
                }
            };
            return Optional.ofNullable(result).filter(range -> range.startInclusive().getYear() > 0);
        } catch (DateTimeException invalidDate) {
            return Optional.empty();
        }
    }

    private static SpendingPeriod day(LocalDate day) {
        return new SpendingPeriod(day, day.plusDays(1));
    }

    private static SpendingPeriod month(YearMonth month) {
        return new SpendingPeriod(month.atDay(1), month.plusMonths(1).atDay(1));
    }

    String label() {
        LocalDate last = endExclusive.minusDays(1);
        return startInclusive.equals(last) ? "em " + DAY.format(startInclusive) + " (UTC)"
                : "de " + DAY.format(startInclusive) + " a " + DAY.format(last) + " (UTC)";
    }
}
