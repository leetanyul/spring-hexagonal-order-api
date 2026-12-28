package dev.sandbox.order.adapter.web;

import dev.sandbox.order.adapter.observability.OrderTracing;
import io.opentelemetry.api.trace.StatusCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceFilter extends OncePerRequestFilter {
  private static final Logger LOG = LoggerFactory.getLogger(TraceFilter.class);
  private static final Set<String> METHODS =
      Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
  private final OrderTracing tracing;

  TraceFilter(OrderTracing tracing) {
    this.tracing = tracing;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    long start = System.nanoTime();
    String method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";
    var span = tracing.request(method);
    var context = span.getSpanContext();
    String trace = context.isValid() ? context.getTraceId() : UUID.randomUUID().toString();
    response.setHeader("X-Trace-Id", trace);
    try (var scope = span.makeCurrent();
        var ignored = MDC.putCloseable("traceId", trace);
        var elastic = MDC.putCloseable("trace.id", trace)) {
      boolean failed = false;
      try {
        chain.doFilter(request, response);
      } catch (IOException | ServletException | RuntimeException error) {
        failed = true;
        OrderTracing.error(error);
        throw error;
      } finally {
        // 인증 필터에서 종료된 요청은 실제 경로나 쿼리 문자열로 대체하지 않는다.
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = pattern == null ? "unmatched" : pattern.toString();
        int status = failed ? 500 : response.getStatus();
        span.updateName(method + " " + route)
            .setAttribute("http.route", route)
            .setAttribute("http.status_code", status);
        if (status >= 500) span.setStatus(StatusCode.ERROR);
        LOG.atInfo()
            .addKeyValue("method", method)
            .addKeyValue("route", route)
            .addKeyValue("status", status)
            .addKeyValue("durationMs", (System.nanoTime() - start) / 1000000)
            .log("HTTP");
      }
    } finally {
      span.end();
    }
  }
}
