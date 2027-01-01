package com.heapdump.analyzer.util;

import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * 분석 원본·산출물 삭제 — 지우지 못한 것을 모아 알린다 (보안 조치 S6-005).
 *
 * <p>종전엔 {@code File.delete()} 의 {@code false} 를 버려, 덤프가 디스크에 남아도 화면은 "삭제 완료" 였다.
 * 사용자가 삭제를 요청한 경로는 {@link #file}·{@link #tree} 로 지우고 {@link #requireAllDeleted} 로 끝낸다.
 * 이유(권한·읽기 전용 등)와 전체 경로는 로그에만, 사용자에게는 파일 이름만 준다.
 */
public final class FileDeletes {

    private static final int MAX_NAMES = 5;

    private final Logger log;
    private final String tag;
    private final List<String> failed = new ArrayList<>();

    public FileDeletes(Logger log, String tag) {
        this.log = log;
        this.tag = tag;
    }

    /** 파일 하나. 없으면 성공으로 본다. @return 지금 그 파일이 없으면 true */
    public boolean file(File f) {
        if (f == null) return true;
        try {
            Files.deleteIfExists(f.toPath());
            return true;
        } catch (IOException | SecurityException e) {
            log.error("[{}] 삭제 실패: {} — {}", tag, f.getAbsolutePath(), e.toString());
            failed.add(f.getName());
            return false;
        }
    }

    /** 디렉토리 트리(링크는 따라가지 않는다). 지울 수 있는 것은 모두 지운다. */
    public boolean tree(File dir) {
        if (dir == null || !Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return true;
        int before = failed.size();
        try {
            Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) { return del(p); }
                @Override public FileVisitResult visitFileFailed(Path p, IOException e) { return del(p); }
                @Override public FileVisitResult postVisitDirectory(Path p, IOException e) {
                    // 안의 것이 남았으면 디렉토리 실패는 당연하다 — 이름을 두 번 세지 않는다
                    return failed.size() > before ? FileVisitResult.CONTINUE : del(p);
                }
                private FileVisitResult del(Path p) {
                    file(p.toFile());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.error("[{}] 디렉토리 삭제 실패: {} — {}", tag, dir.getAbsolutePath(), e.toString());
            failed.add(dir.getName());
        }
        return failed.size() == before;
    }

    public boolean allDeleted() { return failed.isEmpty(); }

    /** 하나라도 남았으면 던진다. {@code consequence} 는 그래서 어떻게 됐는지(예: "분석 기록은 그대로 두었습니다."). */
    public void requireAllDeleted(String consequence) {
        if (failed.isEmpty()) return;
        StringBuilder names = new StringBuilder(String.join(", ", failed.subList(0, Math.min(MAX_NAMES, failed.size()))));
        if (failed.size() > MAX_NAMES) names.append(" 외 ").append(failed.size() - MAX_NAMES).append("개");
        throw new UserFacingException("서버에서 지우지 못한 파일이 있습니다(" + names + "). " + consequence + " 관리자에게 문의하세요.");
    }
}
