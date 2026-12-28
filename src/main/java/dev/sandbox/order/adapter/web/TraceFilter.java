package dev.sandbox.order.adapter.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceFilter extends OncePerRequestFilter {
  private static final Logger LOG = LoggerFactory.getLogger(TraceFilter.class);

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    String trace = UUID.randomUUID().toString();
    long start = System.nanoTime();
    response.setHeader("X-Trace-Id", trace);
    try (var ignored = MDC.putCloseable("traceId", trace)) {
      try {
        chain.doFilter(request, response);
      } finally {
        LOG.atInfo()
            .addKeyValue("method", request.getMethod())
            .addKeyValue("status", response.getStatus())
            .addKeyValue("durationMs", (System.nanoTime() - start) / 1000000)
            .addKeyValue(
                "route",
                request.getAttribute(
                    "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern"))
            .log("HTTP");
      }
    }
  }
}
