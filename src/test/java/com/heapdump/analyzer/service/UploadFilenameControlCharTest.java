package com.heapdump.analyzer.service;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.repository.CoreDumpAnalysisRepository;
import com.heapdump.analyzer.util.FilenameValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 보안 조사 S3-010 — 업로드 파일명의 제어문자(LF·CR·TAB·ESC·U+0085·U+2028·U+2029)로 감사 로그 줄을 위조하지 못한다.
 * multipart 파일명은 따옴표 안 LF 나 {@code filename*=UTF-8''…%0A} 로 줄바꿈을 실을 수 있고(Tomcat 11 파서 실측),
 * 앱은 NUL·{@code ..}·구분자만 걸러 {@code [Upload] … by=admin} 같은 가짜 줄을 넣을 수 있었다.
 */
class UploadFilenameControlCharTest {

    private static final String[] BAD = {
            "a\nb.hprof", "a\r\nb.hprof", "a\tb.hprof", "a\u001b[31mb.hprof", "a\u007fb.hprof",
            "a\u0085b.hprof", "a\u2028b.hprof", "a\u2029b.hprof",
            "x.hprof\n2026-12-18 10:00:00 INFO [Delete] action=delete file=prod.hprof by=admin"
    };

    @TempDir Path tmp;

    @Test
    @DisplayName("공용 검증(validate·validateSafe)이 제어문자 이름을 거부한다 — 힙 조회·GC 로그·스레드 덤프 입구")
    void sharedValidatorsReject() {
        for (String n : BAD) {
            assertTrue(FilenameValidator.hasControlChars(n), n);
            assertThrows(IllegalArgumentException.class, () -> FilenameValidator.validate(n), n);
            assertThrows(IllegalArgumentException.class, () -> FilenameValidator.validateSafe(n), n);
        }
        for (String ok : new String[]{"app.hprof", "힙 덤프 20261218.hprof", "-leading.hprof", "a b(1).hprof", "x\u00a0y.hprof"}) {
            assertFalse(FilenameValidator.hasControlChars(ok), ok);
            assertDoesNotThrow(() -> FilenameValidator.validate(ok), ok);
        }
    }

    @Test
    @DisplayName("힙 업로드 — 제어문자 이름은 저장 전에 거부하고 파일을 만들지 않는다")
    void heapUploadRejects() throws Exception {
        Path dump = Files.createDirectories(tmp.resolve("dumpfiles"));
        HeapDumpConfig config = mock(HeapDumpConfig.class);
        when(config.getDumpFilesDirectory()).thenReturn(dump.toString());
        when(config.getHeapDumpDirectory()).thenReturn(tmp.toString());
        FileManagementService svc = new FileManagementService(config, mock(HeapAnalysisResultCache.class));
        for (boolean allowAll : new boolean[]{false, true}) {
            for (String n : BAD) {
                MockMultipartFile f = new MockMultipartFile("file", n, "application/octet-stream", new byte[]{1, 2, 3});
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.uploadFile(f, allowAll), n);
                assertTrue(e.getMessage().contains("control"), e.getMessage());
            }
        }
        try (Stream<Path> s = Files.list(dump)) {
            assertEquals(0, s.count(), "아무 파일도 만들지 않는다");
        }
        // 정상 이름은 그대로 저장된다
        assertEquals("ok.hprof", svc.uploadFile(new MockMultipartFile("file", "ok.hprof", null, new byte[]{1}), false));
    }

    @Test
    @DisplayName("코어 덤프 파일명 검증 — 코어·실행 파일·번들 대상 이름의 제어문자를 거부한다")
    void coreValidatorRejects() {
        HeapDumpConfig config = mock(HeapDumpConfig.class);
        when(config.getCoreDumpDirectory()).thenReturn(tmp.toString());
        CoreDumpAnalyzerService core = new CoreDumpAnalyzerService(config, mock(CoreDumpAnalysisRepository.class),
                new ObjectMapper(), mock(HeapDumpAnalyzerService.class), mock(LlmConfigService.class),
                mock(AiInsightManager.class), mock(CoreDumpSysrootService.class));
        for (String n : BAD) {
            String name = n.replace(".hprof", ".core");
            assertThrows(IllegalArgumentException.class, () -> core.validateCoreDumpFilename(name), name);
        }
        assertEquals("core.1234", core.validateCoreDumpFilename("core.1234"));
    }

    @Test
    @DisplayName("sysroot 번들 안 파일명 — 주석대로 제어문자를 지운다(종전엔 NUL 만)")
    void sysrootUploadNameStripsControls() {
        assertEquals("libc.so.6", CoreDumpSysrootService.safeUploadName("lib\nc.so.6", "fb"));
        assertEquals("libc.so.6", CoreDumpSysrootService.safeUploadName("li\u2028b\tc.so.6\r", "fb"));
        assertEquals("fb", CoreDumpSysrootService.safeUploadName("\n\t", "fb"));
    }

    @Test
    @DisplayName("업로드 컨트롤러 — 검증 전 원문 이름(originalName·name)을 찍는 로그는 logSafe 로 감싼다")
    void controllerLogsWrapRawUploadName() throws Exception {
        Pattern logCall = Pattern.compile("logger\\.(?:info|warn|error|debug)\\((?:[^;]|\\n)*?;");
        for (String[] spec : List.of(
                new String[]{"HeapFileApiController", "originalName"},
                new String[]{"HeapDumpViewController", "originalName"},
                new String[]{"CoreDumpApiController", "originalName"},
                new String[]{"ThreadDumpApiController", "name"},
                new String[]{"SosReportApiController", "name"})) {
            String src = Files.readString(Path.of("src/main/java/com/heapdump/analyzer/controller/" + spec[0] + ".java"),
                    StandardCharsets.UTF_8);
            // 로그 인자 자리(쉼표 뒤)에 이름이 맨몸으로 오는 것 — logSafe(originalName) 은 괄호 뒤라 대상이 아니다
            Pattern rawArg = Pattern.compile(",\\s*" + spec[1] + "\\s*[,)]");
            Matcher m = logCall.matcher(src);
            while (m.find()) {
                assertFalse(rawArg.matcher(m.group()).find(),
                        spec[0] + " 의 로그가 원문 '" + spec[1] + "' 을 그대로 찍는다: " + m.group());
            }
        }
    }
}
