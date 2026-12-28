package dev.sandbox.order.adapter.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class OrderTracingTest {
  private MockEnvironment environment() {
    return new MockEnvironment()
        .withProperty("orders.apm.enabled", "true")
        .withProperty("orders.apm.server-url", "http://127.0.0.1:1")
        .withProperty("orders.apm.service-name", "test")
        .withProperty("orders.apm.service-version", "test")
        .withProperty("orders.apm.environment", "local");
  }

  @Test
  void defaultIsDisabled() {
    try (var tracing = new OrderTracing(new MockEnvironment())) {
      assertThat(tracing.request("GET").getSpanContext().isValid()).isFalse();
    }
  }

  @Test
  void zeroSampleRateStillCorrelatesLogs() {
    try (var tracing =
        new OrderTracing(environment().withProperty("orders.apm.sample-rate", "0"))) {
      var span = tracing.request("GET");
      assertThat(span.getSpanContext().isValid()).isTrue();
      assertThat(span.isRecording()).isFalse();
      span.end();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"-0.1", "1.2", "NaN", "bad"})
  void invalidSamplingDoesNotStopApplication(String value) {
    try (var tracing =
        new OrderTracing(environment().withProperty("orders.apm.sample-rate", value))) {
      assertThat(tracing.request("GET").isRecording()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://apm.example.invalid",
        "https://apm.example.invalid/path",
        "https://apm.example.invalid?query=x",
        "https://user@apm.example.invalid"
      })
  void rejectCredentialsOverPlainHttpOrInEndpoint(String endpoint) {
    try (var tracing =
        new OrderTracing(
            environment()
                .withProperty("orders.apm.server-url", endpoint)
                .withProperty("orders.apm.api-key", UUID.randomUUID().toString()))) {
      assertThat(tracing.request("GET").isRecording()).isFalse();
    }
  }
}
