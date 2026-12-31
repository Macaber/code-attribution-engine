package com.macaber.attribution.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LineEvidenceTest {

    private static String norm(String line) {
        return line.replaceAll("\\s+", "").toLowerCase();
    }

    @Test
    void boilerplateLinesHaveZeroWeight() {
        assertEquals(0.0, LineEvidence.weight(norm("}")));
        assertEquals(0.0, LineEvidence.weight(norm("return null;")));
        assertEquals(0.0, LineEvidence.weight(norm("import java.util.List;")));
        assertEquals(0.0, LineEvidence.weight(norm("package com.example.app;")));
        assertEquals(0.0, LineEvidence.weight(norm("public String getName() {")));
        assertEquals(0.0, LineEvidence.weight(norm("public void setName(String name) {")));
        assertEquals(0.0, LineEvidence.weight(norm("@Override")));
        assertEquals(0.0, LineEvidence.weight(norm("</div>")));
        assertEquals(0.0, LineEvidence.weight(norm("break;")));
    }

    @Test
    void distinctiveLinesScaleWithLength() {
        double shortLine = LineEvidence.weight(norm("return a + b;"));
        double mediumLine = LineEvidence.weight(norm("const total = price * quantity;"));
        double longLine = LineEvidence.weight(
                norm("return orderRepository.findByCustomerIdAndStatus(customerId, OrderStatus.PAID);"));

        assertTrue(shortLine > 0 && shortLine < 0.5);
        assertTrue(mediumLine > shortLine);
        assertTrue(longLine >= 1.0, "one long distinctive line should reach min evidence alone");
    }

    @Test
    void twoMediumLinesReachMinEvidence() {
        double sum = LineEvidence.weight(norm("const total = price * quantity;"))
                + LineEvidence.weight(norm("return total * discountRate;"));
        assertTrue(sum >= 1.0);
    }
}
