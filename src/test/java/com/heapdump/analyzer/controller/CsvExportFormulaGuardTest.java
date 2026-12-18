package com.heapdump.analyzer.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 보안 조사 S3-014 — 전송 이력 CSV({@code GET /api/servers/transfers/export}, USER 도 내려받는다)는 서버 이름(USER 입력)·
 * 원격 파일명·경로·ssh 오류 문구를 그대로 셀로 냈다. {@code =HYPERLINK(…)} 가 엑셀 수식으로 열렸다.
 * 지금은 LLM Guard 이력 내보내기와 같은 규칙({@code CsvCodec.neutralizeFormula})을 쓴다.
 */
class CsvExportFormulaGuardTest {

    @Test
    @DisplayName("전송 이력 CSV 셀 — 수식 시작 문자열은 ' 로 중화, 숫자는 그대로, 인용 규칙은 유지")
    void transferCsvCellNeutralizes() {
        assertEquals("'=HYPERLINK(1)", ServerController.csvCell("=HYPERLINK(1)"));
        assertEquals("\"'=HYPERLINK(\"\"http://x\"\",\"\"a\"\")\"", ServerController.csvCell("=HYPERLINK(\"http://x\",\"a\")"));
        assertEquals("'-rw-r--r--", ServerController.csvCell("-rw-r--r--"), "원격 오류 문구");
        assertEquals("42", ServerController.csvCell(42L));
        assertEquals("-1", ServerController.csvCell(-1L));
        assertEquals("", ServerController.csvCell(null));
        assertEquals("was01", ServerController.csvCell("was01"));
    }

    @Test
    @DisplayName("LLM Guard 이력 내보내기는 같은 규칙에 위임한다")
    void guardExportDelegates() {
        assertEquals("'@x", LlmGuardAdminController.safeCell("@x"));
        assertEquals("'=1", LlmGuardAdminController.safeCell("=1"));
        assertEquals("a", LlmGuardAdminController.safeCell("a"));
        assertEquals(null, LlmGuardAdminController.safeCell(null));
        assertEquals("", LlmGuardAdminController.safeCell(""));
    }
}
