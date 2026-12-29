package com.heapdump.analyzer.controller;

import com.heapdump.analyzer.model.entity.SosReportAnalysisEntity;
import com.heapdump.analyzer.parser.sosreport.SosRules;
import com.heapdump.analyzer.service.SosReportAnalyzerService;
import com.heapdump.analyzer.util.AuthUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;
import java.util.Optional;

/**
 * sosreport 화면(2026-12-23) — 목록·업로드({@code /sosreport}), 결과({@code /sosreport/analyze/{fn}}).
 * 결과 본문은 화면이 {@code /api/sosreport/{fn}/result} 로 받는다. 미분석이면 결과 화면의 JS 가 분석을 시작하고 상태를 폴링한다.
 */
@Controller
@RequestMapping("/sosreport")
public class SosReportViewController {

    private static final Logger logger = LoggerFactory.getLogger(SosReportViewController.class);

    private final SosReportAnalyzerService service;

    /** 소개 모달 표시 여부를 읽는 데만 쓴다. 생성자에 넣지 않은 것은 이 컨트롤러를 직접 만드는 시험들 때문이다. */
    private com.heapdump.analyzer.service.UserService userService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUserService(com.heapdump.analyzer.service.UserService userService) {
        this.userService = userService;
    }

    public SosReportViewController(SosReportAnalyzerService service) {
        this.service = service;
    }

    @GetMapping
    public String index(Model model, Authentication auth) {
        List<SosReportAnalysisEntity> files;
        try {
            files = service.syncWithDisk();
        } catch (RuntimeException e) {
            logger.warn("[SosReport] action=list-sync-failed — {}", e.toString());
            files = service.history();
        }
        model.addAttribute("files", files);
        model.addAttribute("isAdmin", AuthUtil.isAdmin(auth));
        model.addAttribute("maxBytes", service.maxFileBytes());
        model.addAttribute("pageIntroShow", userService != null && auth != null
                && userService.shouldShowIntro(auth.getName(), com.heapdump.analyzer.service.UserService.IntroPage.SOSREPORT));
        return "sosreport/index";
    }

    @GetMapping("/analyze/{filename:.+}")
    public String analyze(@PathVariable String filename, Model model) {
        String safe = service.validateFilename(filename);
        Optional<SosReportAnalysisEntity> entity = service.find(safe);
        boolean fileExists = service.fileOf(safe).isFile();
        String status = entity.map(SosReportAnalysisEntity::getStatus)
                .orElse(fileExists ? SosReportAnalysisEntity.STATUS_NOT_ANALYZED : "MISSING");
        if (service.isAnalyzing(safe)) status = SosReportAnalysisEntity.STATUS_ANALYZING;
        model.addAttribute("filename", safe);
        model.addAttribute("entity", entity.orElse(null));
        model.addAttribute("fileExists", fileExists);
        model.addAttribute("status", status);
        model.addAttribute("llmEnabled", service.isLlmEnabled());
        model.addAttribute("ruleset", SosRules.RULESET);
        return "sosreport/analyze";
    }
}
