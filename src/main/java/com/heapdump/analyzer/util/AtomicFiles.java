package com.heapdump.analyzer.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.UUID;

/**
 * 설정 파일을 통째로 바꿔 쓴다 (보안 조치 S6-003, 2026-12-23 — BACKEND_NOTES.md 함정 133).
 *
 * <p>{@code Files.write}·Jackson {@code writeValue(File)} 는 원본을 먼저 비우고 쓴다. 디스크가 차면 앞부분만 남아
 * settings.json 이 깨지고, 다음 기동에서 2차 인증·계정 잠금 같은 보안 설정이 기본값으로 돌아갔다.
 * 여기서는 같은 디렉터리의 임시 파일에 끝까지 쓴 뒤 이름을 바꾼다 — 실패하면 원본은 그대로다.
 */
public final class AtomicFiles {

    private static final Logger logger = LoggerFactory.getLogger(AtomicFiles.class);

    private AtomicFiles() { }

    /**
     * {@code file} 의 내용을 {@code content} 로 바꾼다. 심볼릭 링크면 가리키는 파일을 바꾸고, 기존 권한·소유자를 유지한다.
     *
     * <p>디렉터리에 새 파일을 만들 권한이 없을 때만(파일 자체는 쓸 수 있는 배치) 종전처럼 제자리에 쓴다.
     * 그 밖의 실패(디스크 부족 등)는 제자리 쓰기로 넘어가지 않고 던진다 — 넘어가면 원본이 잘린다.
     */
    public static void write(Path file, byte[] content) throws IOException {
        Path target = Files.exists(file) ? file.toRealPath() : file.toAbsolutePath();
        Path tmp = target.resolveSibling("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                keepAttributes(target, tmp);   // 내용을 쓰기 전에 — 잠깐이라도 원본보다 넓은 권한으로 두지 않는다
                ByteBuffer buf = ByteBuffer.wrap(content);
                while (buf.hasRemaining()) ch.write(buf);
                ch.force(true);
            } catch (AccessDeniedException e) {
                if (Files.exists(tmp) || !Files.isWritable(target)) throw e;
                logger.warn("[AtomicFiles] 디렉터리에 쓸 수 없어 제자리에 씁니다: {}", target);
                Files.write(target, content);
                return;
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 기존 파일의 권한·소유자를 옮긴다. 새로 만드는 파일이면 umask 를 따른다. */
    private static void keepAttributes(Path from, Path to) throws IOException {
        if (!Files.exists(from)) return;
        PosixFileAttributeView src = Files.getFileAttributeView(from, PosixFileAttributeView.class);
        PosixFileAttributeView dst = Files.getFileAttributeView(to, PosixFileAttributeView.class);
        if (src == null || dst == null) return;   // POSIX 가 아닌 파일시스템
        PosixFileAttributes a = src.readAttributes();
        try {
            if (!a.owner().equals(dst.readAttributes().owner())) dst.setOwner(a.owner());
            if (!a.group().equals(dst.readAttributes().group())) dst.setGroup(a.group());
        } catch (IOException e) {
            logger.debug("[AtomicFiles] 소유자 유지 실패(root 가 아니면 정상): {} — {}", from, e.toString());
        }
        dst.setPermissions(a.permissions());   // 소유자를 바꾼 뒤에 — chown 이 일부 비트를 지운다
    }
}
