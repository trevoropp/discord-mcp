package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageReaction;
import net.dv8tion.jda.api.entities.User;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Remembers each bulk DM send as a campaign, so "who has answered?" is one call. A campaign keeps
 * who was messaged and the ID of the DM each person received; {@code campaign_status} then reads
 * the DM archive to say who replied (and what they first said), who only reacted, and who has not
 * responded at all.
 */
@Service
public class CampaignService {

    private static final int MAX_CAMPAIGNS = 500;

    private record Campaign(String id, OffsetDateTime at, String guildId, String preview, Map<String, String> sent) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmArchiveService dmArchive;
    private final Path file;
    private final Map<String, Campaign> campaigns = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** How long after a bulk DM a person's DM wake still names it. */
    private static final long RECENT_HOURS = 72;

    public CampaignService(JDA jda, CompactFormatter compact, DmArchiveService dmArchive, DmInboxService inbox,
                           @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.dmArchive = dmArchive;
        this.file = inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("campaigns.txt");
        load();
        // A DM wake names the bulk DM its sender last received, so the agent can tell what an answer is about.
        inbox.setCampaignProvider(this::latestFor);
    }

    /** {campaignId, when it was sent, the start of its text} for the newest bulk DM this person received in the last three days, or null. */
    public synchronized String[] latestFor(String userId) {
        OffsetDateTime cutoff = OffsetDateTime.now().minusHours(RECENT_HOURS);
        Campaign latest = null;
        for (Campaign c : campaigns.values()) {
            if (c.at().isAfter(cutoff) && c.sent().containsKey(userId) && (latest == null || c.at().isAfter(latest.at()))) {
                latest = c;
            }
        }
        if (latest == null) {
            return null;
        }
        String preview = latest.preview().length() > 120 ? latest.preview().substring(0, 120) + "..." : latest.preview();
        return new String[] {latest.id(), compact.time(latest.at()), preview};
    }

    /** Records a bulk send. sent maps each recipient's user ID to the ID of the DM they received. */
    public synchronized String record(String guildId, String message, Map<String, String> sent) {
        byte[] b = new byte[4];
        random.nextBytes(b);
        StringBuilder id = new StringBuilder("c");
        for (byte x : b) {
            id.append(String.format("%02x", x));
        }
        String preview = message == null ? "" : (message.length() > 200 ? message.substring(0, 200) + "..." : message);
        campaigns.put(id.toString(), new Campaign(id.toString(), OffsetDateTime.now(), guildId == null ? "-" : guildId, preview,
                new LinkedHashMap<>(sent)));
        while (campaigns.size() > MAX_CAMPAIGNS) {
            campaigns.remove(campaigns.keySet().iterator().next());
        }
        save();
        return id.toString();
    }

    @Tool(name = "campaign_status", description = "See who has responded to a bulk DM. Give the campaignId that send_bulk_private_message returned. For each person it says whether they replied by DM since it was sent (with the start of their first reply), and lists who has not responded, ready to follow up. checkReactions=true also looks at emoji reactions on the DM each person received, which costs one Discord lookup per person. Omit campaignId to list recent campaigns.", resultConverter = RawTextResult.class)
    public String campaignStatus(@ToolParam(description = "Campaign ID, e.g. c1a2b3c4 (omit to list recent campaigns)", required = false) String campaignId,
                                 @ToolParam(description = "true = also check emoji reactions on each DM", required = false) String checkReactions) {
        if (campaignId == null || campaignId.isBlank()) {
            if (campaigns.isEmpty()) {
                return "No bulk DM campaigns on record.";
            }
            StringBuilder list = new StringBuilder();
            List<Campaign> all = new ArrayList<>(campaigns.values());
            for (int i = all.size() - 1; i >= Math.max(0, all.size() - 15); i--) {
                Campaign c = all.get(i);
                list.append("- ").append(c.id()).append(" | ").append(compact.time(c.at())).append(" | ").append(c.sent().size())
                    .append(" people | ").append(c.preview().replace("\n", " ")).append("\n");
            }
            return list.toString().stripTrailing();
        }
        Campaign c;
        synchronized (this) {
            c = campaigns.get(campaignId.trim());
        }
        if (c == null) {
            throw new IllegalArgumentException("No campaign with that ID");
        }
        boolean reactions = "true".equalsIgnoreCase(checkReactions);
        Guild guild = c.guildId().equals("-") ? null : jda.getGuildById(c.guildId());
        List<String> replied = new ArrayList<>();
        List<String> reacted = new ArrayList<>();
        List<String> silent = new ArrayList<>();
        for (Map.Entry<String, String> e : c.sent().entrySet()) {
            String userId = e.getKey();
            String who = name(userId, guild);
            long after = 0;
            try {
                after = Long.parseUnsignedLong(e.getValue());
            } catch (NumberFormatException ex) {
                after = 0;
            }
            String firstReply = after == 0 ? null : dmArchive.firstIncomingAfter(userId, after);
            if (firstReply != null) {
                replied.add("- " + who + ": " + (firstReply.length() > 160 ? firstReply.substring(0, 160) + "..." : firstReply));
                continue;
            }
            if (reactions && after != 0) {
                try {
                    User user = jda.retrieveUserById(userId).complete();
                    Message m = user.openPrivateChannel().complete().retrieveMessageById(e.getValue()).complete();
                    if (!m.getReactions().isEmpty()) {
                        StringBuilder emoji = new StringBuilder();
                        for (MessageReaction r : m.getReactions()) {
                            emoji.append(r.getEmoji().getFormatted()).append(' ');
                        }
                        reacted.add("- " + who + ": " + emoji.toString().trim());
                        continue;
                    }
                } catch (Exception ex) {
                    // fall through: treat as no response
                }
            }
            silent.add(who + " (" + userId + ")");
        }
        StringBuilder out = new StringBuilder();
        out.append("Campaign ").append(c.id()).append(", sent ").append(compact.time(c.at())).append(" to ").append(c.sent().size())
           .append(" people: ").append(c.preview().replace("\n", " ")).append("\n");
        out.append("Replied (").append(replied.size()).append("):\n").append(replied.isEmpty() ? "- nobody yet\n" : String.join("\n", replied) + "\n");
        if (reactions) {
            out.append("Reacted only (").append(reacted.size()).append("):\n").append(reacted.isEmpty() ? "- nobody\n" : String.join("\n", reacted) + "\n");
        }
        out.append("No response (").append(silent.size()).append("): ").append(silent.isEmpty() ? "nobody" : String.join(", ", silent));
        return out.toString();
    }

    private String name(String userId, Guild guild) {
        if (guild != null) {
            Member m = guild.getMemberById(userId);
            if (m != null) {
                return m.getNickname() != null && !m.getNickname().isBlank() ? m.getNickname()
                        : m.getUser().getGlobalName() != null ? m.getUser().getGlobalName() : m.getUser().getName();
            }
        }
        User u = jda.getUserById(userId);
        return u == null ? userId : (u.getGlobalName() != null ? u.getGlobalName() : u.getName());
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length < 5) {
                    continue;
                }
                Map<String, String> sent = new LinkedHashMap<>();
                for (String pair : f[4].split(",")) {
                    String[] kv = pair.split(":");
                    if (kv.length == 2) {
                        sent.put(kv[0], kv[1]);
                    }
                }
                campaigns.put(f[0], new Campaign(f[0], OffsetDateTime.parse(f[1]), f[2],
                        new String(Base64.getDecoder().decode(f[3]), StandardCharsets.UTF_8), sent));
            }
        } catch (Exception ex) {
            System.err.println("Could not load campaigns from " + file + ": " + ex.getMessage());
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Campaign c : campaigns.values()) {
                StringBuilder sent = new StringBuilder();
                for (Map.Entry<String, String> e : c.sent().entrySet()) {
                    sent.append(sent.length() == 0 ? "" : ",").append(e.getKey()).append(':').append(e.getValue());
                }
                lines.add(c.id() + "\t" + c.at() + "\t" + c.guildId() + "\t"
                        + Base64.getEncoder().encodeToString(c.preview().getBytes(StandardCharsets.UTF_8)) + "\t" + sent);
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save campaigns to " + file + ": " + ex.getMessage());
        }
    }
}
