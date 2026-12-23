package com.heapdump.analyzer.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code application.properties} 줄 단위 치환 — 런타임 설정 동기화·DB 설정 저장이 함께 쓴다(보안 조치 S1-009, 2026-12-13).
 *
 * <p>종전에는 값을 {@code key=value} 로 그대로 붙였다. 값에 줄바꿈이 있으면 그 뒤가 <b>새 속성 줄</b>이 되고
 * (예: LLM URL 에 {@code \nmat.cli.path=...}), 값이 {@code \} 로 끝나면 다음 줄을 값으로 삼켰다. 이 파일은 다음 빌드 때 JAR 에 들어가
 * 실행 경로 설정까지 바꿀 수 있었다. 이제 값은 {@link java.util.Properties} 형식으로 이스케이프해 쓴다 —
 * 한 줄을 벗어나지 않고, Spring 이 다시 읽으면 원래 값이 그대로 나온다.
 *
 * <p>줄 치환 방식(주석·순서 보존)은 그대로다. 파일에 없는 키는 추가하지 않는다(종전 동작).
 */
public final class PropertiesLines {

    private PropertiesLines() { }

    /**
     * 파일의 값을 바꿔 쓴다. 읽기부터 쓰기까지 한 번에 하나만 하고(동시 저장이 서로의 변경을 지우지 않게),
     * 쓰기는 {@link AtomicFiles} 로 통째로 바꾼다 — 디스크가 차도 원본이 잘리지 않는다(보안 조치 S6-003).
     */
    public static synchronized void updateFile(Path file, Map<String, String> updates) throws IOException {
        writeLines(file, replaceValues(Files.readAllLines(file, StandardCharsets.UTF_8), updates));
    }

    /** {@code Files.write(file, lines)} 와 같은 모양으로, 통째로 바꿔 쓴다. */
    public static void writeLines(Path file, List<String> lines) throws IOException {
        String nl = System.lineSeparator();
        AtomicFiles.write(file, lines.isEmpty() ? new byte[0]
                : (String.join(nl, lines) + nl).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * {@code lines} 에서 {@code key=} 로 시작하는 줄을 이스케이프한 새 값으로 바꾼 목록을 돌려준다.
     * 키는 코드 상수만 온다고 보고 검사하지 않는다 — 값만 사용자 입력이다.
     */
    public static List<String> replaceValues(List<String> lines, Map<String, String> updates) {
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            String trimmed = line.trim();
            String replacement = null;
            for (Map.Entry<String, String> e : updates.entrySet()) {
                if (trimmed.startsWith(e.getKey() + "=")) {
                    replacement = e.getKey() + "=" + escapeValue(e.getValue());
                    break;
                }
            }
            out.add(replacement != null ? replacement : line);
        }
        return out;
    }

    /**
     * properties 값 이스케이프 — {@code \}·제어 문자·앞쪽 공백만 바꾸고 나머지(한글 포함)는 그대로 둔다.
     * 일반 설정값(URL·경로·모델명·숫자)에는 이 문자들이 없으므로 파일 모양은 종전과 같다.
     */
    public static String escapeValue(String value) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\f' -> sb.append("\\f");
                case ' ' -> sb.append(sb.isEmpty() ? "\\ " : " ");   // 앞쪽 공백은 읽을 때 잘려 나간다
                default -> {
                    if (c < 0x20 || c == 0x7f || c == 0x2028 || c == 0x2029 || c == 0x85) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
