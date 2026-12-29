package com.heapdump.analyzer.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/**
 * 저장소({@code dumpfiles/})에 파일을 넣는 이동 — 같은 이름이 있으면 <b>절대 덮어쓰지 않는다</b> (2026-12-23, v2.8.1).
 *
 * <p>⚠ {@code Files.move(src, target)} 는 {@code REPLACE_EXISTING} 이 없어도 안전하지 않다. 같은 파일시스템에서는 '있는지 확인' 과
 * '이름 바꾸기' 가 따로라, 같은 이름을 동시에 옮기면 둘 다 성공하고 앞 파일이 사라진다(4000회 중 2589회 재현).
 * 하드링크 만들기는 대상이 있으면 커널이 거부하므로 확인과 생성이 한 동작이다.
 */
public final class StoreFiles {

    private static final Logger logger = LoggerFactory.getLogger(StoreFiles.class);

    /** 다른 파일시스템에서 옮겨 오는 동안의 이름 — 점으로 시작해 어느 목록에도 보이지 않는다. */
    private static final String STAGED_PREFIX = ".incoming-";
    private static final String STAGED_SUFFIX = ".part";

    /** 하드링크를 못 만드는 파일시스템용 — 확인과 이동 사이에 다른 이동이 끼지 못하게 한다. */
    private static final Object MOVE_LOCK = new Object();

    private StoreFiles() {}

    /**
     * {@code source} 를 {@code target} 으로 옮긴다. 대상 디렉토리는 있어야 한다.
     *
     * @throws FileAlreadyExistsException 같은 이름이 이미 있다(동시에 옮긴 경우 포함) — {@code source} 는 그대로 남는다
     */
    public static void moveNoReplace(Path source, Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        if (link(source, target)) return;

        Path dir = target.toAbsolutePath().getParent();
        if (Files.getFileStore(source).equals(Files.getFileStore(dir))) {
            lockedMove(source, target);
            return;
        }
        // 다른 파일시스템(원격 전송의 /tmp 등) — 숨긴 이름으로 다 받은 뒤 넣는다. 바로 복사하면 받는 도중의 파일이 목록에 보인다
        Path staged = dir.resolve(STAGED_PREFIX + UUID.randomUUID() + STAGED_SUFFIX);
        try {
            Files.copy(source, staged);
            if (!link(staged, target)) lockedMove(staged, target);
        } finally {
            Files.deleteIfExists(staged);
        }
        Files.delete(source);
    }

    /** 하드링크로 옮긴다. 이 파일시스템·권한에서 링크를 만들 수 없으면 false. */
    private static boolean link(Path source, Path target) throws IOException {
        try {
            Files.createLink(target, source);
        } catch (FileAlreadyExistsException e) {
            throw e;
        } catch (IOException | UnsupportedOperationException e) {
            logger.debug("[StoreFiles] 하드링크 불가 — 다른 방법으로 옮긴다: {}", e.toString());
            return false;
        }
        try {
            Files.delete(source);
        } catch (IOException e) {
            Files.deleteIfExists(target);   // 두 곳에 남기지 않는다 — 원본은 그대로 있다
            throw e;
        }
        return true;
    }

    private static void lockedMove(Path source, Path target) throws IOException {
        synchronized (MOVE_LOCK) {
            Files.move(source, target);
        }
    }

    /** 옮기던 중 서버가 꺼져 남은 {@code .incoming-*.part} 를 지운다. 이동이 없는 기동 시점에만 부른다. */
    public static int sweepStaged(File dir) {
        File[] left = dir.listFiles((d, n) -> n.startsWith(STAGED_PREFIX) && n.endsWith(STAGED_SUFFIX));
        int n = 0;
        if (left != null) for (File f : left) if (f.isFile() && f.delete()) n++;
        return n;
    }
}
