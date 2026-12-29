package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.SosReportResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** AI 전송 전 별칭화와 프롬프트 — 호스트명·주소·계정이 그대로 나가지 않고, 받은 답은 원래 이름으로 돌아온다. */
class SosAliasAndPromptTest {

    private static SosReportResult sample() {
        SosReportResult r = new SosReportResult();
        SosReportResult.Overview o = r.getOverview();
        o.setHostname("web01");
        o.setFqdn("web01.example.com");
        o.setOsRelease("Red Hat Enterprise Linux release 8.10 (Ootpa)");
        o.setKernel("4.18.0-553.el8_10.x86_64");
        o.setCpuCount(4);
        o.setMemTotalKb(8_000_000L);
        o.setMemAvailableKb(200_000L);
        o.setUptime(" 10:15:01 up 12 days,  3:04,  2 users,  load average: 9.50, 8.10, 7.00");
        SosReportResult.Proc p = new SosReportResult.Proc();
        p.setUser("appuser"); p.setPid("4242"); p.setCommand("/usr/bin/java -Dserver=web01.example.com -jar app.jar"); p.setRssKb(1_600_000);
        r.getTopProcs().add(p);
        SosReportResult.Proc root = new SosReportResult.Proc();
        root.setUser("root"); root.setPid("1"); root.setCommand("/usr/lib/systemd/systemd");
        r.getTopProcs().add(root);
        SosReportResult.Nic n = new SosReportResult.Nic();
        n.setName("eth0"); n.getAddrs().add("192.0.2.10/24"); n.getAddrs().add("2001:db8::10/64");
        r.getNics().add(n);
        SosReportResult.Finding f = new SosReportResult.Finding();
        f.setCode("OOM_KILLER"); f.setSeverity("High"); f.setArea("메모리"); f.setTitle("OOM killer 가 프로세스를 종료했습니다");
        f.setDetail("2회, 희생 프로세스 java");
        f.setAdvice("힙과 네이티브 메모리 합을 확인하세요.");
        f.setBasis(new ArrayList<>(List.of(
                "Dec  1 09:00:01 web01 kernel: Out of memory: Killed process 4242 (java) uid appuser",
                "Dec  1 09:00:02 web01 sshd[1]: Accepted publickey for appuser from 192.0.2.77 port 51234",
                "Dec  1 09:00:03 web01 kernel: eth0: link up 52:54:00:ab:cd:ef")));
        r.getFindings().add(f);
        return r;
    }

    @Test
    @DisplayName("별칭 — 호스트명·FQDN·IPv4·IPv6·MAC·일반 계정을 바꾸고 되돌린다")
    void maskAndUnmask() {
        SosAliasMap a = SosAliasMap.from(sample());
        String in = "web01.example.com(web01) 192.0.2.77 2001:db8::10 52:54:00:ab:cd:ef appuser root";
        String masked = a.mask(in);
        for (String secret : List.of("web01", "example.com", "192.0.2.77", "2001:db8::10", "52:54:00:ab:cd:ef", "appuser")) {
            assertFalse(masked.contains(secret), secret + " 가 남았다: " + masked);
        }
        assertTrue(masked.contains("root"), "시스템 계정은 그대로 둔다: " + masked);
        assertTrue(masked.contains("HOST_") && masked.contains("IP_") && masked.contains("MAC_") && masked.contains("USER_"), masked);
        assertEquals(in, a.unmask(masked));
    }

    @Test
    @DisplayName("별칭 — 같은 값은 같은 별칭, 낱말 안의 일부는 건드리지 않고, 시각·버전은 주소로 보지 않는다")
    void stableAndWordBounded() {
        SosAliasMap a = SosAliasMap.from(sample());
        String m = a.mask("192.0.2.77 → 192.0.2.77, myweb01x, 09:00:01, kernel 4.18.0-553.el8_10");
        String[] ips = m.split(" → |, ");
        assertEquals(ips[0], ips[1]);
        assertTrue(m.contains("myweb01x"), m);
        assertTrue(m.contains("09:00:01"), "시각은 그대로: " + m);
        assertTrue(m.contains("4.18.0-553.el8_10"), "커널 버전은 그대로: " + m);
    }

    @Test
    @DisplayName("별칭 — 응답 맵·목록 안의 문자열도 되돌린다")
    void unmaskDeep() {
        SosAliasMap a = SosAliasMap.from(sample());
        String host = a.mask("web01"), ip = a.mask("192.0.2.77");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", host + " 에서 OOM");
        data.put("recommendations", new ArrayList<>(List.of(ip + " 접속 확인", "메모리 증설")));
        @SuppressWarnings("unchecked") Map<String, Object> back = (Map<String, Object>) a.unmaskDeep(data);
        assertEquals("web01 에서 OOM", back.get("summary"));
        assertEquals(List.of("192.0.2.77 접속 확인", "메모리 증설"), back.get("recommendations"));
    }

    @Test
    @DisplayName("프롬프트 — 원래 호스트명·주소·계정이 없고, 소견과 형식 지시는 들어 있다")
    void promptHasNoIdentifiers() {
        SosReportResult r = sample();
        String p = SosReportPromptBuilder.build(r, SosAliasMap.from(r));
        for (String secret : List.of("web01", "example.com", "192.0.2.10", "192.0.2.77", "2001:db8::10", "52:54:00:ab:cd:ef", "appuser")) {
            assertFalse(p.contains(secret), secret + " 가 프롬프트에 남았다");
        }
        assertTrue(p.contains("OOM_KILLER") && p.contains("Killed process 4242"), "소견과 근거 줄");
        assertTrue(p.contains("Red Hat Enterprise Linux release 8.10"), "OS 정보는 진단에 필요하다");
        assertTrue(p.trim().endsWith("}"), "JSON 형식 지시가 끝에 있어야 한다");
        assertTrue(p.contains("\"checkCommands\""));
    }

    @Test
    @DisplayName("프롬프트 — 프로세스 명령줄·상세·근거 줄의 비밀번호가 나가지 않는다(S8-001), 화면용 결과는 그대로")
    void promptHidesCommandLineSecrets() {
        SosReportResult r = sample();
        String cmd = "/usr/bin/java -Ddb.password=Zx9secretA -Xmx2g -jar app.jar --token Zx9secretB";
        r.getTopProcs().get(0).setCommand(cmd);
        r.getFindings().get(0).setDetail("희생 프로세스 java -Dkey.passphrase=Zx9secretC");
        r.getFindings().get(0).setBasis(new ArrayList<>(List.of("app[1]: connect postgres://app:Zx9secretD@db/x failed")));
        String p = SosReportPromptBuilder.build(r, SosAliasMap.from(r));
        assertFalse(p.contains("Zx9secret"), p);
        assertTrue(p.contains("-Ddb.password=****") && p.contains("-Xmx2g -jar app.jar"), "진단에 필요한 옵션은 남긴다: " + p);
        assertEquals(cmd, r.getTopProcs().get(0).getCommand());
    }

    @Test
    @DisplayName("프롬프트 — 길이 상한을 넘으면 본문만 자르고 형식 지시는 남긴다")
    void promptIsCapped() {
        SosReportResult r = sample();
        for (int i = 0; i < 60; i++) {
            SosReportResult.Finding f = new SosReportResult.Finding();
            f.setCode("X_" + i); f.setSeverity("Low"); f.setArea("설정"); f.setTitle("제목 " + i);
            f.setDetail("상세 ".repeat(300));
            f.setBasis(new ArrayList<>(List.of("근거 줄 ".repeat(200))));
            r.getFindings().add(f);
        }
        String p = SosReportPromptBuilder.build(r, SosAliasMap.from(r));
        assertTrue(p.length() <= SosReportPromptBuilder.MAX_CHARS, "길이 " + p.length());
        assertTrue(p.contains("## 출력 형식") && p.trim().endsWith("}"));
        assertFalse(p.contains("X_" + SosReportPromptBuilder.MAX_FINDINGS), "소견은 " + SosReportPromptBuilder.MAX_FINDINGS + "건까지만");
    }
}
