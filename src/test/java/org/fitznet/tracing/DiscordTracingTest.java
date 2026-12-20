package org.fitznet.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

@Tag("unit")
@Tag("fast")
class DiscordTracingTest {

  private ExecutorService callbackPool;
  private SdkTracerProvider tracerProvider;

  @BeforeAll
  static void waitForSlf4j() throws InterruptedException {
    Slf4jReady.await();
  }

  @BeforeEach
  void setUp() {
    MDC.clear();
    callbackPool = Executors.newSingleThreadExecutor();
    tracerProvider = SdkTracerProvider.builder().build();
  }

  @AfterEach
  void tearDown() throws Exception {
    callbackPool.shutdownNow();
    callbackPool.awaitTermination(5, TimeUnit.SECONDS);
    tracerProvider.close();
    MDC.clear();
  }

  @Test
  void wrappedCallbackRunsWithCallersCorrelationIdAndSpanOnAnotherThread() throws Exception {
    AtomicReference<String> correlationId = new AtomicReference<>();
    AtomicReference<SpanContext> spanContext = new AtomicReference<>();
    AtomicReference<String> value = new AtomicReference<>();

    Span span = tracerProvider.get("test").spanBuilder("discord /currentcount").startSpan();
    Consumer<String> callback;
    TraceContext.put("abc12345", "abc12345", DiscordTracing.TRANSPORT);
    try (Scope ignored = span.makeCurrent()) {
      callback =
          DiscordTracing.wrap(
              (String v) -> {
                value.set(v);
                correlationId.set(MDC.get(TraceContext.MDC_CORRELATION_ID));
                spanContext.set(Span.current().getSpanContext());
              });
    } finally {
      TraceContext.clear();
      span.end();
    }

    callbackPool.submit(() -> callback.accept("user")).get(5, TimeUnit.SECONDS);

    assertEquals("user", value.get());
    assertEquals("abc12345", correlationId.get());
    assertEquals(span.getSpanContext(), spanContext.get());
  }

  @Test
  void callbackThreadStateIsRestoredAfterwardsEvenOnException() throws Exception {
    TraceContext.put("abc12345", "abc12345", DiscordTracing.TRANSPORT);
    Runnable failing =
        DiscordTracing.wrap(
            (Runnable)
                () -> {
                  throw new IllegalStateException("boom");
                });
    TraceContext.clear();

    AtomicReference<String> poolIdAfter = new AtomicReference<>();
    AtomicReference<String> poolOwnKeyAfter = new AtomicReference<>();
    AtomicReference<Boolean> spanAfter = new AtomicReference<>();
    callbackPool
        .submit(
            () -> {
              MDC.put("pool", "own");
              assertThrows(IllegalStateException.class, failing::run);
              poolIdAfter.set(MDC.get(TraceContext.MDC_CORRELATION_ID));
              poolOwnKeyAfter.set(MDC.get("pool"));
              spanAfter.set(Span.current().getSpanContext().isValid());
            })
        .get(5, TimeUnit.SECONDS);

    assertNull(poolIdAfter.get(), "callback's correlation id must not leak into the pool");
    assertEquals("own", poolOwnKeyAfter.get(), "pool thread's own MDC must be put back");
    assertFalse(spanAfter.get());
  }

  @Test
  void callbackCreatedOutsideAnEventRunsWithEmptyMdc() throws Exception {
    Runnable task =
        DiscordTracing.wrap(
            (Runnable) () -> assertNull(MDC.get(TraceContext.MDC_CORRELATION_ID)));

    callbackPool
        .submit(
            () -> {
              MDC.put(TraceContext.MDC_CORRELATION_ID, "stale");
              task.run();
              assertEquals("stale", MDC.get(TraceContext.MDC_CORRELATION_ID));
            })
        .get(5, TimeUnit.SECONDS);
  }

  @Test
  void componentPrefixKeepsTwoSegments() {
    assertEquals("joenet:seasons", DiscordTracing.componentPrefix("joenet:seasons:81189:Title"));
    assertEquals("joenet:episodefix", DiscordTracing.componentPrefix("joenet:episodefix:seasons:1"));
    assertEquals("joenet:movies", DiscordTracing.componentPrefix("joenet:movies"));
    assertEquals("plain", DiscordTracing.componentPrefix("plain"));
    assertEquals("unknown", DiscordTracing.componentPrefix(""));
    assertEquals("unknown", DiscordTracing.componentPrefix(null));
    assertEquals(64, DiscordTracing.componentPrefix("x".repeat(200)).length());
  }
}
