package com.utfp.traffic.controller;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReportCsvEscapeTest {

    @Test
    void nullAndEmptyReturnEmptyString() {
        assertEquals("", ReportController.escapeCsvCell(null));
        assertEquals("", ReportController.escapeCsvCell(""));
    }

    @Test
    void normalValuesAreReturnedAsIs() {
        assertEquals("JN-001", ReportController.escapeCsvCell("JN-001"));
        assertEquals("经十路与千佛山路交叉口", ReportController.escapeCsvCell("经十路与千佛山路交叉口"));
        assertEquals("1280", ReportController.escapeCsvCell(1280));
        assertEquals("28.5", ReportController.escapeCsvCell(new BigDecimal("28.5")));
    }

    @Test
    void rfc4180SpecialCharactersAreQuotedAndEscaped() {
        assertEquals("\"历下区,经十路\"", ReportController.escapeCsvCell("历下区,经十路"));
        assertEquals("\"\"\"严重\"\"拥堵\"", ReportController.escapeCsvCell("\"严重\"拥堵"));
        assertEquals("\"第一行\n第二行\"", ReportController.escapeCsvCell("第一行\n第二行"));
        assertEquals("\"含逗号,与\"\"引号\"\"和\n换行\"", ReportController.escapeCsvCell("含逗号,与\"引号\"和\n换行"));
    }

    @Test
    void formulaInjectionPrefixesAreNeutralizedWithLeadingApostrophe() {
        assertEquals("'=SUM(A1:A10)", ReportController.escapeCsvCell("=SUM(A1:A10)"));
        assertEquals("'+1+2", ReportController.escapeCsvCell("+1+2"));
        assertEquals("'-100", ReportController.escapeCsvCell("-100"));
        assertEquals("'@cmd|' /C calc'!A0", ReportController.escapeCsvCell("@cmd|' /C calc'!A0"));
        assertEquals("'\tTAB", ReportController.escapeCsvCell("\tTAB"));
        assertEquals("\"'=HYPERLINK(\"\"http://evil\"\",\"\"click\"\")\"",
                ReportController.escapeCsvCell("=HYPERLINK(\"http://evil\",\"click\")"));
        assertEquals("\"'\rCR\"", ReportController.escapeCsvCell("\rCR"));
    }
}
