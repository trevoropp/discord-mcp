package dev.saseq.configs;

import dev.saseq.services.ChannelArchiveService;
import dev.saseq.services.CampaignService;
import dev.saseq.services.DiscordService;
import dev.saseq.services.InsightsService;
import dev.saseq.services.CommandService;
import dev.saseq.services.InteractionService;
import dev.saseq.services.RosterService;
import dev.saseq.services.SchedulerService;
import dev.saseq.services.WakeToolsService;
import dev.saseq.services.FileToolsService;
import dev.saseq.services.ReadingToolsService;
import dev.saseq.services.TypingService;
import dev.saseq.services.DmArchiveService;
import dev.saseq.services.DmInboxService;
import dev.saseq.services.PersonActionsService;
import dev.saseq.services.PersonNotesService;
import dev.saseq.services.MessageService;
import dev.saseq.services.UserService;
import dev.saseq.services.ChannelService;
import dev.saseq.services.CategoryService;
import dev.saseq.services.WebhookService;
import dev.saseq.services.ThreadService;
import dev.saseq.services.ModerationService;
import dev.saseq.services.RoleService;
import dev.saseq.services.VoiceChannelService;
import dev.saseq.services.ScheduledEventService;
import dev.saseq.services.InviteService;
import dev.saseq.services.ChannelPermissionService;
import dev.saseq.services.EmojiService;
import dev.saseq.services.ForumService;
import dev.saseq.services.ServerDirectoryService;
import dev.saseq.services.ToolUsageStats;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import org.springframework.ai.mcp.customizer.McpStatelessSyncServerCustomizer;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DiscordMcpConfig {
    @Bean
    public ToolCallbackProvider discordTools(DiscordService discordService,
                                             MessageService messageService,
                                             UserService userService,
                                             ChannelService channelService,
                                             CategoryService categoryService,
                                             WebhookService webhookService,
                                             ThreadService threadService,
                                             RoleService roleService,
                                             ModerationService moderationService,
                                             VoiceChannelService voiceChannelService,
                                             ScheduledEventService scheduledEventService,
                                             InviteService inviteService,
                                             ChannelPermissionService channelPermissionService,
                                             EmojiService emojiService,
                                             ForumService forumService,
                                             DmInboxService dmInboxService,
                                             ServerDirectoryService serverDirectoryService,
                                             DmArchiveService dmArchiveService,
                                             PersonNotesService personNotesService,
                                             ChannelArchiveService channelArchiveService,
                                             ReadingToolsService readingToolsService,
                                             FileToolsService fileToolsService,
                                             TypingService typingService,
                                             PersonActionsService personActionsService,
                                             InteractionService interactionService,
                                             SchedulerService schedulerService,
                                             RosterService rosterService,
                                             CampaignService campaignService,
                                             InsightsService insightsService,
                                             WakeToolsService wakeToolsService,
                                             CommandService commandService,
                                             ToolUsageStats toolUsageStats) {
        ToolCallbackProvider provider = MethodToolCallbackProvider.builder().toolObjects(
                discordService,
                messageService,
                dmInboxService,
                serverDirectoryService,
                dmArchiveService,
                personNotesService,
                channelArchiveService,
                readingToolsService,
                fileToolsService,
                typingService,
                personActionsService,
                interactionService,
                schedulerService,
                rosterService,
                campaignService,
                insightsService,
                wakeToolsService,
                commandService,
                userService,
                channelService,
                categoryService,
                webhookService,
                threadService,
                roleService,
                moderationService,
                voiceChannelService,
                scheduledEventService,
                inviteService,
                channelPermissionService,
                emojiService,
                forumService,
                toolUsageStats
        ).build();
        // Measure every tool call (count, bytes returned, duration) so agents can see their real context cost.
        ToolCallback[] wrapped = java.util.Arrays.stream(provider.getToolCallbacks())
                .map(toolUsageStats::wrap)
                .toArray(ToolCallback[]::new);
        return new ToolCallbackProvider() {
            @Override
            public ToolCallback[] getToolCallbacks() {
                return wrapped;
            }
        };
    }

    /**
     * Agents often write a number or true/false where a tool takes text (count: 5, dryRun: true),
     * and sometimes pass an argument from a newer tool list. The tools read all of that fine. The
     * MCP layer's own schema check would refuse such a call before it reaches the tool, so it is
     * turned off; each tool still checks what it is given and answers in plain words.
     */
    @Bean
    public McpStatelessSyncServerCustomizer looseToolArguments() {
        return serverBuilder -> serverBuilder.validateToolInputs(false);
    }

    @Bean
    public JDA jda(@Value("${DISCORD_TOKEN:}") String token) throws InterruptedException {
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("The environment variable DISCORD_TOKEN is not set. Set it to run the application.");
        }
        return JDABuilder.createDefault(token)
                .enableIntents(GatewayIntent.GUILD_MEMBERS, GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.SCHEDULED_EVENTS, GatewayIntent.MESSAGE_CONTENT,
                        // "is typing" in DMs, so a DM wake can wait for someone who is still writing
                        GatewayIntent.DIRECT_MESSAGE_TYPING)
                // Typing in a DM is read from the raw event: it needs no cached channel.
                .setRawEventsEnabled(true)
                // Load and keep the full member list of every server so lookups work for everyone, not only the owner.
                .setMemberCachePolicy(MemberCachePolicy.ALL)
                .setChunkingFilter(ChunkingFilter.ALL)
                .build()
                .awaitReady();
    }
}
