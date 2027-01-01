package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.ChatAttachments;
import com.heapdump.analyzer.util.ChatMessages;
import com.heapdump.analyzer.util.StreamCancelledException;
import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.model.entity.AiChatMessage;
import com.heapdump.analyzer.model.entity.AiChatSession;
import com.heapdump.analyzer.model.entity.AnalysisHistoryEntity;
import com.heapdump.analyzer.repository.AiChatMessageRepository;
import com.heapdump.analyzer.repository.AiChatSessionRepository;
import com.heapdump.analyzer.repository.AnalysisHistoryRepository;
import com.heapdump.analyzer.service.HeapDumpAnalyzerService;
import com.heapdump.analyzer.service.LlmConfigService;
import com.heapdump.analyzer.service.RagService;
import com.heapdump.analyzer.service.llmguard.InputVerdict;
import com.heapdump.analyzer.service.llmguard.LlmGuardService;
import com.heapdump.analyzer.service.llmguard.MaskResult;
import com.heapdump.analyzer.service.promptsecurity.PromptSecurityService;
import com.heapdump.analyzer.util.AuthUtil;
import com.heapdump.analyzer.util.LlmGuardContext;
import com.heapdump.analyzer.util.SseJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.security.Principal;
import java.util.*;
import java.util.stream.Collectors;

@Controller
public class AiChatController {

    private static final Logger logger = LoggerFactory.getLogger(AiChatController.class);

    private final AiChatSessionRepository sessionRepo;
    private final AiChatMessageRepository messageRepo;
    private final AnalysisHistoryRepository historyRepo;
    private final HeapDumpAnalyzerService analyzerService;
    private final LlmConfigService llmConfig;
    private final com.heapdump.analyzer.config.HeapDumpConfig config;
    private final RagService ragService;
    /** 입력 점검·우회 저장 경로 재가림·읽기 시점 가림 (LLM Guard). */
    private final LlmGuardService guard;
    /** 사내 Prompt Security — 저장 전 입력 검사·우회 저장 경로 검사. 비활성이면 모두 통과. */
    private final PromptSecurityService promptSecurity;

    public AiChatController(AiChatSessionRepository sessionRepo,
                            AiChatMessageRepository messageRepo,
                            AnalysisHistoryRepository historyRepo,
                            HeapDumpAnalyzerService analyzerService,
                            LlmConfigService llmConfig,
                            com.heapdump.analyzer.config.HeapDumpConfig config,
                            RagService ragService,
                            LlmGuardService guard,
                            PromptSecurityService promptSecurity) {
        this.sessionRepo = sessionRepo;
        this.messageRepo = messageRepo;
        this.historyRepo = historyRepo;
        this.analyzerService = analyzerService;
        this.llmConfig = llmConfig;
        this.config = config;
        this.ragService = ragService;
        this.guard = guard;
        this.promptSecurity = promptSecurity;
    }

    // ── 페이지 라우팅 ────────────────────────────────────────────

    @GetMapping("/ai-chat")
    public String aiChatPage(org.springframework.ui.Model model, Authentication authentication) {
        model.addAttribute("isAdmin", isAdmin(authentication));
        model.addAttribute("currentUser", authentication != null ? authentication.getName() : "");
        return "ai-chat";
    }

    // ── 세션 CRUD API ────────────────────────────────────────────

    /**
     * 세션 목록 조회 (최신순).
     * - 비-ADMIN: 본인 세션만 (username 파라미터 무시).
     * - ADMIN  : 모든 사용자 세션. user 파라미터 지정 시 해당 사용자만 필터링.
     * 응답에 username 필드 포함 — 프론트가 사용자 태그 표시.
     */
    @GetMapping("/api/ai-chat/sessions")
    @ResponseBody
    public ResponseEntity<List<Map<String, Object>>> listSessions(
            Authentication authentication,
            @RequestParam(required = false) String filename,
            @RequestParam(required = false) String user,
            @RequestParam(required = false) String q) {
        String currentUser = authentication.getName();
        boolean admin = isAdmin(authentication);

        // 파라미터 정규화: trim + empty → null. 분기 가독성 향상 + 검색 경로와 정책 통일.
        String qNorm = (q == null) ? null : q.trim();
        if (qNorm != null && qNorm.isEmpty()) qNorm = null;
        String filenameNorm = (filename == null || filename.isEmpty()) ? null : filename;
        String userNorm     = (user     == null || user.isEmpty())     ? null : user;
        // 비-ADMIN 은 user 파라미터를 무시하고 본인 username 강제 (기존 정책 유지)
        String effectiveUsername = admin ? userNorm : currentUser;

        List<AiChatSession> sessions;
        if (qNorm != null) {
            // LIKE wildcard escape: '|' 가 ESCAPE 문자 (Repository @Query 와 동일). 먼저 '|' 자체를 이중화한 뒤 %/_ escape.
            String escaped = qNorm.replace("|", "||")
                                  .replace("%", "|%")
                                  .replace("_", "|_");
            sessions = sessionRepo.searchSessions("%" + escaped + "%", effectiveUsername, filenameNorm);
            logger.debug("[AI-Chat] search q='{}' user={} file={} hits={}",
                qNorm, effectiveUsername, filenameNorm, sessions.size());
        } else if (admin) {
            // ADMIN: user 필터 우선, 그 다음 filename, 둘 다 있으면 username + filename
            if (effectiveUsername != null && filenameNorm != null) {
                sessions = sessionRepo.findByUsernameAndFilenameOrderByUpdatedAtDesc(effectiveUsername, filenameNorm);
            } else if (effectiveUsername != null) {
                sessions = sessionRepo.findByUsernameOrderByUpdatedAtDesc(effectiveUsername);
            } else if (filenameNorm != null) {
                sessions = sessionRepo.findByFilenameOrderByUpdatedAtDesc(filenameNorm);
            } else {
                sessions = sessionRepo.findAllByOrderByUpdatedAtDesc();
            }
        } else {
            // USER: 본인 것만
            if (filenameNorm != null) {
                sessions = sessionRepo.findByUsernameAndFilenameOrderByUpdatedAtDesc(currentUser, filenameNorm);
            } else {
                sessions = sessionRepo.findByUsernameOrderByUpdatedAtDesc(currentUser);
            }
        }

        // 분석 인스턴스(filename + analyzedAt) 매칭으로 분석 상태 판정
        // - currentAnalysis : 현재 분석과 동일 (정상 연결)
        // - previousAnalysis: filename은 존재하지만 analyzedAt이 다름 (재업로드/재분석된 이전 분석의 채팅)
        // - analysisDeleted : filename에 해당하는 분석이 아예 없음 (분석 기록 삭제됨)
        List<Map<String, Object>> result = sessions.stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("title", s.getTitle());
            m.put("username", s.getUsername());
            m.put("filename", s.getFilename());
            m.put("analyzedAt", s.getAnalyzedAt() != null ? s.getAnalyzedAt().toString() : null);
            m.put("model", s.getModel());
            m.put("messageCount", s.getMessageCount());
            m.put("createdAt", s.getCreatedAt() != null ? s.getCreatedAt().toString() : null);
            m.put("updatedAt", s.getUpdatedAt() != null ? s.getUpdatedAt().toString() : null);

            String state = "general"; // filename 없는 일반 채팅
            if (s.getFilename() != null && !s.getFilename().isEmpty()) {
                if (s.getAnalyzedAt() == null) {
                    // 마이그레이션 이전 데이터 — analysis_history에 filename row 존재 여부만 확인
                    state = historyRepo.existsByFilename(s.getFilename()) ? "currentAnalysis" : "analysisDeleted";
                } else if (historyRepo.existsByFilenameAndAnalyzedAt(s.getFilename(), s.getAnalyzedAt())) {
                    state = "currentAnalysis";
                } else if (historyRepo.existsByFilename(s.getFilename())) {
                    state = "previousAnalysis";
                } else {
                    state = "analysisDeleted";
                }
            }
            m.put("analysisState", state);
            return m;
        }).collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

    /** 새 세션 생성 */
    @PostMapping("/api/ai-chat/sessions")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> createSession(
            Principal principal,
            @RequestBody Map<String, String> body) {
        String username = principal.getName();
        String filename = body.get("filename");
        String title = body.get("title");

        AiChatSession session = new AiChatSession();
        session.setUsername(username);
        session.setFilename(filename != null && !filename.isEmpty() ? filename : null);
        // 분석에 연결된 채팅이라면 현재 AnalysisHistory의 analyzedAt을 스냅샷으로 저장.
        // 같은 파일명으로 분석이 새로 이뤄지면 analyzedAt이 갱신되므로, 이 세션은 자연히 "이전 분석"의 채팅으로 분리된다.
        if (session.getFilename() != null) {
            historyRepo.findByFilename(session.getFilename())
                    .ifPresent(h -> session.setAnalyzedAt(h.getAnalyzedAt()));
        }
        session.setTitle(title != null && !title.isEmpty() ? title : "새 채팅");
        session.setModel(llmConfig.getLlmModel());
        session.setMessageCount(0);
        sessionRepo.save(session);

        // 제목은 자유 입력이라 남기지 않는다. filename 은 검증 전 값이라 logSafe
        logger.info("[AI-Chat] action=create-session id={} file={} analyzedAt={} by={}",
                session.getId(), AuthUtil.logSafe(session.getFilename()), session.getAnalyzedAt(), AuthUtil.who(principal));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("sessionId", session.getId());
        res.put("title", session.getTitle());
        return ResponseEntity.ok(res);
    }

    /** 세션 삭제 — owner 또는 ADMIN */
    @DeleteMapping("/api/ai-chat/sessions/{id}")
    @ResponseBody
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<Map<String, Object>> deleteSession(
            Authentication authentication,
            @PathVariable Long id) {
        String username = authentication.getName();
        Optional<AiChatSession> opt = sessionRepo.findById(id);
        if (opt.isEmpty() || !canAccess(opt.get(), authentication)) {
            return ResponseEntity.status(404).body(Map.of("success", false, "error", "세션을 찾을 수 없습니다."));
        }
        messageRepo.deleteBySessionId(id);
        sessionRepo.deleteById(id);
        logger.info("[AI-Chat] 세션 삭제 — id={}, by={}, owner={}",
            id, username, opt.get().getUsername());
        return ResponseEntity.ok(Map.of("success", true));
    }

    /** 세션 제목 수정 — owner 또는 ADMIN */
    @PutMapping("/api/ai-chat/sessions/{id}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> updateSession(
            Authentication authentication,
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        Optional<AiChatSession> opt = sessionRepo.findById(id);
        if (opt.isEmpty() || !canAccess(opt.get(), authentication)) {
            return ResponseEntity.status(404).body(Map.of("success", false, "error", "세션을 찾을 수 없습니다."));
        }
        AiChatSession session = opt.get();
        String title = body.get("title");
        if (title != null && !title.isEmpty()) {
            session.setTitle(title);
            sessionRepo.save(session);
            // 제목 본문은 남기지 않는다(대화 내용이 들어가는 칸)
            logger.info("[AI-Chat] action=rename-session id={} owner={} by={}",
                    id, session.getUsername(), AuthUtil.who(authentication));
        }
        return ResponseEntity.ok(Map.of("success", true, "title", session.getTitle()));
    }

    /** ADMIN 전용: 채팅 작성자 username distinct 목록 (사용자 필터 셀렉트 옵션) */
    @GetMapping("/api/ai-chat/users")
    @ResponseBody
    public ResponseEntity<?> listChatUsers(Authentication authentication) {
        if (!isAdmin(authentication)) {
            return ResponseEntity.status(403).body(Map.of("success", false, "error", "ADMIN 권한이 필요합니다."));
        }
        return ResponseEntity.ok(sessionRepo.findDistinctUsernames());
    }

    // ── 메시지 CRUD API ──────────────────────────────────────────

    /** 세션의 메시지 목록 조회 — owner 또는 ADMIN */
    @GetMapping("/api/ai-chat/sessions/{sessionId}/messages")
    @ResponseBody
    public ResponseEntity<?> getMessages(
            Authentication authentication,
            @PathVariable Long sessionId) {
        Optional<AiChatSession> opt = sessionRepo.findById(sessionId);
        if (opt.isEmpty() || !canAccess(opt.get(), authentication)) {
            return ResponseEntity.status(404).body(Map.of("success", false, "error", "세션을 찾을 수 없습니다."));
        }
        List<AiChatMessage> messages = messageRepo.findBySessionIdOrderByCreatedAtAsc(sessionId);
        List<Map<String, Object>> result = messages.stream().map(m -> {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", m.getId());
            map.put("role", m.getRole());
            // 읽기 시점 가림 — 배포 이전에 저장된 assistant 응답(기록 없음, DB 값은 바꾸지 않는다)
            map.put("content", "assistant".equals(m.getRole()) ? guard.maskForDisplay(m.getContent()) : m.getContent());
            map.put("createdAt", m.getCreatedAt() != null ? m.getCreatedAt().toString() : null);
            return map;
        }).collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

    /** 메시지 저장 (user 또는 assistant) */
    @PostMapping("/api/ai-chat/sessions/{sessionId}/messages")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> saveMessage(
            Authentication authentication,
            @PathVariable Long sessionId,
            @RequestBody Map<String, String> body) {
        Optional<AiChatSession> opt = sessionRepo.findById(sessionId);
        if (opt.isEmpty() || !canAccess(opt.get(), authentication)) {
            return ResponseEntity.status(404).body(Map.of("success", false, "error", "세션을 찾을 수 없습니다."));
        }

        String role = body.get("role");
        String content = body.get("content");
        if (role == null || content == null || content.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "role/content 필수"));
        }
        if (!ChatMessages.isAllowedRole(role)) {   // 저장한 메시지는 다음 턴의 이력이 된다(S8-006)
            return ResponseEntity.badRequest().body(Map.of("success", false, "errorCode", ChatMessages.CODE_INVALID,
                    "error", "role 은 user 또는 assistant 여야 합니다."));
        }
        // 외부 검사·가림보다 앞 — assistant 는 checkText 를 거치지 않는다(S8-002, 함정 146)
        if (LlmGuardService.exceedsInputLimit(content)) {
            logger.warn("[AI-Chat] action=save-message result=REJECTED reason=INPUT_TOO_LONG sessionId={} chars={} by={}",
                    sessionId, content.length(), AuthUtil.who(authentication));
            return ResponseEntity.badRequest().body(LlmGuardService.tooLongError());
        }
        // ⚠ 우회 저장 경로 — 화면은 이 API 를 부르지 않지만, ai-chat.html 이 저장된 이력을 다음 턴에 다시 보내므로
        //   여기 저장된 user 메시지는 점검 없이 LLM 으로 간다(이력은 다시 점검하지 않는다). 그래서 같은 판정을 건다.
        // 사내 Prompt Security(활성 시) — user 는 프롬프트, assistant 는 응답으로 본다. 가렸으면 가린 값을 저장한다.
        PromptSecurityService.Decision ps = "assistant".equals(role)
                ? promptSecurity.screenResponse(AuthUtil.who(authentication), content)
                : promptSecurity.screenPrompt(AuthUtil.who(authentication), content);
        if (ps.denied()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("errorCode", ps.code);
            err.put("error", ps.message);
            return ResponseEntity.badRequest().body(err);
        }
        if (ps.modified()) content = ps.text;
        if ("assistant".equals(role)) {
            MaskResult masked = guard.maskText(content);
            if (!masked.isEmpty()) {
                content = masked.text();
                guard.recordOutput(AuthUtil.who(authentication), masked);
            }
        } else {
            InputVerdict verdict = guard.checkText(AuthUtil.who(authentication), content, body.get("sensitiveAck"));
            if (!verdict.passes()) {
                return ResponseEntity.badRequest().body(verdict.toJsonError());
            }
        }

        AiChatMessage msg = new AiChatMessage();
        msg.setSessionId(sessionId);
        msg.setRole(role);
        msg.setContent(content);
        messageRepo.save(msg);
        // 메시지 본문은 남기지 않는다
        logger.info("[AI-Chat] action=save-message sessionId={} msgId={} role={} by={}",
                sessionId, msg.getId(), AuthUtil.logSafe(role), AuthUtil.who(authentication));

        // 세션 업데이트: messageCount, title 자동 생성
        AiChatSession session = opt.get();
        session.setMessageCount(session.getMessageCount() + 1);
        if ("user".equals(role) && ("새 채팅".equals(session.getTitle()) || session.getTitle() == null)) {
            String autoTitle = content.length() > 40 ? content.substring(0, 40) + "..." : content;
            session.setTitle(autoTitle);
        }
        if (llmConfig.getLlmModel() != null) {
            session.setModel(llmConfig.getLlmModel());
        }
        sessionRepo.save(session);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("messageId", msg.getId());
        res.put("title", session.getTitle());
        return ResponseEntity.ok(res);
    }

    // ── 스트리밍 채팅 (세션 기반) ─────────────────────────────────

    @SuppressWarnings("unchecked")
    @PostMapping(value = "/api/ai-chat/sessions/{sessionId}/stream",
                 produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    public SseEmitter streamChat(
            Authentication authentication,
            @PathVariable Long sessionId,
            @RequestBody Map<String, Object> body) {

        SseEmitter emitter = new SseEmitter(config.getSseEmitterTimeoutMinutes() * 60L * 1000);

        Optional<AiChatSession> opt = sessionRepo.findById(sessionId);
        if (opt.isEmpty() || !canAccess(opt.get(), authentication)) {
            SseJson.sendError(emitter, "NOT_FOUND", "세션을 찾을 수 없습니다.");
            return emitter;
        }

        // 역할·형식 검사가 입력 점검보다 앞이다 — 점검은 마지막 user 메시지만 본다(S8-006, 함정 155)
        ChatMessages.Parsed parsed = ChatMessages.parse(body.get("messages"));
        if (!parsed.ok()) {
            logger.warn("[AI-Chat-Stream] action=reject code={} sessionId={} by={}", parsed.code(), sessionId, AuthUtil.who(authentication));
            SseJson.sendError(emitter, parsed.code(), parsed.error());
            return emitter;
        }
        String context = body.get("context") != null ? String.valueOf(body.get("context")) : "";

        // 꺼져 있으면 첨부를 풀어 보지도 않는다
        Object rawAttachments = body.get("attachments");
        if (rawAttachments instanceof List<?> ra && !ra.isEmpty() && !llmConfig.isLlmFileAttachEnabled()) {
            logger.warn("[AI-Chat-Attach] 첨부 거부 — FILE_ATTACH_DISABLED, sessionId={}", sessionId);
            SseJson.sendError(emitter, "FILE_ATTACH_DISABLED", "파일 첨부 기능이 비활성화 상태입니다. LLM 설정에서 활성화하세요.");
            return emitter;
        }
        ChatAttachments.Parsed files = ChatAttachments.parse(rawAttachments);
        if (!files.ok()) {
            logger.warn("[AI-Chat-Attach] 첨부 거부 — {}, sessionId={}, by={}", files.code(), sessionId, AuthUtil.who(authentication));
            SseJson.sendError(emitter, files.code(), files.error());
            return emitter;
        }
        final List<Map<String, Object>> attachments = files.files();
        if (!attachments.isEmpty()) {
            // 이미지 첨부는 Vision 지원 provider 가 필요(텍스트/로그 전용은 모든 provider 에서 본문 주입으로 처리)
            if (files.hasImage() && !llmConfig.isFileAttachCapable()) {
                logger.warn("[AI-Chat-Attach] 첨부 거부 — FILE_ATTACH_UNSUPPORTED(image), sessionId={}, provider={}", sessionId, llmConfig.getLlmProvider());
                SseJson.sendError(emitter, "FILE_ATTACH_UNSUPPORTED", "현재 LLM provider가 이미지 첨부(Vision)를 지원하지 않습니다. 텍스트/로그 파일은 첨부 가능합니다.");
                return emitter;
            }
            logger.info("[AI-Chat-Attach] 첨부 파일 {}개 검증 완료 — sessionId={}, provider={}, hasImage={}", attachments.size(), sessionId, llmConfig.getLlmProvider(), files.hasImage());
        }

        // 앞선 이력은 클라이언트 값을 쓰지 않는다 — 저장할 때 점검한 DB 값을 읽고, 클라이언트 목록은 몇 개를 쓸지만 정한다
        int wantedHistory = parsed.messages().size() - 1;
        List<Map<String, String>> messages = new ArrayList<>(wantedHistory == 0 ? List.of()
                : ChatMessages.history(messageRepo.findBySessionIdOrderByCreatedAtAsc(sessionId), wantedHistory, guard::maskForDisplay));
        messages.add(parsed.last());

        String systemPrompt = llmConfig.getLlmChatSystemPrompt();
        if (!context.trim().isEmpty()) {
            systemPrompt += "\n\n아래는 사용자가 현재 보고 있는 힙 덤프 분석 결과입니다. "
                + "이 데이터를 참고하여 질문에 답하세요:\n\n" + context;
        }
        // 총량 상한 — 저장·RAG·호출량 차감보다 앞(S8-005)
        if (llmConfig.exceedsInputBudget(systemPrompt, parsed.last().get("content"), attachments)) {
            logger.warn("[AI-Chat-Stream] action=reject code=INPUT_TOO_LONG sessionId={} contextLen={} by={}",
                    sessionId, context.length(), AuthUtil.who(authentication));
            SseJson.sendError(emitter, InputVerdict.CODE_TOO_LONG, llmConfig.inputTooLongMessage());
            return emitter;
        }

        // 민감정보 입력 점검 — 저장·RAG·호출량 게이트보다 앞(거부돼도 호출량을 차감하지 않는다)
        String sensitiveAck = body.get("sensitiveAck") instanceof String ? (String) body.get("sensitiveAck") : null;
        InputVerdict verdict = guard.checkInput(AuthUtil.who(authentication), messages, attachments, sensitiveAck);
        if (!verdict.passes()) {
            SseJson.sendGuard(emitter, verdict);
            return emitter;
        }

        // 사내 Prompt Security — 저장·RAG·게이트보다 앞(함정 85 와 같은 이유: 차단·가림 전 원문이 저장되면 다음 턴 이력으로
        // LLM 에 간다). 첨부 파일 → 마지막 user 문구. 통과하면 같은 요청의 게이트가 다시 보지 않도록 표지가 남는다.
        PromptSecurityService.ChatScreen psScreen =
                promptSecurity.screenChatInput(AuthUtil.who(authentication), messages, attachments);
        if (!psScreen.allowed) {
            logger.warn("[AI-Chat-Stream] Prompt Security 거부 — sessionId={}, code={}, by={}",
                    sessionId, psScreen.code, AuthUtil.who(authentication));
            SseJson.sendError(emitter, psScreen.code, psScreen.message);
            return emitter;
        }
        final List<Map<String, String>> llmMessages = psScreen.messages;
        final Map<String, Object> psInputSignal = psScreen.signal();

        // 마지막 user 메시지 DB 저장 (가렸으면 가린 문구)
        Map<String, String> lastUserMsg = llmMessages.get(llmMessages.size() - 1);
        if ("user".equals(lastUserMsg.get("role"))) {
            try {
                AiChatMessage userMsg = new AiChatMessage();
                userMsg.setSessionId(sessionId);
                userMsg.setRole("user");
                // base64 미저장 — 첨부 파일명만 텍스트로 기록
                StringBuilder contentBuilder = new StringBuilder(lastUserMsg.get("content") != null ? lastUserMsg.get("content") : "");
                for (Map<String, Object> att : attachments) {
                    String name = (String) att.get("name");
                    if (name != null) contentBuilder.append(" [첨부: ").append(name).append("]");
                }
                userMsg.setContent(contentBuilder.toString());
                AiChatMessage savedUser = messageRepo.save(userMsg);
                logger.info("[AI-Chat-Stream] User 메시지 저장 완료 — sessionId={}, msgId={}, by={}",
                        sessionId, savedUser.getId(), AuthUtil.who(authentication));

                AiChatSession session = opt.get();
                session.setMessageCount(session.getMessageCount() + 1);
                if ("새 채팅".equals(session.getTitle()) || session.getTitle() == null) {
                    String c = lastUserMsg.get("content");
                    session.setTitle(c.length() > 40 ? c.substring(0, 40) + "..." : c);
                }
                sessionRepo.save(session);
            } catch (Exception e) {
                logger.error("[AI-Chat-Stream] User 메시지 저장 실패 — sessionId={}, error={}", sessionId, e.getMessage(), e);
            }
        }

        // RAG 컨텍스트 주입 (활성화 시 마지막 사용자 메시지로 검색)
        if (lastUserMsg != null) {
            String ragContext = ragService.fetchContextForLlm(lastUserMsg.get("content"));
            // 서버가 덧붙이는 참고 자료는 자리가 없으면 그것만 뺀다 — 질문을 거부할 일은 아니다
            if (!ragContext.isEmpty() && !llmConfig.exceedsInputBudget(systemPrompt + ragContext, lastUserMsg.get("content"), attachments)) {
                systemPrompt += ragContext;
            }
        }
        // OOM 컨텍스트 주입 (세션에 바인딩된 분석에 OOM 스레드가 감지된 경우)
        String sessionFilename = opt.get().getFilename();
        if (sessionFilename != null && !sessionFilename.isEmpty()) {
            String oomSection = analyzerService.buildOomPromptSection(sessionFilename);
            if (!oomSection.isEmpty()
                    && !llmConfig.exceedsInputBudget(systemPrompt + "\n\n" + oomSection, lastUserMsg.get("content"), attachments)) {
                systemPrompt += "\n\n" + oomSection;
                logger.info("[AI-Chat-Stream] OOM context injected for session {} ({}): {} char(s)",
                    sessionId, sessionFilename, oomSection.length());
            }
        }

        final String finalSystemPrompt = systemPrompt;
        final String model = llmConfig.getLlmModel();
        final Long sid = sessionId;
        final List<Map<String, Object>> finalAttachments = attachments;
        // 기록용 요청 맥락 — 스레드에서는 RequestContextHolder 가 비므로 여기서 잡아 넘긴다
        final LlmGuardContext.Snapshot guardCtx = LlmGuardContext.capture();

        // ⚠ DelegatingSecurityContextRunnable 필수 — 호출량 게이트가 SecurityContextHolder 로
        //   사용자를 식별하는데, 맨 Runnable 로 스레드를 띄우면 컨텍스트가 전파되지 않아
        //   모든 사용자가 "system" 버킷을 공유하게 된다.
        new Thread(new org.springframework.security.concurrent.DelegatingSecurityContextRunnable(() -> {
            LlmGuardContext.bind(guardCtx);
            StringBuilder fullText = new StringBuilder();
            try {
                emitter.send(SseEmitter.event().name("start")
                    .data("{\"model\":\"" + (model != null ? model : "") + "\"}"));

                // fullText: onChunk 로 받은 조각(이미 가린 값)을 이어 붙여 저장한다 — LlmConfigService 가 끝부분(홀드백)을
                // onDone 보다 먼저 onChunk 로 내보내므로 여기서 빠지지 않는다.
                llmConfig.callLlmChatStream(llmMessages, finalSystemPrompt, finalAttachments,
                    chunk -> {
                        try {
                            fullText.append(chunk);
                            emitter.send(SseEmitter.event().name("chunk").data(SseJson.chunk(chunk)));
                        } catch (Exception e) {
                            throw new StreamCancelledException(e);   // 받을 사람이 없다 — LLM 연결까지 끊는다(S8-005)
                        }
                    },
                    (ft, latencyMs) -> {
                        // assistant 메시지 DB 저장 (재시도 포함)
                        boolean saved = false;
                        Long savedMsgId = null;
                        for (int retry = 0; retry < 3 && !saved; retry++) {
                            try {
                                AiChatMessage assistantMsg = new AiChatMessage();
                                assistantMsg.setSessionId(sid);
                                assistantMsg.setRole("assistant");
                                assistantMsg.setContent(fullText.toString());
                                AiChatMessage result = messageRepo.save(assistantMsg);
                                savedMsgId = result.getId();
                                saved = true;
                            } catch (Exception e) {
                                logger.error("[AI-Chat-Stream] Assistant 메시지 저장 실패 (시도 {}/3) — sessionId={}, error={}",
                                    retry + 1, sid, e.getMessage());
                                if (retry < 2) {
                                    try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                                }
                            }
                        }

                        if (saved) {
                            logger.info("[AI-Chat-Stream] Assistant 메시지 저장 완료 — sessionId={}, msgId={}, length={}",
                                sid, savedMsgId, fullText.length());
                            try {
                                AiChatSession s = sessionRepo.findById(sid).orElse(null);
                                if (s != null) {
                                    s.setMessageCount(s.getMessageCount() + 1);
                                    if (model != null) s.setModel(model);
                                    sessionRepo.save(s);
                                }
                            } catch (Exception e) {
                                logger.warn("[AI-Chat-Stream] 세션 업데이트 실패 — sessionId={}", sid, e);
                            }
                        } else {
                            logger.error("[AI-Chat-Stream] Assistant 메시지 저장 최종 실패 — sessionId={}, contentLength={}", sid, fullText.length());
                        }

                        try {
                            emitter.send(SseEmitter.event().name("done")
                                .data(SseJson.done(latencyMs, saved, LlmGuardContext.takeLastOutputGuard(),
                                        SseJson.mergeSignals(psInputSignal, LlmGuardContext.takeLastPromptSecurity()))));
                            emitter.complete();
                        } catch (Exception e) {
                            logger.warn("[AI-Chat-Stream] SSE done 이벤트 전송 실패 — sessionId={}", sid);
                        }
                    },
                    (errorCode, errorMsg) -> {
                        logger.warn("[AI-Chat-Stream] LLM 에러 — sessionId={}, code={}, msg={}", sid, errorCode, errorMsg);
                        SseJson.sendError(emitter, errorCode, errorMsg);
                    }
                );
            } catch (StreamCancelledException gone) {
                logger.info("[AI-Chat-Stream] action=cancelled reason=client-disconnect sessionId={} receivedChars={}", sid, fullText.length());
                savePartialAnswer(sid, model, fullText.toString());
            } catch (Exception e) {
                logger.error("[AI-Chat-Stream] 스트리밍 스레드 에러 — sessionId={}, error={}", sid, e.getMessage(), e);
                SseJson.sendError(emitter, "INTERNAL_ERROR", PublicErrors.only(logger, "AI 응답을 처리하지 못했습니다", e));
            } finally {
                LlmGuardContext.clear();
            }
        }), "ai-chat-session-stream-" + System.currentTimeMillis()).start();

        emitter.onTimeout(emitter::complete);
        return emitter;
    }

    /** 브라우저가 떠난 뒤 — 그때까지 받은(이미 가린) 답을 남긴다. 다시 열면 질문만 있고 답이 없는 대화가 되지 않게. */
    private void savePartialAnswer(Long sessionId, String model, String text) {
        if (text.isBlank()) return;
        try {
            AiChatMessage m = new AiChatMessage();
            m.setSessionId(sessionId);
            m.setRole("assistant");
            m.setContent(text + "\n\n(연결이 끊겨 여기까지만 받았습니다)");
            messageRepo.save(m);
            sessionRepo.findById(sessionId).ifPresent(s -> {
                s.setMessageCount(s.getMessageCount() + 1);
                if (model != null) s.setModel(model);
                sessionRepo.save(s);
            });
        } catch (RuntimeException e) {
            logger.warn("[AI-Chat-Stream] 중단된 답변 저장 실패 — sessionId={}", sessionId, e);
        }
    }

    // ── 권한 헬퍼 ───────────────────────────────────────────────

    private boolean isAdmin(Authentication authentication) {
        if (authentication == null || authentication.getAuthorities() == null) return false;
        for (GrantedAuthority a : authentication.getAuthorities()) {
            if ("ROLE_ADMIN".equals(a.getAuthority())) return true;
        }
        return false;
    }

    /** ADMIN 이거나 세션 소유자(username 일치) 일 때만 true. */
    private boolean canAccess(AiChatSession session, Authentication authentication) {
        if (session == null || authentication == null) return false;
        if (isAdmin(authentication)) return true;
        return session.getUsername() != null && session.getUsername().equals(authentication.getName());
    }
}
