package com.guo.config;

import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;

/**
 * 请求链路追踪过滤器
 * <p>
 * 为每个请求生成/透传 traceId 并放入 MDC，日志格式中通过 %X{traceId} 输出，
 * 便于把同一请求的多条日志串起来排查问题。
 *
 * @author gcs
 */
@Component
public class TraceIdFilter extends OncePerRequestFilter {

    /** traceId 请求/响应头名称 */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    /** traceId 在 request attribute 中的 key，用于异常处理时读取（不依赖线程上下文） */
    public static final String TRACE_ID_ATTR = "traceId";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {
        // 优先透传上游 traceId（如前端/网关携带），否则生成新的
        String traceId = request.getHeader(TRACE_ID_HEADER);
        if (!StringUtils.hasText(traceId)) {
            traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        MDC.put("traceId", traceId);
        // 回写响应头，便于前端在报错时把 traceId 反馈回来
        response.setHeader(TRACE_ID_HEADER, traceId);
        // 同时放入 request attribute，异常处理器可据此读取，避免线程上下文不一致导致取不到
        request.setAttribute(TRACE_ID_ATTR, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 线程会被复用，必须清理，否则会串号
            MDC.remove("traceId");
        }
    }
}