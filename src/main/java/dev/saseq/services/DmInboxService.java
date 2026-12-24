package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Keeps an inbox of direct messages sent to the bot.
 *
 * Discord does not let a bot list its DM conversations or poll for new DMs, so without this
 * the only way to read a DM was {@code read_private_messages}, which needs the sender's user ID
 * up front. A DM from someone the agent had not already messaged was invisible to it.
 *
 * This service listens for every DM the bot receives, stores it in memory, and exposes it through
 * {@code check_dm_inbox}.
 *
 * Optionally it also forwards messages to an HTTP endpoint the moment they arrive, so an agent can
 * be triggered instead of polling. Each server has its own endpoint: set {@code WEBHOOK_URL_<guildId>}
 * (and {@code WEBHOOK_SECRET_<guildId>}, sent in the header named by {@code WEBHOOK_SECRET_HEADER},
 * default {@code X-Webhook-Secret}). A server message that mentions the bot, or lands in a channel
 * listed in {@code WEBHOOK_CHANNEL_IDS}, goes to that server's endpoint as
 * {@code "type":"channel_message"}. A DM ({@code "type":"dm_received"}) goes to exactly one server's
 * endpoint: the one named for that user in {@code WEBHOOK_DM_OVERRIDES} ({@code userId:guildId,...}),
 * else the first server in {@code WEBHOOK_DM_PRIORITY} (comma-separated guild IDs) the user is a
 * member of. The payload carries {@code routedGuildId}/{@code routedGuildName} and
 * {@code memberGuildIds} (every routed server the sender belongs to) so an agent can hand off a
 * message that belongs to another business. Edits to any forwarded message are sent as
 * {@code "type":"message_edited"} with the new content, unless the text and attachments are
 * unchanged from the last version this process forwarded. A duplicate Discord delivery of a
 * message that is already queued or was accepted by the webhook is not pushed again.
 * A delivery that fails with a network error, a 5xx, a 429 or a 408 is retried once after a short
 * delay and then queued for later; any other 4xx is not retried, but the response body is logged
 * so the rejection can be diagnosed.
 *
 * Bursts are coalesced: the first message from a sender starts a hold of
 * {@code WEBHOOK_COALESCE_SECONDS} (default 45, 0 disables), and anything more they send in that
 * window, including edits to held messages, goes out in the same push with {@code content} joined
 * by newlines and {@code messageIds}/{@code messageCount} listing what it covers. Messages that
 * @mention the bot skip the hold. Held messages are flushed on shutdown.
 *
 * The set of watched channels is editable at runtime ({@link #setWatch}) and saved to disk;
 * {@code WEBHOOK_CHANNEL_IDS} only seeds it. A watched channel has one of three modes. "fast":
 * the per-sender hold above. "batched": the whole channel's exchange is pushed once it has been
 * quiet for {@code WEBHOOK_BATCH_QUIET_SECONDS} (default 120), at most
 * {@code WEBHOOK_BATCH_MAX_SECONDS} (default 300) after its first message. "slow": the same, with
 * {@code WEBHOOK_SLOW_QUIET_SECONDS} (default 600) and {@code WEBHOOK_SLOW_MAX_SECONDS} (default
 * 1800), except that a message that looks addressed to the bot (a question, a request, the
 * bot's name) goes out at once with whatever the channel was holding. @mentions, replies to the
 * bot, urgent keywords, and approve/decline reactions always wake at once and carry the same
 * channel's held messages with them; holds in other channels are left to their own timers.
 * An acknowledgement-only message ("ok", "thanks", an emoji) in a watched channel does not start
 * a wake: it joins a hold that is already open, or else waits and is delivered as
 * {@code heldMessages} on the server's next push ({@code WEBHOOK_ACK_FILTER=off} disables this).
 * Member join and leave events ride along the same way as {@code heldMemberEvents}.
 * {@code get_push_stats} reports pushes per server, channel and type per day, and for message
 * wakes how many led to no reply or reaction from the bot there within ten minutes.
 *
 * Every push carries {@code wakeSeq} and {@code wakeId} (a per-server number that only goes up,
 * across restarts, so a receiver can spot a gap), {@code attention} ({@code urgent},
 * {@code respond} or {@code fyi}, see {@link WakeLabels}) with {@code attentionReason} and
 * {@code addressedToBot}, and {@code contextComplete} (true when {@code recentMessages} reaches
 * back to the bot's own last post there). How much earlier conversation rides along is a
 * per-server option ({@link WakeSettings}), as are quiet hours and digest times. A fourth watch
 * mode, "digest", never wakes by itself: its messages, and ordinary watched-channel messages
 * during a server's quiet hours, are collected and sent as one {@code channel_digest} event at
 * the next digest time or when quiet hours end. A push that still fails after its quick retry
 * goes to a queue on disk and is tried again for up to an hour ({@link WakeOutbox}); it then
 * arrives with {@code isRetry:true} and {@code delayedSeconds}. After a restart, messages posted
 * while the bot was away are handled as if they had just arrived, with {@code deliveredLate:true}.
 * Threads follow their parent channel. A message with an
 * urgent keyword ({@code WEBHOOK_URGENT_KEYWORDS}) is pushed at once from anywhere with
 * {@code urgent:true}. After three failed pushes in a row to one server, {@code WEBHOOK_ALERT_USER_ID}
 * is DMed (at most hourly). {@link #pushEvent} sends non-message events for other services.
 *
 * The inbox holds at most {@link #MAX_INBOX_SIZE} messages (oldest dropped first). Set
 * {@code INBOX_FILE} to a path on persistent storage (e.g. a mounted volume) and the inbox is
 * written there on every change and reloaded on startup, so a restart or redeploy loses nothing.
 * Without it the inbox is memory-only and empty after each restart.
 */
@Service
public class DmInboxService extends ListenerAdapter implements DisposableBean {

    /** About two weeks of DMs at a few hundred per day. */
    private static final int MAX_INBOX_SIZE = 3000;
    private static final Duration WEBHOOK_RETRY_DELAY = Duration.ofSeconds(5);

    private final JDA jda;
    private final CompactFormatter compact;
    private final PersonNotesService personNotes;
    /** How many saved notes about the sender ride along in a push. */
    private static final int NOTES_IN_PUSH = 8;
    private final Deque<InboxEntry> inbox = new ArrayDeque<>();
    /** How many earlier messages of the conversation ride along in each webhook push. */
    private static final int CONTEXT_MESSAGES = 6;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** One server's agent endpoint. guildName is the name at startup; use {@link #liveName} when reporting it. */
    private record Route(String guildId, String guildName, String url, String secret) {}

    /** Watch modes: fast = per-sender hold of a few seconds; batched = whole-channel quiet-period batching. */
    public static final String MODE_FAST = "fast";
    public static final String MODE_BATCHED = "batched";
    /** Like batched but with a long hold, and an early wake when a message looks addressed to the bot. */
    public static final String MODE_SLOW = "slow";
    /** No wakes of its own: the channel's messages go out in the server's digest at set times. */
    public static final String MODE_DIGEST = "digest";

    private final String webhookSecretHeader;
    /** guild ID -> that server's webhook. Servers without a configured URL are not pushed anywhere. */
    private final Map<String, Route> routes;
    /** Guild IDs in the order used to pick one agent for a DM from someone in several servers. */
    private final List<String> dmPriority;
    /** user ID -> guild ID: force that person's DMs to a particular server's agent. */
    private final Map<String, String> dmOverrides;
    /** channel ID -> watch mode. Every human message in a watched channel is pushed, no mention needed. */
    private final Map<String, String> watched = new java.util.concurrent.ConcurrentHashMap<>();
    private final Path watchFile;
    private final Path inboxFile;
    private final WebhookWakeFilter wakeFilter;
    private final HeldMemberEvents heldMemberEvents = new HeldMemberEvents();
    /** People who are DMed at once about a message with a safety keyword. */
    private final List<String> urgentNotifyIds;
    private final Map<String, Long> lastEscalation = new java.util.concurrent.ConcurrentHashMap<>();
    private final long slowQuietMillis;
    private final long slowMaxMillis;
    private final boolean ackFilter;
    /** channel ID -> when the bot last posted there, so a short reply right after it is never treated as chatter. */
    private final Map<String, Long> lastBotPost = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long BOT_RECENT_MILLIS = 30L * 60 * 1000;
    /** guild ID -> acknowledgement-only messages waiting for that server's next push, as JSON objects. */
    private final Map<String, List<String>> heldChatter = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_HELD_CHATTER = 30;
    /** "day\tguildId\tchannel\ttype" -> count. Types are webhook event types, plus held_* and skipped_* for wakes avoided. */
    private final Map<String, Integer> pushStats = new java.util.concurrent.ConcurrentHashMap<>();
    private final Path statsFile;
    private static final int STATS_DAYS_KEPT = 35;
    private static final java.util.regex.Pattern DIRECTED = java.util.regex.Pattern.compile(
            "\\?|\\b(iris|can you|could you|can someone|could someone|can anyone|please|pls)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final List<String> ACK_PHRASES = List.of(
            "thank you so much", "thanks a lot", "much appreciated", "appreciate it", "thank you", "no problem",
            "no worries", "sounds good", "copy that", "roger that", "rajah dat", "got it", "will do", "10 4",
            "ok", "okay", "okey", "k", "kk", "thanks", "thankyou", "ty", "tysm", "thx", "gotcha", "copy", "copied",
            "roger", "rajah", "np", "cool", "perfect", "great", "nice", "bet", "appreciated", "noted", "understood",
            "awesome", "shoots", "mahalo");
    private static final Set<String> ACK_FILLERS = Set.of("for", "your", "the", "help", "so", "much", "very", "all",
            "everyone", "team", "guys", "man", "bro", "sis", "cuz", "ah", "a", "lot", "again", "you", "that", "it");
    private final long coalesceMillis;
    /** Batched channels: push once the channel has been quiet this long... */
    private final long batchQuietMillis;
    /** ...but never hold the first message longer than this. */
    private final long batchMaxMillis;
    /** Words that push a message at once from any channel or DM. Null when disabled. */
    private final java.util.regex.Pattern urgentPattern;
    /** Who to DM when a server's webhook keeps failing. Empty disables the alert. */
    private final String alertUserId;
    private final Map<String, Integer> consecutiveFailures = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> lastAlertAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int FAILURES_BEFORE_ALERT = 3;
    private static final long ALERT_INTERVAL_MILLIS = 60L * 60 * 1000;
    private static final String DEFAULT_URGENT_KEYWORDS = "accident,collision,wreck,hit and run,injured,injury,bleeding,hospital,ambulance,911,police,emergency,robbed,robbery,assault,assaulted,threatened,gun,weapon";
    private final Map<String, Batch> pending = new HashMap<>();
    /** Pushes that could not be delivered, retried for up to an hour. */
    private final WakeOutbox outbox;
    /** Per-server options: timezone, quiet hours, digest times, how much context a wake carries. */
    private final WakeSettings settings;
    private final WakeOutcomes outcomes = new WakeOutcomes();
    private final WakeDigest digest;
    /** guild ID -> number of the last wake sent to that server's agent; survives restarts. */
    private final Map<String, Long> wakeSeq = new java.util.concurrent.ConcurrentHashMap<>();
    private final Path seqFile;
    private final Path heartbeatFile;
    /** When the previous run of the bot was last known alive (epoch millis), or 0 on a first run. */
    private final long previousAliveAt;
    /** user ID -> their DM channel ID, so a reply or reaction by the bot there can be matched to a DM wake. */
    private final Map<String, String> dmChannelIds = new java.util.concurrent.ConcurrentHashMap<>();
    /** Where that map is kept between restarts, one "userId, channelId" pair per line; a later line wins. */
    private final Path dmChannelFile;
    /** Messages that arrived while the bot was restarting and are being delivered after the fact. */
    private final Set<String> lateIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** (guildId, how many) -> latest journal notes; set by the reading tools. */
    private volatile java.util.function.BiFunction<String, Integer, List<String>> journalProvider;
    /** userId -> roster fields; set by the roster. */
    private volatile java.util.function.Function<String, Map<String, String>> rosterProvider;
    /** Who wrote last in each DM conversation and how often the bot has reached out; shared by every agent. */
    private final ContactLedger contacts;
    /** userId -> true while an await_reply is waiting on them; set by the scheduler. */
    private volatile java.util.function.Predicate<String> openWaitCheck;
    /** userId -> {campaignId, when sent, preview} of the latest recent bulk DM they received; set by campaigns. */
    private volatile java.util.function.Function<String, String[]> campaignProvider;
    /** message ID -> the message it replies to, as a ready JSON object for the wake. Small and bounded. */
    private final Map<String, String> replyRefs = java.util.Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 500;
        }
    });
    private static final int MIN_CONTEXT_MESSAGES = 6;
    private static final int CONTEXT_TEXT_LIMIT = 500;
    private static final int JOURNAL_IN_PUSH = 3;
    private static final long REPLAY_MAX_AGE_MILLIS = 2L * 60 * 60 * 1000;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "webhook-coalesce");
        t.setDaemon(true);
        return t;
    });

    public DmInboxService(JDA jda,
                          CompactFormatter compact,
                          PersonNotesService personNotes,
                          Environment env,
                          @Value("${WEBHOOK_SECRET_HEADER:X-Webhook-Secret}") String webhookSecretHeader,
                          @Value("${WEBHOOK_CHANNEL_IDS:}") String webhookChannelIds,
                          @Value("${WEBHOOK_DM_PRIORITY:}") String dmPriority,
                          @Value("${WEBHOOK_DM_OVERRIDES:}") String dmOverrides,
                          @Value("${WEBHOOK_COALESCE_SECONDS:45}") String coalesceSeconds,
                          @Value("${WEBHOOK_BATCH_QUIET_SECONDS:120}") String batchQuietSeconds,
                          @Value("${WEBHOOK_BATCH_MAX_SECONDS:300}") String batchMaxSeconds,
                          @Value("${WEBHOOK_SLOW_QUIET_SECONDS:600}") String slowQuietSeconds,
                          @Value("${WEBHOOK_SLOW_MAX_SECONDS:1800}") String slowMaxSeconds,
                          @Value("${WEBHOOK_ACK_FILTER:on}") String ackFilterSetting,
                          @Value("${URGENT_NOTIFY_USER_IDS:}") String urgentNotifySetting,
                          @Value("${WEBHOOK_URGENT_KEYWORDS:}") String urgentKeywords,
                          @Value("${WEBHOOK_ALERT_USER_ID:}") String alertUserId,
                          @Value("${WATCH_FILE:}") String watchFilePath,
                          @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.personNotes = personNotes;
        this.inboxFile = (inboxFilePath == null || inboxFilePath.isBlank()) ? null : Path.of(inboxFilePath.trim());
        this.wakeFilter = new WebhookWakeFilter(this.inboxFile == null
                ? null : this.inboxFile.resolveSibling("delivered-message-ids.txt"));
        loadInbox();
        this.batchQuietMillis = seconds(batchQuietSeconds, 120, "WEBHOOK_BATCH_QUIET_SECONDS");
        this.batchMaxMillis = Math.max(this.batchQuietMillis, seconds(batchMaxSeconds, 300, "WEBHOOK_BATCH_MAX_SECONDS"));
        this.slowQuietMillis = seconds(slowQuietSeconds, 600, "WEBHOOK_SLOW_QUIET_SECONDS");
        this.slowMaxMillis = Math.max(this.slowQuietMillis, seconds(slowMaxSeconds, 1800, "WEBHOOK_SLOW_MAX_SECONDS"));
        this.ackFilter = ackFilterSetting == null || !ackFilterSetting.trim().equalsIgnoreCase("off");
        String notify = urgentNotifySetting == null ? "" : urgentNotifySetting.trim();
        this.urgentNotifyIds = notify.equalsIgnoreCase("off") ? List.of()
                : !notify.isEmpty() ? splitIds(notify)
                : (alertUserId == null || alertUserId.isBlank()) ? List.of() : List.of(alertUserId.trim());
        this.statsFile = this.inboxFile == null ? null : this.inboxFile.resolveSibling("push-stats.txt");
        loadStats();
        scheduler.scheduleAtFixedRate(this::saveStats, 5, 5, TimeUnit.MINUTES);
        this.outbox = new WakeOutbox(this.inboxFile == null ? null : this.inboxFile.resolveSibling("wake-queue.txt"));
        this.settings = new WakeSettings(this.inboxFile == null ? null : this.inboxFile.resolveSibling("wake-options.txt"), compact.zone());
        this.digest = new WakeDigest(this.inboxFile == null ? null : this.inboxFile.resolveSibling("wake-digest.txt"));
        this.contacts = new ContactLedger(this.inboxFile == null ? null : this.inboxFile.resolveSibling("dm-contacts.txt"));
        this.dmChannelFile = this.inboxFile == null ? null : this.inboxFile.resolveSibling("dm-channels.txt");
        loadDmChannels();
        this.seqFile = this.inboxFile == null ? null : this.inboxFile.resolveSibling("wake-seq.txt");
        loadSeq();
        this.heartbeatFile = this.inboxFile == null ? null : this.inboxFile.resolveSibling("heartbeat.txt");
        this.previousAliveAt = readHeartbeat();
        scheduler.scheduleWithFixedDelay(() -> quietly("heartbeat", this::writeHeartbeat), 5, 20, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> quietly("wake queue", this::drainOutbox), 20, 15, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> quietly("wake outcomes", this::settleOutcomes), 60, 60, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> quietly("digest", this::releaseDueDigests), 30, 30, TimeUnit.SECONDS);
        this.alertUserId = alertUserId == null ? "" : alertUserId.trim();
        this.urgentPattern = compileKeywords(urgentKeywords);
        // The watch list lives next to the inbox on the volume unless WATCH_FILE says otherwise.
        if (watchFilePath != null && !watchFilePath.isBlank()) {
            this.watchFile = Path.of(watchFilePath.trim());
        } else {
            this.watchFile = this.inboxFile == null ? null : this.inboxFile.resolveSibling("watched-channels.txt");
        }
        long coalesce;
        try {
            coalesce = Math.round(Double.parseDouble(coalesceSeconds.trim()) * 1000);
        } catch (Exception ex) {
            System.err.println("WEBHOOK_COALESCE_SECONDS '" + coalesceSeconds + "' is not a number; using 45");
            coalesce = 45_000;
        }
        this.coalesceMillis = Math.max(0, coalesce);
        this.webhookSecretHeader = (webhookSecretHeader == null || webhookSecretHeader.isBlank())
                ? "X-Webhook-Secret" : webhookSecretHeader.trim();
        // Saved watch list wins; WEBHOOK_CHANNEL_IDS only seeds it the first time.
        if (!loadWatched()) {
            for (String id : splitIds(webhookChannelIds)) {
                watched.put(id, MODE_FAST);
            }
            saveWatched();
        }

        // One webhook per server: WEBHOOK_URL_<guildId> and WEBHOOK_SECRET_<guildId>.
        Map<String, Route> found = new LinkedHashMap<>();
        for (Guild guild : jda.getGuilds()) {
            String url = env.getProperty("WEBHOOK_URL_" + guild.getId(), "").trim();
            if (url.isEmpty()) {
                continue;
            }
            String secret = env.getProperty("WEBHOOK_SECRET_" + guild.getId(), "").trim();
            found.put(guild.getId(), new Route(guild.getId(), guild.getName(), url, secret));
        }
        this.routes = Map.copyOf(found);

        List<String> priority = new ArrayList<>(splitIds(dmPriority));
        priority.removeIf(id -> !routes.containsKey(id));
        for (String id : found.keySet()) { // any routed server not listed goes last, in server order
            if (!priority.contains(id)) {
                priority.add(id);
            }
        }
        this.dmPriority = List.copyOf(priority);

        Map<String, String> overrides = new HashMap<>();
        for (String pair : splitIds(dmOverrides)) {
            String[] parts = pair.split(":");
            if (parts.length == 2 && routes.containsKey(parts[1].trim())) {
                overrides.put(parts[0].trim(), parts[1].trim());
            } else {
                System.err.println("WEBHOOK_DM_OVERRIDES: ignoring '" + pair + "' (expected userId:guildId of a routed server)");
            }
        }
        this.dmOverrides = Map.copyOf(overrides);

        if (routes.isEmpty()) {
            System.out.println("Message webhook disabled: no WEBHOOK_URL_<guildId> is set");
        } else {
            System.out.println("Message webhook enabled for " + routes.size() + " server(s): "
                    + routes.values().stream().map(Route::guildName).collect(Collectors.joining(", "))
                    + "; forwarding DMs, mentions of the bot, and " + watched.size() + " watched channel(s) ("
                    + watched.values().stream().filter(MODE_BATCHED::equals).count() + " batched: quiet "
                    + (batchQuietMillis / 1000) + "s, max " + (batchMaxMillis / 1000) + "s; "
                    + watched.values().stream().filter(MODE_SLOW::equals).count() + " slow: quiet "
                    + (slowQuietMillis / 1000) + "s, max " + (slowMaxMillis / 1000) + "s; "
                    + watched.values().stream().filter(MODE_DIGEST::equals).count() + " digest)"
                    + "; " + outbox.size() + " wake(s) waiting in the retry queue"
                    + (ackFilter ? "; acknowledgement-only messages ride along" : "; acknowledgement filter off")
                    + (urgentPattern == null ? "; urgent keywords off" : "; urgent keywords on")
                    + "; DM priority " + this.dmPriority.stream().map(id -> routes.get(id).guildName()).collect(Collectors.joining(" > "))
                    + (this.dmOverrides.isEmpty() ? "" : "; " + this.dmOverrides.size() + " DM override(s)")
                    + (coalesceMillis > 0 ? "; coalescing bursts over " + (coalesceMillis / 1000.0) + "s" : "; no coalescing")
                    + "; DM holds wait while the person is typing (per-server cap, default " + DmHold.DEFAULT_CAP_SECONDS + "s)");
            for (Guild guild : jda.getGuilds()) {
                if (!routes.containsKey(guild.getId())) {
                    System.out.println("Message webhook: no WEBHOOK_URL_" + guild.getId() + " for server '" + guild.getName() + "', its messages are not pushed");
                }
            }
        }
        jda.addEventListener(this);
    }

    private static long seconds(String raw, long fallback, String name) {
        try {
            return Math.max(0, Math.round(Double.parseDouble(raw.trim()) * 1000));
        } catch (Exception ex) {
            System.err.println(name + " '" + raw + "' is not a number; using " + fallback);
            return fallback * 1000;
        }
    }

    /** Whole-word, case-insensitive match on any keyword. "off" disables; blank uses the defaults. */
    private static java.util.regex.Pattern compileKeywords(String raw) {
        if (raw != null && raw.trim().equalsIgnoreCase("off")) {
            return null;
        }
        List<String> words = splitIds(raw == null || raw.isBlank() ? DEFAULT_URGENT_KEYWORDS : raw);
        if (words.isEmpty()) {
            return null;
        }
        String alternation = words.stream().map(java.util.regex.Pattern::quote).collect(Collectors.joining("|"));
        return java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}])(" + alternation + ")(?![\\p{L}\\p{N}])",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);
    }

    /** The urgent keyword found in this text, or null. */
    /** The urgent keyword found in this text, or null; for other services that report on safety hits. */
    public String urgentKeywordOf(String text) {
        return urgentKeyword(text);
    }

    /** How many times a counted event of this type happened in a server over the last days (today included). */
    public int statCount(String guildId, String type, int days) {
        String from = java.time.LocalDate.now(compact.zone()).minusDays(Math.max(1, days) - 1L).toString();
        int total = 0;
        for (Map.Entry<String, Integer> e : pushStats.entrySet()) {
            String[] f = e.getKey().split("\t");
            if (f.length == 4 && f[0].compareTo(from) >= 0 && f[1].equals(guildId) && f[3].equals(type)) {
                total += e.getValue();
            }
        }
        return total;
    }

    /**
     * Tells people directly about a message with a safety keyword, in addition to waking the
     * agent, so a human hears about it even if the agent is slow or down. Recipients are
     * {@code URGENT_NOTIFY_USER_IDS} (default: the alert user); "off" disables it. One notice per
     * channel or DM every ten minutes at most, and never to the person who wrote the message.
     */
    private void escalate(String key, String where, Message message, InboxEntry entry, String keyword, String guildId) {
        try {
            count(guildId, message.isFromGuild() ? message.getChannel().getName() : "DM", "urgent");
            if (urgentNotifyIds.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            Long last = lastEscalation.get(key);
            if (last != null && now - last < 10L * 60 * 1000) {
                return;
            }
            lastEscalation.put(key, now);
            String text = entry.content().length() > 300 ? entry.content().substring(0, 300) + "..." : entry.content();
            String notice = "\u26A0\uFE0F Possible safety issue (matched \"" + keyword + "\") in **" + where + "** from **"
                    + entry.displayName() + "**:\n> " + text.replace("\n", "\n> ") + "\n" + message.getJumpUrl()
                    + "\nThe agent was woken as well. This notice comes straight from the bot.";
            for (String id : urgentNotifyIds) {
                if (id.equals(entry.userId())) {
                    continue;
                }
                jda.retrieveUserById(id)
                        .flatMap(User::openPrivateChannel)
                        .flatMap(channel -> channel.sendMessage(notice))
                        .queue(null, err -> System.err.println("Urgent notice to " + id + " could not be sent: " + err.getMessage()));
            }
        } catch (Exception ex) {
            System.err.println("Urgent notice failed: " + ex.getMessage());
        }
    }

    private String urgentKeyword(String text) {
        if (urgentPattern == null || text == null || text.isBlank()) {
            return null;
        }
        java.util.regex.Matcher m = urgentPattern.matcher(text);
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    public String liveName(String guildId) {
        Guild guild = jda.getGuildById(guildId);
        if (guild != null) {
            return guild.getName();
        }
        Route route = routes.get(guildId);
        return route == null ? guildId : route.guildName();
    }

    // ---- watch list (which channels push every message), editable at runtime ----

    /** The watch mode of a channel ("fast" or "batched"), or null when it is not watched. */
    public String watchMode(String channelId) {
        return channelId == null ? null : watched.get(channelId);
    }

    /** Sets or clears the watch mode for channels and saves the list. mode null removes them. */
    public void setWatch(java.util.Collection<String> channelIds, String mode) {
        for (String id : channelIds) {
            if (mode == null) {
                watched.remove(id);
            } else {
                watched.put(id, mode);
            }
        }
        saveWatched();
    }

    public Map<String, String> watchedSnapshot() {
        return new HashMap<>(watched);
    }

    /** True when this server has an agent webhook, i.e. pushes from it go somewhere. */
    public boolean isRouted(String guildId) {
        return routes.containsKey(guildId);
    }

    private boolean loadWatched() {
        if (watchFile == null || !Files.exists(watchFile)) {
            return false;
        }
        try {
            for (String line : Files.readAllLines(watchFile, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.trim().split("\\s+");
                String saved = f.length > 1 ? f[1] : MODE_FAST;
                watched.put(f[0], MODE_BATCHED.equals(saved) ? MODE_BATCHED : MODE_SLOW.equals(saved) ? MODE_SLOW
                        : MODE_DIGEST.equals(saved) ? MODE_DIGEST : MODE_FAST);
            }
            return true;
        } catch (Exception ex) {
            System.err.println("Could not load watched channels from " + watchFile + ": " + ex.getMessage());
            return false;
        }
    }

    private synchronized void saveWatched() {
        if (watchFile == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            lines.add("# discord-mcp watched channels v1: channelId mode");
            watched.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(e -> lines.add(e.getKey() + " " + e.getValue()));
            Path parent = watchFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = watchFile.resolveSibling(watchFile.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, watchFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save watched channels to " + watchFile + ": " + ex.getMessage());
        }
    }

    private static List<String> splitIds(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** Every routed server this user is a member of, in DM priority order. */
    private List<String> memberGuildIds(User user) {
        List<String> ids = new ArrayList<>();
        for (String guildId : dmPriority) {
            Guild guild = jda.getGuildById(guildId);
            if (guild != null && guild.getMember(user) != null) {
                ids.add(guildId);
            }
        }
        return ids;
    }

    /** The server whose agent owns this user's DMs: an explicit override, else the first routed server they belong to. */
    private String dmRouteFor(User user, List<String> memberGuildIds) {
        String override = dmOverrides.get(user.getId());
        if (override != null) {
            return override;
        }
        return memberGuildIds.isEmpty() ? null : memberGuildIds.get(0);
    }

    private record InboxEntry(String messageId,
                              String userId,
                              String username,
                              String displayName,
                              OffsetDateTime receivedAt,
                              String content,
                              List<String> attachmentUrls,
                              boolean unread) {
        InboxEntry markRead() {
            return new InboxEntry(messageId, userId, username, displayName, receivedAt, content, attachmentUrls, false);
        }
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        handleIncoming(event.getMessage(), false);
    }

    /** The bot reacting somewhere counts as it acting there, for the no-action figures. */
    @Override
    public void onMessageReactionAdd(net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent event) {
        if (event.getUserIdLong() == jda.getSelfUser().getIdLong()) {
            outcomes.noteBotAction(event.getChannel().getId(), System.currentTimeMillis());
        }
    }

    /**
     * Handles a message that arrived while the bot was restarting, found afterwards in the channel
     * or DM history, exactly as if it had just come in: it joins the inbox, the holds and the
     * wakes the usual way, marked as delivered late. Messages already handled before the restart,
     * and ones too old to matter in real time, are left alone.
     */
    public void replayMissed(Message message) {
        try {
            long created = message.getTimeCreated().toInstant().toEpochMilli();
            long now = System.currentTimeMillis();
            if (previousAliveAt <= 0 || created < previousAliveAt - 30_000 || now - created > REPLAY_MAX_AGE_MILLIS) {
                return;
            }
            if (wakeFilter.isHandled(message.getId()) || outbox.carries(message.getId())) {
                return;
            }
            lateIds.add(message.getId());
            handleIncoming(message, true);
        } catch (Exception ex) {
            System.err.println("Could not replay missed message " + message.getId() + ": " + ex.getMessage());
        }
    }

    /** When the previous run of the bot was last known alive (epoch millis); 0 when unknown. */
    public long previousAliveAt() {
        return previousAliveAt;
    }

    private void handleIncoming(Message message, boolean late) {
        User author = message.getAuthor();
        if (author.isBot() || author.getIdLong() == jda.getSelfUser().getIdLong()) {
            if (author.getIdLong() == jda.getSelfUser().getIdLong() && !late) {
                if (message.isFromGuild()) {
                    lastBotPost.put(message.getChannel().getId(), System.currentTimeMillis());
                } else if (message.getChannelType() == ChannelType.PRIVATE) {
                    noteOwnDm(message);
                }
                outcomes.noteBotAction(message.getChannel().getId(), System.currentTimeMillis());
            }
            return;
        }
        InboxEntry entry = toEntry(message);
        rememberReply(message);

        if (message.getChannelType() == ChannelType.PRIVATE) {
            rememberDmChannel(author.getId(), message.getChannel().getId());
            synchronized (inbox) {
                boolean alreadyInInbox = false;
                for (InboxEntry e : inbox) {
                    if (e.messageId().equals(entry.messageId())) {
                        alreadyInInbox = true;
                        break;
                    }
                }
                if (!alreadyInInbox) {
                    inbox.addLast(entry);
                    while (inbox.size() > MAX_INBOX_SIZE) {
                        inbox.removeFirst();
                    }
                    saveInbox();
                }
            }
            if (!wakeFilter.claimOriginal(entry.messageId())) {
                return; // duplicate delivery of a DM already queued or handled
            }
            wakeFilter.remember(entry.messageId(), entry.content(), entry.attachmentUrls());
            String dmKeyword = urgentKeyword(entry.content());
            if (dmKeyword != null) {
                escalate("u:" + author.getId(), "a DM to the bot", message, entry, dmKeyword, dmRouteGuildId(author));
            }
            boolean held = dmKeyword == null && holdDmThanks(author, entry);
            contacts.noteIncoming(author.getId(), entry.receivedAt().toInstant().toEpochMilli());
            if (!held) {
                queueDm("dm_received", author, entry, dmKeyword);
            }
            return;
        }

        if (!message.isFromGuild()) {
            return;
        }
        String mode = watchModeOf(message);
        boolean mention = mentionsBot(message);
        boolean replyToBot = repliesToBot(message);
        String keyword = urgentKeyword(entry.content());
        boolean urgent = keyword != null;
        if (urgent) {
            escalate("c:" + message.getChannel().getId(), message.getGuild().getName() + " #" + message.getChannel().getName(),
                    message, entry, keyword, message.getGuild().getId());
        }
        if (!WakePolicy.shouldForwardChannelMessage(mode != null, mention, replyToBot, urgent)) {
            return;
        }
        if (!wakeFilter.claimOriginal(entry.messageId())) {
            return; // duplicate delivery of a channel message already queued or handled
        }
        wakeFilter.remember(entry.messageId(), entry.content(), entry.attachmentUrls());
        // Mentions, replies to the bot, and urgent keywords go out at once. In a slow or digest channel
        // so does anything that looks addressed to the bot. Otherwise the channel's saved mode decides the hold.
        boolean slow = MODE_SLOW.equals(mode);
        boolean digestMode = MODE_DIGEST.equals(mode);
        boolean looksAddressed = DIRECTED.matcher(entry.content()).find();
        boolean direct = WakePolicy.immediateChannelWake(mention, replyToBot, urgent);
        Place place = placeOf(message);
        String guildId = message.getGuild().getId();
        boolean quiet = settings.inQuietHours(guildId, System.currentTimeMillis());
        if (!isRouted(guildId)) {
            return;
        }
        String reason = WakeLabels.channelReason(urgent, mention, replyToBot, looksAddressed, MODE_FAST.equals(mode));
        if (WakePolicy.holdForDigest(digestMode, quiet, direct, looksAddressed)) {
            // Digest channel, or the server's quiet hours: no wake now, it goes out with the next digest,
            // marked if it would have been a "respond" wake so it is handled then and not just read.
            digest.add(guildId, digestLine(place, entry, false, "respond".equals(WakeLabels.attention(reason, isAckOnly(entry)))),
                    settings.nextRelease(guildId, System.currentTimeMillis()));
            count(guildId, place.channelName(), quiet ? "held_quiet_hours" : "held_digest");
            return;
        }
        boolean immediate = direct || ((slow || digestMode) && looksAddressed);
        if (!immediate && ackFilter && isAckOnly(entry) && !botPostedRecently(place.channelId())
                && !holdOpenFor(entry.userId(), place.channelId())) {
            // "ok", "thanks", an emoji: nothing to act on by itself. It is not dropped: it goes out
            // with this server's next push. (With a hold already open it would simply have joined it.)
            holdChatter(guildId, place, entry);
            wakeFilter.markHandled(List.of(entry.messageId()));
            count(guildId, place.channelName(), "held_ack");
            return;
        }
        boolean perChannel = !immediate && (MODE_BATCHED.equals(mode) || slow);
        queueForWebhook("channel_message", entry, guildId, memberGuildIds(author),
                place, immediate, perChannel, slow, keyword, reason);
    }

    private WakeDigest.Line digestLine(Place place, InboxEntry e, boolean edited, boolean respond) {
        Guild guild = null;
        try {
            var channel = jda.getGuildChannelById(place.channelId());
            guild = channel == null ? null : channel.getGuild();
        } catch (Exception ex) {
            guild = null;
        }
        return new WakeDigest.Line(place.channelId(), place.channelName(), e.messageId(), e.userId(), nameIn(guild, e),
                e.receivedAt().toInstant().toEpochMilli(), e.content(), e.attachmentUrls().size(), edited, respond);
    }

    private boolean botPostedRecently(String channelId) {
        Long at = lastBotPost.get(channelId);
        return at != null && System.currentTimeMillis() - at < BOT_RECENT_MILLIS;
    }

    /** True when this sender or this channel already has messages waiting, so one more adds no wake. */
    private boolean holdOpenFor(String userId, String channelId) {
        synchronized (pending) {
            return pending.containsKey(channelKey(channelId))
                    || pending.containsKey(senderKey("channel_message", userId, channelId));
        }
    }

    /**
     * True for a message that only acknowledges: no attachment, and either no words at all (an
     * emoji, a sticker) or at most six words made up of acknowledgement phrases and filler. "yes",
     * "no" and "done" are deliberately not acknowledgements: they can be answers.
     */
    static boolean isAckOnly(String content, boolean hasAttachments) {
        if (hasAttachments) {
            return false;
        }
        String text = content == null ? "" : content.toLowerCase()
                .replaceAll("<a?:\\w+:\\d+>", " ")       // custom emoji
                .replaceAll("[^\\p{L}\\p{N}\\s]", " ")  // punctuation and emoji
                .trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return true;
        }
        String[] words = text.split(" ");
        if (words.length > 6) {
            return false;
        }
        boolean sawAck = false;
        int i = 0;
        while (i < words.length) {
            int matched = 0;
            for (String phrase : ACK_PHRASES) { // longest phrases are listed first
                String[] parts = phrase.split(" ");
                if (i + parts.length > words.length) {
                    continue;
                }
                boolean same = true;
                for (int j = 0; j < parts.length; j++) {
                    if (!parts[j].equals(words[i + j])) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    matched = parts.length;
                    break;
                }
            }
            if (matched > 0) {
                sawAck = true;
                i += matched;
            } else if (ACK_FILLERS.contains(words[i])) {
                i++;
            } else {
                return false;
            }
        }
        return sawAck;
    }

    private static boolean isAckOnly(InboxEntry e) {
        return isAckOnly(e.content(), !e.attachmentUrls().isEmpty());
    }

    private void holdChatter(String guildId, Place place, InboxEntry e) {
        Guild guild = jda.getGuildById(guildId);
        String json = "{"
                + "\"channelId\":\"" + escape(place.channelId()) + "\","
                + "\"channelName\":" + jsonOrNull(place.channelName()) + ","
                + "\"messageId\":\"" + escape(e.messageId()) + "\","
                + "\"userId\":\"" + escape(e.userId()) + "\","
                + "\"from\":\"" + escape(nameIn(guild, e)) + "\","
                + "\"at\":\"" + escape(compact.time(e.receivedAt())) + "\","
                + "\"text\":\"" + escape(e.content()) + "\""
                + "}";
        addHeld(guildId, json);
    }

    private void addHeld(String guildId, String json) {
        heldChatter.compute(guildId, (id, existing) -> {
            List<String> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
            next.add(json);
            while (next.size() > MAX_HELD_CHATTER) {
                next.remove(0);
            }
            return next;
        });
    }

    /**
     * A closing "thanks" or "ok" in a DM that cannot be an answer to anything: the bot's last
     * message to this person was a plain reply, it has not asked them anything or reached out to
     * them in the last twelve hours, and nobody is waiting on a reply from them. It is not
     * dropped: it rides along as a held message on the server's next wake. Returns true when held.
     */
    private boolean holdDmThanks(User author, InboxEntry entry) {
        try {
            if (!ackFilter || !isAckOnly(entry)) {
                return false;
            }
            String route = dmRouteGuildId(author);
            if (route == null || !routes.containsKey(route) || !settings.of(route).holdDmThanks) {
                return false;
            }
            if (!contacts.thanksMayHold(author.getId(), System.currentTimeMillis())) {
                return false;
            }
            java.util.function.Predicate<String> waiting = openWaitCheck;
            if (waiting != null && waiting.test(author.getId())) {
                return false;
            }
            synchronized (pending) {
                if (pending.containsKey(senderKey("dm_received", author.getId(), null))) {
                    return false; // their other messages are already waiting to go out: this one just joins them
                }
            }
            Guild guild = jda.getGuildById(route);
            addHeld(route, "{"
                    + "\"channelId\":null,"
                    + "\"channelName\":null,"
                    + "\"dm\":true,"
                    + "\"messageId\":\"" + escape(entry.messageId()) + "\","
                    + "\"userId\":\"" + escape(entry.userId()) + "\","
                    + "\"from\":\"" + escape(nameIn(guild, entry)) + "\","
                    + "\"at\":\"" + escape(compact.time(entry.receivedAt())) + "\","
                    + "\"text\":\"" + escape(entry.content()) + "\""
                    + "}");
            wakeFilter.markHandled(List.of(entry.messageId()));
            markRead(List.of(entry.messageId()));
            count(route, "DM", "held_ack");
            return true;
        } catch (Exception ex) {
            return false; // when in doubt, wake
        }
    }

    private static final java.util.regex.Pattern ASKS = java.util.regex.Pattern.compile(
            "\\?|\\b(confirm|let me know|reply|respond|tell me|send me|which|choose|pick|yes or no)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** True when a message from the bot asks for an answer, so a short "ok" after it must not be held. */
    static boolean asksSomething(String text) {
        return text != null && ASKS.matcher(text).find();
    }

    /** Keeps the conversation state up to date when the bot itself sends a DM, whichever tool sent it. */
    private void noteOwnDm(Message message) {
        try {
            boolean asks = asksSomething(message.getContentRaw()) || !message.getComponents().isEmpty();
            long at = message.getTimeCreated().toInstant().toEpochMilli();
            var channel = message.getChannel().asPrivateChannel();
            String channelId = channel.getId();
            User to = channel.getUser();
            if (to != null) {
                rememberDmChannel(to.getId(), channelId);
                contacts.noteOutgoing(to.getId(), at, contacts.isReply(to.getId(), at), asks);
            } else {
                channel.retrieveUser().queue(
                        u -> {
                            rememberDmChannel(u.getId(), channelId);
                            contacts.noteOutgoing(u.getId(), at, contacts.isReply(u.getId(), at), asks);
                        },
                        err -> { });
            }
        } catch (Exception ex) {
            // conversation state is a convenience; never let it disturb message handling
        }
    }

    /** Remembers which message this one replies to, so the wake can show it. */
    private void rememberReply(Message message) {
        try {
            Message ref = message.getReferencedMessage();
            if (ref == null) {
                return;
            }
            String from;
            try {
                from = compact.bestName(ref.getAuthor(), message.isFromGuild() ? message.getGuild() : null);
            } catch (Exception ex) {
                from = ref.getAuthor().getName();
            }
            String text = ref.getContentDisplay();
            if (text.length() > 300) {
                text = text.substring(0, 300) + "...";
            }
            replyRefs.put(message.getId(), "{"
                    + "\"messageId\":\"" + escape(ref.getId()) + "\","
                    + "\"from\":\"" + escape(from) + "\","
                    + "\"fromBot\":" + (ref.getAuthor().getIdLong() == jda.getSelfUser().getIdLong()) + ","
                    + "\"at\":\"" + escape(compact.time(ref.getTimeCreated())) + "\","
                    + "\"text\":\"" + escape(text) + "\""
                    + "}");
        } catch (Exception ex) {
            // a wake without the quoted message is fine
        }
    }

    public ContactLedger contacts() {
        return contacts;
    }

    /**
     * Notes which DM channel belongs to which person, from any DM either way, and keeps it on
     * disk: the channel ID shows up in every DM's message link, and callers mistake it for a
     * server channel, so the bot must be able to say whose DM it is even after a restart.
     */
    private void rememberDmChannel(String userId, String channelId) {
        if (userId == null || channelId == null || channelId.equals(dmChannelIds.put(userId, channelId)) || dmChannelFile == null) {
            return;
        }
        try {
            Files.write(dmChannelFile, List.of(userId + "\t" + channelId), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ex) {
            // only a convenience for error messages and wake outcomes
        }
    }

    private void loadDmChannels() {
        if (dmChannelFile == null || !Files.exists(dmChannelFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(dmChannelFile, StandardCharsets.UTF_8);
            for (String line : lines) {
                String[] f = line.split("\t");
                if (f.length == 2) {
                    dmChannelIds.put(f[0], f[1]);
                }
            }
            if (lines.size() > dmChannelIds.size() * 2 + 100) {
                // repeated pairs piled up: write the map back once
                List<String> compacted = new ArrayList<>();
                dmChannelIds.forEach((user, channel) -> compacted.add(user + "\t" + channel));
                Files.write(dmChannelFile, compacted, StandardCharsets.UTF_8);
            }
        } catch (Exception ex) {
            System.err.println("Could not load DM channels from " + dmChannelFile + ": " + ex.getMessage());
        }
    }

    /** The user whose DM channel this is, when a DM with them has ever been seen; otherwise null. */
    public String userOfDmChannel(String channelId) {
        for (Map.Entry<String, String> e : dmChannelIds.entrySet()) {
            if (e.getValue().equals(channelId)) {
                return e.getKey();
            }
        }
        return null;
    }

    public void setOpenWaitCheck(java.util.function.Predicate<String> check) {
        this.openWaitCheck = check;
    }

    public void setCampaignProvider(java.util.function.Function<String, String[]> provider) {
        this.campaignProvider = provider;
    }

    /** Discord says someone is typing. In a DM with messages already held, the hold waits for them. */
    @Override
    public void onRawGateway(net.dv8tion.jda.api.events.RawGatewayEvent event) {
        try {
            if (!"TYPING_START".equals(event.getType())) {
                return;
            }
            var d = event.getPayload();
            if (d.hasKey("guild_id") && !d.isNull("guild_id")) {
                return; // typing in a server channel: not used
            }
            if (d.hasKey("user_id") && !d.isNull("user_id")) {
                noteTyping(d.getString("user_id"));
            }
        } catch (Exception ex) {
            // a missed typing signal only means the plain hold applies
        }
    }

    void noteTyping(String userId) {
        String key = senderKey("dm_received", userId, null);
        synchronized (pending) {
            Batch batch = pending.get(key);
            if (batch == null || batch.entries.isEmpty()) {
                return;
            }
            batch.lastTypingAt = System.currentTimeMillis();
            rescheduleDm(key, batch);
        }
    }

    /** Sets a held DM batch's timer from the typing-hold rules. Call with the pending lock held. */
    private void rescheduleDm(String key, Batch batch) {
        long cap = settings.of(batch.guildId).typingHoldSeconds * 1000L;
        long fireAt = DmHold.fireAt(batch.firstAt, batch.lastMessageAt, batch.lastTypingAt, batch.lastImageOnly, coalesceMillis, cap);
        if (batch.timer != null) {
            batch.timer.cancel(false);
        }
        batch.timer = scheduler.schedule(() -> flush(key, batch), Math.max(0, fireAt - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
    }

    /** Where a server message was posted. For a thread, the parent is the channel the thread belongs to. */
    private record Place(String channelId, String channelName, String parentChannelId, String parentChannelName) {}

    private Place placeOf(Message message) {
        String id = message.getChannel().getId();
        String name = message.getChannel().getName();
        if (message.getChannelType().isThread()) {
            try {
                var parent = message.getChannel().asThreadChannel().getParentChannel();
                return new Place(id, name, parent.getId(), parent.getName());
            } catch (Exception ex) {
                return new Place(id, name, null, null);
            }
        }
        return new Place(id, name, null, null);
    }

    /** A thread is watched when its parent channel is, unless the thread itself has its own setting. */
    private String watchModeOf(Message message) {
        String own = watched.get(message.getChannel().getId());
        if (own != null || !message.getChannelType().isThread()) {
            return own;
        }
        try {
            return watched.get(message.getChannel().asThreadChannel().getParentChannel().getId());
        } catch (Exception ex) {
            return null;
        }
    }

    /** Routes a DM to the one server agent that owns this person's DMs, if any. */
    private void queueDm(String type, User author, InboxEntry entry, String keyword) {
        List<String> memberOf = memberGuildIds(author);
        String routeGuildId = dmRouteFor(author, memberOf);
        if (routeGuildId == null) {
            if (!routes.isEmpty()) {
                System.out.println("DM " + entry.messageId() + " from " + author.getName()
                        + " not pushed: not a member of any routed server (still in the inbox)");
            }
            return;
        }
        queueForWebhook(type, entry, routeGuildId, memberOf, new Place(null, null, null, null),
                keyword != null, false, false, keyword, keyword != null ? WakeLabels.URGENT_KEYWORD : WakeLabels.DM);
    }

    /** The server whose agent handles this user's DMs, or null when they are in no routed server. */
    public String dmRouteGuildId(User user) {
        return dmRouteFor(user, memberGuildIds(user));
    }

    /**
     * An edit to a message that would have been forwarded when it was sent is forwarded again as
     * {@code message_edited}, carrying the new content, so the agent is not left acting on text the
     * sender has since changed. Edited DMs also replace their original entry in the inbox.
     */
    @Override
    public void onMessageUpdate(MessageUpdateEvent event) {
        Message message = event.getMessage();
        User author = message.getAuthor();
        if (author.isBot() || author.getIdLong() == jda.getSelfUser().getIdLong()) {
            return;
        }
        InboxEntry edited = toEntry(message);

        if (message.getChannelType() == ChannelType.PRIVATE) {
            WebhookWakeFilter.Snapshot previous = inboxSnapshot(edited.messageId());
            synchronized (inbox) {
                List<InboxEntry> updated = new ArrayList<>(inbox.size());
                boolean replaced = false;
                for (InboxEntry e : inbox) {
                    if (e.messageId().equals(edited.messageId())) {
                        // keep the original received time and read state, swap in the new content
                        updated.add(new InboxEntry(e.messageId(), e.userId(), e.username(), e.displayName(),
                                e.receivedAt(), edited.content(), edited.attachmentUrls(), e.unread()));
                        replaced = true;
                    } else {
                        updated.add(e);
                    }
                }
                if (replaced) {
                    inbox.clear();
                    inbox.addAll(updated);
                    saveInbox();
                }
            }
            if (wakeFilter.isNoOpEdit(edited.messageId(), edited.content(), edited.attachmentUrls(), previous)) {
                wakeFilter.remember(edited.messageId(), edited.content(), edited.attachmentUrls());
                return; // embed unfurl, pin, or other update that did not change the DM
            }
            wakeFilter.remember(edited.messageId(), edited.content(), edited.attachmentUrls());
            // Edited while the original is still held: the hold picks up the new text, no extra push.
            if (!updatePendingIfHeld("dm_received", edited, null)) {
                queueDm("message_edited", author, edited, null);
            }
            return;
        }

        if (!message.isFromGuild()) {
            return;
        }
        if (watchModeOf(message) != null || mentionsBot(message) || repliesToBot(message)) {
            if (wakeFilter.isNoOpEdit(edited.messageId(), edited.content(), edited.attachmentUrls(), null)) {
                wakeFilter.remember(edited.messageId(), edited.content(), edited.attachmentUrls());
                count(message.getGuild().getId(), message.getChannel().getName(), "skipped_unchanged_edit");
                return; // embed unfurl, pin, or other update that did not change the channel message
            }
            wakeFilter.remember(edited.messageId(), edited.content(), edited.attachmentUrls());
            String channelId = message.getChannel().getId();
            String guildId = message.getGuild().getId();
            boolean mention = mentionsBot(message);
            boolean replyToBot = repliesToBot(message);
            Place place = placeOf(message);
            boolean fastChannel = MODE_FAST.equals(watchModeOf(message));
            if (digest.replaceIfHeld(guildId, digestLine(place, edited, true, false))) {
                return; // still waiting in the digest: it now carries the corrected text
            }
            if (updatePendingIfHeld("channel_message", edited, channelId)) {
                return;
            }
            if (isRouted(guildId) && WakePolicy.holdForDigest(MODE_DIGEST.equals(watchModeOf(message)),
                    settings.inQuietHours(guildId, System.currentTimeMillis()), mention || replyToBot, false)) {
                // An edit in a digest channel or during quiet hours is no reason to wake either.
                digest.add(guildId, digestLine(place, edited, true, fastChannel), settings.nextRelease(guildId, System.currentTimeMillis()));
                return;
            }
            queueForWebhook("message_edited", edited, guildId, memberGuildIds(author), place, false, false, false, null,
                    mention ? WakeLabels.MENTION : replyToBot ? WakeLabels.REPLY_TO_BOT : WakeLabels.EDIT);
        }
    }

    private WebhookWakeFilter.Snapshot inboxSnapshot(String messageId) {
        synchronized (inbox) {
            for (InboxEntry e : inbox) {
                if (e.messageId().equals(messageId)) {
                    return new WebhookWakeFilter.Snapshot(e.content(), e.attachmentUrls());
                }
            }
        }
        return null;
    }

    /**
     * Every DM still in the inbox, oldest first, as {messageId, userId, username, displayName,
     * receivedAt (ISO), content, attachment file names joined by newlines}. Used once to seed the
     * DM archive.
     */
    public List<String[]> inboxExport() {
        List<String[]> out = new ArrayList<>();
        synchronized (inbox) {
            for (InboxEntry e : inbox) {
                String files = e.attachmentUrls().stream().map(DmInboxService::fileNameOf).collect(Collectors.joining("\n"));
                out.add(new String[] {e.messageId(), e.userId(), e.username(), e.displayName(),
                        e.receivedAt().toString(), e.content(), files});
            }
        }
        return out;
    }

    private static String fileNameOf(String url) {
        String u = url;
        int q = u.indexOf('?');
        if (q >= 0) {
            u = u.substring(0, q);
        }
        return u.substring(u.lastIndexOf('/') + 1);
    }

    private InboxEntry toEntry(Message message) {
        User author = message.getAuthor();
        return new InboxEntry(
                message.getId(),
                author.getId(),
                author.getName(),
                author.getGlobalName() != null ? author.getGlobalName() : author.getName(),
                message.getTimeCreated(),
                message.getContentRaw(),
                message.getAttachments().stream().map(Message.Attachment::getUrl).toList(),
                true
        );
    }

    private boolean mentionsBot(Message message) {
        return message.getMentions().isMentioned(jda.getSelfUser(), Message.MentionType.USER);
    }

    /** True when this message is a Discord reply to one of the bot's own messages. */
    private boolean repliesToBot(Message message) {
        try {
            Message referenced = message.getReferencedMessage();
            if (referenced == null && message.getMessageReference() != null) {
                referenced = message.getMessageReference().getMessage();
            }
            return referenced != null
                    && referenced.getAuthor().getIdLong() == jda.getSelfUser().getIdLong();
        } catch (Exception ex) {
            return false;
        }
    }

    /** Holds a member join or leave until the next real push for this server. */
    public void holdMemberEvent(String guildId, String type, Map<String, Object> fields) {
        if (!isRouted(guildId)) {
            return;
        }
        heldMemberEvents.hold(guildId, type, fields);
        count(guildId, null, "held_" + type);
    }

    /**
     * Lists DMs the bot has received. By default returns only unread ones and marks them read.
     */
    @Tool(name = "check_dm_inbox", description = "List direct messages sent to the bot. A DM is marked read automatically once its webhook push is accepted by an agent or the bot replies to that user, so unread means no agent has received it yet. Returns unread DMs by default and marks them as read, so each call shows what still needs attention. Use this to find out who has messaged the bot, then reply with send_private_message using the sender's user ID. Output is compact: one line per DM with local time, name, user ID, [unread] flag and text. The inbox is saved to disk and survives bot restarts and redeploys; it keeps the most recent " + MAX_INBOX_SIZE + " DMs (roughly two weeks), oldest dropped first.", resultConverter = RawTextResult.class)
    public String checkDmInbox(@ToolParam(description = "true (default) = only DMs not yet returned by a previous call; false = every DM kept in the inbox", required = false) String unreadOnly,
                               @ToolParam(description = "true (default) = mark the returned DMs as read; false = leave them unread so the next call returns them again", required = false) String markAsRead,
                               @ToolParam(description = "Only return DMs from this user ID", required = false) String fromUserId) {
        boolean onlyUnread = !"false".equalsIgnoreCase(unreadOnly);
        boolean mark = !"false".equalsIgnoreCase(markAsRead);

        List<InboxEntry> selected = new ArrayList<>();
        synchronized (inbox) {
            List<InboxEntry> updated = new ArrayList<>(inbox.size());
            for (InboxEntry entry : inbox) {
                boolean matches = (!onlyUnread || entry.unread())
                        && (fromUserId == null || fromUserId.isBlank() || fromUserId.equals(entry.userId()));
                if (matches) {
                    selected.add(entry);
                    updated.add(mark ? entry.markRead() : entry);
                } else {
                    updated.add(entry);
                }
            }
            inbox.clear();
            inbox.addAll(updated);
            if (mark && !selected.isEmpty()) {
                saveInbox();
            }
        }

        if (selected.isEmpty()) {
            return onlyUnread ? "No unread DMs." : "No DMs in the inbox.";
        }
        String body = selected.stream().map(this::format).collect(Collectors.joining("\n"));
        return "**" + selected.size() + (onlyUnread ? " unread" : "") + " DM(s):**\n" + body;
    }

    private String format(InboxEntry e) {
        StringBuilder sb = new StringBuilder();
        sb.append("- ").append(compact.time(e.receivedAt())).append("  ")
          .append(e.displayName()).append(" (user ").append(e.userId()).append(")")
          .append(e.unread() ? " [unread]" : "").append(": ")
          .append(e.content().replace("\n", "\n    "));
        for (String url : e.attachmentUrls()) {
            sb.append(" [📎 ").append(url).append("]");
        }
        return sb.toString();
    }

    /** Marks the given inbox messages read. Returns how many changed. No-op for IDs not in the inbox. */
    public int markRead(java.util.Collection<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return 0;
        }
        Set<String> ids = new java.util.HashSet<>(messageIds);
        return markReadWhere(e -> e.unread() && ids.contains(e.messageId()));
    }

    /** Marks every unread DM from this user read, e.g. because the bot just replied to them. */
    public int markReadFromUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        return markReadWhere(e -> e.unread() && userId.equals(e.userId()));
    }

    private int markReadWhere(java.util.function.Predicate<InboxEntry> which) {
        int changed = 0;
        synchronized (inbox) {
            List<InboxEntry> updated = new ArrayList<>(inbox.size());
            for (InboxEntry e : inbox) {
                if (which.test(e)) {
                    updated.add(e.markRead());
                    changed++;
                } else {
                    updated.add(e);
                }
            }
            if (changed > 0) {
                inbox.clear();
                inbox.addAll(updated);
                saveInbox();
            }
        }
        return changed;
    }

    // ---- webhook delivery, with per-sender coalescing ----

    /** Messages waiting to be pushed as a single webhook call: one sender's burst, or a whole channel's exchange. */
    private static final class Batch {
        final String type;
        final Route route;
        /** For channel messages, the server the channel is in; for DMs, the server whose agent was chosen. */
        final String guildId;
        final List<String> memberGuildIds;
        final Place place;
        /** True when this batch collects everyone's messages in a batched channel. */
        final boolean perChannel;
        /** True when the channel is in slow mode: the long quiet and max hold apply. */
        boolean slow;
        /** Why this push is going out; the strongest reason among its messages. See {@link WakeLabels}. */
        String reason;
        final String urgentKeyword;
        final long firstAt = System.currentTimeMillis();
        /** For a DM hold: when its latest message came, when the sender was last seen typing, and whether that message was files only. */
        long lastMessageAt = firstAt;
        long lastTypingAt;
        boolean lastImageOnly;
        java.util.concurrent.ScheduledFuture<?> timer;
        final List<InboxEntry> entries = new ArrayList<>();

        Batch(String type, Route route, String guildId, List<String> memberGuildIds, Place place,
              boolean perChannel, String urgentKeyword) {
            this.type = type;
            this.route = route;
            this.guildId = guildId;
            this.memberGuildIds = memberGuildIds;
            this.place = place;
            this.perChannel = perChannel;
            this.urgentKeyword = urgentKeyword;
        }
    }

    private static String senderKey(String type, String userId, String channelId) {
        return type + ":" + userId + ":" + (channelId == null ? "dm" : channelId);
    }

    private static String channelKey(String channelId) {
        return "chan:" + channelId;
    }

    /**
     * Queues a message for the webhook of the server {@code guildId}.
     * <ul>
     * <li>{@code immediate} (a mention, a reply to the bot, or an urgent keyword): sent now.
     * Held messages in the same channel are included in that push, and other held channel
     * batches for the server are flushed with it.</li>
     * <li>{@code perChannel} (an ordinary watched-channel message): joins that channel's batch,
     * which goes out once the channel has been quiet for the quiet period, and no later than
     * the max hold after its first message, so a back-and-forth arrives as one event.</li>
     * <li>otherwise: the sender's own short hold, so a thought typed as several messages is one event.</li>
     * </ul>
     * An edit to a held message replaces it in the batch.
     */
    private void queueForWebhook(String type, InboxEntry e, String guildId, List<String> memberGuildIds,
                                 Place place, boolean immediate, boolean perChannel, boolean slow, String keyword,
                                 String reason) {
        Route route = routes.get(guildId);
        if (route == null) {
            return; // server has no agent webhook configured
        }
        if (immediate || (!perChannel && coalesceMillis <= 0)) {
            List<InboxEntry> entries = new ArrayList<>();
            boolean batched = false;
            if (immediate && place.channelId() != null) {
                Batch held = takePending(channelKey(place.channelId()));
                if (held != null && !held.entries.isEmpty()) {
                    entries.addAll(held.entries);
                    batched = true;
                }
            } else if (immediate && "dm_received".equals(type)) {
                // An urgent DM takes the sender's messages that were still held with it, as one wake.
                Batch held = takePending(senderKey(type, e.userId(), null));
                if (held != null) {
                    entries.addAll(held.entries);
                }
            }
            entries.add(e);
            Batch now = new Batch(type, route, guildId, memberGuildIds, place, batched, keyword);
            now.reason = reason;
            forwardToWebhook(now, entries, false);
            return;
        }
        String key = perChannel ? channelKey(place.channelId()) : senderKey(type, e.userId(), place.channelId());
        synchronized (pending) {
            Batch batch = pending.get(key);
            if (batch == null) {
                batch = new Batch(type, route, guildId, memberGuildIds, place, perChannel, keyword);
                batch.slow = slow;
                pending.put(key, batch);
            }
            batch.reason = WakeLabels.stronger(batch.reason, reason);
            if (batch.timer == null && batch.entries.isEmpty()) {
                if (!perChannel) {
                    Batch mine = batch;
                    batch.timer = scheduler.schedule(() -> flush(key, mine), coalesceMillis, TimeUnit.MILLISECONDS);
                }
            }
            boolean replaced = false;
            for (int i = 0; i < batch.entries.size(); i++) {
                if (batch.entries.get(i).messageId().equals(e.messageId())) {
                    batch.entries.set(i, e); // edited while held: push the final text only
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                batch.entries.add(e);
            }
            if (!perChannel && place.channelId() == null && "dm_received".equals(type)) {
                // A DM hold also waits while the person is still typing, within the server's cap.
                long now = System.currentTimeMillis();
                if (batch.entries.size() > 1 && now > batch.firstAt + coalesceMillis) {
                    count(guildId, "DM", "held_typing"); // would have been a second wake without the typing hold
                }
                if (batch.entries.size() > 1) {
                    batch.lastMessageAt = now; // the first message's time is the hold's start
                }
                batch.lastImageOnly = e.content().isBlank() && !e.attachmentUrls().isEmpty();
                rescheduleDm(key, batch);
            }
            if (perChannel) {
                // Restart the quiet timer on every message, capped by the max hold from the first one.
                if (batch.timer != null) {
                    batch.timer.cancel(false);
                }
                long sinceFirst = System.currentTimeMillis() - batch.firstAt;
                long wait = Math.max(0, batch.slow
                        ? Math.min(slowQuietMillis, slowMaxMillis - sinceFirst)
                        : Math.min(batchQuietMillis, batchMaxMillis - sinceFirst));
                Batch mine = batch;
                batch.timer = scheduler.schedule(() -> flush(key, mine), wait, TimeUnit.MILLISECONDS);
            }
        }
    }

    /** True if this message is still waiting in a hold, in which case an edit just updates it. */
    private boolean updatePendingIfHeld(String type, InboxEntry edited, String channelId) {
        synchronized (pending) {
            for (String key : channelId == null
                    ? List.of(senderKey(type, edited.userId(), null))
                    : List.of(senderKey(type, edited.userId(), channelId), channelKey(channelId))) {
                Batch batch = pending.get(key);
                if (batch == null) {
                    continue;
                }
                for (int i = 0; i < batch.entries.size(); i++) {
                    if (batch.entries.get(i).messageId().equals(edited.messageId())) {
                        batch.entries.set(i, edited);
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Sends the batch if it is still the one waiting under this key (a stale timer does nothing). */
    private void flush(String key, Batch expected) {
        synchronized (pending) {
            if (pending.get(key) != expected) {
                return;
            }
            pending.remove(key);
        }
        if (expected.entries.isEmpty()) {
            return;
        }
        try {
            forwardToWebhook(expected, expected.entries, false);
        } catch (Exception ex) {
            // Runs on the scheduler thread, which would otherwise swallow this and drop the batch unlogged.
            System.err.println("Message webhook: failed to send " + expected.type + " " + expected.entries.get(0).messageId()
                    + " (+" + (expected.entries.size() - 1) + ") to " + liveName(expected.guildId) + ": " + ex.getMessage());
        }
    }

    /** Removes a waiting batch so an immediate wake can include or flush it. */
    private Batch takePending(String key) {
        synchronized (pending) {
            Batch batch = pending.remove(key);
            if (batch != null && batch.timer != null) {
                batch.timer.cancel(false);
            }
            return batch;
        }
    }

    /** Pushes whatever is still held, synchronously, so a shutdown or redeploy does not drop a batch. */
    @Override
    public void destroy() {
        List<Batch> remaining;
        synchronized (pending) {
            remaining = new ArrayList<>(pending.values());
            pending.clear();
        }
        for (Batch batch : remaining) {
            if (!batch.entries.isEmpty()) {
                forwardToWebhook(batch, batch.entries, true);
            }
        }
        saveStats();
        writeHeartbeat();
        scheduler.shutdownNow();
    }

    /** Everything needed to send one push, and to queue it for later if the agent cannot be reached. */
    private record Delivery(Route route, String body, String retryBody, String label, List<String> inboxIds,
                            List<String> messageIds, String type, String guildId, String placeId, String channelLabel) {}

    /**
     * Builds and sends one webhook call for one or more messages from the same sender. The payload
     * keeps the single-message fields (messageId and receivedAt are the first message's, content is
     * all messages joined by newlines) and adds messageIds and messageCount.
     */
    private void forwardToWebhook(Batch batch, List<InboxEntry> entries, boolean sync) {
        InboxEntry first = entries.get(0);
        String label = batch.type + " " + first.messageId() + (entries.size() > 1 ? " (+" + (entries.size() - 1) + ")" : "")
                + " -> " + liveName(batch.guildId);
        boolean dm = batch.place.channelId() == null;
        String channelLabel = dm ? "DM" : batch.place.channelName();
        count(batch.guildId, channelLabel, batch.type);
        String heldJson = heldJson(batch.guildId);
        long seq = nextSeq(batch.guildId);
        String placeId = dm ? dmChannelIds.get(first.userId()) : batch.place.channelId();
        if (sync) {
            // Shutdown flush: no time for a context fetch, send what we have.
            String body = buildBody(batch, entries, "[]", false, heldJson, false, seq);
            Delivery d = new Delivery(batch.route, body, buildBody(batch, entries, "[]", false, heldJson, true, seq), label,
                    inboxIds(batch, entries), messageIds(entries), batch.type, batch.guildId, placeId, channelLabel);
            try {
                HttpResponse<String> response = httpClient.send(post(batch.route, body), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 300) {
                    markRead(d.inboxIds());
                    if (!"message_edited".equals(batch.type)) {
                        wakeFilter.markHandled(d.messageIds());
                    }
                } else {
                    System.err.println("Message webhook returned HTTP " + response.statusCode() + " for " + label + " during shutdown flush");
                    giveUpOrQueue(d, retriable(response.statusCode()));
                }
            } catch (Exception ex) {
                System.err.println("Message webhook delivery failed for " + label + " during shutdown flush: " + ex.getMessage());
                giveUpOrQueue(d, true);
            }
            return;
        }
        // Fetch the earlier messages of the conversation (before this batch) so the agent can
        // usually reply without a read_private_messages / read_messages round trip.
        int wanted = Math.min(WakeSettings.MAX_CONTEXT_MESSAGES, settings.of(batch.guildId).contextMessages);
        RestAction<MessageHistory> history = null;
        if (wanted > 0) {
            if (dm) {
                history = jda.openPrivateChannelById(first.userId())
                        .flatMap(pc -> pc.getHistoryBefore(first.messageId(), wanted));
            } else {
                MessageChannel channel = jda.getChannelById(MessageChannel.class, batch.place.channelId());
                history = channel == null ? null : channel.getHistoryBefore(first.messageId(), wanted);
            }
        }
        java.util.function.BiConsumer<String, Boolean> send = (ctx, complete) -> {
            try {
                sendWebhook(new Delivery(batch.route,
                        buildBody(batch, entries, ctx, complete, heldJson, false, seq),
                        buildBody(batch, entries, ctx, complete, heldJson, true, seq), label,
                        inboxIds(batch, entries), messageIds(entries), batch.type, batch.guildId, placeId, channelLabel), 1);
            } catch (Exception ex) {
                // Runs inside a Discord callback, which would otherwise swallow this and lose the wake unlogged.
                System.err.println("Message webhook: could not build or send " + label + ": " + ex);
                noteDeliveryFailure(batch.type, messageIds(entries));
            }
        };
        if (history == null) {
            send.accept("[]", false);
            return;
        }
        history.queue(
                h -> {
                    String ctx = "[]";
                    boolean complete = false;
                    try {
                        List<Message> earlier = new ArrayList<>(h.getRetrievedHistory());
                        earlier.sort((x, y) -> x.getTimeCreated().compareTo(y.getTimeCreated()));
                        boolean reachedStart = earlier.size() < wanted;
                        boolean[] fromBot = new boolean[earlier.size()];
                        int[] lengths = new int[earlier.size()];
                        long self = jda.getSelfUser().getIdLong();
                        for (int i = 0; i < earlier.size(); i++) {
                            fromBot[i] = earlier.get(i).getAuthor().getIdLong() == self;
                            lengths[i] = Math.min(CONTEXT_TEXT_LIMIT, earlier.get(i).getContentDisplay().length()) + 40;
                        }
                        int[] window = WakeLabels.contextWindow(fromBot, lengths, MIN_CONTEXT_MESSAGES,
                                settings.of(batch.guildId).contextChars);
                        ctx = recentMessagesJson(earlier.subList(window[0], earlier.size()));
                        complete = window[1] == 1 || (reachedStart && window[0] == 0);
                    } catch (Exception ex) {
                        // A wake without context is far better than no wake.
                        System.err.println("Message webhook: could not prepare context for " + label + ": " + ex + "; sending without it");
                        ctx = "[]";
                        complete = false;
                    }
                    send.accept(ctx, complete);
                },
                err -> {
                    System.err.println("Message webhook: could not fetch context for " + label + ": " + err.getMessage() + "; sending without it");
                    send.accept("[]", false);
                });
    }

    private static List<String> messageIds(List<InboxEntry> entries) {
        return entries.stream().map(InboxEntry::messageId).toList();
    }

    /**
     * After a push fails for good: an original message may be claimed again if Discord
     * redelivers it; an edit drops its snapshot so a later copy of that correction is pushed.
     */
    private void noteDeliveryFailure(String type, List<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return;
        }
        if ("message_edited".equals(type)) {
            messageIds.forEach(wakeFilter::forgetSnapshot);
            return;
        }
        wakeFilter.releaseFailed(messageIds);
    }

    /** Oldest first: {@code [{"from","fromUserId","isBot","at","atIso","text","attachments":[names]}]}. */
    private String recentMessagesJson(List<Message> messages) {
        return messages.stream()
                .sorted((a, b) -> a.getTimeCreated().compareTo(b.getTimeCreated()))
                .map(m -> "{"
                        + "\"from\":\"" + escape(compact.bestName(m.getAuthor(), m.isFromGuild() ? m.getGuild() : null)) + "\","
                        + "\"fromUserId\":\"" + escape(m.getAuthor().getId()) + "\","
                        + "\"isBot\":" + m.getAuthor().isBot() + ","
                        + "\"at\":\"" + escape(compact.time(m.getTimeCreated())) + "\","
                        + "\"atIso\":\"" + escape(m.getTimeCreated().toString()) + "\","
                        + "\"text\":\"" + escape(contextText(m)) + "\","
                        + "\"attachments\":[" + m.getAttachments().stream()
                                .map(a -> "\"" + escape(a.getFileName()) + "\"").collect(Collectors.joining(",")) + "]"
                        + "}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    /** An earlier message's text for context: polls and buttons shown, long posts cut with a note of how much. */
    private static String contextText(Message m) {
        String text = m.getContentDisplay();
        String extras = CompactFormatter.extras(m);
        if (!extras.isEmpty()) {
            text = text.isBlank() ? extras : text + " " + extras;
        }
        if (text.length() > CONTEXT_TEXT_LIMIT) {
            text = text.substring(0, CONTEXT_TEXT_LIMIT) + " ...(+" + (text.length() - CONTEXT_TEXT_LIMIT) + " chars)";
        }
        return text;
    }

    /**
     * Builds one webhook request. The payload keeps the single-message fields (messageId and
     * receivedAt are the first message's, content is all messages joined by newlines) and adds
     * messageIds, messageCount, sender details for the routed server, recentMessages, and isRetry.
     */
    private String buildBody(Batch batch, List<InboxEntry> entries, String recentMessagesJson, boolean contextComplete,
                             String heldMemberEventsJson, boolean isRetry, long seq) {
        InboxEntry first = entries.get(0);
        boolean onlyAcks = entries.stream().allMatch(DmInboxService::isAckOnly);
        String reason = batch.reason == null ? WakeLabels.WATCHED_CHANNEL : batch.reason;
        boolean late = entries.stream().anyMatch(x -> lateIds.contains(x.messageId()));
        List<String> attachments = entries.stream().flatMap(x -> x.attachmentUrls().stream()).toList();
        boolean dm = batch.place.channelId() == null;
        Guild routed = jda.getGuildById(batch.guildId);

        // Who the first sender is in the routed server: nickname and roles, so the agent needs no roster lookup.
        String nickname = null;
        List<String> roles = List.of();
        Member member = routed == null ? null : routed.getMemberById(first.userId());
        if (member != null) {
            nickname = member.getNickname();
            roles = member.getRoles().stream().map(Role::getName).toList();
        }
        String senderName = nickname != null && !nickname.isBlank() ? nickname : first.displayName();

        // One line per message; when several people are in the batch each line says who spoke.
        long senderCount = entries.stream().map(InboxEntry::userId).distinct().count();
        String content = senderCount <= 1
                ? entries.stream().map(InboxEntry::content).collect(Collectors.joining("\n"))
                : entries.stream().map(x -> nameIn(routed, x) + ": " + x.content()).collect(Collectors.joining("\n"));
        String messages = entries.stream()
                .map(x -> "{"
                        + "\"messageId\":\"" + escape(x.messageId()) + "\","
                        + "\"userId\":\"" + escape(x.userId()) + "\","
                        + "\"from\":\"" + escape(nameIn(routed, x)) + "\","
                        + "\"at\":\"" + escape(compact.time(x.receivedAt())) + "\","
                        + "\"text\":\"" + escape(x.content()) + "\","
                        + "\"attachments\":[" + x.attachmentUrls().stream()
                                .map(u -> "\"" + escape(u) + "\"").collect(Collectors.joining(",")) + "]"
                        + "}")
                .collect(Collectors.joining(",", "[", "]"));

        String json = "{"
                + "\"type\":\"" + batch.type + "\","
                + "\"wakeId\":\"" + escape(batch.guildId) + "-" + seq + "\","
                + "\"wakeSeq\":" + seq + ","
                + "\"isRetry\":" + isRetry + ","
                // urgent, respond or fyi: how much attention this wake deserves, and why it was sent
                + "\"attention\":\"" + WakeLabels.attention(reason, onlyAcks) + "\","
                + "\"attentionReason\":\"" + (onlyAcks && !WakeLabels.URGENT_KEYWORD.equals(reason) ? WakeLabels.ACKNOWLEDGEMENT : reason) + "\","
                + "\"addressedToBot\":" + WakeLabels.addressedToBot(reason) + ","
                + "\"deliveredLate\":" + late + ","
                + "\"lateReason\":" + (late ? "\"bot_restart\"" : "null") + ","
                + "\"urgent\":" + (batch.urgentKeyword != null) + ","
                + "\"matchedKeyword\":" + jsonOrNull(batch.urgentKeyword) + ","
                + "\"batched\":" + batch.perChannel + ","
                // guildId stays null for DMs (they have no server); routedGuildId says whose agent received it
                + "\"guildId\":" + jsonOrNull(dm ? null : batch.guildId) + ","
                + "\"routedGuildId\":\"" + escape(batch.guildId) + "\","
                + "\"routedGuildName\":\"" + escape(liveName(batch.guildId)) + "\","
                + "\"memberGuildIds\":[" + batch.memberGuildIds.stream()
                        .map(x -> "\"" + escape(x) + "\"").collect(Collectors.joining(",")) + "],"
                + "\"channelId\":" + jsonOrNull(batch.place.channelId()) + ","
                + "\"channelName\":" + jsonOrNull(batch.place.channelName()) + ","
                + "\"parentChannelId\":" + jsonOrNull(batch.place.parentChannelId()) + ","
                + "\"parentChannelName\":" + jsonOrNull(batch.place.parentChannelName()) + ","
                + "\"messageId\":\"" + escape(first.messageId()) + "\","
                + "\"messageIds\":[" + entries.stream()
                        .map(x -> "\"" + escape(x.messageId()) + "\"").collect(Collectors.joining(",")) + "],"
                + "\"messageCount\":" + entries.size() + ","
                + "\"senderCount\":" + senderCount + ","
                + "\"userId\":\"" + escape(first.userId()) + "\","
                + "\"username\":\"" + escape(first.username()) + "\","
                + "\"displayName\":\"" + escape(first.displayName()) + "\","
                + "\"sender\":{"
                        + "\"name\":\"" + escape(senderName) + "\","
                        + "\"nickname\":" + jsonOrNull(nickname) + ","
                        + "\"roles\":[" + roles.stream().map(r -> "\"" + escape(r) + "\"").collect(Collectors.joining(",")) + "]"
                        + "},"
                // What agents have saved about this person for this server; empty for a multi-sender batch.
                + "\"senderNotes\":[" + (senderCount > 1 ? "" : personNotes.notesFor(first.userId(), batch.guildId, NOTES_IN_PUSH).stream()
                        .map(n -> "\"" + escape(n) + "\"").collect(Collectors.joining(","))) + "],"
                + "\"receivedAt\":\"" + escape(first.receivedAt().toString()) + "\","
                + "\"receivedAtLocal\":\"" + escape(compact.time(first.receivedAt())) + "\","
                + "\"content\":\"" + escape(content) + "\","
                + "\"attachments\":[" + attachments.stream()
                        .map(u -> "\"" + escape(u) + "\"").collect(Collectors.joining(",")) + "],"
                + "\"messages\":" + messages + ","
                + "\"recentMessages\":" + recentMessagesJson + ","
                // true when recentMessages reaches back to the bot's own last post here: nothing in between is missing
                + "\"contextComplete\":" + contextComplete + ","
                + "\"journalNotes\":" + journalJson(batch.guildId) + ","
                + "\"senderRoster\":" + (senderCount > 1 ? "{}" : rosterJson(first.userId())) + ","
                // The message this one answers with Discord's Reply, and the bulk DM this person last received, if any.
                + "\"replyTo\":" + replyToJson(entries) + ","
                + "\"campaign\":" + (dm && senderCount <= 1 ? campaignJson(first.userId()) : "null") + ","
                + "\"heldMemberEvents\":" + heldMemberEventsJson
                + "}";
        return json;
    }

    private String replyToJson(List<InboxEntry> entries) {
        for (InboxEntry e : entries) {
            String ref = replyRefs.get(e.messageId());
            if (ref != null) {
                return ref;
            }
        }
        return "null";
    }

    private String campaignJson(String userId) {
        try {
            java.util.function.Function<String, String[]> provider = campaignProvider;
            String[] c = provider == null ? null : provider.apply(userId);
            if (c == null) {
                return "null";
            }
            return "{\"campaignId\":\"" + escape(c[0]) + "\",\"sentAt\":\"" + escape(c[1]) + "\",\"preview\":\"" + escape(c[2]) + "\"}";
        } catch (Exception ex) {
            return "null";
        }
    }

    /** The latest journal notes for this server, so the agent starts from what was already handled. */
    private String journalJson(String guildId) {
        try {
            java.util.function.BiFunction<String, Integer, List<String>> provider = journalProvider;
            List<String> notes = provider == null ? List.of() : provider.apply(guildId, JOURNAL_IN_PUSH);
            return notes.stream().map(n -> "\"" + escape(n) + "\"").collect(Collectors.joining(",", "[", "]"));
        } catch (Exception ex) {
            return "[]";
        }
    }

    /** The sender's roster fields (work identifiers), so no lookup is needed to know who they are. */
    private String rosterJson(String userId) {
        try {
            java.util.function.Function<String, Map<String, String>> provider = rosterProvider;
            Map<String, String> fields = provider == null ? Map.of() : provider.apply(userId);
            return fields.entrySet().stream()
                    .map(e -> "\"" + escape(e.getKey()) + "\":\"" + escape(e.getValue()) + "\"")
                    .collect(Collectors.joining(",", "{", "}"));
        } catch (Exception ex) {
            return "{}";
        }
    }

    public void setJournalProvider(java.util.function.BiFunction<String, Integer, List<String>> provider) {
        this.journalProvider = provider;
    }

    public void setRosterProvider(java.util.function.Function<String, Map<String, String>> provider) {
        this.rosterProvider = provider;
    }

    /**
     * Everything waiting to ride along with this server's next push, then cleared: the value of
     * {@code heldMemberEvents}, followed by the {@code heldMessages} field (acknowledgement-only
     * channel messages). It is spliced in right after the {@code "heldMemberEvents":} key.
     */
    private String heldJson(String guildId) {
        List<String> chatter = heldChatter.remove(guildId);
        return heldMemberEventsJson(guildId) + ",\"heldMessages\":"
                + (chatter == null ? "[]" : chatter.stream().collect(Collectors.joining(",", "[", "]")));
    }

    // ---- push statistics ----

    private void count(String guildId, String channel, String type) {
        if (guildId == null) {
            return;
        }
        String day = java.time.LocalDate.now(compact.zone()).toString();
        pushStats.merge(day + "\t" + guildId + "\t" + (channel == null ? "-" : channel.replace('\t', ' ')) + "\t" + type, 1, Integer::sum);
    }

    private void loadStats() {
        if (statsFile == null || !Files.exists(statsFile)) {
            return;
        }
        try {
            String oldest = java.time.LocalDate.now(compact.zone()).minusDays(STATS_DAYS_KEPT).toString();
            for (String line : Files.readAllLines(statsFile, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t");
                if (f.length == 5 && f[0].compareTo(oldest) >= 0) {
                    pushStats.put(f[0] + "\t" + f[1] + "\t" + f[2] + "\t" + f[3], Integer.parseInt(f[4]));
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load push statistics from " + statsFile + ": " + ex.getMessage());
        }
    }

    private synchronized void saveStats() {
        if (statsFile == null) {
            return;
        }
        try {
            String oldest = java.time.LocalDate.now(compact.zone()).minusDays(STATS_DAYS_KEPT).toString();
            pushStats.keySet().removeIf(k -> k.substring(0, 10).compareTo(oldest) < 0);
            List<String> lines = new ArrayList<>();
            pushStats.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(e -> lines.add(e.getKey() + "\t" + e.getValue()));
            Path tmp = statsFile.resolveSibling(statsFile.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, statsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save push statistics to " + statsFile + ": " + ex.getMessage());
        }
    }

    @Tool(name = "get_push_stats", description = "How many webhook pushes (agent wakes) the bot sent, per server, event type and channel, over the last days, counted by the bot itself. Also shows wakes avoided: acknowledgement-only messages held for the next push (held_ack, including a closing thanks in a DM), DMs that joined an open hold because the person was still typing (held_typing), member joins and leaves held (held_member_joined, held_member_left) and edits that changed nothing (skipped_unchanged_edit). For message wakes it also shows how many led to no reply or reaction from the bot in that channel or DM within 10 minutes, per channel: a high share means the channel wakes you for things that need nothing, so a slower mode (batched, slow, digest) fits it. Delivery problems (pushes queued for retry, delivered late, or given up after an hour) are listed too. Use it to see which channels cost the most wakes and to tune watch modes with set_channel_watch. Counting starts when each figure was first deployed.", resultConverter = RawTextResult.class)
    public String getPushStats(@ToolParam(description = "How many days back, 1-35 (default 7)", required = false) String days,
                               @ToolParam(description = "Only this server", required = false) String guildId) {
        int n = 7;
        if (days != null && !days.isBlank()) {
            try {
                n = Math.max(1, Math.min(STATS_DAYS_KEPT, Integer.parseInt(days.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("days must be a number");
            }
        }
        String from = java.time.LocalDate.now(compact.zone()).minusDays(n - 1L).toString();
        String only = guildId == null || guildId.isBlank() ? null : guildId.trim();
        // guild -> type -> count, and guild -> channel -> count (wakes only)
        Map<String, Map<String, Integer>> byType = new java.util.TreeMap<>();
        Map<String, Map<String, Integer>> byChannel = new java.util.TreeMap<>();
        // guild -> channel -> {wakes the bot acted on, wakes with no visible action}
        Map<String, Map<String, int[]>> outcomesByChannel = new HashMap<>();
        for (Map.Entry<String, Integer> e : pushStats.entrySet()) {
            String[] f = e.getKey().split("\t");
            if (f.length != 4 || f[0].compareTo(from) < 0 || (only != null && !only.equals(f[1]))) {
                continue;
            }
            byType.computeIfAbsent(f[1], k -> new java.util.TreeMap<>()).merge(f[3], e.getValue(), Integer::sum);
            if (f[3].startsWith("outcome_")) {
                int[] o = outcomesByChannel.computeIfAbsent(f[1], k -> new HashMap<>()).computeIfAbsent(f[2], k -> new int[2]);
                o[f[3].equals("outcome_acted") ? 0 : 1] += e.getValue();
            } else if (!f[3].startsWith("held_") && !f[3].startsWith("skipped_") && !f[3].startsWith("delivery_")
                    && !"-".equals(f[2])) {
                byChannel.computeIfAbsent(f[1], k -> new HashMap<>()).merge(f[2], e.getValue(), Integer::sum);
            }
        }
        if (byType.isEmpty()) {
            return "No pushes recorded since " + from + ".";
        }
        StringBuilder out = new StringBuilder("Pushes since " + from + " (" + n + " day(s), " + compact.zone().getId() + "):\n");
        for (Map.Entry<String, Map<String, Integer>> g : byType.entrySet()) {
            int wakes = 0;
            List<String> sent = new ArrayList<>();
            List<String> avoided = new ArrayList<>();
            List<String> delivery = new ArrayList<>();
            for (Map.Entry<String, Integer> t : g.getValue().entrySet()) {
                if (t.getKey().startsWith("held_") || t.getKey().startsWith("skipped_")) {
                    avoided.add(t.getKey() + " " + t.getValue());
                } else if (t.getKey().startsWith("delivery_")) {
                    delivery.add(t.getKey().substring(9) + " " + t.getValue());
                } else if (t.getKey().startsWith("outcome_")) {
                    continue; // shown per channel below
                } else {
                    wakes += t.getValue();
                    sent.add(t.getKey() + " " + t.getValue());
                }
            }
            out.append("## ").append(liveName(g.getKey())).append(": ").append(wakes).append(" wake(s)\n");
            if (!sent.isEmpty()) {
                out.append("  by type: ").append(String.join(", ", sent)).append("\n");
            }
            Map<String, Integer> channels = byChannel.get(g.getKey());
            if (channels != null) {
                out.append("  by channel: ").append(channels.entrySet().stream()
                        .sorted((a, b) -> b.getValue() - a.getValue()).limit(12)
                        .map(c -> ("DM".equals(c.getKey()) ? "DM" : "#" + c.getKey()) + " " + c.getValue())
                        .collect(Collectors.joining(", "))).append("\n");
            }
            if (!avoided.isEmpty()) {
                out.append("  wakes avoided: ").append(String.join(", ", avoided)).append("\n");
            }
            Map<String, int[]> outcomes = outcomesByChannel.get(g.getKey());
            if (outcomes != null) {
                int acted = 0;
                int none = 0;
                for (int[] o : outcomes.values()) {
                    acted += o[0];
                    none += o[1];
                }
                out.append("  no reply or reaction from the bot within 10 min: ").append(none).append(" of ").append(acted + none)
                   .append(" message wake(s) (").append(Math.round(100.0 * none / Math.max(1, acted + none))).append("%)\n");
                if (none > 0) {
                    out.append("    by channel: ").append(outcomes.entrySet().stream()
                            .filter(c -> c.getValue()[1] > 0)
                            .sorted((a, b) -> b.getValue()[1] - a.getValue()[1]).limit(12)
                            .map(c -> ("DM".equals(c.getKey()) ? "DM" : "#" + c.getKey()) + " " + c.getValue()[1] + " of "
                                    + (c.getValue()[0] + c.getValue()[1]))
                            .collect(Collectors.joining(", "))).append("\n");
                }
            }
            if (!delivery.isEmpty() || outbox.size(g.getKey()) > 0) {
                out.append("  delivery problems: ").append(delivery.isEmpty() ? "none recorded" : String.join(", ", delivery))
                   .append("; waiting in the retry queue now: ").append(outbox.size(g.getKey())).append("\n");
            }
            int held = digest.size(g.getKey());
            if (held > 0) {
                out.append("  waiting for the next digest: ").append(held).append(" message(s)\n");
            }
        }
        return out.toString().stripTrailing();
    }

    /** Held join/leave events ride along with the next real push, then are cleared. */
    private String heldMemberEventsJson(String guildId) {
        List<HeldMemberEvents.Event> held = heldMemberEvents.drain(guildId);
        if (held.isEmpty()) {
            return "[]";
        }
        return held.stream().map(event -> {
            StringBuilder json = new StringBuilder("{\"type\":\"").append(escape(event.type())).append("\"");
            for (Map.Entry<String, Object> f : event.fields().entrySet()) {
                json.append(",\"").append(escape(f.getKey())).append("\":").append(jsonValue(f.getValue()));
            }
            return json.append("}").toString();
        }).collect(Collectors.joining(",", "[", "]"));
    }

    private String jsonValue(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Boolean || v instanceof Number) {
            return String.valueOf(v);
        }
        if (v instanceof java.util.Collection<?> c) {
            return c.stream().map(x -> "\"" + escape(String.valueOf(x)) + "\"")
                    .collect(Collectors.joining(",", "[", "]"));
        }
        return "\"" + escape(String.valueOf(v)) + "\"";
    }

    private HttpRequest post(Route route, String json) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(route.url()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (!route.secret().isEmpty()) {
            request.header(webhookSecretHeader, route.secret());
        }
        return request.build();
    }

    /** Server nickname when the sender has one there, else their display name. */
    private static String nameIn(Guild guild, InboxEntry e) {
        if (guild != null) {
            Member m = guild.getMemberById(e.userId());
            if (m != null && m.getNickname() != null && !m.getNickname().isBlank()) {
                return m.getNickname();
            }
        }
        return e.displayName();
    }

    /**
     * Pushes a non-message event (a channel or server change, or a reaction) to one server's agent. String values are quoted, Boolean and Number values are
     * written raw, a List becomes an array of strings, and null stays null. Does nothing for a
     * server without a webhook.
     */
    public void pushEvent(String guildId, String type, Map<String, Object> fields) {
        sendEvent(guildId, type, fields, List.of(), null);
    }

    /**
     * {@code messageIds}: channel messages this event delivers (a digest), marked handled once it
     * is accepted. {@code attention}: the label to use instead of the usual one for this event type.
     */
    private void sendEvent(String guildId, String type, Map<String, Object> fields, List<String> messageIds, String attention) {
        Route route = guildId == null ? null : routes.get(guildId);
        if (route == null) {
            return;
        }
        if (WakePolicy.holdMemberEvent(type)) {
            holdMemberEvent(guildId, type, fields);
            return;
        }
        count(guildId, null, type);
        String body = eventBodyWith(guildId, type, fields, nextSeq(guildId), heldJson(guildId), attention);
        Delivery d = new Delivery(route, body + ",\"isRetry\":false}", body + ",\"isRetry\":true}",
                type + " -> " + liveName(guildId), List.of(), messageIds, type, guildId, null, null);
        try {
            sendWebhook(d, 1);
        } catch (Exception ex) {
            System.err.println("Message webhook: failed to send " + type + " to " + liveName(guildId) + ": " + ex.getMessage());
            giveUpOrQueue(d, true);
        }
    }

    /** An event's JSON without its closing brace, so isRetry can be added per attempt. */
    private String eventBodyWith(String guildId, String type, Map<String, Object> fields, long seq, String heldJson,
                                 String attention) {
        StringBuilder json = new StringBuilder("{")
                .append("\"type\":\"").append(escape(type)).append("\",")
                .append("\"wakeId\":\"").append(escape(guildId)).append("-").append(seq).append("\",")
                .append("\"wakeSeq\":").append(seq).append(",")
                .append("\"attention\":\"").append(attention != null ? attention : WakeLabels.eventAttention(type)).append("\",")
                .append("\"routedGuildId\":\"").append(escape(guildId)).append("\",")
                .append("\"routedGuildName\":\"").append(escape(liveName(guildId))).append("\",")
                .append("\"at\":\"").append(escape(compact.time(OffsetDateTime.now()))).append("\"");
        for (Map.Entry<String, Object> f : fields.entrySet()) {
            json.append(",\"").append(escape(f.getKey())).append("\":").append(jsonValue(f.getValue()));
        }
        return json.append(",\"heldMemberEvents\":").append(heldJson).toString();
    }

    /** Inbox IDs a batch covers: only DMs live in the inbox, channel messages do not. */
    private static List<String> inboxIds(Batch batch, List<InboxEntry> entries) {
        return batch.place.channelId() == null ? entries.stream().map(InboxEntry::messageId).toList() : List.of();
    }

    /** A failure worth trying again later: the receiver was unreachable, overloaded or erroring, not rejecting the payload. */
    static boolean retriable(int status) {
        return status >= 500 || status == 429 || status == 408;
    }

    /**
     * Sends one webhook request. A network failure, a 5xx, a 429 or a 408 is retried once after
     * {@link #WEBHOOK_RETRY_DELAY}; if that fails too the push goes to the wake queue and is
     * tried again for up to an hour. Any other 4xx means the receiver rejected the payload, so
     * it is logged with the response body and not retried.
     */
    private void sendWebhook(Delivery d, int attempt) {
        httpClient.sendAsync(post(d.route(), attempt == 1 ? d.body() : d.retryBody()), HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    int status = response.statusCode();
                    if (status < 300) {
                        delivered(d);
                        return;
                    }
                    if (retriable(status) && attempt == 1) {
                        System.err.println("Message webhook returned HTTP " + status + " for " + d.label() + "; retrying once");
                        retryWebhook(d);
                        return;
                    }
                    recordFailure(d.guildId(), "HTTP " + status);
                    String body = response.body() == null ? "" : response.body().strip();
                    if (body.length() > 500) {
                        body = body.substring(0, 500) + "...";
                    }
                    System.err.println("Message webhook returned HTTP " + status + " for " + d.label()
                            + (attempt > 1 ? " (after retry)" : "")
                            + (body.isEmpty() ? "" : ": " + body));
                    giveUpOrQueue(d, retriable(status));
                })
                .exceptionally(ex -> {
                    if (attempt == 1) {
                        System.err.println("Message webhook delivery failed for " + d.label() + ": "
                                + ex.getMessage() + "; retrying once");
                        retryWebhook(d);
                    } else {
                        recordFailure(d.guildId(), String.valueOf(ex.getMessage()));
                        System.err.println("Message webhook delivery failed for " + d.label()
                                + " after retry: " + ex.getMessage());
                        giveUpOrQueue(d, true);
                    }
                    return null;
                });
    }

    /** An agent accepted the push. */
    private void delivered(Delivery d) {
        // Delivered to an agent: these DMs no longer need the fallback sweep.
        markRead(d.inboxIds());
        if (!"message_edited".equals(d.type())) {
            wakeFilter.markHandled(d.messageIds());
        }
        consecutiveFailures.remove(d.guildId());
        if (d.placeId() != null && ("channel_message".equals(d.type()) || "dm_received".equals(d.type()))) {
            outcomes.noteWake(d.guildId(), d.channelLabel(), d.placeId(), System.currentTimeMillis());
        }
    }

    /** The retry carries isRetry:true so a receiver that already handled the first attempt can skip it. */
    private void retryWebhook(Delivery d) {
        CompletableFuture.delayedExecutor(WEBHOOK_RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> sendWebhook(d, 2));
    }

    /**
     * A push failed for now. If trying later can help, it goes to the wake queue (kept on disk,
     * retried for up to an hour); otherwise, or when the queue cannot take it, it is given up.
     */
    private void giveUpOrQueue(Delivery d, boolean worthRetrying) {
        if (worthRetrying && outbox.add(d.guildId(), d.type(), d.label(), d.retryBody(), d.inboxIds(), d.messageIds(),
                System.currentTimeMillis())) {
            count(d.guildId(), null, "delivery_queued");
            System.err.println("Message webhook: " + d.label() + " queued for later delivery (" + outbox.size() + " waiting)");
            return;
        }
        count(d.guildId(), null, "delivery_dropped");
        noteDeliveryFailure(d.type(), d.messageIds());
    }

    /** Tries the queued pushes that are due; gives up the ones that have waited more than an hour. */
    private void drainOutbox() {
        drainOutbox(System.currentTimeMillis());
    }

    /** {@code now} is a parameter so a test can move the clock past the retry delay. */
    void drainOutbox(long now) {
        for (WakeOutbox.Item item : outbox.takeDue(now, 5)) {
            Route route = routes.get(item.guildId);
            if (route == null || WakeOutbox.expired(item, now)) {
                outbox.dropped(item);
                count(item.guildId, null, "delivery_dropped");
                noteDeliveryFailure(item.type, item.messageIds);
                System.err.println("Message webhook: gave up on " + item.label + " after "
                        + ((now - item.createdAt) / 60_000) + " min in the queue");
                continue;
            }
            String body = WakeOutbox.lateBody(item.body, (now - item.createdAt) / 1000);
            httpClient.sendAsync(post(route, body), HttpResponse.BodyHandlers.ofString())
                    .thenAccept(response -> {
                        if (response.statusCode() < 300) {
                            outbox.delivered(item);
                            markRead(item.inboxIds);
                            if (!"message_edited".equals(item.type)) {
                                wakeFilter.markHandled(item.messageIds);
                            }
                            consecutiveFailures.remove(item.guildId);
                            count(item.guildId, null, "delivery_late");
                            System.out.println("Message webhook: delivered " + item.label + " from the queue, "
                                    + ((System.currentTimeMillis() - item.createdAt) / 1000) + "s late");
                        } else if (retriable(response.statusCode())) {
                            outbox.failed(item, System.currentTimeMillis());
                            recordFailure(item.guildId, "HTTP " + response.statusCode());
                        } else {
                            outbox.dropped(item);
                            count(item.guildId, null, "delivery_dropped");
                            noteDeliveryFailure(item.type, item.messageIds);
                            System.err.println("Message webhook returned HTTP " + response.statusCode() + " for queued " + item.label + "; not retried");
                        }
                    })
                    .exceptionally(ex -> {
                        outbox.failed(item, System.currentTimeMillis());
                        recordFailure(item.guildId, String.valueOf(ex.getMessage()));
                        return null;
                    });
        }
    }

    /** How many pushes are waiting in the retry queue for this server (all servers when null). */
    public int queuedWakes(String guildId) {
        return guildId == null ? outbox.size() : outbox.size(guildId);
    }

    // ---- digest, quiet hours, options, test ping ----

    private static final int DIGEST_LINES_IN_PUSH = 80;
    private static final int DIGEST_TEXT_LIMIT = 300;

    private void releaseDueDigests() {
        releaseDueDigests(System.currentTimeMillis());
    }

    /** {@code now} is a parameter so a test can move the clock to the next digest time. */
    void releaseDueDigests(long now) {
        for (String guildId : digest.dueGuilds(now)) {
            releaseDigest(guildId);
        }
    }

    /**
     * Sends everything held for this server's digest as one wake. Messages that would have been
     * "respond" wakes (fast channels such as attendance, or ones that look addressed to the bot)
     * go in {@code needsHandling} and make the whole digest {@code attention: respond}; ordinary
     * talk goes in {@code messages}. When there is more than fits, the ones that need handling
     * are kept and the oldest ordinary ones are left out.
     */
    private void releaseDigest(String guildId) {
        List<WakeDigest.Line> lines = new ArrayList<>(digest.take(guildId));
        if (lines.isEmpty()) {
            return;
        }
        lines.sort((a, b) -> Long.compare(a.at(), b.at()));
        Map<String, Integer> perChannel = new LinkedHashMap<>();
        List<WakeDigest.Line> respond = new ArrayList<>();
        List<WakeDigest.Line> ordinary = new ArrayList<>();
        for (WakeDigest.Line l : lines) {
            perChannel.merge("#" + l.channelName() + " (" + l.channelId() + ")", 1, Integer::sum);
            (l.respond() ? respond : ordinary).add(l);
        }
        int omitted = 0;
        if (respond.size() > DIGEST_LINES_IN_PUSH) {
            omitted += respond.size() - DIGEST_LINES_IN_PUSH;
            respond = respond.subList(respond.size() - DIGEST_LINES_IN_PUSH, respond.size());
        }
        int room = DIGEST_LINES_IN_PUSH - respond.size();
        if (ordinary.size() > room) {
            omitted += ordinary.size() - room;
            ordinary = ordinary.subList(ordinary.size() - room, ordinary.size());
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("messageCount", lines.size());
        f.put("needsHandlingCount", (int) lines.stream().filter(WakeDigest.Line::respond).count());
        f.put("heldSince", compact.time(OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(lines.get(0).at()), compact.zone())));
        f.put("channels", perChannel.entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).toList());
        f.put("needsHandling", respond.stream().map(this::digestText).toList());
        f.put("messages", ordinary.stream().map(this::digestText).toList());
        f.put("omitted", omitted);
        f.put("note", "These messages did not wake you when they were posted (digest channel or quiet hours). "
                + (respond.isEmpty() ? "Nothing here was addressed to the bot or urgent: those woke you at the time. "
                        : "needsHandling holds posts from time-critical channels (attendance, shift swaps, delivery issues) "
                                + "or ones that look addressed to you: handle each as you would a normal wake. messages is ordinary talk. ")
                + (omitted > 0 ? "The oldest " + omitted + " are left out here: catch_up with this guildId returns them. " : "")
                + "read_messages(around=id) shows any one in full.");
        sendEvent(guildId, "channel_digest", f, lines.stream().map(WakeDigest.Line::messageId).toList(),
                respond.isEmpty() ? null : "respond");
    }

    private String digestText(WakeDigest.Line l) {
        String text = l.text().length() > DIGEST_TEXT_LIMIT
                ? l.text().substring(0, DIGEST_TEXT_LIMIT) + " ...(+" + (l.text().length() - DIGEST_TEXT_LIMIT) + " chars)" : l.text();
        return "#" + l.channelName() + " " + compact.time(OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(l.at()), compact.zone()))
                + " " + l.from() + ": " + text.replace("\n", " ")
                + (l.files() > 0 ? " [" + l.files() + " file(s)]" : "") + (l.edited() ? " (edited)" : "")
                + " (id " + l.messageId() + ")";
    }

    /** This server's wake options (timezone, quiet hours, digest times, context size). */
    public WakeSettings settings() {
        return settings;
    }

    /** How many messages are waiting for this server's next digest, and when it is due (epoch millis, or null). */
    public int digestHeld(String guildId) {
        return digest.size(guildId);
    }

    public Long digestDueAt(String guildId) {
        return digest.dueAt(guildId);
    }

    /** Routed servers, as {guildId, name}, in DM priority order. */
    public List<String[]> routedServers() {
        List<String[]> out = new ArrayList<>();
        for (String id : dmPriority) {
            out.add(new String[] {id, liveName(id)});
        }
        return out;
    }

    /**
     * Sends a test event to one server's agent and reports what came back. It is a real wake:
     * the agent runs once, sees type test_ping, and has nothing to do.
     */
    public String testWebhook(String guildId, String note) {
        Route route = guildId == null ? null : routes.get(guildId.trim());
        if (route == null) {
            throw new IllegalArgumentException("That server has no agent webhook configured");
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("note", note == null || note.isBlank() ? "Connection test. No action needed." : note.strip());
        long seq = nextSeq(route.guildId());
        String body = eventBodyWith(route.guildId(), "test_ping", f, seq, "[],\"heldMessages\":[]", null) + ",\"isRetry\":false}";
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = httpClient.send(post(route, body), HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (response.statusCode() < 300) {
                return "The " + liveName(route.guildId()) + " agent's endpoint accepted the test (HTTP " + response.statusCode()
                        + ", " + ms + " ms, wake number " + seq + "). The agent was woken once with type test_ping.";
            }
            String text = response.body() == null ? "" : response.body().strip();
            return "The " + liveName(route.guildId()) + " agent's endpoint answered HTTP " + response.statusCode() + " after " + ms
                    + " ms" + (text.isEmpty() ? "." : ": " + (text.length() > 300 ? text.substring(0, 300) + "..." : text));
        } catch (Exception ex) {
            return "Could not reach the " + liveName(route.guildId()) + " agent's endpoint: " + ex.getMessage();
        }
    }

    // ---- wake numbers, heartbeat, outcomes ----

    /** The next wake number for this server. Numbers only go up, across restarts, so a receiver can spot a gap. */
    private synchronized long nextSeq(String guildId) {
        long next = wakeSeq.merge(guildId, 1L, Long::sum);
        if (seqFile != null) {
            try {
                List<String> lines = new ArrayList<>();
                for (Map.Entry<String, Long> e : wakeSeq.entrySet()) {
                    lines.add(e.getKey() + " " + e.getValue());
                }
                Path tmp = seqFile.resolveSibling(seqFile.getFileName() + ".tmp");
                Files.write(tmp, lines, StandardCharsets.UTF_8);
                Files.move(tmp, seqFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ex) {
                System.err.println("Could not save wake numbers to " + seqFile + ": " + ex.getMessage());
            }
        }
        return next;
    }

    private void loadSeq() {
        if (seqFile == null || !Files.exists(seqFile)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(seqFile, StandardCharsets.UTF_8)) {
                String[] f = line.trim().split("\\s+");
                if (f.length == 2) {
                    wakeSeq.put(f[0], Long.parseLong(f[1]));
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load wake numbers from " + seqFile + ": " + ex.getMessage());
        }
    }

    private long readHeartbeat() {
        if (heartbeatFile == null || !Files.exists(heartbeatFile)) {
            return 0;
        }
        try {
            return Long.parseLong(Files.readString(heartbeatFile, StandardCharsets.UTF_8).trim());
        } catch (Exception ex) {
            return 0;
        }
    }

    private void writeHeartbeat() {
        if (heartbeatFile == null) {
            return;
        }
        try {
            Files.writeString(heartbeatFile, String.valueOf(System.currentTimeMillis()), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // a missed heartbeat only widens the window looked at after the next restart
        }
    }

    /** Runs a background job without letting one failure stop its schedule. */
    private static void quietly(String what, Runnable job) {
        try {
            job.run();
        } catch (Throwable t) {
            System.err.println("Background job '" + what + "' failed: " + t.getMessage());
        }
    }

    private void settleOutcomes() {
        for (WakeOutcomes.Result r : outcomes.settle(System.currentTimeMillis())) {
            count(r.guildId(), r.channelLabel(), r.acted() ? "outcome_acted" : "outcome_none");
        }
    }

    /**
     * Counts a push that failed for good. After several in a row for one server, DMs the alert
     * user (at most once an hour per server) so a dead agent webhook does not go unnoticed.
     */
    private void recordFailure(String routeGuildId, String reason) {
        if (routeGuildId == null) {
            return;
        }
        int failures = consecutiveFailures.merge(routeGuildId, 1, Integer::sum);
        if (failures < FAILURES_BEFORE_ALERT || alertUserId.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastAlertAt.get(routeGuildId);
        if (last != null && now - last < ALERT_INTERVAL_MILLIS) {
            return;
        }
        lastAlertAt.put(routeGuildId, now);
        String text = "Heads up: the last " + failures + " pushes to the " + liveName(routeGuildId)
                + " agent failed (" + reason + "). Messages there are not reaching the agent in real time."
                + " They are queued and retried for up to an hour (" + outbox.size(routeGuildId) + " waiting now);"
                + " DMs also stay in the inbox.";
        try {
            jda.retrieveUserById(alertUserId)
                    .flatMap(User::openPrivateChannel)
                    .flatMap(channel -> channel.sendMessage(text))
                    .queue(null, err -> System.err.println("Webhook failure alert could not be sent: " + err.getMessage()));
        } catch (Exception ex) {
            System.err.println("Webhook failure alert could not be sent: " + ex.getMessage());
        }
    }

    // ---- persistence (one entry per line, fields tab-separated, free text base64-encoded) ----

    private static final String FILE_HEADER = "# discord-mcp dm inbox v1";

    /** Must be called with the inbox lock held. Failures are logged, never thrown: the inbox keeps working in memory. */
    private void saveInbox() {
        if (inboxFile == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>(inbox.size() + 1);
            lines.add(FILE_HEADER);
            for (InboxEntry e : inbox) {
                lines.add(String.join("\t",
                        e.messageId(),
                        e.userId(),
                        b64(e.username()),
                        b64(e.displayName()),
                        e.receivedAt().toString(),
                        e.unread() ? "1" : "0",
                        b64(e.content()),
                        e.attachmentUrls().stream().map(DmInboxService::b64).collect(Collectors.joining(","))));
            }
            Path parent = inboxFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = inboxFile.resolveSibling(inboxFile.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, inboxFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save DM inbox to " + inboxFile + ": " + ex.getMessage());
        }
    }

    private void loadInbox() {
        if (inboxFile == null || !Files.exists(inboxFile)) {
            return;
        }
        int loaded = 0;
        try {
            for (String line : Files.readAllLines(inboxFile, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t", -1);
                if (f.length < 8) {
                    continue;
                }
                List<String> attachments = f[7].isEmpty()
                        ? List.of()
                        : Arrays.stream(f[7].split(",")).map(DmInboxService::unb64).toList();
                synchronized (inbox) {
                    inbox.addLast(new InboxEntry(f[0], f[1], unb64(f[2]), unb64(f[3]),
                            OffsetDateTime.parse(f[4]), unb64(f[6]), attachments, "1".equals(f[5])));
                    while (inbox.size() > MAX_INBOX_SIZE) {
                        inbox.removeFirst();
                    }
                }
                loaded++;
            }
            System.out.println("Loaded " + loaded + " DM(s) into the inbox from " + inboxFile);
        } catch (Exception ex) {
            System.err.println("Could not load DM inbox from " + inboxFile + ": " + ex.getMessage());
        }
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private static String jsonOrNull(String s) {
        return s == null ? "null" : "\"" + escape(s) + "\"";
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
