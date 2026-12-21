package com.heapdump.analyzer.util;

import com.heapdump.analyzer.config.HeapDumpConfig;
import com.heapdump.analyzer.service.RagConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 시크릿 마스킹 규칙 (보안 조사 S5-006, 2026-12-21).
 *
 * <p>예전 규칙은 키를 앞 4 + 뒤 4(LLM 은 앞 7 + 뒤 4)로 보여 줘서 8자짜리 값이면 <b>전체</b>를 돌려줬고,
 * RAG 비밀번호는 뒤 2자를 보여 줬다. 지금은 앞쪽은 한 글자도 주지 않고, 16자 이상일 때만 뒤 4자를 준다.
 */
class SecretMaskTest {

    @Test
    @DisplayName("빈 값은 빈 문자열 — 설정 안 됨과 구분된다")
    void emptyIsEmpty() {
        assertEquals("", SecretMask.key(null));
        assertEquals("", SecretMask.key(""));
        assertEquals("", SecretMask.password(null));
        assertEquals("", SecretMask.password(""));
    }

    @Test
    @DisplayName("16자 미만 키는 한 글자도 드러내지 않는다 — 8자 값이 통째로 나가던 경계")
    void shortKeysRevealNothing() {
        for (int len = 1; len < SecretMask.MIN_LENGTH_FOR_TAIL; len++) {
            String v = "K".repeat(len - 1) + "Z";
            assertEquals("****", SecretMask.key(v), "길이 " + len);
        }
    }

    @Test
    @DisplayName("16자 이상 키는 뒤 4자만 — 앞쪽 글자는 나가지 않는다")
    void longKeysRevealOnlyTail() {
        assertEquals("****MNOP", SecretMask.key("ABCDEFGHIJKLMNOP"));
        String masked = SecretMask.key("sk-ant-api03-secretsecret-WXYZ");
        assertEquals("****WXYZ", masked);
        assertFalse(masked.contains("sk-"), "앞쪽 접두도 키의 일부다");
    }

    @Test
    @DisplayName("비밀번호는 길이와 무관하게 꼬리도 주지 않는다")
    void passwordRevealsNothing() {
        assertEquals("****", SecretMask.password("a"));
        assertEquals("****", SecretMask.password("correct-horse-battery-staple-99"));
    }

    @Test
    @DisplayName("RAG 설정 — 8자 Chroma 토큰·ES API 키는 ****, 비밀번호 꼬리 2자도 더는 나가지 않는다")
    void ragConfigUsesSameRule() {
        RagConfigService rag = new RagConfigService(new HeapDumpConfig());
        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("ragChromaToken", "ENC(" + AesEncryptor.encrypt("tok12345") + ")");
        saved.put("ragApiKey", "ENC(" + AesEncryptor.encrypt("api-key8") + ")");
        saved.put("ragEmbeddingApiKey", "ENC(" + AesEncryptor.encrypt("emb-0123456789-TAIL") + ")");
        saved.put("ragPassword", "ENC(" + AesEncryptor.encrypt("elastic-pw-42") + ")");
        rag.applyFromSettings(saved);

        assertEquals("****", rag.getRagChromaTokenMasked());
        assertEquals("****", rag.getRagApiKeyMasked());
        assertEquals("****TAIL", rag.getRagEmbeddingApiKeyMasked());
        assertEquals("****", rag.getRagPasswordMasked());
    }
}
