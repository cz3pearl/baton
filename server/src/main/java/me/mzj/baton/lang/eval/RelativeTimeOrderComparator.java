package me.mzj.baton.lang.eval;

import me.mzj.baton.lang.lex.LiteralValue;
import me.mzj.baton.lang.lex.Literals;
import me.mzj.baton.lang.syntax.SyntaxSymbols;

import java.util.List;
import java.util.Objects;

/**
 * 相对时间先后比较器（规范一、5，五、6，DEC-20261220-01 第 1 条）：
 * <ul>
 *   <li>不同事件的相对时间比较恒返回 {@link EvalResult#UNCLEAR}；</li>
 *   <li>同一事件且两边单位均非 {@code "月"} 时，以 64 位 {@code long} 按 {@code 1 周 = 7 天} 比较有符号偏移天数；</li>
 *   <li>同一事件且至少一边单位为 {@code "月"} 时，在公历 400 年全闰年周期（{@code 2000-01-01} 至 {@code 2399-12-31}，
 *       共 {@code 4,800} 个月、{@code 146,097} 个事件日期）上以 64 位无溢出序数日按对日（当月无该日取当月最后一天）全周期核验：
 *       全部满足返回 {@link EvalResult#TRUE}，全部不满足返回 {@link EvalResult#FALSE}，兼具满足与不满足返回 {@link EvalResult#UNCLEAR}。</li>
 * </ul>
 */
public final class RelativeTimeOrderComparator {

    static final int CYCLE_400Y_TOTAL_DAYS = 146_097;

    private record MonthEntry(long totalMonth, long firstDayOrdinal, int daysInMonth) {
    }

    private static final List<MonthEntry> CYCLE_400Y_MONTHS = build400YearMonthTable();

    private RelativeTimeOrderComparator() {
    }

    public static EvalResult compare(SyntaxSymbols.BinaryOp op, String leftText, String rightText) {
        Objects.requireNonNull(op, "op");
        if (op != SyntaxSymbols.BinaryOp.GTE && op != SyntaxSymbols.BinaryOp.LTE) {
            throw new IllegalArgumentException("相对时间先后比较仅支持 不低于 / 不高于: " + op);
        }
        LiteralValue.RelativeTimeLiteral lr = Literals.parseRelativeTime(leftText);
        LiteralValue.RelativeTimeLiteral rr = Literals.parseRelativeTime(rightText);
        if (!lr.event().equals(rr.event())) {
            return EvalResult.UNCLEAR;
        }

        long lSign = "后".equals(lr.direction()) ? 1L : -1L;
        long rSign = "后".equals(rr.direction()) ? 1L : -1L;
        String lUnit = lr.unit();
        String rUnit = rr.unit();
        long lAmt = lr.amount();
        long rAmt = rr.amount();

        boolean lIsMonth = "月".equals(lUnit);
        boolean rIsMonth = "月".equals(rUnit);

        if (!lIsMonth && !rIsMonth) {
            long lDays = lSign * ("周".equals(lUnit) ? lAmt * 7L : lAmt);
            long rDays = rSign * ("周".equals(rUnit) ? rAmt * 7L : rAmt);
            boolean ok = (op == SyntaxSymbols.BinaryOp.GTE) ? (lDays >= rDays) : (lDays <= rDays);
            return ok ? EvalResult.TRUE : EvalResult.FALSE;
        }

        long lDayOff = lIsMonth ? 0L : lSign * ("周".equals(lUnit) ? lAmt * 7L : lAmt);
        long rDayOff = rIsMonth ? 0L : rSign * ("周".equals(rUnit) ? rAmt * 7L : rAmt);
        long lMonthOff = lIsMonth ? lSign * lAmt : 0L;
        long rMonthOff = rIsMonth ? rSign * rAmt : 0L;

        boolean sawTrue = false;
        boolean sawFalse = false;
        boolean isGe = (op == SyntaxSymbols.BinaryOp.GTE);

        for (MonthEntry monthEntry : CYCLE_400Y_MONTHS) {
            long lFirst = 0L;
            int lMaxDay = 0;
            if (lIsMonth) {
                long lTargetTotMonth = monthEntry.totalMonth() + lMonthOff;
                long lTargetYear = Math.floorDiv(lTargetTotMonth, 12L);
                int lTargetMonth = (int) Math.floorMod(lTargetTotMonth, 12L) + 1;
                lFirst = toOrdinalDay(lTargetYear, lTargetMonth, 1);
                lMaxDay = daysInMonth(lTargetYear, lTargetMonth);
            }

            long rFirst = 0L;
            int rMaxDay = 0;
            if (rIsMonth) {
                long rTargetTotMonth = monthEntry.totalMonth() + rMonthOff;
                long rTargetYear = Math.floorDiv(rTargetTotMonth, 12L);
                int rTargetMonth = (int) Math.floorMod(rTargetTotMonth, 12L) + 1;
                rFirst = toOrdinalDay(rTargetYear, rTargetMonth, 1);
                rMaxDay = daysInMonth(rTargetYear, rTargetMonth);
            }

            long firstOrd = monthEntry.firstDayOrdinal();
            int dim = monthEntry.daysInMonth();
            for (int d = 1; d <= dim; d++) {
                long baseOrd = firstOrd + (d - 1);
                long tl = lIsMonth
                        ? (lFirst + (Math.min(d, lMaxDay) - 1))
                        : (baseOrd + lDayOff);
                long tr = rIsMonth
                        ? (rFirst + (Math.min(d, rMaxDay) - 1))
                        : (baseOrd + rDayOff);

                boolean cond = isGe ? (tl >= tr) : (tl <= tr);
                if (cond) {
                    sawTrue = true;
                } else {
                    sawFalse = true;
                }
                if (sawTrue && sawFalse) {
                    return EvalResult.UNCLEAR;
                }
            }
        }

        return sawTrue ? EvalResult.TRUE : EvalResult.FALSE;
    }

    /**
     * 64 位有符号整数无溢出公历序数日（Howard Hinnant {@code days_from_civil} 算法，支持任意正负年份）。
     */
    static long toOrdinalDay(long year, int month, int day) {
        long yAdj = year - (month <= 2 ? 1L : 0L);
        long era = Math.floorDiv(yAdj, 400L);
        long yoe = yAdj - era * 400L;
        int mp = month + (month > 2 ? -3 : 9);
        long doy = (153L * mp + 2L) / 5L + day - 1L;
        long doe = yoe * 365L + yoe / 4L - yoe / 100L + doy;
        return era * 146_097L + doe;
    }

    static boolean isLeapYear(long year) {
        return Math.floorMod(year, 4L) == 0L
                && (Math.floorMod(year, 100L) != 0L || Math.floorMod(year, 400L) == 0L);
    }

    static int daysInMonth(long year, int month) {
        return switch (month) {
            case 2 -> isLeapYear(year) ? 29 : 28;
            case 4, 6, 9, 11 -> 30;
            case 1, 3, 5, 7, 8, 10, 12 -> 31;
            default -> throw new IllegalArgumentException("非法的月份: " + month);
        };
    }

    private static List<MonthEntry> build400YearMonthTable() {
        MonthEntry[] entries = new MonthEntry[400 * 12];
        int idx = 0;
        int totalDays = 0;
        for (int y = 2000; y < 2400; y++) {
            for (int m = 1; m <= 12; m++) {
                int dim = daysInMonth(y, m);
                long firstOrd = toOrdinalDay(y, m, 1);
                entries[idx++] = new MonthEntry((long) y * 12L + (m - 1), firstOrd, dim);
                totalDays += dim;
            }
        }
        if (totalDays != CYCLE_400Y_TOTAL_DAYS) {
            throw new IllegalStateException("公历 400 年周期总天数应为 146097，实际为: " + totalDays);
        }
        return List.of(entries);
    }
}
