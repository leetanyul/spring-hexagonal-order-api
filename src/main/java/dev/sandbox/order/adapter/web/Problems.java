package dev.sandbox.order.adapter.web;

import dev.sandbox.order.adapter.observability.OrderTracing;
import dev.sandbox.order.domain.Failure;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.ObjectMapper;

@RestControllerAdvice
public class Problems {
  private static final Logger LOG = LoggerFactory.getLogger(Problems.class);
  private final ObjectMapper mapper;

  public Problems(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  static String title(HttpStatus status) {
    // Spring 7에서 바뀐 422 표준 문구가 기존 오류 응답과 예제를 바꾸지 않도록 고정한다.
    return status.value() == 422 ? "Unprocessable Entity" : status.getReasonPhrase();
  }

  static ProblemDetail problem(HttpStatus status, String code) {
    var result = ProblemDetail.forStatusAndDetail(status, title(status));
    result.setTitle(title(status));
    result.setType(
        URI.create("urn:order:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
    result.setProperty("code", code);
    result.setProperty("traceId", MDC.get("traceId"));
    return result;
  }

  private HttpStatus status(Failure.Code code) {
    return switch (code) {
      case INVALID_INPUT -> HttpStatus.BAD_REQUEST;
      case INVALID_CREDENTIALS -> HttpStatus.UNAUTHORIZED;
      case FORBIDDEN -> HttpStatus.FORBIDDEN;
      case NOT_FOUND -> HttpStatus.NOT_FOUND;
      case PAYMENT_DECLINED, REFUND_DECLINED -> HttpStatus.UNPROCESSABLE_CONTENT;
      case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
      case LOGIN_LIMIT -> HttpStatus.TOO_MANY_REQUESTS;
      default -> HttpStatus.CONFLICT;
    };
  }

  public void write(HttpServletResponse response, Failure.Code code) throws IOException {
    HttpStatus status = status(code);
    response.setStatus(status.value());
    if (status == HttpStatus.UNAUTHORIZED) response.setHeader("WWW-Authenticate", "Bearer");
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    mapper.writeValue(response.getOutputStream(), problem(status, code.name()));
  }

  @ExceptionHandler(Failure.class)
  ResponseEntity<ProblemDetail> failure(Failure failure) {
    var status = status(failure.code());
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(problem(status, failure.code().name()));
  }

  @ExceptionHandler({DataAccessException.class, TransactionException.class})
  ProblemDetail unavailable(Exception failure) {
    OrderTracing.error(failure);
    LOG.warn("storage failure {}", failure.getClass().getSimpleName());
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE");
  }

  @ExceptionHandler(Exception.class)
  ProblemDetail handle(Exception failure) {
    if (failure instanceof ErrorResponse error) {
      var status = HttpStatus.valueOf(error.getStatusCode().value());
      return problem(status, status == HttpStatus.NOT_FOUND ? "NOT_FOUND" : "INVALID_INPUT");
    }
    if (failure instanceof org.springframework.http.converter.HttpMessageNotReadableException
        || failure instanceof org.springframework.beans.TypeMismatchException)
      return problem(HttpStatus.BAD_REQUEST, "INVALID_INPUT");
    OrderTracing.error(failure);
    LOG.error("unexpected failure {}", failure.getClass().getName());
    return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
  }
}
