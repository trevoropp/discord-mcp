package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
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
import java.util.Comparator;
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
 * A delivery that fails with a network error or a 5xx is retried once after a short delay; a 4xx
 * is not retried, but the response body is logged so the rejection can be diagnosed.
 *
 * Bursts are coalesced: the first message from a sender starts a hold of
 * {@code WEBHOOK_COALESCE_SECONDS} (default 45, 0 disables), and anything more they send in that
 * window, including edits to held messages, goes out in the same push with {@code content} joined
 * by newlines and {@code messageIds}/{@code messageCount} listing what it covers. Messages that
 * @mention the bot skip the hold. Held messages are flushed on shutdown.
 *
 * The set of watched channels is editable at runtime ({@link #setWatch}) and saved to disk;
 * {@code WEBHOOK_CHANNEL_IDS} only seeds it. Ordinary watched-channel messages that are not
 * DMs, mentions, replies to the bot, or urgent are held with the batched quiet/max timers
 * ({@code WEBHOOK_BATCH_QUIET_SECONDS} default 120, {@code WEBHOOK_BATCH_MAX_SECONDS} default 300)
 * even when the stored watch mode is still {@code fast}, so the hold applies without a live
 * watch-mode change. DMs keep the per-sender coalesce hold. @mentions, replies to the bot,
 * urgent keywords, and approve/decline reactions still wake at once; any held channel batch
 * for that server is flushed with that wake. Member join and leave events are kept but held
 * until the next real push. Threads follow their parent channel. A message with an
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
                    + (batchQuietMillis / 1000) + "s, max " + (batchMaxMillis / 1000) + "s)"
                    + (urgentPattern == null ? "; urgent keywords off" : "; urgent keywords on")
                    + "; DM priority " + this.dmPriority.stream().map(id -> routes.get(id).guildName()).collect(Collectors.joining(" > "))
                    + (this.dmOverrides.isEmpty() ? "" : "; " + this.dmOverrides.size() + " DM override(s)")
                    + (coalesceMillis > 0 ? "; coalescing bursts over " + (coalesceMillis / 1000.0) + "s" : "; no coalescing"));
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
    private String urgentKeyword(String text) {
        if (urgentPattern == null || text == null || text.isBlank()) {
            return null;
        }
        java.util.regex.Matcher m = urgentPattern.matcher(text);
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    private String liveName(String guildId) {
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
                watched.put(f[0], f.length > 1 && MODE_BATCHED.equals(f[1]) ? MODE_BATCHED : MODE_FAST);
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
        Message message = event.getMessage();
        User author = message.getAuthor();
        if (author.isBot() || author.getIdLong() == jda.getSelfUser().getIdLong()) {
            return;
        }
        InboxEntry entry = toEntry(message);

        if (message.getChannelType() == ChannelType.PRIVATE) {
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
            queueDm("dm_received", author, entry, urgentKeyword(entry.content()));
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
        if (!WakePolicy.shouldForwardChannelMessage(mode != null, mention, replyToBot, urgent)) {
            return;
        }
        if (!wakeFilter.claimOriginal(entry.messageId())) {
            return; // duplicate delivery of a channel message already queued or handled
        }
        wakeFilter.remember(entry.messageId(), entry.content(), entry.attachmentUrls());
        // Mentions, replies to the bot, and urgent keywords go out at once. Ordinary watched
        // messages use the batched quiet/max hold, including channels still stored as fast.
        boolean immediate = WakePolicy.immediateChannelWake(mention, replyToBot, urgent);
        boolean holdAsChannelBatch = WakePolicy.holdOrdinaryWatchedMessage(mode != null, mention, replyToBot, urgent);
        Place place = placeOf(message);
        queueForWebhook("channel_message", entry, message.getGuild().getId(), memberGuildIds(author),
                place, immediate, holdAsChannelBatch, keyword);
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
                keyword != null, false, keyword);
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
                return; // embed unfurl, pin, or other update that did not change the channel message
            }
            wakeFilter.remember(edited.messageId(), edited.content(), edited.attachmentUrls());
            String channelId = message.getChannel().getId();
            if (!updatePendingIfHeld("channel_message", edited, channelId)) {
                queueForWebhook("message_edited", edited, message.getGuild().getId(), memberGuildIds(author),
                        placeOf(message), false, false, null);
            }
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
    }

    /**
     * Lists DMs the bot has received. By default returns only unread ones and marks them read.
     */
    @Tool(name = "check_dm_inbox", description = "List direct messages sent to the bot. A DM is marked read automatically once its webhook push is accepted by an agent or the bot replies to that user, so unread means no agent has received it yet. Returns unread DMs by default and marks them as read, so each call shows what still needs attention. Use this to find out who has messaged the bot, then reply with send_private_message using the sender's user ID. Output is compact: one line per DM with local time, name, user ID, [unread] flag and text. The inbox is saved to disk and survives bot restarts and redeploys; it keeps the most recent " + MAX_INBOX_SIZE + " DMs (roughly two weeks), oldest dropped first.")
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

    /**
     * Lists the users the bot currently has a DM conversation open with.
     */
    @Tool(name = "list_dm_conversations", description = "List users the bot has an open DM conversation with, newest activity first. Only conversations seen since the bot last started are included.")
    public String listDmConversations() {
        List<PrivateChannel> channels = jda.getPrivateChannels().stream()
                .filter(c -> c.getUser() != null)
                .sorted(Comparator.comparingLong(PrivateChannel::getLatestMessageIdLong).reversed())
                .toList();
        if (channels.isEmpty()) {
            return "No DM conversations known since the bot started.";
        }
        String body = channels.stream()
                .map(c -> {
                    User u = c.getUser();
                    return String.format("- user ID: %s | username: %s | display name: %s",
                            u.getId(), u.getName(), u.getGlobalName() != null ? u.getGlobalName() : "(none)");
                })
                .collect(Collectors.joining("\n"));
        return "**" + channels.size() + " DM conversation(s):**\n" + body;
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
        final String urgentKeyword;
        final long firstAt = System.currentTimeMillis();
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
                                 Place place, boolean immediate, boolean perChannel, String keyword) {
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
            }
            entries.add(e);
            flushChannelHolds(guildId, place.channelId());
            forwardToWebhook(new Batch(type, route, guildId, memberGuildIds, place, batched, keyword), entries, false);
            return;
        }
        String key = perChannel ? channelKey(place.channelId()) : senderKey(type, e.userId(), place.channelId());
        synchronized (pending) {
            Batch batch = pending.get(key);
            if (batch == null) {
                batch = new Batch(type, route, guildId, memberGuildIds, place, perChannel, keyword);
                pending.put(key, batch);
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
            if (perChannel) {
                // Restart the quiet timer on every message, capped by the max hold from the first one.
                if (batch.timer != null) {
                    batch.timer.cancel(false);
                }
                long sinceFirst = System.currentTimeMillis() - batch.firstAt;
                long wait = Math.max(0, Math.min(batchQuietMillis, batchMaxMillis - sinceFirst));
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
            if (!expected.perChannel) {
                // A DM or edit wake should not leave ordinary channel messages sitting past it.
                flushChannelHolds(expected.guildId, expected.place.channelId());
            }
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

    /**
     * Sends every held ordinary channel batch for this server, except {@code exceptChannelId}.
     * Used when an immediate event arrives so held work is not delayed past that wake.
     */
    private void flushChannelHolds(String guildId, String exceptChannelId) {
        List<Batch> toSend = new ArrayList<>();
        synchronized (pending) {
            List<String> keys = new ArrayList<>(pending.keySet());
            for (String key : keys) {
                Batch batch = pending.get(key);
                if (batch == null || !batch.perChannel || !guildId.equals(batch.guildId)) {
                    continue;
                }
                if (exceptChannelId != null && exceptChannelId.equals(batch.place.channelId())) {
                    continue;
                }
                pending.remove(key);
                if (batch.timer != null) {
                    batch.timer.cancel(false);
                }
                toSend.add(batch);
            }
        }
        for (Batch batch : toSend) {
            if (!batch.entries.isEmpty()) {
                forwardToWebhook(batch, batch.entries, false);
            }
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
        scheduler.shutdownNow();
    }

    /**
     * Builds and sends one webhook call for one or more messages from the same sender. The payload
     * keeps the single-message fields (messageId and receivedAt are the first message's, content is
     * all messages joined by newlines) and adds messageIds and messageCount.
     */
    private void forwardToWebhook(Batch batch, List<InboxEntry> entries, boolean sync) {
        InboxEntry first = entries.get(0);
        String label = batch.type + " " + first.messageId() + (entries.size() > 1 ? " (+" + (entries.size() - 1) + ")" : "")
                + " -> " + liveName(batch.guildId);
        String routeId = batch.guildId;
        String heldJson = heldMemberEventsJson(batch.guildId);
        if (sync) {
            // Shutdown flush: no time for a context fetch, send what we have.
            HttpRequest request = buildRequest(batch, entries, "[]", heldJson, false);
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 300) {
                    markRead(inboxIds(batch, entries));
                    if (!"message_edited".equals(batch.type)) {
                        wakeFilter.markHandled(messageIds(entries));
                    }
                } else {
                    System.err.println("Message webhook returned HTTP " + response.statusCode() + " for " + label + " during shutdown flush");
                    noteDeliveryFailure(batch.type, entries);
                }
            } catch (Exception ex) {
                System.err.println("Message webhook delivery failed for " + label + " during shutdown flush: " + ex.getMessage());
                noteDeliveryFailure(batch.type, entries);
            }
            return;
        }
        // Fetch the last few messages of the conversation (before this batch) so the agent can
        // usually reply without a read_private_messages / read_messages round trip.
        RestAction<MessageHistory> history;
        if (batch.place.channelId() == null) {
            history = jda.openPrivateChannelById(first.userId())
                    .flatMap(pc -> pc.getHistoryBefore(first.messageId(), CONTEXT_MESSAGES));
        } else {
            MessageChannel channel = jda.getChannelById(MessageChannel.class, batch.place.channelId());
            history = channel == null ? null : channel.getHistoryBefore(first.messageId(), CONTEXT_MESSAGES);
        }
        if (history == null) {
            sendWebhook(buildRequest(batch, entries, "[]", heldJson, false), buildRequest(batch, entries, "[]", heldJson, true),
                    label, 1, inboxIds(batch, entries), messageIds(entries), batch.type, routeId);
            return;
        }
        history.queue(
                h -> {
                    String ctx = recentMessagesJson(h.getRetrievedHistory());
                    sendWebhook(buildRequest(batch, entries, ctx, heldJson, false), buildRequest(batch, entries, ctx, heldJson, true),
                            label, 1, inboxIds(batch, entries), messageIds(entries), batch.type, routeId);
                },
                err -> {
                    System.err.println("Message webhook: could not fetch context for " + label + ": " + err.getMessage() + "; sending without it");
                    sendWebhook(buildRequest(batch, entries, "[]", heldJson, false), buildRequest(batch, entries, "[]", heldJson, true),
                            label, 1, inboxIds(batch, entries), messageIds(entries), batch.type, routeId);
                });
    }

    private static List<String> messageIds(List<InboxEntry> entries) {
        return entries.stream().map(InboxEntry::messageId).toList();
    }

    /**
     * After a push fails for good: an original message may be claimed again if Discord
     * redelivers it; an edit drops its snapshot so a later copy of that correction is pushed.
     */
    private void noteDeliveryFailure(String type, List<InboxEntry> entries) {
        List<String> ids = messageIds(entries);
        if ("message_edited".equals(type)) {
            for (InboxEntry e : entries) {
                wakeFilter.forgetSnapshot(e.messageId());
            }
            return;
        }
        wakeFilter.releaseFailed(ids);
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
                        + "\"text\":\"" + escape(m.getContentDisplay()) + "\","
                        + "\"attachments\":[" + m.getAttachments().stream()
                                .map(a -> "\"" + escape(a.getFileName()) + "\"").collect(Collectors.joining(",")) + "]"
                        + "}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    /**
     * Builds one webhook request. The payload keeps the single-message fields (messageId and
     * receivedAt are the first message's, content is all messages joined by newlines) and adds
     * messageIds, messageCount, sender details for the routed server, recentMessages, and isRetry.
     */
    private HttpRequest buildRequest(Batch batch, List<InboxEntry> entries, String recentMessagesJson,
                                     String heldMemberEventsJson, boolean isRetry) {
        InboxEntry first = entries.get(0);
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
                + "\"isRetry\":" + isRetry + ","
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
                + "\"heldMemberEvents\":" + heldMemberEventsJson
                + "}";
        return post(batch.route, json);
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
        Route route = guildId == null ? null : routes.get(guildId);
        if (route == null) {
            return;
        }
        if (WakePolicy.holdMemberEvent(type)) {
            holdMemberEvent(guildId, type, fields);
            return;
        }
        // An immediate directory event should not leave ordinary channel holds waiting past it.
        flushChannelHolds(guildId, null);
        String heldJson = heldMemberEventsJson(guildId);
        StringBuilder json = new StringBuilder("{")
                .append("\"type\":\"").append(escape(type)).append("\",")
                .append("\"routedGuildId\":\"").append(escape(guildId)).append("\",")
                .append("\"routedGuildName\":\"").append(escape(liveName(guildId))).append("\",")
                .append("\"at\":\"").append(escape(compact.time(OffsetDateTime.now()))).append("\"");
        for (Map.Entry<String, Object> f : fields.entrySet()) {
            json.append(",\"").append(escape(f.getKey())).append("\":");
            Object v = f.getValue();
            if (v == null) {
                json.append("null");
            } else if (v instanceof Boolean || v instanceof Number) {
                json.append(v);
            } else if (v instanceof java.util.Collection<?> c) {
                json.append(c.stream().map(x -> "\"" + escape(String.valueOf(x)) + "\"").collect(Collectors.joining(",", "[", "]")));
            } else {
                json.append("\"").append(escape(String.valueOf(v))).append("\"");
            }
        }
        String body = json.append(",\"heldMemberEvents\":").append(heldJson).toString();
        try {
            sendWebhook(post(route, body + ",\"isRetry\":false}"), post(route, body + ",\"isRetry\":true}"),
                    type + " -> " + liveName(guildId), 1, List.of(), List.of(), type, guildId);
        } catch (Exception ex) {
            System.err.println("Message webhook: failed to send " + type + " to " + liveName(guildId) + ": " + ex.getMessage());
        }
    }

    /**
     * Sends one webhook request. A network failure or a 5xx is retried once after
     * {@link #WEBHOOK_RETRY_DELAY}; a 4xx means the receiver rejected the payload, so it is
     * logged with the response body and not retried.
     */
    /** Inbox IDs a batch covers: only DMs live in the inbox, channel messages do not. */
    private static List<String> inboxIds(Batch batch, List<InboxEntry> entries) {
        return batch.place.channelId() == null ? entries.stream().map(InboxEntry::messageId).toList() : List.of();
    }

    private void sendWebhook(HttpRequest request, HttpRequest retryRequest, String label, int attempt,
                             List<String> inboxIds, List<String> messageIds, String type, String routeGuildId) {
        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    int status = response.statusCode();
                    if (status < 300) {
                        // Delivered to an agent: these DMs no longer need the fallback sweep.
                        markRead(inboxIds);
                        if (!"message_edited".equals(type)) {
                            wakeFilter.markHandled(messageIds);
                        }
                        consecutiveFailures.remove(routeGuildId);
                        return;
                    }
                    if (status >= 500 && attempt == 1) {
                        System.err.println("Message webhook returned HTTP " + status + " for " + label
                                + "; retrying once");
                        retryWebhook(retryRequest, label, inboxIds, messageIds, type, routeGuildId);
                        return;
                    }
                    recordFailure(routeGuildId, "HTTP " + status);
                    if (!messageIds.isEmpty()) {
                        if ("message_edited".equals(type)) {
                            messageIds.forEach(wakeFilter::forgetSnapshot);
                        } else {
                            wakeFilter.releaseFailed(messageIds);
                        }
                    }
                    String body = response.body() == null ? "" : response.body().strip();
                    if (body.length() > 500) {
                        body = body.substring(0, 500) + "...";
                    }
                    System.err.println("Message webhook returned HTTP " + status + " for " + label
                            + (attempt > 1 ? " (after retry)" : "")
                            + (body.isEmpty() ? "" : ": " + body));
                })
                .exceptionally(ex -> {
                    if (attempt == 1) {
                        System.err.println("Message webhook delivery failed for " + label + ": "
                                + ex.getMessage() + "; retrying once");
                        retryWebhook(retryRequest, label, inboxIds, messageIds, type, routeGuildId);
                    } else {
                        recordFailure(routeGuildId, String.valueOf(ex.getMessage()));
                        if (!messageIds.isEmpty()) {
                            if ("message_edited".equals(type)) {
                                messageIds.forEach(wakeFilter::forgetSnapshot);
                            } else {
                                wakeFilter.releaseFailed(messageIds);
                            }
                        }
                        System.err.println("Message webhook delivery failed for " + label
                                + " after retry: " + ex.getMessage());
                    }
                    return null;
                });
    }

    /** The retry carries isRetry:true so a receiver that already handled the first attempt can skip it. */
    private void retryWebhook(HttpRequest retryRequest, String label, List<String> inboxIds,
                              List<String> messageIds, String type, String routeGuildId) {
        CompletableFuture.delayedExecutor(WEBHOOK_RETRY_DELAY.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> sendWebhook(retryRequest, retryRequest, label, 2, inboxIds, messageIds, type, routeGuildId));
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
                + " DMs stay in the inbox and channel messages can still be swept.";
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
