package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Time, handled by the bot so an agent does not have to wake up to check a clock.
 *
 * {@code schedule_message} sends a message later or on a repeating schedule with no agent run at
 * all. {@code remind_me} wakes the agent at a set time with a note. {@code await_reply} wakes the
 * agent only if a person has not written back by a deadline. Jobs are saved next to the DM inbox
 * and survive restarts; a one-time message that is more than an hour late (the bot was down) is
 * not sent late: the agent is told it was missed instead.
 */
@Service
public class SchedulerService implements DisposableBean {

    private static final long LATE_LIMIT_MILLIS = 60L * 60 * 1000;
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("EEE M/d h:mm a z");

    private static final class Job {
        String id;
        String kind; // message, reminder, await
        String guildId; // server whose agent hears about it; "-" when none
        String channelId; // "-" when none
        String userIds; // "-" when none
        String text;
        String attachments; // "" when none
        boolean silent;
        long nextRun; // epoch millis
        String repeat; // "" for once, days as MON,TUE,..., or a monthly rule such as monthly:last-tue
        String owner = ""; // which agent asked, echoed back in the events about this job
        String time; // HH:mm for repeating jobs
        String zone;
        long createdAt;
        String status; // active, done, cancelled, missed
        // Only set for a DM that was held for DM quiet hours: what it needs to go out as it was asked.
        boolean held;
        boolean noCount; // the sender said it should not count as a contact
        String rows = ""; // per-person values of a held bulk DM
        String overrideBlock = ""; // reason given for messaging someone the roster blocks
        boolean bulk; // came from a bulk send: placeholders are filled in when it goes out, even for one person
    }

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmInboxService inbox;
    private final MessageService messages;
    private final UserService users;
    private final DmArchiveService dmArchive;
    private final ChannelArchiveService archive;
    private final Path file;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private long counter = 1;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "bot-scheduler");
        t.setDaemon(true);
        return t;
    });

    public SchedulerService(JDA jda,
                            CompactFormatter compact,
                            DmInboxService inbox,
                            MessageService messages,
                            UserService users,
                            DmArchiveService dmArchive,
                            ChannelArchiveService archive,
                            @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.inbox = inbox;
        this.messages = messages;
        this.users = users;
        this.dmArchive = dmArchive;
        this.archive = archive;
        this.file = inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("schedule.txt");
        load();
        // An unprompted DM sent during a server's DM quiet hours is handed here and goes out when they end.
        if (users != null && users.gate() != null) {
            users.gate().setHolder(this::holdDm);
        }
        // A short "ok" from someone whose reply is being waited on is an answer, never held.
        inbox.setOpenWaitCheck(this::awaitingReplyFrom);
        ticker.scheduleWithFixedDelay(this::tick, 30, 20, TimeUnit.SECONDS);
        long active = jobs.values().stream().filter(j -> j.status.equals("active")).count();
        System.out.println("Scheduler: " + active + " active job(s)");
    }

    /** Queues a DM held for quiet hours as a one-time job. Returns its ID. */
    private String holdDm(String userIds, String guildId, String text, String attachments, boolean silent, String rows,
                          long releaseAt, String owner, boolean countsAsContact, String overrideBlock, boolean bulk) {
        Job j = new Job();
        j.kind = "message";
        j.channelId = "-";
        j.userIds = userIds;
        j.guildId = guildId == null || guildId.isBlank() ? routeOfUser(userIds.split(",")[0].trim()) : guildId;
        j.text = text == null ? "" : text;
        j.attachments = attachments == null ? "" : attachments.trim();
        j.silent = silent;
        j.owner = owner == null ? "" : owner.trim();
        j.zone = inbox.settings().zone(j.guildId.equals("-") ? null : j.guildId).getId();
        j.createdAt = System.currentTimeMillis();
        j.status = "active";
        j.repeat = "";
        j.time = "";
        j.nextRun = releaseAt;
        j.held = true;
        j.noCount = !countsAsContact;
        j.rows = rows == null ? "" : rows;
        j.overrideBlock = overrideBlock == null ? "" : overrideBlock;
        j.bulk = bulk;
        add(j);
        return j.id;
    }

    private boolean awaitingReplyFrom(String userId) {
        synchronized (jobs) {
            for (Job j : jobs.values()) {
                if (j.status.equals("active") && j.kind.equals("await") && j.channelId.equals("-") && j.userIds.equals(userId)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- time parsing ----

    private ZoneId zoneOf(String timezone) {
        if (timezone == null || timezone.isBlank()) {
            return compact.zone();
        }
        try {
            return ZoneId.of(timezone.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Unknown timezone '" + timezone + "'. Use a name like Pacific/Honolulu or America/Chicago.");
        }
    }

    /** A point in time from an ISO date-time (with or without offset), "HH:mm" (its next occurrence), or "+N" minutes. */
    static long parseWhen(String when, ZoneId zone, long now) {
        if (when == null || when.isBlank()) {
            throw new IllegalArgumentException("A time is required");
        }
        String w = when.trim();
        try {
            if (w.matches("\\+\\d{1,5}")) {
                return now + Long.parseLong(w.substring(1)) * 60_000;
            }
            if (w.matches("\\d{1,2}:\\d{2}")) {
                LocalTime t = LocalTime.parse(w.length() == 4 ? "0" + w : w);
                ZonedDateTime candidate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zone).with(t);
                if (!candidate.toInstant().isAfter(Instant.ofEpochMilli(now))) {
                    candidate = candidate.plusDays(1);
                }
                return candidate.toInstant().toEpochMilli();
            }
            try {
                return OffsetDateTime.parse(w).toInstant().toEpochMilli();
            } catch (DateTimeParseException ex) {
                return LocalDateTime.parse(w).atZone(zone).toInstant().toEpochMilli();
            }
        } catch (DateTimeParseException | NumberFormatException ex) {
            throw new IllegalArgumentException("Could not read the time '" + when
                    + "'. Use 2026-12-24T06:30 (local), 2026-12-24T06:30:00-10:00, 06:30 (next time it is 6:30), or +45 (minutes from now).");
        }
    }

    /** Days for a repeat setting: daily, weekdays, weekends, or a list such as mon,wed,fri. Empty for once. */
    static Set<DayOfWeek> parseRepeat(String repeat) {
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        if (repeat == null || repeat.isBlank() || repeat.trim().equalsIgnoreCase("none") || repeat.trim().equalsIgnoreCase("once")) {
            return days;
        }
        String r = repeat.trim().toLowerCase();
        if (r.equals("daily") || r.equals("every day")) {
            return EnumSet.allOf(DayOfWeek.class);
        }
        if (r.equals("weekdays")) {
            return EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
        }
        if (r.equals("weekends")) {
            return EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        }
        for (String part : r.split("[,\\s]+")) {
            if (part.length() < 3) {
                throw new IllegalArgumentException("repeat must be daily, weekdays, weekends, or days such as mon,wed,fri");
            }
            boolean found = false;
            for (DayOfWeek d : DayOfWeek.values()) {
                if (d.name().toLowerCase().startsWith(part.substring(0, 3))) {
                    days.add(d);
                    found = true;
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Unknown day '" + part + "' in repeat");
            }
        }
        return days;
    }

    /** The next time after {@code after} that falls on one of the days at the given local time. */
    static long nextOccurrence(Set<DayOfWeek> days, LocalTime time, ZoneId zone, long after) {
        ZonedDateTime candidate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(after), zone).with(time);
        for (int i = 0; i < 9; i++) {
            if (candidate.toInstant().toEpochMilli() > after && days.contains(candidate.getDayOfWeek())) {
                return candidate.toInstant().toEpochMilli();
            }
            candidate = candidate.plusDays(1).with(time);
        }
        throw new IllegalStateException("No next occurrence found");
    }

    private String show(long epochMillis, String zone) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.of(zone)).format(SHOW);
    }

    private String guildOfChannel(String channelId) {
        GuildChannel c = jda.getGuildChannelById(channelId);
        if (c == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        return c.getGuild().getId();
    }

    private String routeOfUser(String userId) {
        try {
            User u = jda.retrieveUserById(userId).complete();
            String routed = inbox.dmRouteGuildId(u);
            return routed == null ? "-" : routed;
        } catch (Exception ex) {
            return "-";
        }
    }

    // ---- tools ----

    @Tool(name = "schedule_message", description = "Have the bot send a message later, or on a repeating schedule, with no agent run when it goes out. Give channelId, or userIds (comma-separated) for DMs, and the message. at is when: 2026-12-24T06:30 (local time), 06:30 (the next time it is 6:30), or +45 (minutes from now). repeat makes it recurring at that time of day: daily, weekdays, weekends, days such as mon,wed,fri, or once a month: monthly:15 (a day of the month), monthly:last (its last day), monthly:1st-mon, monthly:last-tue or monthly:2nd-last-tue (a weekday counted from the start or the end of the month). timezone is a name like Pacific/Honolulu or America/Chicago (default: the bot's display timezone). silent=true sends without a phone notification. Tags (@Name, #channel) and bulk-DM placeholders ({first}, roster fields) work as usual. Scheduled messages can carry files: pass URLs or Discord message links in attachmentUrls (store the file with store_file first and use its link; upload: references expire). Use this for fixed announcements and reminders, so no agent has to wake up just to post the same text. list_scheduled shows what is queued; cancel_scheduled stops one.", resultConverter = RawTextResult.class)
    public String scheduleMessage(@ToolParam(description = "The message to send") String message,
                                  @ToolParam(description = "When: 2026-12-24T06:30, 06:30, or +45") String at,
                                  @ToolParam(description = "Channel to post in", required = false) String channelId,
                                  @ToolParam(description = "Comma-separated user IDs to DM instead", required = false) String userIds,
                                  @ToolParam(description = "daily, weekdays, weekends, days such as mon,wed,fri, or monthly:15 / monthly:last / monthly:1st-mon / monthly:last-tue / monthly:2nd-last-tue (omit for one time)", required = false) String repeat,
                                  @ToolParam(description = "Timezone name, e.g. Pacific/Honolulu or America/Chicago", required = false) String timezone,
                                  @ToolParam(description = "Files to attach: URLs or Discord message links", required = false) String attachmentUrls,
                                  @ToolParam(description = "true = no push notification", required = false) String silent,
                                  @ToolParam(description = "Your agent or reader name; comes back as owner in scheduled_missed and scheduled_failed events", required = false) String owner) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message cannot be empty");
        }
        boolean toChannel = channelId != null && !channelId.isBlank();
        boolean toPeople = userIds != null && !userIds.isBlank();
        if (toChannel == toPeople) {
            throw new IllegalArgumentException("Give exactly one of channelId or userIds");
        }
        if (attachmentUrls != null && attachmentUrls.contains(UploadStore.PREFIX)) {
            throw new IllegalArgumentException("upload: references expire; store the file with store_file and pass the message link");
        }
        ZoneId zone = zoneOf(timezone);
        long now = System.currentTimeMillis();
        boolean monthly = MonthlyRule.isMonthly(repeat);
        Set<DayOfWeek> days = monthly ? EnumSet.noneOf(DayOfWeek.class) : parseRepeat(repeat);
        Job j = new Job();
        j.owner = owner == null ? "" : owner.trim();
        j.kind = "message";
        j.channelId = toChannel ? channelId.trim() : "-";
        j.userIds = toPeople ? userIds.trim() : "-";
        j.guildId = toChannel ? guildOfChannel(channelId.trim()) : routeOfUser(userIds.split(",")[0].trim());
        j.text = message;
        j.attachments = attachmentUrls == null ? "" : attachmentUrls.trim();
        j.silent = "true".equalsIgnoreCase(silent);
        j.zone = zone.getId();
        j.createdAt = now;
        j.status = "active";
        if (monthly) {
            long first = parseWhen(at, zone, now);
            LocalTime t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(first), zone).toLocalTime().withSecond(0).withNano(0);
            j.repeat = MonthlyRule.parse(repeat);
            j.time = t.toString();
            j.nextRun = MonthlyRule.next(j.repeat, t, zone, now);
        } else if (days.isEmpty()) {
            j.repeat = "";
            j.time = "";
            j.nextRun = parseWhen(at, zone, now);
            if (j.nextRun <= now) {
                throw new IllegalArgumentException("That time has already passed");
            }
        } else {
            long first = parseWhen(at, zone, now);
            LocalTime t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(first), zone).toLocalTime().withSecond(0).withNano(0);
            j.repeat = String.join(",", days.stream().map(DayOfWeek::name).toList());
            j.time = t.toString();
            j.nextRun = nextOccurrence(days, t, zone, now);
        }
        add(j);
        return "Scheduled #" + j.id + ": " + (j.repeat.isEmpty() ? "once, " : "repeating (" + j.repeat.toLowerCase() + "), next ")
                + show(j.nextRun, j.zone) + ". cancel_scheduled " + j.id + " stops it.";
    }

    @Tool(name = "remind_me", description = "Have the bot wake you at a set time with a note, instead of you checking back on a timer. At that time the server's agent receives a reminder event carrying your note. Give the note, when (2026-12-24T16:00, 16:00, or +90 for minutes from now) and the guildId whose agent should be woken; optionally the channelId or userId it concerns, which come back with the event. Use it for follow-ups: 'check whether the part arrived', 'ask again tomorrow morning'.", resultConverter = RawTextResult.class)
    public String remindMe(@ToolParam(description = "What to be reminded of, written so it makes sense later") String note,
                           @ToolParam(description = "When: 2026-12-24T16:00, 16:00, or +90") String at,
                           @ToolParam(description = "Server whose agent is woken") String guildId,
                           @ToolParam(description = "Channel this concerns", required = false) String channelId,
                           @ToolParam(description = "Person this concerns", required = false) String userId,
                           @ToolParam(description = "Timezone name (default: the bot's)", required = false) String timezone,
                           @ToolParam(description = "Your agent or reader name; comes back as owner in the reminder event, so the right agent picks it up when several share a server", required = false) String owner) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("note cannot be empty");
        }
        if (guildId == null || guildId.isBlank() || jda.getGuildById(guildId.trim()) == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        ZoneId zone = zoneOf(timezone);
        long now = System.currentTimeMillis();
        Job j = new Job();
        j.owner = owner == null ? "" : owner.trim();
        j.kind = "reminder";
        j.guildId = guildId.trim();
        j.channelId = channelId == null || channelId.isBlank() ? "-" : channelId.trim();
        j.userIds = userId == null || userId.isBlank() ? "-" : userId.trim();
        j.text = note.strip();
        j.attachments = "";
        j.zone = zone.getId();
        j.repeat = "";
        j.time = "";
        j.createdAt = now;
        j.status = "active";
        j.nextRun = parseWhen(at, zone, now);
        if (j.nextRun <= now) {
            throw new IllegalArgumentException("That time has already passed");
        }
        add(j);
        return "Reminder #" + j.id + " set for " + show(j.nextRun, j.zone) + ".";
    }

    @Tool(name = "await_reply", description = "Wake the agent only if someone has NOT written back by a deadline. Give the userId you are waiting on, by (2026-12-24T17:00, 17:00, or +120 for minutes from now) and a note. If the person DMs the bot before then (or posts in channelId, when you give one), nothing happens: their message reaches you the normal way. If the deadline passes in silence, the server's agent gets a no_reply event with your note, so you can follow up or escalate. Use it after asking someone a question, instead of checking back on a timer.", resultConverter = RawTextResult.class)
    public String awaitReply(@ToolParam(description = "Person you are waiting on") String userId,
                             @ToolParam(description = "Deadline: 2026-12-24T17:00, 17:00, or +120") String by,
                             @ToolParam(description = "What you asked and what to do if there is no answer") String note,
                             @ToolParam(description = "Watch for their post in this channel instead of a DM", required = false) String channelId,
                             @ToolParam(description = "Server whose agent is woken (default: the channel's, or the one that handles this person's DMs)", required = false) String guildId,
                             @ToolParam(description = "Timezone name (default: the bot's)", required = false) String timezone,
                             @ToolParam(description = "Your agent or reader name; comes back as owner in the no_reply event, so the right agent picks it up when several share a server", required = false) String owner) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId cannot be empty");
        }
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("note cannot be empty");
        }
        ZoneId zone = zoneOf(timezone);
        long now = System.currentTimeMillis();
        Job j = new Job();
        j.owner = owner == null ? "" : owner.trim();
        j.kind = "await";
        j.userIds = userId.trim();
        j.channelId = channelId == null || channelId.isBlank() ? "-" : channelId.trim();
        j.guildId = guildId != null && !guildId.isBlank() ? guildId.trim()
                : !j.channelId.equals("-") ? guildOfChannel(j.channelId) : routeOfUser(j.userIds);
        if (j.guildId.equals("-")) {
            throw new IllegalArgumentException("No server's agent handles this person; give guildId");
        }
        j.text = note.strip();
        j.attachments = "";
        j.zone = zone.getId();
        j.repeat = "";
        j.time = "";
        j.createdAt = now;
        j.status = "active";
        j.nextRun = parseWhen(by, zone, now);
        if (j.nextRun <= now) {
            throw new IllegalArgumentException("That time has already passed");
        }
        add(j);
        return "Waiting on a reply (#" + j.id + ") until " + show(j.nextRun, j.zone) + ". You will only hear about it if they stay silent.";
    }

    @Tool(name = "list_scheduled", description = "List what the bot has queued: scheduled and repeating messages, reminders, and replies being waited on, with their next time and ID. DMs held for a server's DM quiet hours are listed too, marked as held, and can be cancelled the same way. Pass guildId to see one server's. Cancel one with cancel_scheduled.", resultConverter = RawTextResult.class)
    public String listScheduled(@ToolParam(description = "Only this server", required = false) String guildId) {
        String only = guildId == null || guildId.isBlank() ? null : guildId.trim();
        StringBuilder out = new StringBuilder();
        synchronized (jobs) {
            for (Job j : jobs.values()) {
                if (!j.status.equals("active") || (only != null && !only.equals(j.guildId))) {
                    continue;
                }
                String target = !j.channelId.equals("-") ? "#" + channelName(j.channelId)
                        : j.userIds.contains(",") ? j.userIds.split(",").length + " people" : "user " + j.userIds;
                String what = switch (j.kind) {
                    case "reminder" -> "reminder";
                    case "await" -> "waiting on reply from " + j.userIds;
                    default -> "message to " + target + (j.held ? " (held for DM quiet hours)" : "");
                };
                String text = j.text.replace("\n", " ");
                out.append("- #").append(j.id).append(" | ").append(what).append(" | ")
                   .append(j.repeat.isEmpty() ? "" : "repeats " + j.repeat.toLowerCase() + " at " + j.time + ", next ")
                   .append(show(j.nextRun, j.zone)).append(" | ").append(text.length() > 120 ? text.substring(0, 120) + "..." : text).append("\n");
            }
        }
        return out.length() == 0 ? "Nothing is scheduled." : out.toString().stripTrailing();
    }

    @Tool(name = "cancel_scheduled", description = "Cancel a scheduled message, a repeating message, a reminder or a reply being waited on, by its ID from list_scheduled.", resultConverter = RawTextResult.class)
    public String cancelScheduled(@ToolParam(description = "ID, e.g. 12") String id) {
        String key = id == null ? "" : id.trim().replace("#", "");
        synchronized (jobs) {
            Job j = jobs.get(key);
            if (j == null || !j.status.equals("active")) {
                throw new IllegalArgumentException("Nothing active with ID " + key);
            }
            j.status = "cancelled";
            save();
        }
        return "Cancelled #" + key + ".";
    }

    private String channelName(String channelId) {
        try {
            GuildChannel c = jda.getGuildChannelById(channelId);
            return c == null ? channelId : c.getName();
        } catch (Exception ex) {
            return channelId;
        }
    }

    // ---- running ----

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            List<Job> due = new ArrayList<>();
            synchronized (jobs) {
                for (Job j : jobs.values()) {
                    if (j.status.equals("active") && j.nextRun <= now) {
                        due.add(j);
                    }
                }
            }
            for (Job j : due) {
                run(j, now);
            }
        } catch (Exception ex) {
            System.err.println("Scheduler tick failed: " + ex.getMessage());
        }
    }

    private void run(Job j, long now) {
        boolean late = now - j.nextRun > LATE_LIMIT_MILLIS;
        try {
            switch (j.kind) {
                case "reminder" -> push(j, "reminder", Map.of("late", late));
                case "await" -> {
                    OffsetDateTime since = OffsetDateTime.ofInstant(Instant.ofEpochMilli(j.createdAt), ZoneId.of("UTC"));
                    boolean replied = j.channelId.equals("-")
                            ? dmArchive.hasIncomingSince(j.userIds, since)
                            : postedSince(j.userIds, j.channelId, since);
                    if (!replied) {
                        push(j, "no_reply", Map.of("waitedSince", compact.time(since)));
                    }
                }
                default -> {
                    if (late && j.repeat.isEmpty()) {
                        j.status = "missed";
                        push(j, "scheduled_missed", Map.of("wasDue", show(j.nextRun, j.zone)));
                    } else if (!late) {
                        send(j);
                    }
                }
            }
        } catch (Exception ex) {
            System.err.println("Scheduled job #" + j.id + " failed: " + ex.getMessage());
            push(j, "scheduled_failed", Map.of("error", String.valueOf(ex.getMessage())));
        }
        synchronized (jobs) {
            if (MonthlyRule.isMonthly(j.repeat) && j.status.equals("active")) {
                j.nextRun = MonthlyRule.next(j.repeat, LocalTime.parse(j.time), ZoneId.of(j.zone), now);
            } else if (!j.repeat.isEmpty() && j.status.equals("active")) {
                Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
                for (String d : j.repeat.split(",")) {
                    days.add(DayOfWeek.valueOf(d));
                }
                j.nextRun = nextOccurrence(days, LocalTime.parse(j.time), ZoneId.of(j.zone), now);
            } else if (j.status.equals("active")) {
                j.status = "done";
            }
            save();
        }
    }

    private void send(Job j) {
        String files = j.attachments.isEmpty() ? null : j.attachments;
        if (!j.channelId.equals("-")) {
            messages.sendMessage(j.channelId, j.text, files, null, j.silent ? "true" : null);
            return;
        }
        // A message scheduled on purpose, or one released from a quiet-hours hold, is not held again.
        String guild = j.guildId.equals("-") ? null : j.guildId;
        DmGate.Options options = new DmGate.Options(guild, false, !j.noCount, j.overrideBlock.isEmpty() ? null : j.overrideBlock, null, true);
        String owner = j.owner.isEmpty() ? null : j.owner;
        String text = j.text.isEmpty() ? null : j.text;
        if (j.userIds.contains(",") || j.bulk) {
            users.sendBulkPrivateMessage(j.userIds, guild, null, text, files, null, j.rows.isEmpty() ? null : j.rows, options, owner);
        } else {
            users.sendPrivateMessage(j.userIds, text, files, null, j.silent ? "true" : null, options, owner);
        }
    }

    private boolean postedSince(String userId, String channelId, OffsetDateTime since) {
        for (ChannelArchiveService.Rec r : archive.newestFirst()) {
            if (r.at().isBefore(since)) {
                return false;
            }
            if (r.userId().equals(userId) && (channelId.equals(r.channelId()) || channelId.equals(r.parentId()))) {
                return true;
            }
        }
        return false;
    }

    private void push(Job j, String type, Map<String, Object> extra) {
        if (j.guildId == null || j.guildId.equals("-")) {
            return;
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("jobId", j.id);
        f.put("owner", j.owner == null || j.owner.isEmpty() ? null : j.owner);
        f.put("note", j.text.length() > 800 ? j.text.substring(0, 800) + "..." : j.text);
        f.put("channelId", j.channelId.equals("-") ? null : j.channelId);
        f.put("channelName", j.channelId.equals("-") ? null : channelName(j.channelId));
        f.put("userId", j.userIds.equals("-") || j.userIds.contains(",") ? null : j.userIds);
        f.putAll(extra);
        try {
            inbox.pushEvent(j.guildId, type, f);
        } catch (Exception ex) {
            System.err.println("Could not push " + type + " for job #" + j.id + ": " + ex.getMessage());
        }
    }

    // ---- persistence ----

    private void add(Job j) {
        synchronized (jobs) {
            j.id = String.valueOf(counter++);
            jobs.put(j.id, j);
            save();
        }
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    /** Must be called with the jobs lock held. Finished jobs older than 30 days are dropped. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            long cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000;
            jobs.values().removeIf(j -> !j.status.equals("active") && j.nextRun < cutoff);
            List<String> lines = new ArrayList<>();
            lines.add("counter\t" + counter);
            for (Job j : jobs.values()) {
                lines.add(String.join("\t", j.id, j.kind, j.guildId, j.channelId, j.userIds, b64(j.text), b64(j.attachments),
                        j.silent ? "1" : "0", String.valueOf(j.nextRun), j.repeat, j.time, j.zone, String.valueOf(j.createdAt), j.status,
                        b64(j.owner), j.held ? "1" : "0", j.noCount ? "1" : "0", b64(j.rows), b64(j.overrideBlock), j.bulk ? "1" : "0"));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save the schedule to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length == 2 && f[0].equals("counter")) {
                    counter = Long.parseLong(f[1]);
                    continue;
                }
                if (f.length < 14) {
                    continue;
                }
                Job j = new Job();
                j.id = f[0];
                j.kind = f[1];
                j.guildId = f[2];
                j.channelId = f[3];
                j.userIds = f[4];
                j.text = unb64(f[5]);
                j.attachments = unb64(f[6]);
                j.silent = "1".equals(f[7]);
                j.nextRun = Long.parseLong(f[8]);
                j.repeat = f[9];
                j.time = f[10];
                j.zone = f[11];
                j.createdAt = Long.parseLong(f[12]);
                j.status = f[13];
                j.owner = f.length > 14 ? unb64(f[14]) : "";
                if (f.length > 18) {
                    j.held = "1".equals(f[15]);
                    j.noCount = "1".equals(f[16]);
                    j.rows = unb64(f[17]);
                    j.overrideBlock = unb64(f[18]);
                    j.bulk = f.length > 19 && "1".equals(f[19]);
                }
                jobs.put(j.id, j);
            }
        } catch (Exception ex) {
            System.err.println("Could not load the schedule from " + file + ": " + ex.getMessage());
        }
    }

    @Override
    public void destroy() {
        ticker.shutdownNow();
    }
}
