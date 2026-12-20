package org.fitznet.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

@Tag("unit")
@Tag("fast")
class TracingEventManagerTest {

  private static final String GUILD_ID = "111222333";

  private InMemorySpanExporter exporter;
  private SdkTracerProvider tracerProvider;
  private TracingEventManager manager;

  @BeforeAll
  static void waitForSlf4j() throws InterruptedException {
    Slf4jReady.await();
  }

  @BeforeEach
  void setUp() {
    MDC.clear();
    exporter = InMemorySpanExporter.create();
    tracerProvider =
        SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    manager = new TracingEventManager(tracerProvider.get("test"));
  }

  @AfterEach
  void tearDown() {
    tracerProvider.close();
    MDC.clear();
  }

  /** What a listener saw while it ran. */
  private record Seen(String correlationId, String transport, SpanContext span) {}

  private List<Seen> recordingListener() {
    List<Seen> seen = new ArrayList<>();
    manager.register(
        (EventListener)
            event ->
                seen.add(
                    new Seen(
                        MDC.get(TraceContext.MDC_CORRELATION_ID),
                        MDC.get(TraceContext.MDC_TRANSPORT),
                        Span.current().getSpanContext())));
    return seen;
  }

  private Guild guild() {
    Guild guild = mock(Guild.class);
    when(guild.getId()).thenReturn(GUILD_ID);
    return guild;
  }

  private SlashCommandInteractionEvent slashCommand(String fullName) {
    SlashCommandInteractionEvent event = mock(SlashCommandInteractionEvent.class);
    when(event.getFullCommandName()).thenReturn(fullName);
    when(event.getId()).thenReturn("987654321");
    Guild guild = guild();
    when(event.getGuild()).thenReturn(guild);
    return event;
  }

  @Test
  void slashCommandRunsInItsOwnSpanWithCorrelationIdInMdc() {
    List<Seen> seen = recordingListener();

    manager.handle(slashCommand("whitelist add"));

    assertEquals(1, seen.size());
    Seen during = seen.get(0);
    assertNotNull(during.correlationId());
    assertEquals("discord", during.transport());

    List<SpanData> spans = exporter.getFinishedSpanItems();
    assertEquals(1, spans.size());
    SpanData span = spans.get(0);
    assertEquals("discord /whitelist add", span.getName());
    assertEquals(SpanKind.SERVER, span.getKind());
    assertEquals(span.getSpanContext(), during.span(), "listener must run inside the span");
    assertEquals(
        during.correlationId(), span.getAttributes().get(DiscordTracing.CORRELATION_ID));
    assertEquals("slash_command", span.getAttributes().get(DiscordTracing.INTERACTION_TYPE));
    assertEquals("whitelist add", span.getAttributes().get(DiscordTracing.COMMAND_NAME));
    assertEquals(GUILD_ID, span.getAttributes().get(DiscordTracing.GUILD_ID));
    assertEquals("987654321", span.getAttributes().get(DiscordTracing.INTERACTION_ID));
    assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());

    assertNull(MDC.get(TraceContext.MDC_CORRELATION_ID), "MDC must be cleared afterwards");
    assertNull(MDC.get(TraceContext.MDC_TRANSPORT));
    assertFalse(Span.current().getSpanContext().isValid(), "span must not stay current");
  }

  @Test
  void everyEventGetsAFreshCorrelationIdAndTrace() {
    List<Seen> seen = recordingListener();

    manager.handle(slashCommand("joenet"));
    manager.handle(slashCommand("joenet"));

    assertNotEquals(seen.get(0).correlationId(), seen.get(1).correlationId());
    assertNotEquals(seen.get(0).span().getTraceId(), seen.get(1).span().getTraceId());
  }

  @Test
  void oneSpanCoversAllListenersOfAnEvent() {
    List<Seen> first = recordingListener();
    List<Seen> second = recordingListener();

    manager.handle(slashCommand("getbotchannel"));

    assertEquals(1, exporter.getFinishedSpanItems().size());
    assertEquals(first.get(0), second.get(0));
  }

  @Test
  void buttonSpanKeepsOnlyTheComponentPrefix() {
    ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
    when(event.getComponentId()).thenReturn("joenet:seasons:81189:Breaking Bad");
    when(event.getId()).thenReturn("1");

    manager.handle(event);

    SpanData span = exporter.getFinishedSpanItems().get(0);
    assertEquals("discord button joenet:seasons", span.getName());
    assertEquals("button", span.getAttributes().get(DiscordTracing.INTERACTION_TYPE));
    assertEquals("joenet:seasons", span.getAttributes().get(DiscordTracing.COMPONENT));
    assertNull(span.getAttributes().get(DiscordTracing.GUILD_ID), "DMs have no guild");
    span.getAttributes()
        .forEach(
            (key, value) ->
                assertFalse(
                    String.valueOf(value).contains("Breaking Bad"),
                    () -> key + " leaks the title"));
  }

  @Test
  void selectMenuAndModalAreNamedByType() {
    StringSelectInteractionEvent select = mock(StringSelectInteractionEvent.class);
    when(select.getComponentId()).thenReturn("joenet:select:movie");
    when(select.getId()).thenReturn("2");
    ModalInteractionEvent modal = mock(ModalInteractionEvent.class);
    when(modal.getModalId()).thenReturn("joenet:search:tv");
    when(modal.getId()).thenReturn("3");

    manager.handle(select);
    manager.handle(modal);

    List<SpanData> spans = exporter.getFinishedSpanItems();
    assertEquals("discord select menu joenet:select", spans.get(0).getName());
    assertEquals("select_menu", spans.get(0).getAttributes().get(DiscordTracing.INTERACTION_TYPE));
    assertEquals("discord modal joenet:search", spans.get(1).getName());
    assertEquals("modal", spans.get(1).getAttributes().get(DiscordTracing.INTERACTION_TYPE));
  }

  @Test
  void voiceJoinIsTracedAsInternalSpan() {
    GuildVoiceUpdateEvent event = mock(GuildVoiceUpdateEvent.class);
    Guild guild = guild();
    when(event.getGuild()).thenReturn(guild);
    when(event.getChannelLeft()).thenReturn(null);
    AudioChannelUnion joined = mock(AudioChannelUnion.class);
    when(event.getChannelJoined()).thenReturn(joined);
    List<Seen> seen = recordingListener();

    manager.handle(event);

    assertNotNull(seen.get(0).correlationId());
    SpanData span = exporter.getFinishedSpanItems().get(0);
    assertEquals("discord voice update", span.getName());
    assertEquals(SpanKind.INTERNAL, span.getKind());
    assertEquals("join", span.getAttributes().get(DiscordTracing.VOICE_ACTION));
    assertEquals(GUILD_ID, span.getAttributes().get(DiscordTracing.GUILD_ID));
  }

  @Test
  void otherGatewayEventsAreDispatchedWithoutSpanOrCorrelationId() {
    List<Seen> seen = recordingListener();

    manager.handle(mock(ReadyEvent.class));

    assertEquals(1, seen.size());
    assertNull(seen.get(0).correlationId());
    assertFalse(seen.get(0).span().isValid());
    assertTrue(exporter.getFinishedSpanItems().isEmpty());
  }

  @Test
  void failingListenerMarksSpanAsErrorWithoutMessageAndOthersStillRun() {
    manager.register(
        (EventListener)
            event -> {
              throw new IllegalStateException("secret user input");
            });
    List<Seen> seen = recordingListener();

    manager.handle(slashCommand("whitelist add"));

    assertEquals(1, seen.size(), "later listeners still run");
    SpanData span = exporter.getFinishedSpanItems().get(0);
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertEquals(
        IllegalStateException.class.getName(),
        span.getAttributes().get(TracingEventManager.EXCEPTION_TYPE));
    assertFalse(span.getStatus().getDescription().contains("secret"));
    assertTrue(span.getEvents().isEmpty(), "no exception event with message or stack trace");
    assertNull(MDC.get(TraceContext.MDC_CORRELATION_ID));
  }

  @Test
  void errorsPropagateButSpanIsEndedAndMdcCleared() {
    manager.register(
        (EventListener)
            event -> {
              throw new AssertionError("boom");
            });

    assertThrows(AssertionError.class, () -> manager.handle(slashCommand("joenet")));

    assertEquals(1, exporter.getFinishedSpanItems().size());
    assertNull(MDC.get(TraceContext.MDC_CORRELATION_ID));
  }

  @Test
  void worksWithTheNoopApiWhenNoAgentIsAttached() {
    manager = new TracingEventManager(OpenTelemetry.noop().getTracer("test"));
    List<Seen> seen = recordingListener();

    manager.handle(slashCommand("currentcount"));

    assertNotNull(seen.get(0).correlationId(), "correlation id does not depend on the agent");
    assertNull(MDC.get(TraceContext.MDC_CORRELATION_ID));
  }

  @Test
  void registerRejectsNonListenersAndUnregisterRemoves() {
    assertThrows(IllegalArgumentException.class, () -> manager.register(new Object()));

    AtomicReference<GenericEvent> received = new AtomicReference<>();
    EventListener listener = received::set;
    manager.register(listener);
    assertEquals(List.of(listener), manager.getRegisteredListeners());

    manager.unregister(listener);
    manager.handle(mock(ReadyEvent.class));
    assertNull(received.get());
    assertTrue(manager.getRegisteredListeners().isEmpty());
  }
}
