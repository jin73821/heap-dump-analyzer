package com.heapdump.analyzer.config;

import com.heapdump.analyzer.service.LlmConfigService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** {@link RequestBodyLimitFilter} 등록 — 본문을 읽는 어떤 필터보다 앞(FormContentFilter 는 -9900, 시큐리티는 -100). */
@Configuration
public class RequestBodyLimitConfig {

    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    @Bean
    public FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(ObjectProvider<LlmConfigService> llm) {
        // 필터는 서버가 뜰 때 만들어진다 — 설정 서비스는 요청 때 찾는다
        FilterRegistrationBean<RequestBodyLimitFilter> reg =
                new FilterRegistrationBean<>(new RequestBodyLimitFilter(() -> llm.getObject().isLlmFileAttachEnabled()));
        reg.setOrder(ORDER);
        return reg;
    }
}
