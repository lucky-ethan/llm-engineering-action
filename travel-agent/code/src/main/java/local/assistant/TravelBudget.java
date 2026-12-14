package local.assistant;

import java.math.BigDecimal;

public final class TravelBudget {
    private static final BigDecimal MAX_AMOUNT = BigDecimal.valueOf(1_000_000);

    private TravelBudget() {}

    public static String calculate(int days, int nights, BigDecimal transport,
                                   BigDecimal hotelPerNight, BigDecimal allowancePerDay) {
        if (days < 1 || days > 365) {
            throw new IllegalArgumentException("出差天数须在 1 到 365 天之间");
        }
        if (nights < 0 || nights > days) {
            throw new IllegalArgumentException("住宿晚数不能为负或超过出差天数");
        }

        BigDecimal fare = amount("往返交通费", transport);
        BigDecimal rate = amount("每晚住宿费", hotelPerNight);
        BigDecimal daily = amount("每日补贴", allowancePerDay);
        BigDecimal lodging = rate.multiply(BigDecimal.valueOf(nights));
        BigDecimal allowance = daily.multiply(BigDecimal.valueOf(days));
        BigDecimal total = fare.add(lodging).add(allowance);

        return """
                单人差旅预算（人民币）
                往返交通 %s 元
                住宿 %s 元/晚 × %d 晚 = %s 元
                补贴 %s 元/天 × %d 天 = %s 元
                合计 %s 元
                仅为估算，未实际下单。""".formatted(fare, rate, nights, lodging, daily, days, allowance, total);
    }

    private static BigDecimal amount(String label, BigDecimal value) {
        if (value == null || value.signum() < 0 || value.compareTo(MAX_AMOUNT) > 0) {
            throw new IllegalArgumentException(label + "须在 0 到 1000000 元之间");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(label + "最多精确到分");
        }
        return value.setScale(2);
    }
}
