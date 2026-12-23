package com.heapdump.analyzer.parser.sosreport;

import java.util.List;
import java.util.regex.Pattern;

/**
 * sosreport 규칙의 시그니처·임계값 단일 출처(2026-12-23). 규칙을 바꾸면 {@link #RULESET} 을 올린다 —
 * 저장된 결과의 {@code meta.ruleset} 과 다르면 화면이 재분석을 안내한다.
 */
public final class SosRules {

    private SosRules() {}

    public static final String RULESET = "2026.12-1";

    /** 로그 시그니처 — {@code needles} 중 하나가 줄에 들어 있으면 센다(대소문자 구분, 정규식 없음 — 수백 MB 로그를 한 번에 훑는다). */
    public record LogSig(String code, String severity, String area, String title, String advice, List<String> needles) {}

    public static final String A_KERNEL = "커널", A_MEMORY = "메모리", A_STORAGE = "저장장치", A_LOAD = "부하",
            A_SERVICE = "서비스", A_NETWORK = "네트워크", A_CONFIG = "설정", A_COLLECT = "수집";

    public static final List<LogSig> LOG_SIGS = List.of(
            new LogSig("KERNEL_PANIC", "Critical", A_KERNEL, "커널 패닉 기록이 있습니다",
                    "패닉 직전의 Call Trace 와 vmcore(/var/crash)를 확보해 원인 모듈을 확인하세요. kdump 가 꺼져 있으면 먼저 켭니다.",
                    List.of("Kernel panic")),
            new LogSig("HARD_LOCKUP", "Critical", A_KERNEL, "하드 락업(NMI watchdog)이 감지됐습니다",
                    "인터럽트가 막힌 채 CPU 가 멈춘 상태입니다. 하드웨어·펌웨어·드라이버를 점검하고 Call Trace 의 모듈을 확인하세요.",
                    List.of("hard LOCKUP")),
            new LogSig("KERNEL_OOPS", "High", A_KERNEL, "커널 Oops/BUG 기록이 있습니다",
                    "Call Trace 의 모듈(서드파티 드라이버 여부)과 커널 버전의 알려진 결함을 확인하세요.",
                    List.of("BUG: unable to handle", "Oops: ", "kernel BUG at", "general protection fault")),
            new LogSig("SOFT_LOCKUP", "High", A_KERNEL, "소프트 락업이 감지됐습니다",
                    "CPU 가 일정 시간 스케줄링을 못 했습니다. 가상화 환경이면 호스트 과할당(steal), 물리 장비면 드라이버·IO 지연을 확인하세요.",
                    List.of("soft lockup")),
            new LogSig("RCU_STALL", "High", A_KERNEL, "RCU stall 이 감지됐습니다",
                    "CPU 가 오래 선점되지 못했습니다. 소프트 락업과 같은 시각이면 같은 원인으로 보고 CPU 과할당·IO 지연을 확인하세요.",
                    List.of("self-detected stall", "detected stalls on CPUs", "detected stall on CPU")),
            new LogSig("HUNG_TASK", "High", A_KERNEL, "오래 멈춘 태스크(hung task)가 있습니다",
                    "'blocked for more than N seconds' 는 대개 IO 지연입니다. 같은 시각의 디스크·멀티패스·NFS 오류를 함께 보세요.",
                    List.of("blocked for more than")),
            new LogSig("MCE", "High", A_KERNEL, "하드웨어 오류(Machine Check)가 기록됐습니다",
                    "mcelog/rasdaemon 기록으로 CPU·메모리 뱅크를 확인하고 하드웨어 점검을 요청하세요.",
                    List.of("[Hardware Error]", "Machine check events logged")),
            new LogSig("OOM_KILLER", "High", A_MEMORY, "OOM killer 가 프로세스를 종료했습니다",
                    "종료된 프로세스와 그 시각의 메모리 사용을 확인하세요. JVM 이면 힙(-Xmx)과 네이티브 메모리 합이 물리 메모리를 넘는지 봅니다.",
                    List.of("invoked oom-killer", "Out of memory: Kill", "oom-kill:", "Memory cgroup out of memory")),
            new LogSig("PAGE_ALLOC_FAIL", "Medium", A_MEMORY, "페이지 할당 실패가 기록됐습니다",
                    "메모리 단편화나 부족입니다. order 값이 높으면 단편화(vm.min_free_kbytes·THP), 낮으면 실제 부족을 의심하세요.",
                    List.of("page allocation failure")),
            new LogSig("FS_READONLY", "Critical", A_STORAGE, "파일시스템이 읽기 전용으로 바뀌었습니다",
                    "하위 장치 오류로 커널이 보호 조치를 한 것입니다. 장치·경로 오류를 해결한 뒤 fsck/xfs_repair 후 다시 마운트하세요.",
                    List.of("Remounting filesystem read-only", "xfs_do_force_shutdown", "Filesystem has been shut down", "remounting filesystem read-only")),
            new LogSig("FS_ERROR", "High", A_STORAGE, "파일시스템 오류가 기록됐습니다",
                    "메타데이터 손상 가능성이 있습니다. 하위 장치 IO 오류 여부를 먼저 보고, 점검 창에서 fsck/xfs_repair 를 계획하세요.",
                    List.of("EXT4-fs error", "Metadata corruption detected", "XFS: Internal error", "Corruption of in-memory data")),
            new LogSig("IO_ERROR", "High", A_STORAGE, "디스크 IO 오류가 기록됐습니다",
                    "장치·케이블·스토리지 경로를 점검하세요. 멀티패스 환경이면 실패한 경로와 같은 시각인지 확인합니다.",
                    List.of("I/O error", "blk_update_request:", "critical medium error", "Medium Error", "print_req_error")),
            new LogSig("MULTIPATH_PATH_DOWN", "Medium", A_STORAGE, "멀티패스 경로 실패가 기록됐습니다",
                    "남은 경로 수를 확인하세요. 0 이 된 적이 있으면 IO 가 멈췄을 수 있습니다.",
                    List.of("remaining active paths:", "checker failed path", "Fail path")),
            new LogSig("NFS_TIMEOUT", "Medium", A_STORAGE, "NFS 서버 무응답이 기록됐습니다",
                    "NFS 서버·네트워크 상태를 확인하세요. hard 마운트면 그동안 프로세스가 멈춥니다.",
                    List.of("not responding, still trying", "not responding, timed out")),
            new LogSig("CONNTRACK_FULL", "High", A_NETWORK, "conntrack 테이블이 가득 찼습니다",
                    "패킷이 버려집니다. net.netfilter.nf_conntrack_max 를 올리거나 불필요한 추적을 줄이세요.",
                    List.of("nf_conntrack: table full")),
            new LogSig("SYN_FLOOD", "Low", A_NETWORK, "SYN flooding 경고가 기록됐습니다",
                    "접속 폭주이거나 backlog 부족입니다. net.core.somaxconn·tcp_max_syn_backlog 와 애플리케이션 accept 지연을 확인하세요.",
                    List.of("Possible SYN flooding", "possible SYN flooding")),
            new LogSig("NIC_LINK_DOWN", "Low", A_NETWORK, "NIC 링크 다운이 기록됐습니다",
                    "의도한 작업이 아니면 스위치 포트·케이블을 확인하세요. 본딩이면 반대쪽 슬레이브 상태도 봅니다.",
                    List.of("NIC Link is Down", "Link is Down", "Link is down")),
            new LogSig("FD_EXHAUSTED", "Medium", A_CONFIG, "'Too many open files' 가 기록됐습니다",
                    "해당 프로세스 계정의 nofile 한도(limits.conf, systemd LimitNOFILE)와 파일·소켓 누수를 확인하세요.",
                    List.of("Too many open files")),
            new LogSig("SEGFAULT", "Low", A_SERVICE, "프로세스 segfault 가 기록됐습니다",
                    "반복되는 프로세스가 있으면 코어 덤프를 받아 분석하세요.",
                    List.of("segfault at "))
    );

    /** OOM 희생 프로세스 — "Killed process 1234 (java)" / "Kill process 1234 (java)". */
    public static final Pattern OOM_VICTIM = Pattern.compile("Kill(?:ed)? process (\\d+) \\(([^)]{1,64})\\)");

    public static final int FS_WARN_PCT = 90, FS_CRIT_PCT = 98;
    public static final int INODE_WARN_PCT = 90;
    public static final double MEM_LOW_RATIO = 0.10, MEM_VERY_LOW_RATIO = 0.05;
    public static final double SWAP_HEAVY_RATIO = 0.50;
    public static final int ZOMBIE_WARN = 20;
    public static final long NIC_ERR_WARN = 100;
    public static final double FD_USE_RATIO = 0.80;
    public static final double CONNTRACK_USE_RATIO = 0.80;
    public static final int RECENT_BOOT_MINUTES = 60;
    public static final int AVC_WARN = 20;

    /** 원인 연결표 — {결과, 원인}. 둘 다 소견으로 나왔을 때만 잇는다. */
    public static final String[][] CAUSES = {
            {"OOM_KILLER", "MEM_LOW"}, {"OOM_KILLER", "SWAP_HEAVY"}, {"PAGE_ALLOC_FAIL", "MEM_LOW"},
            {"FS_READONLY", "IO_ERROR"}, {"FS_READONLY", "FS_ERROR"}, {"FS_ERROR", "IO_ERROR"},
            {"IO_ERROR", "MULTIPATH_DEGRADED"}, {"IO_ERROR", "MULTIPATH_PATH_DOWN"},
            {"HUNG_TASK", "IO_ERROR"}, {"HUNG_TASK", "NFS_TIMEOUT"}, {"HUNG_TASK", "MULTIPATH_PATH_DOWN"},
            {"SOFT_LOCKUP", "LOAD_HIGH"}, {"RCU_STALL", "SOFT_LOCKUP"},
            {"KERNEL_PANIC", "KERNEL_OOPS"}, {"KERNEL_PANIC", "HARD_LOCKUP"}, {"KERNEL_PANIC", "MCE"},
            {"REBOOT_RECENT", "KERNEL_PANIC"}, {"REBOOT_RECENT", "HARD_LOCKUP"},
            {"FD_EXHAUSTED", "ULIMIT_DEFAULT"}, {"FD_EXHAUSTED", "FD_NEAR_LIMIT"},
            {"BOND_DEGRADED", "NIC_LINK_DOWN"}, {"NIC_ERRORS", "NIC_LINK_DOWN"},
            {"FAILED_UNITS", "FS_FULL"}, {"LOAD_HIGH", "ZOMBIES"},
    };

    /** 커널 taint 비트 → 설명(주요 비트만). */
    public static final String[][] TAINT_BITS = {
            {"0", "P: 비공개 라이선스 모듈"}, {"1", "F: 강제 로드 모듈"}, {"4", "M: Machine Check 발생"},
            {"7", "D: 커널 Oops/BUG 발생"}, {"9", "W: 커널 경고(WARN) 발생"}, {"12", "O: 트리 밖(out-of-tree) 모듈"},
            {"13", "E: 서명 없는 모듈"}, {"14", "L: 소프트 락업 발생"},
    };

    public static int rank(String severity) {
        if (severity == null) return 0;
        return switch (severity) {
            case "Critical" -> 5;
            case "High" -> 4;
            case "Medium" -> 3;
            case "Low" -> 2;
            case "Info" -> 1;
            default -> 0;
        };
    }
}
