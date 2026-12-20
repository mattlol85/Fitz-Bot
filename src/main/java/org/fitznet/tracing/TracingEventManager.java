package org.fitznet.tracing;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.hooks.IEventManager;
import net.dv8tion.jda.api.hooks.InterfacedEventManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Discord counterpart of {@link RequestTracingFilter} and {@link GrpcTracingInterceptor}. Works
 * like JDA's default {@link InterfacedEventManager}, but runs every traced event (see {@link
 * DiscordTracing#isTraced}) with a fresh correlation id in the MDC and inside its own span, so the
 * handlers' log lines and their outbound Radarr/Sonarr calls all belong to that one trace. The MDC
 * is cleared and the span ended when the listeners return, also when one of them throws.
 *
 * <p>Spans come from the OpenTelemetry API, which the Java agent backs at runtime. Without the
 * agent the API is a no-op, so the bot keeps its correlation ids and simply exports nothing.
 */
public class TracingEventManager implements IEventManager {

  private static final Logger log = LoggerFactory.getLogger(TracingEventManager.class);

  /** Only the type: exception messages may quote user input. */
  static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");

  private final List<EventListener> listeners = new CopyOnWriteArrayList<>();
  private final Tracer tracer;

  public TracingEventManager() {
    this(GlobalOpenTelemetry.getTracer(DiscordTracing.INSTRUMENTATION_SCOPE));
  }

  public TracingEventManager(Tracer tracer) {
    this.tracer = tracer;
  }

  @Override
  public void register(Object listener) {
    if (!(listener instanceof EventListener eventListener)) {
      throw new IllegalArgumentException(
          "Listener must implement EventListener, got " + listener.getClass().getName());
    }
    listeners.add(eventListener);
  }

  @Override
  public void unregister(Object listener) {
    listeners.remove(listener);
  }

  @Override
  public List<Object> getRegisteredListeners() {
    return Collections.unmodifiableList(List.copyOf(listeners));
  }

  @Override
  public void handle(GenericEvent event) {
    if (!DiscordTracing.isTraced(event)) {
      dispatch(event, Span.getInvalid());
      return;
    }

    DiscordTracing.SpanDescription description = DiscordTracing.describe(event);
    String correlationId = TraceContext.newId();
    Span span =
        tracer
            .spanBuilder(description.name())
            .setSpanKind(description.kind())
            .setAllAttributes(description.attributes())
            .setAttribute(DiscordTracing.CORRELATION_ID, correlationId)
            .startSpan();

    TraceContext.put(correlationId, correlationId, DiscordTracing.TRANSPORT);
    long start = System.currentTimeMillis();
    try (Scope ignored = span.makeCurrent()) {
      dispatch(event, span);
    } finally {
      try {
        log.info("{} ({}ms)", description.name(), System.currentTimeMillis() - start);
      } finally {
        span.end();
        TraceContext.clear();
      }
    }
  }

  /** Same contract as {@link InterfacedEventManager}: one failing listener does not stop the rest. */
  private void dispatch(GenericEvent event, Span span) {
    for (EventListener listener : listeners) {
      try {
        listener.onEvent(event);
      } catch (Throwable t) {
        log.error("One of the EventListeners had an uncaught exception", t);
        span.setAttribute(EXCEPTION_TYPE, t.getClass().getName());
        span.setStatus(StatusCode.ERROR, t.getClass().getSimpleName());
        if (t instanceof Error error) {
          throw error;
        }
      }
    }
  }
}
