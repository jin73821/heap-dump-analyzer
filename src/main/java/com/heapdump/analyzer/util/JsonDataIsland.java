package com.heapdump.analyzer.util;

/**
 * {@code <script type="application/json">} 데이터 섬에 싣는 JSON 텍스트 이스케이프 (보안 조사 S3-003).
 *
 * <p>데이터 섬은 {@code th:utext} 로 원문 그대로 나가므로 JSON 안의 문자열이 HTML 파서를 건드리면 안 된다.
 * 종전처럼 {@code </} 만 {@code <\/} 로 바꾸면 {@code <!--<script>} 한 줄이 브라우저를 '이중 이스케이프' 상태로
 * 보내, 템플릿의 {@code </script>} 가 요소를 닫지 못하고 뒤 마크업·스크립트가 JSON 요소의 글자가 된다
 * (대시보드 탐지 현황·GC 로그 결과 화면이 통째로 사라졌다).
 *
 * <p>그래서 {@code <}·{@code >}·{@code &} 를 JSON 유니코드 이스케이프(백슬래시 + {@code u003c}·{@code u003e}·{@code u0026})로
 * 바꾼다(소스 주석에 그 모양을 그대로 쓰면 javac 가 먼저 풀어 버린다). 세 글자는 JSON 의 구조 문자가 아니라 문자열 값 안에서만 나오므로 {@code JSON.parse} 결과는 같다.
 * 입력은 직렬화기(Jackson)가 만든 올바른 JSON 이어야 한다.
 */
public final class JsonDataIsland {

    private JsonDataIsland() {}

    public static String escape(String json) {
        if (json == null) return "null";
        StringBuilder sb = null;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            String rep = c == '<' ? "\\u003c" : c == '>' ? "\\u003e" : c == '&' ? "\\u0026" : null;
            if (rep == null) {
                if (sb != null) sb.append(c);
                continue;
            }
            if (sb == null) sb = new StringBuilder(json.length() + 16).append(json, 0, i);
            sb.append(rep);
        }
        return sb == null ? json : sb.toString();
    }
}
