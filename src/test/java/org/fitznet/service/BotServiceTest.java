package org.fitznet.service;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotServiceTest {

    private static final String GUILD_ID = "999";

    @Mock private JDA jda;
    @Mock private Guild guild;
    @Mock private CommandListUpdateAction updateAction;
    @Captor private ArgumentCaptor<Collection<? extends CommandData>> sentCommands;

    private BotService botService;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(jda.getGuilds()).thenReturn(List.of(guild));
        when(jda.getGuildById(GUILD_ID)).thenReturn(guild);
        when(guild.updateCommands()).thenReturn(updateAction);
        when(updateAction.addCommands(anyCollection())).thenReturn(updateAction);

        botService = new BotService();
        ReflectionTestUtils.setField(botService, "jda", jda);
    }

    @Test
    void forceUpdateCommands_KeepsWhitelistCommands() {
        botService.forceUpdateCommands();

        Set<String> names = sentCommandNames();
        assertTrue(names.containsAll(Set.of("joenet", "currentcount", "whitelist", "setwhitelistrole")),
                "updateCommands() replaces the guild's whole list, but it only had " + names);
    }

    @Test
    void forceUpdateCommands_SendsSameListAsGuildRegistration() {
        botService.forceUpdateCommands();
        botService.registerGuildCommands(GUILD_ID);

        verify(updateAction, times(2)).addCommands(sentCommands.capture());
        List<Collection<? extends CommandData>> lists = sentCommands.getAllValues();
        assertEquals(names(lists.get(1)), names(lists.get(0)));
    }

    private Set<String> sentCommandNames() {
        verify(updateAction).addCommands(sentCommands.capture());
        verify(updateAction).queue(any(), any());
        return names(sentCommands.getValue());
    }

    private static Set<String> names(Collection<? extends CommandData> commands) {
        return commands.stream().map(CommandData::getName).collect(Collectors.toSet());
    }
}
