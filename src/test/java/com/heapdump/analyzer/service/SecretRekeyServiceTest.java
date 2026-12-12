package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.UserRepository;
import com.heapdump.analyzer.util.AesEncryptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 키 이행 — users.otp_secret 과 application.properties 의 ENC 값 재봉인 (보안 조치 H6) + Spring 이 읽은 외부 설정 파일 찾기(v2.7.13,
 * 재빌드할 수 없는 사내망).
 *
 * <p>복호화 결과는 주입해서 만든다: "OLD:" 접두는 이전 키로 풀린 값, "CUR:" 는 현재 키 값, 그 밖은 실패.
 */
class SecretRekeyServiceTest {

    private static AesEncryptor.Decrypted fake(String stored) {
        String body = stored.substring(4, stored.length() - 1);
        if (body.startsWith("OLD:")) {
            return new AesEncryptor.Decrypted(body.substring(4), true, null, AesEncryptor.Decrypted.Format.V2, false, true);
        }
        if (body.startsWith("CUR:")) {
            return new AesEncryptor.Decrypted(body.substring(4), true, null, AesEncryptor.Decrypted.Format.V2, false, false);
        }
        return new AesEncryptor.Decrypted(null, false, "BadPadding", AesEncryptor.Decrypted.Format.FAILED, false, false);
    }

    private static SecretRekeyService service(UserRepository repo) {
        return service(repo, null);
    }

    private static SecretRekeyService service(UserRepository repo, StandardEnvironment env) {
        SecretRekeyService s = new SecretRekeyService(repo, null, env);
        s.decryptor = SecretRekeyServiceTest::fake;
        s.encryptor = plain -> "NEW:" + plain;
        return s;
    }

    private static User user(long id, String name, String otp) {
        User u = new User();
        u.setId(id);
        u.setUsername(name);
        u.setOtpSecret(otp);
        return u;
    }

    @Test
    @DisplayName("OTP seed — 이전 키 값만 compare-and-set 으로 바꾸고, 못 푸는 값은 사용자 목록으로 알린다")
    void otpSecrets() {
        UserRepository repo = Mockito.mock(UserRepository.class);
        when(repo.findAll()).thenReturn(List.of(
                user(1, "alice", "ENC(OLD:SEEDA)"),
                user(2, "bob", "ENC(CUR:SEEDB)"),
                user(3, "carol", "ENC(garbage)"),
                user(4, "dave", null)));
        when(repo.replaceOtpSecret(anyLong(), anyString(), anyString())).thenReturn(1);

        SecretRekeyService.OtpResult r = service(repo).rekeyOtpSecrets();

        assertEquals(1, r.resealed());
        assertEquals(List.of("carol"), r.unreadable());
        verify(repo).replaceOtpSecret(1L, "ENC(OLD:SEEDA)", "ENC(NEW:SEEDA)");
        verify(repo, never()).replaceOtpSecret(eq(2L), anyString(), anyString());
        verify(repo, never()).replaceOtpSecret(eq(3L), anyString(), anyString());
    }

    @Test
    @DisplayName("OTP seed — 그사이 다시 등록돼 바뀌었으면(0행) 재봉인 건수에 넣지 않는다")
    void otpSecretChangedMeanwhile() {
        UserRepository repo = Mockito.mock(UserRepository.class);
        when(repo.findAll()).thenReturn(List.of(user(1, "alice", "ENC(OLD:SEEDA)")));
        when(repo.replaceOtpSecret(anyLong(), anyString(), anyString())).thenReturn(0);
        assertEquals(0, service(repo).rekeyOtpSecrets().resealed());
    }

    @Test
    @DisplayName("properties 재봉인 — 이전 키 ENC 값만 같은 평문으로 다시 쓰고, 주석·순서·나머지 줄은 그대로")
    void propertiesFileResealsPreviousKeyValues(@TempDir Path dir) throws Exception {
        File f = dir.resolve("application.properties").toFile();
        Files.write(f.toPath(), List.of(
                "# comment spring.datasource.password=ENC(OLD:in-comment)",
                "spring.datasource.url=jdbc:mariadb://h/db",
                "spring.datasource.password=ENC(OLD:dbpw)",
                "llm.api.key = ENC(OLD:other)",
                "rag.elasticsearch.password=ENC(CUR:cur)"), StandardCharsets.UTF_8);

        assertEquals(List.of("spring.datasource.password", "llm.api.key"), service(null).rekeyPropertiesFile(f));
        assertEquals(List.of(
                "# comment spring.datasource.password=ENC(OLD:in-comment)",
                "spring.datasource.url=jdbc:mariadb://h/db",
                "spring.datasource.password=ENC(NEW:dbpw)",
                "llm.api.key=ENC(NEW:other)",
                "rag.elasticsearch.password=ENC(CUR:cur)"), Files.readAllLines(f.toPath(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("properties 재봉인 — 현재 키 값·평문·풀리지 않는 값·파일 없음은 건드리지 않는다")
    void propertiesFileUntouched(@TempDir Path dir) throws Exception {
        SecretRekeyService s = service(null);
        for (String v : List.of("ENC(CUR:dbpw)", "plain-password", "ENC(garbage)")) {
            File f = dir.resolve("p-" + Math.abs(v.hashCode()) + ".properties").toFile();
            Files.write(f.toPath(), List.of("spring.datasource.password=" + v), StandardCharsets.UTF_8);
            assertTrue(s.rekeyPropertiesFile(f).isEmpty(), v);
            assertEquals(List.of("spring.datasource.password=" + v), Files.readAllLines(f.toPath(), StandardCharsets.UTF_8));
        }
        assertTrue(s.rekeyPropertiesFile(null).isEmpty());
        assertTrue(s.rekeyPropertiesFile(dir.resolve("missing.properties").toFile()).isEmpty());
    }

    /** JAR 안 application.properties 처럼 보이는 출처 — 내용은 메모리에서 준다. */
    private static final class FakeJarResource extends ClassPathResource {
        private final String body;
        FakeJarResource(String body) { super("application.properties"); this.body = body; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)); }
        @Override public boolean exists() { return true; }
    }

    /** Spring Boot 설정 로더처럼 리소스를 OriginTrackedResource 로 감싸 읽는다(실제 운영에서 CLASSPATH 판정이 빗나간 원인). */
    private static PropertySource<?> load(String name, org.springframework.core.io.Resource r) throws Exception {
        return new PropertiesPropertySourceLoader().load(name, org.springframework.boot.origin.OriginTrackedResource.of(r, null)).get(0);
    }

    @Test
    @DisplayName("재빌드 없는 사내망 — 작업 디렉토리 application.properties 가 JAR 사본을 덮으면 그 파일을 찾아 재봉인한다")
    void externalFileThatSpringReadIsResealed(@TempDir Path dir) throws Exception {
        File ext = dir.resolve("application.properties").toFile();
        Files.write(ext.toPath(), List.of("spring.datasource.password=ENC(OLD:prod-pw)", "llm.api.key=ENC(OLD:key)"),
                StandardCharsets.UTF_8);
        StandardEnvironment env = new StandardEnvironment();
        // Spring 은 외부 파일을 클래스패스보다 앞에 둔다
        env.getPropertySources().addLast(load("file [application.properties]", new FileSystemResource(ext)));
        env.getPropertySources().addLast(load("class path resource [application.properties]",
                new FakeJarResource("spring.datasource.password=ENC(OLD:dev-pw)\n")));
        SecretRekeyService s = service(null, env);

        SecretRekeyService.DbSource src = s.datasourcePasswordSource();
        assertEquals(SecretRekeyService.DbSource.Kind.FILE, src.kind());
        assertEquals(ext.getAbsolutePath(), src.where());
        assertTrue(src.previousKey());

        List<File> files = s.propertiesFilesToReseal();
        assertEquals(1, files.size(), "JAR 안 사본은 대상이 아니다 — 고칠 수 없다");
        assertEquals(ext.getCanonicalPath(), files.get(0).getCanonicalPath());
        assertEquals(List.of("spring.datasource.password", "llm.api.key"), s.rekeyPropertiesFile(files.get(0)));
        assertEquals("spring.datasource.password=ENC(NEW:prod-pw)", Files.readAllLines(ext.toPath(), StandardCharsets.UTF_8).get(0));
    }

    @Test
    @DisplayName("DB 비밀번호 출처 — JAR 안 사본만 있으면 CLASSPATH, 출처 정보가 없는 값은 OTHER")
    void datasourceSourceKinds() throws Exception {
        StandardEnvironment jarOnly = new StandardEnvironment();
        jarOnly.getPropertySources().addLast(load("class path resource [application.properties]",
                new FakeJarResource("spring.datasource.password=ENC(OLD:dev-pw)\n")));
        SecretRekeyService s = service(null, jarOnly);
        assertEquals(SecretRekeyService.DbSource.Kind.CLASSPATH, s.datasourcePasswordSource().kind());
        assertTrue(s.datasourcePasswordSource().previousKey());
        assertTrue(s.propertiesFilesToReseal().isEmpty());

        StandardEnvironment other = new StandardEnvironment();
        other.getPropertySources().addFirst(new MapPropertySource("custom", Map.of("spring.datasource.password", "ENC(CUR:x)")));
        SecretRekeyService.DbSource src = service(null, other).datasourcePasswordSource();
        assertEquals(SecretRekeyService.DbSource.Kind.OTHER, src.kind());
        assertFalse(src.previousKey());

        assertEquals(SecretRekeyService.DbSource.Kind.NONE, service(null, null).datasourcePasswordSource().kind());
    }
}
