package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.util.ClientIp;
import com.heapdump.analyzer.util.PublicErrors;
import com.heapdump.analyzer.util.RequestBodyTooLargeException;
import com.heapdump.analyzer.util.UserFacingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 전역 예외 핸들러.
 *
 * `IllegalArgumentException` 은 보통 `FilenameValidator` 등 입력 검증에서 던져진다.
 * Accept 헤더가 HTML 인 경우(브라우저 GET 페이지) 홈으로 redirect 하고,
 * 그 외(REST/AJAX/POST 폼)는 400 JSON 응답으로 변환한다.
 */
@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public Object handleIllegalArgument(IllegalArgumentException e, HttpServletRequest request) {
        logger.warn("[Validation] Rejected {} {}: {}",
                request.getMethod(), request.getRequestURI(), e.getMessage());

        if (preferHtml(request)) {
            ModelAndView mv = new ModelAndView(new RedirectView("/?error=invalidFilename", true));
            return mv;
        }

        Map<String, String> body = new LinkedHashMap<>();
        body.put("error", PublicErrors.only(logger, "요청이 올바르지 않습니다", e));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /** 사용자에게 보여 줄 문구를 담은 실패(삭제 실패 등, S6-005) — 500. 화면마다 {@code error}·{@code message} 를 달리 읽어 둘 다 싣는다. */
    @ExceptionHandler(UserFacingException.class)
    public ResponseEntity<Map<String, Object>> handleUserFacing(UserFacingException e, HttpServletRequest request) {
        logger.warn("[Error] {} {} — {}", request.getMethod(), request.getRequestURI(), e.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("status", "error");
        body.put("error", e.getMessage());
        body.put("message", e.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /** 길이를 밝히지 않은 본문이 읽는 도중 상한을 넘었다(S7-002) — 413. 그 밖의 읽기 실패는 다시 던져 종전 처리(400)에 맡긴다. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        if (!RequestBodyTooLargeException.causedBy(e)) throw e;
        logger.warn("[Security] action=body-rejected path={} method={} contentLength=-1 ip={}",
                request.getRequestURI(), request.getMethod(), ClientIp.resolve(request));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", RequestBodyTooLargeException.CODE);
        body.put("error", RequestBodyTooLargeException.MESSAGE);
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                .header("Connection", "close")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private boolean preferHtml(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri != null && uri.startsWith("/api/")) return false;

        String xrw = request.getHeader("X-Requested-With");
        if (xrw != null && xrw.equalsIgnoreCase("XMLHttpRequest")) return false;

        String accept = request.getHeader("Accept");
        if (accept == null) return false;
        return accept.contains(MediaType.TEXT_HTML_VALUE);
    }
}
