package com.heapdump.analyzer.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 암호화 키 이행 (보안 조치 H6, 2026-12-12) — 이전 키로 풀고 현재 키로 다시 봉인한다.
 *
 * <p>테스트 JVM 에는 운영 키가 없으므로(기본 키 상태) 키를 인자로 받는 내부 경로로 검증한다.
 */
class EncryptionKeyRotationTest {

    private static final String DEFAULT_SEED = "HeapDumpAnalyzer2026!@#SecretKey";
    private static final String NEW_SEED = "unit-test-new-key-0123456789abcdef";

    @Test
    @DisplayName("이전 키 목록 — 키를 넣으면 내장 기본 키가 이전 키, OLD 가 있으면 그것이 먼저")
    void previousSeeds() {
        assertEquals(List.of(), AesEncryptor.previousSeeds(DEFAULT_SEED, null), "기본 키 상태엔 이전 키가 없다");
        assertEquals(List.of(DEFAULT_SEED), AesEncryptor.previousSeeds(NEW_SEED, null));
        assertEquals(List.of("old-key", DEFAULT_SEED), AesEncryptor.previousSeeds(NEW_SEED, "old-key"));
        assertEquals(List.of(DEFAULT_SEED), AesEncryptor.previousSeeds(NEW_SEED, NEW_SEED), "OLD 가 현재 키와 같으면 무시");
    }

    @Test
    @DisplayName("기본 키로 봉인한 v2 값 — 새 키로는 실패, 이전 키로 풀려 previousKey=true")
    void v2ValueFromDefaultKey() {
        String c = AesEncryptor.encryptWith("db-secret-value", DEFAULT_SEED);
        AesEncryptor.Decrypted d = AesEncryptor.decryptWithFallback(c, NEW_SEED, List.of(DEFAULT_SEED));
        assertFalse(d.isFailed());
        assertTrue(d.healthy());
        assertTrue(d.previousKey());
        assertEquals("db-secret-value", d.value());

        AesEncryptor.Decrypted noFallback = AesEncryptor.decryptWithFallback(c, NEW_SEED, List.of());
        assertTrue(noFallback.isFailed() || !noFallback.healthy(), "이전 키가 없으면 풀리지 않아야 한다");
    }

    @Test
    @DisplayName("현재 키로 봉인한 값은 previousKey=false, 기본 키로는 풀리지 않는다")
    void currentKeyValue() {
        String c = AesEncryptor.encryptWith("short", NEW_SEED);   // 15바이트 이하 = 모호 구간 길이와 같은 경우
        AesEncryptor.Decrypted d = AesEncryptor.decryptWithFallback(c, NEW_SEED, List.of(DEFAULT_SEED));
        assertEquals("short", d.value());
        assertFalse(d.previousKey());

        AesEncryptor.Decrypted withDefault = AesEncryptor.decryptWithFallback(c, DEFAULT_SEED, List.of());
        assertTrue(withDefault.isFailed() || !withDefault.healthy(), "새 키 값이 기본 키로 풀리면 이행의 의미가 없다");
    }

    @Test
    @DisplayName("마커 없는 레거시 고정 IV(64 HEX) 값도 이전 키로 풀린다")
    void legacyFixedIvFromDefaultKey() throws Exception {
        String legacy = legacyEncrypt("legacy-password-16b+", DEFAULT_SEED);
        assertTrue(legacy.length() <= 64);
        AesEncryptor.Decrypted d = AesEncryptor.decryptWithFallback(legacy, NEW_SEED, List.of(DEFAULT_SEED));
        assertEquals("legacy-password-16b+", d.value());
        assertTrue(d.previousKey());
    }

    @Test
    @DisplayName("16바이트(32 HEX) 레거시 값 — 새 키에서 빈 문자열로 '정상' 복호화되면 안 되고 이전 키로 풀린다(운영 기동 실패 사례)")
    void shortLegacyValueIsNotEmptySuccess() throws Exception {
        String legacy = legacyEncrypt("db-pw-15bytes!!".substring(0, 15), DEFAULT_SEED);   // 15바이트 → 1블록
        assertEquals(32, legacy.length());
        AesEncryptor.Decrypted d = AesEncryptor.decryptWithFallback(legacy, NEW_SEED, List.of(DEFAULT_SEED));
        assertEquals("db-pw-15bytes!!".substring(0, 15), d.value(), "빈 문자열이면 DB 에 비밀번호 없이 붙는다");
        assertTrue(d.previousKey());

        AesEncryptor.Decrypted noFallback = AesEncryptor.decryptWithFallback(legacy, NEW_SEED, List.of());
        assertTrue(noFallback.isFailed() || !noFallback.healthy(), "새 키로는 실패여야 한다 — 빈 값 정상 금지");
        assertFalse("".equals(noFallback.value()) && noFallback.healthy());
    }

    @Test
    @DisplayName("어느 키로도 안 풀리면 실패 — previousKey 로 표시하지 않는다")
    void unknownKeyFails() {
        String c = AesEncryptor.encryptWith("x-value", "some-other-key");
        AesEncryptor.Decrypted d = AesEncryptor.decryptWithFallback(c, NEW_SEED, List.of(DEFAULT_SEED));
        assertTrue(d.isFailed() || !d.healthy());
        assertFalse(d.previousKey());
    }

    @Test
    @DisplayName("SecretValue — 이전 키 값은 다음 저장 때 한 번만 새로 봉인하고, 그 뒤엔 같은 값(churn 없음)")
    void secretValueResealsOnce() {
        String stored = "ENC(" + AesEncryptor.encryptWith("api-key-value", DEFAULT_SEED) + ")";
        // 테스트 JVM 은 기본 키 상태라 실제로는 previousKey 가 서지 않는다 — 운영에서 키를 넣은 첫 기동의 결과를 직접 만든다
        AesEncryptor.Decrypted d =
                new AesEncryptor.Decrypted("api-key-value", true, null, AesEncryptor.Decrypted.Format.V2, false, true);
        SecretValue v = SecretValue.fromDecrypted(stored, d);
        assertTrue(v.needsReseal());
        assertEquals("api-key-value", v.usable());

        String first = v.forStorage();
        assertNotEquals(stored, first, "이전 키 암호문을 그대로 되저장하면 안 된다");
        assertTrue(first.startsWith("ENC(v2"));
        assertFalse(v.needsReseal());
        assertEquals(first, v.forStorage(), "두 번째 저장부터는 같은 암호문 — 매 저장 재암호화(churn) 금지");
    }

    @Test
    @DisplayName("SecretValue — 현재 키 값은 원본 암호문 그대로, 손상 값은 재봉인하지 않는다")
    void secretValueKeepsCurrentAndBroken() {
        String stored = "ENC(v2" + "ab".repeat(32) + ")";
        SecretValue current = SecretValue.fromDecrypted(stored,
                new AesEncryptor.Decrypted("ok-value", true, null, AesEncryptor.Decrypted.Format.V2, false, false));
        assertFalse(current.needsReseal());
        assertEquals(stored, current.forStorage());

        SecretValue broken = SecretValue.fromDecrypted(stored,
                new AesEncryptor.Decrypted(null, false, "BadPadding", AesEncryptor.Decrypted.Format.FAILED, false, false));
        assertFalse(broken.needsReseal());
        assertEquals(stored, broken.forStorage(), "풀리지 않는 값은 원본을 보존한다(세탁 금지)");
    }

    /** AesEncryptor 의 레거시 고정 IV 형식을 테스트 쪽에서 재현한다(운영 코드는 더 이상 이 형식으로 암호화하지 않는다). */
    private static String legacyEncrypt(String plain, String seed) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] key = sha.digest(seed.getBytes(StandardCharsets.UTF_8));
        byte[] iv = Arrays.copyOf(MessageDigest.getInstance("SHA-256")
                .digest((seed + "IV").getBytes(StandardCharsets.UTF_8)), 16);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] out = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : out) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
