package dev.saseq.services;

import net.dv8tion.jda.api.entities.Message;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Closes the blind spot around a restart. While the bot is down (every deploy, about half a
 * minute) Discord delivers nothing to it, and it does not replay those messages afterwards. Once
 * the bot is back, this looks at what was posted in the meantime, in channels and in recently
 * active DM conversations, and hands each message to the wake service exactly as if it had just
 * arrived, marked as delivered late. Messages already handled before the restart are skipped, and
 * so is anything more than two hours old.
 */
@Service
public class RestartCatchUpService {

    private static final int DM_PEOPLE = 40;

    public RestartCatchUpService(DmInboxService inbox, ChannelArchiveService archive, DmArchiveService dmArchive) {
        if (inbox.previousAliveAt() <= 0) {
            System.out.println("Restart catch-up: first run with a heartbeat, nothing to look back at");
            return;
        }
        long downSeconds = Math.max(0, (System.currentTimeMillis() - inbox.previousAliveAt()) / 1000);
        Thread worker = new Thread(() -> {
            int channelMessages = 0;
            int dms = 0;
            try {
                List<Message> missed = archive.startupGap().get(10, TimeUnit.MINUTES);
                for (Message m : missed) {
                    if (!m.getAuthor().isBot()) {
                        inbox.replayMissed(m);
                        channelMessages++;
                    }
                }
            } catch (Exception ex) {
                System.err.println("Restart catch-up: channels could not be checked: " + ex.getMessage());
            }
            try {
                for (Message m : dmArchive.syncRecentDms(DM_PEOPLE, OffsetDateTime.now().minusHours(48))) {
                    inbox.replayMissed(m);
                    dms++;
                }
            } catch (Exception ex) {
                System.err.println("Restart catch-up: DMs could not be checked: " + ex.getMessage());
            }
            System.out.println("Restart catch-up: the bot was away about " + downSeconds + "s; looked at " + channelMessages
                    + " channel message(s) and " + dms + " DM(s) from that time");
        }, "restart-catch-up");
        worker.setDaemon(true);
        worker.start();
    }
}
