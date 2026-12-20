package org.fitznet.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.Map;
import java.util.function.Consumer;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.interaction.GenericInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.GenericCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericSelectMenuInteractionEvent;
import org.slf4j.MDC;

/**
 * Discord side of request tracing: which JDA events count as a request, how their span is named
 * and described, and how the correlation id and trace context follow work that a handler hands
 * to JDA's callback threads ({@link #wrap(Consumer)}).
 *
 * <p>Spans only carry ids and names chosen by the bot (command names, the fixed prefix of a
 * component id, guild and interaction ids). They never carry interaction tokens, option values,
 * modal input, select values or message content: those can hold secrets or user text.
 */
public final class DiscordTracing {

  /** Instrumentation scope of the spans, as shown in Tempo. */
  public static final String INSTRUMENTATION_SCOPE = "org.fitznet.discord";

  /** {@code transport} MDC value for work started by a Discord event. */
  public static final String TRANSPORT = "discord";

  /** Searchable in Tempo as {@code { span.correlation.id = "..." }}. */
  public static final AttributeKey<String> CORRELATION_ID = AttributeKey.stringKey("correlation.id");

  public static final AttributeKey<String> INTERACTION_TYPE =
      AttributeKey.stringKey("discord.interaction.type");
  public static final AttributeKey<String> INTERACTION_ID =
      AttributeKey.stringKey("discord.interaction.id");
  public static final AttributeKey<String> COMMAND_NAME =
      AttributeKey.stringKey("discord.command.name");

  /** Fixed prefix of a button, select menu or modal id, e.g. {@code joenet:seasons}. */
  public static final AttributeKey<String> COMPONENT = AttributeKey.stringKey("discord.component");

  public static final AttributeKey<String> GUILD_ID = AttributeKey.stringKey("discord.guild.id");
  public static final AttributeKey<String> VOICE_ACTION =
      AttributeKey.stringKey("discord.voice.action");

  /** Component ids can carry ids and titles after the second segment, so only keep two. */
  private static final int COMPONENT_SEGMENTS = 2;

  private static final int MAX_COMPONENT_LENGTH = 64;

  private DiscordTracing() {}

  /** Name, kind and attributes of the span opened for one event. */
  record SpanDescription(String name, SpanKind kind, Attributes attributes) {}

  /** Interactions (commands, buttons, selects, modals) and voice channel changes are traced. */
  public static boolean isTraced(GenericEvent event) {
    return event instanceof GenericInteractionCreateEvent
        || event instanceof GuildVoiceUpdateEvent;
  }

  static SpanDescription describe(GenericEvent event) {
    AttributesBuilder attributes = Attributes.builder();

    if (event instanceof GuildVoiceUpdateEvent voice) {
      putGuild(attributes, voice.getGuild());
      attributes.put(VOICE_ACTION, voiceAction(voice));
      return new SpanDescription("discord voice update", SpanKind.INTERNAL, attributes.build());
    }

    GenericInteractionCreateEvent interaction = (GenericInteractionCreateEvent) event;
    attributes.put(INTERACTION_ID, interaction.getId());
    putGuild(attributes, interaction.getGuild());

    String type;
    String name;
    if (event instanceof SlashCommandInteractionEvent slash) {
      type = "slash_command";
      name = "discord /" + slash.getFullCommandName();
      attributes.put(COMMAND_NAME, slash.getFullCommandName());
    } else if (event instanceof GenericCommandInteractionEvent command) {
      type = "context_command";
      name = "discord command " + command.getFullCommandName();
      attributes.put(COMMAND_NAME, command.getFullCommandName());
    } else if (event instanceof CommandAutoCompleteInteractionEvent autoComplete) {
      // Only the command name: the focused option holds what the user is typing
      type = "autocomplete";
      String command = autoComplete.getFullCommandName();
      name = "discord autocomplete /" + command;
      attributes.put(COMMAND_NAME, command);
    } else if (event instanceof GenericComponentInteractionCreateEvent component) {
      type =
          event instanceof ButtonInteractionEvent
              ? "button"
              : event instanceof GenericSelectMenuInteractionEvent<?, ?> ? "select_menu" : "component";
      String prefix = componentPrefix(component.getComponentId());
      name = "discord " + type.replace('_', ' ') + " " + prefix;
      attributes.put(COMPONENT, prefix);
    } else if (event instanceof ModalInteractionEvent modal) {
      type = "modal";
      String prefix = componentPrefix(modal.getModalId());
      name = "discord modal " + prefix;
      attributes.put(COMPONENT, prefix);
    } else {
      type = "interaction";
      name = "discord interaction";
    }
    attributes.put(INTERACTION_TYPE, type);
    return new SpanDescription(name, SpanKind.SERVER, attributes.build());
  }

  /**
   * First two {@code :}-separated segments of a component id ({@code joenet:seasons:123:Title}
   * becomes {@code joenet:seasons}), which keeps span names few and leaves out ids and titles.
   */
  static String componentPrefix(String componentId) {
    if (componentId == null || componentId.isEmpty()) {
      return "unknown";
    }
    String[] parts = componentId.split(":", COMPONENT_SEGMENTS + 1);
    String prefix =
        parts.length > COMPONENT_SEGMENTS
            ? parts[0] + ":" + parts[1]
            : String.join(":", parts);
    return prefix.length() > MAX_COMPONENT_LENGTH
        ? prefix.substring(0, MAX_COMPONENT_LENGTH)
        : prefix;
  }

  private static void putGuild(AttributesBuilder attributes, Guild guild) {
    if (guild != null) {
      attributes.put(GUILD_ID, guild.getId());
    }
  }

  private static String voiceAction(GuildVoiceUpdateEvent event) {
    if (event.getChannelLeft() == null) {
      return "join";
    }
    return event.getChannelJoined() == null ? "leave" : "move";
  }

  /**
   * Wraps a JDA callback (for example a {@code queue(success, failure)} consumer) so it runs
   * with the MDC (correlation id) and OpenTelemetry context of the thread that created it, and
   * puts the callback thread's own state back afterwards, also when the callback throws.
   */
  public static <T> Consumer<T> wrap(Consumer<T> callback) {
    Map<String, String> mdc = MDC.getCopyOfContextMap();
    Context context = Context.current();
    return value -> runWith(mdc, context, () -> callback.accept(value));
  }

  /** {@link Runnable} counterpart of {@link #wrap(Consumer)}. */
  public static Runnable wrap(Runnable task) {
    Map<String, String> mdc = MDC.getCopyOfContextMap();
    Context context = Context.current();
    return () -> runWith(mdc, context, task);
  }

  private static void runWith(Map<String, String> mdc, Context context, Runnable task) {
    Map<String, String> previous = MDC.getCopyOfContextMap();
    setMdc(mdc);
    try (Scope ignored = context.makeCurrent()) {
      task.run();
    } finally {
      setMdc(previous);
    }
  }

  private static void setMdc(Map<String, String> values) {
    if (values == null) {
      MDC.clear();
    } else {
      MDC.setContextMap(values);
    }
  }
}
