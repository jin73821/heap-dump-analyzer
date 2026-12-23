package com.heapdump.analyzer.service;

import com.heapdump.analyzer.model.entity.User;
import com.heapdump.analyzer.repository.UserRepository;
import com.heapdump.analyzer.util.AesEncryptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.OriginTrackedResource;
import org.springframework.boot.origin.SystemEnvironmentOrigin;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * 암호화 키 이행 — 이전 키로 봉인된 시크릿을 현재 키로 옮긴다 (보안 조치 H6, 2026-12-12).
 *
 * <p>운영에 {@code HEAP_ANALYZER_ENCRYPTION_KEY} 가 없어 모든 시크릿이 소스에 있는 내장 기본 키로 암호화돼 있었다. 키를 넣고
 * 기동하면 {@link AesEncryptor} 가 옛 값을 이전 키로 풀어 주므로 앱은 그대로 돈다. 남는 일은 저장된 값을 새 키로 다시 쓰는
 * 것이고, 세 곳에 나뉘어 있다.
 * <ol>
 *   <li>settings.json·application.properties 의 시크릿(LLM·RAG·SSO) — {@code SecretValue} 가 봉인하고
 *       {@code HeapDumpAnalyzerService.loadPersistedSettings} 가 기동 때 한 번 저장한다.</li>
 *   <li>{@code users.otp_secret} — 여기서 사용자마다 compare-and-set 으로 바꾼다.</li>
 *   <li>application.properties 파일의 {@code ENC(…)} 줄 — 여기서 이전 키 값만 같은 평문 그대로 새 키로 다시 쓴다. 대상 파일은
 *       ① <b>Spring 이 실제로 읽은 외부 설정 파일</b>(설정 출처 {@link OriginLookup} 로 찾는다 — 작업 디렉토리의
 *       application.properties, {@code config/} 아래 등) ② 화면 설정을 되쓰는 파일
 *       ({@code HeapDumpAnalyzerService.findExternalPropertiesFile} — 개발 서버는 소스의 application.properties).
 *       ①이 있으면 <b>재빌드 없이</b> 다음 기동부터 새 키 값을 읽는다(재빌드가 안 되는 사내망, v2.7.13).
 *       DB 비밀번호를 JAR 안 사본에서 읽는 개발 서버는 다음 빌드 때 바뀐다(그전까지는 이전 키로 풀린다).</li>
 * </ol>
 * DB 비밀번호를 JAR 안이나 환경변수에서 읽고 있어 앱이 고칠 수 없으면, 무엇을 하면 되는지 경고로 남긴다.
 * 기본 키로 돌고 있으면 아무것도 바꾸지 않고 경고만 남긴다. 현재 키로도 이전 키로도 풀리지 않는 값은 건드리지 않는다
 * (OTP 는 그 사용자의 OTP 초기화가 필요하다).
 */
@Service
public class SecretRekeyService {

    private static final Logger logger = LoggerFactory.getLogger(SecretRekeyService.class);

    static final String DATASOURCE_PASSWORD_KEY = "spring.datasource.password";

    private final UserRepository userRepository;
    private final HeapDumpAnalyzerService analyzerService;
    /** 설정 출처 조회용 — 테스트에서는 null 일 수 있다 */
    private final Environment environment;

    /** 테스트가 이전 키 상태를 만들 수 있게 바꿔 끼우는 지점. 운영은 AesEncryptor 그대로다. */
    Function<String, AesEncryptor.Decrypted> decryptor = AesEncryptor::decryptIfEncryptedChecked;
    UnaryOperator<String> encryptor = AesEncryptor::encrypt;

    public SecretRekeyService(UserRepository userRepository, HeapDumpAnalyzerService analyzerService,
                              Environment environment) {
        this.userRepository = userRepository;
        this.analyzerService = analyzerService;
        this.environment = environment;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (AesEncryptor.isUsingDefaultKey()) {
            logger.warn("[Secret] 내장 기본 키로 시크릿을 암복호화하고 있습니다 — 소스를 가진 사람은 DB 비밀번호·API 키·OTP seed 를 풀 수 있습니다."
                    + " security/encryption.key 에 키를 두고 restart.sh 로 재기동하세요(docs/guide/BACKEND_NOTES.md 'AES 암호화').");
            return;
        }
        OtpResult otp = rekeyOtpSecrets();
        Map<String, List<String>> props = new LinkedHashMap<>();
        for (File f : propertiesFilesToReseal()) {
            List<String> keys = rekeyPropertiesFile(f);
            if (!keys.isEmpty()) props.put(f.getAbsolutePath(), keys);
        }
        boolean db = props.values().stream().anyMatch(k -> k.contains(DATASOURCE_PASSWORD_KEY));
        DbSource src = datasourcePasswordSource();
        logger.info("[Secret] action=rekey-check key=env otpResealed={} otpUnreadable={} dbPasswordResealed={} propsResealed={}"
                        + " dbPasswordSource={} previousKeyHits={} by=system",
                otp.resealed, otp.unreadable, db, props, src.describe(), AesEncryptor.previousKeyDecryptCount());
        warnIfDbPasswordStuck(src, props.keySet());
        if (!otp.unreadable.isEmpty()) {
            logger.warn("[Secret] 현재 키·이전 키 모두로 풀리지 않는 OTP seed — 해당 사용자는 OTP 로그인이 안 된다. 관리자 화면에서 OTP 초기화 필요: {}",
                    otp.unreadable);
        }
    }

    /** OTP seed 재봉인 결과 — 옮긴 건수와 어느 키로도 풀리지 않는 사용자. */
    record OtpResult(int resealed, List<String> unreadable) {}

    OtpResult rekeyOtpSecrets() {
        int resealed = 0;
        List<String> unreadable = new ArrayList<>();
        for (User u : userRepository.findAll()) {
            String stored = u.getOtpSecret();
            if (stored == null || !stored.startsWith("ENC(")) continue;
            AesEncryptor.Decrypted d = decryptor.apply(stored);
            if (d.isFailed() || !d.healthy()) {
                unreadable.add(u.getUsername());
                continue;
            }
            if (!d.previousKey()) continue;
            try {
                String next = "ENC(" + encryptor.apply(d.value()) + ")";
                if (userRepository.replaceOtpSecret(u.getId(), stored, next) == 1) {
                    resealed++;
                    logger.info("[Secret] action=rekey target=otp_secret user={} by=system", u.getUsername());
                } else {
                    logger.info("[Secret] OTP seed 가 그사이 바뀌어 재봉인을 건너뜀: user={}", u.getUsername());
                }
            } catch (RuntimeException e) {
                logger.warn("[Secret] OTP seed 재봉인 실패 user={} — {}", u.getUsername(), e.toString());
            }
        }
        return new OtpResult(resealed, unreadable);
    }

    /**
     * properties 파일의 {@code key=ENC(…)} 줄 가운데 이전 키로 풀리는 값만 현재 키로 다시 쓴다. 바꾼 키 목록을 돌려준다.
     * 평문은 그대로라 값은 바뀌지 않는다 — 화면 변경분을 덮을 걱정이 없다. 주석·평문·현재 키 값·풀리지 않는 값은 건드리지 않는다.
     */
    List<String> rekeyPropertiesFile(File propsFile) {
        List<String> changed = new ArrayList<>();
        if (propsFile == null || !propsFile.isFile()) return changed;
        try {
            List<String> lines = Files.readAllLines(propsFile.toPath(), StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) continue;
                int eq = t.indexOf('=');
                if (eq <= 0) continue;
                String key = t.substring(0, eq).trim();
                String value = t.substring(eq + 1).trim();
                if (!value.startsWith("ENC(") || !value.endsWith(")")) continue;
                AesEncryptor.Decrypted d = decryptor.apply(value);
                if (d.isFailed() || !d.healthy() || !d.previousKey()) continue;
                lines.set(i, key + "=ENC(" + encryptor.apply(d.value()) + ")");
                changed.add(key);
            }
            if (!changed.isEmpty()) {
                com.heapdump.analyzer.util.PropertiesLines.writeLines(propsFile.toPath(), lines);
                logger.info("[Secret] action=rekey target=properties file={} keys={} by=system", propsFile.getAbsolutePath(), changed);
            }
        } catch (IOException | RuntimeException e) {
            logger.warn("[Secret] properties 재봉인 실패 file={} — {}", propsFile.getAbsolutePath(), e.toString());
            changed.clear();
        }
        return changed;
    }

    /** 재봉인 대상 — Spring 이 읽은 외부 설정 파일(ENC 값이 있는 것) + 화면 설정을 되쓰는 파일. 같은 파일은 한 번만. */
    List<File> propertiesFilesToReseal() {
        Map<String, File> out = new LinkedHashMap<>();
        if (environment instanceof ConfigurableEnvironment ce) {
            for (PropertySource<?> ps : ce.getPropertySources()) {
                if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(ps)) continue;
                if (!(ps instanceof EnumerablePropertySource<?> eps)) continue;
                for (String name : eps.getPropertyNames()) {
                    if (!String.valueOf(eps.getProperty(name)).trim().startsWith("ENC(")) continue;
                    File f = externalFile(OriginLookup.getOrigin(ps, name));
                    if (f != null) out.putIfAbsent(canonical(f), f);
                    break;   // 한 출처 = 한 파일 — ENC 값 하나로 파일을 알면 충분하다
                }
            }
        }
        File writeBack = analyzerService != null ? analyzerService.findExternalPropertiesFilePublic() : null;
        if (writeBack != null && writeBack.isFile()) out.putIfAbsent(canonical(writeBack), writeBack);
        return new ArrayList<>(out.values());
    }

    /** 출처가 JAR 밖의 파일이면 그 파일, 아니면 null(클래스패스·환경변수·명령줄). */
    static File externalFile(Origin origin) {
        for (Origin o = origin; o != null; o = o.getParent()) {
            if (!(o instanceof TextResourceOrigin tro)) continue;
            Resource r = unwrap(tro.getResource());
            if (r == null || isClasspath(r) || !r.isFile()) return null;
            try {
                File f = r.getFile();
                return f.isFile() ? f : null;
            } catch (IOException e) {
                logger.debug("[Secret] 설정 출처를 파일로 바꾸지 못함: {} — {}", r, e.toString());
                return null;
            }
        }
        return null;
    }

    /** Spring Boot 는 설정 파일 리소스를 {@link OriginTrackedResource} 로 감싸 둔다 — 실제 리소스를 꺼낸다. */
    static Resource unwrap(Resource r) {
        Resource cur = r;
        for (int i = 0; i < 4 && cur instanceof OriginTrackedResource otr; i++) cur = otr.getResource();
        return cur;
    }

    /** JAR(클래스패스) 안의 설정인가 — 압축을 풀어 실행할 때의 target/classes 도 클래스패스로 본다. */
    static boolean isClasspath(Resource r) {
        if (r instanceof ClassPathResource) return true;
        String d = r.getDescription();
        return d != null && d.startsWith("class path resource");
    }

    private static String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }

    /** DB 비밀번호를 어디서 읽었나 — 우선순위가 가장 높은 출처. */
    record DbSource(Kind kind, String where, boolean previousKey) {
        enum Kind { FILE, CLASSPATH, ENV, OTHER, NONE }
        String describe() { return kind + (where == null ? "" : "(" + where + ")"); }
    }

    DbSource datasourcePasswordSource() {
        if (!(environment instanceof ConfigurableEnvironment ce)) return new DbSource(DbSource.Kind.NONE, null, false);
        for (PropertySource<?> ps : ce.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(ps)) continue;
            if (!ps.containsProperty(DATASOURCE_PASSWORD_KEY)) continue;
            String value = String.valueOf(ps.getProperty(DATASOURCE_PASSWORD_KEY)).trim();
            boolean prev = false;
            if (value.startsWith("ENC(") && value.endsWith(")")) {
                AesEncryptor.Decrypted d = decryptor.apply(value);
                prev = !d.isFailed() && d.healthy() && d.previousKey();
            }
            Origin origin = OriginLookup.getOrigin(ps, DATASOURCE_PASSWORD_KEY);
            File f = externalFile(origin);
            if (f != null) return new DbSource(DbSource.Kind.FILE, f.getAbsolutePath(), prev);
            for (Origin o = origin; o != null; o = o.getParent()) {
                if (o instanceof TextResourceOrigin tro && tro.getResource() != null && isClasspath(unwrap(tro.getResource()))) {
                    return new DbSource(DbSource.Kind.CLASSPATH, "JAR 안 application.properties", prev);
                }
                if (o instanceof SystemEnvironmentOrigin) return new DbSource(DbSource.Kind.ENV, "환경변수", prev);
            }
            return new DbSource(DbSource.Kind.OTHER, ps.getName(), prev);
        }
        return new DbSource(DbSource.Kind.NONE, null, false);
    }

    /** 실행 중인 DB 비밀번호가 이전 키 값인데 앱이 그 자리를 고칠 수 없으면 할 일을 남긴다. */
    void warnIfDbPasswordStuck(DbSource src, java.util.Set<String> resealedFiles) {
        if (!src.previousKey()) return;
        switch (src.kind()) {
            case FILE -> {
                if (resealedFiles.contains(src.where())) {
                    logger.info("[Secret] DB 비밀번호를 읽는 {} 를 새 키로 다시 봉인했다 — 다음 기동부터 새 키 값을 읽는다(재빌드 불필요)", src.where());
                }
            }
            case CLASSPATH -> {
                File wb = analyzerService != null ? analyzerService.findExternalPropertiesFilePublic() : null;
                boolean devSource = wb != null && wb.getPath().replace('\\', '/').endsWith("src/main/resources/application.properties");
                if (devSource) {
                    logger.info("[Secret] DB 비밀번호를 JAR 안 사본에서 읽는다 — 소스 application.properties 는 새 키 값이니 다음 빌드 때 JAR 에 반영된다");
                } else {
                    logger.warn("[Secret] DB 비밀번호를 JAR 안 application.properties 에서 읽고 있고 이전 키 값이다(이전 키로 풀려 동작은 한다)."
                            + " 재빌드 없이 바꾸려면 작업 디렉토리({})에 application.properties 를 두고 JAR 의 spring.datasource.password 줄을"
                            + " 그대로 옮겨 넣은 뒤 재기동하라 — 앱이 그 파일을 새 키로 다시 봉인한다", System.getProperty("user.dir"));
                }
            }
            case ENV, OTHER -> logger.warn("[Secret] DB 비밀번호를 {} 에서 받고 있고 이전 키 값이다 — 앱이 바꿀 수 없다."
                    + " bash heap_enc.sh '<비밀번호>' 로 다시 암호화해 그 자리에 넣어라(heap_enc.sh 도 security/encryption.key 를 쓴다)", src.describe());
            default -> { }
        }
    }
}
