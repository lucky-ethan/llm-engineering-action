package local.assistant;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

import static java.math.BigDecimal.ZERO;
import static org.junit.jupiter.api.Assertions.*;

class TravelBudgetTest {
    @Test
    void countsRoundTripFareOnlyOnce() {
        String result = TravelBudget.calculate(3, 2, new BigDecimal("1100"),
                new BigDecimal("420"), new BigDecimal("100"));
        assertTrue(result.contains("住宿 420.00 元/晚 × 2 晚 = 840.00 元"));
        assertTrue(result.contains("补贴 100.00 元/天 × 3 天 = 300.00 元"));
        assertTrue(result.contains("合计 2240.00 元"));
        assertTrue(result.contains("未实际下单"));
    }

    @Test
    void supportsDayTripsAndExactCents() {
        String result = TravelBudget.calculate(1, 0, new BigDecimal("10.010"),
                new BigDecimal("420"), new BigDecimal("0.09"));
        assertTrue(result.contains("合计 10.10 元"));
    }

    @Test
    void rejectsInvalidDurations() {
        assertThrows(IllegalArgumentException.class, () -> TravelBudget.calculate(0, 0, ZERO, ZERO, ZERO));
        assertThrows(IllegalArgumentException.class, () -> TravelBudget.calculate(366, 2, ZERO, ZERO, ZERO));
        assertThrows(IllegalArgumentException.class, () -> TravelBudget.calculate(2, -1, ZERO, ZERO, ZERO));
        assertThrows(IllegalArgumentException.class, () -> TravelBudget.calculate(2, 3, ZERO, ZERO, ZERO));
    }

    @Test
    void rejectsMissingInvalidAndSubCentAmounts() {
        assertThrows(IllegalArgumentException.class, () -> TravelBudget.calculate(1, 0, null, ZERO, ZERO));
        assertThrows(IllegalArgumentException.class, () ->
                TravelBudget.calculate(1, 0, new BigDecimal("-1"), ZERO, ZERO));
        assertThrows(IllegalArgumentException.class, () ->
                TravelBudget.calculate(2, 1, ZERO, new BigDecimal("1000000.01"), ZERO));
        assertThrows(IllegalArgumentException.class, () ->
                TravelBudget.calculate(1, 0, ZERO, ZERO, new BigDecimal("0.009")));
    }
}
