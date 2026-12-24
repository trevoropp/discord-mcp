package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the code audit changed: the channel lookup and its error, long text that must stay one message, and file download errors. */
class AuditFixesTest {

    private static final String ID = "1564722219232272387";

    private JDA jda;
    private DmInboxService inbox;
    private ChannelFinder finder;

    @BeforeEach
    void setUp() {
        jda = mock(JDA.class);
        inbox = mock(DmInboxService.class);
        finder = new ChannelFinder(jda, inbox);
    }

    @Test
    void aServerChannelIsFound() {
        MessageChannel channel = mock(MessageChannel.class);
        when(channel.getType()).thenReturn(ChannelType.TEXT);
        when(jda.getChannelById(MessageChannel.class, ID)).thenReturn(channel);
        assertSame(channel, finder.find(ID));
        assertSame(channel, finder.require(" " + ID + " "));
    }

    @Test
    void aDmIsNotAServerChannelAndTheErrorPointsToTheDmTools() {
        MessageChannel dm = mock(MessageChannel.class);
        when(dm.getType()).thenReturn(ChannelType.PRIVATE);
        when(jda.getChannelById(MessageChannel.class, ID)).thenReturn(dm);
        when(inbox.userOfDmChannel(ID)).thenReturn("1409294738216980571");
        assertNull(finder.find(ID));
        String error = assertThrows(IllegalArgumentException.class, () -> finder.require(ID)).getMessage();
        assertTrue(error.contains("is the DM with user 1409294738216980571"), error);
        assertTrue(error.contains("userId=1409294738216980571"), error);
    }

    @Test
    void theErrorSaysWhatTheIdReallyIs() {
        Guild guild = mock(Guild.class);
        when(guild.getName()).thenReturn("Fleet Servicing");
        when(jda.getGuildById("1520312221094248598")).thenReturn(guild);
        assertTrue(finder.explain("1520312221094248598").contains("is the server Fleet Servicing"));

        GuildChannel category = mock(GuildChannel.class);
        when(category.getType()).thenReturn(ChannelType.CATEGORY);
        when(category.getName()).thenReturn("Team Channels");
        when(category.getGuild()).thenReturn(guild);
        when(jda.getGuildChannelById("1520945311399280772")).thenReturn(category);
        String aboutCategory = finder.explain("1520945311399280772");
        assertTrue(aboutCategory.contains("is the category 'Team Channels'"), aboutCategory);
        assertTrue(aboutCategory.contains("holds no messages itself"), aboutCategory);

        User user = mock(User.class);
        when(user.getName()).thenReturn("trevoropp");
        when(jda.getUserById("1409294738216980571")).thenReturn(user);
        String aboutPerson = finder.explain("1409294738216980571");
        assertTrue(aboutPerson.contains("is the person trevoropp"), aboutPerson);
        assertTrue(aboutPerson.contains("read_private_messages"), aboutPerson);
    }

    @Test
    void aPlaceholderOrAnUnknownIdGetsAPlainAnswer() {
        assertTrue(finder.explain("PLACEHOLDER").contains("is not a Discord ID"));
        assertNull(finder.find("PLACEHOLDER"));
        assertEquals("channelId cannot be empty", finder.explain(" "));
        String unknown = finder.explain(ID);
        assertTrue(unknown.contains("no channel with that ID"), unknown);
        assertTrue(unknown.contains("list_threads"), unknown);
    }

    @Test
    void textThatMustStayOneMessageIsRefusedWithItsSizeNotItsContent() {
        MessageSplitter.requireFits("short", "An edited message");
        MessageSplitter.requireFits(null, "An edited message");
        String secret = "do not echo this back ".repeat(120);
        String error = assertThrows(IllegalArgumentException.class,
                () -> MessageSplitter.requireFits(secret, "An edited message")).getMessage();
        assertTrue(error.startsWith("An edited message can hold 2000 characters and this is " + secret.length()), error);
        assertTrue(error.length() < 200, "the error must not carry the text");
    }

    @Test
    void anExpiredDiscordFileLinkSaysWhatToUseInstead() {
        URI discord = URI.create("https://cdn.discordapp.com/attachments/1/2/IMG_2381.png?ex=6b2ded41&is=6b2c9bc1&hm=0afb");
        assertTrue(AttachmentFetcher.expiredHint(discord, 404).contains("expire after about a day"));
        assertTrue(AttachmentFetcher.expiredHint(discord, 403).contains("get_attachment"));
        assertEquals("", AttachmentFetcher.expiredHint(discord, 500));
        assertEquals("", AttachmentFetcher.expiredHint(URI.create("https://example.com/file.png"), 404));
        // the long signature is left out of error messages
        assertEquals("https://cdn.discordapp.com/attachments/1/2/IMG_2381.png", AttachmentFetcher.shown(discord.toString()));
        assertEquals("https://example.com/file.png", AttachmentFetcher.shown("https://example.com/file.png"));
    }
}
