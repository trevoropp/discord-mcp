package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.messages.MessagePoll;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.utils.messages.MessagePollBuilder;
import net.dv8tion.jda.api.utils.messages.MessagePollData;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Structured answers instead of free text. An agent posts a message with buttons, a short form,
 * or a draft for a person to approve; the click or submission comes back as an exact event
 * ({@code button_clicked}, {@code form_submitted}, {@code approval_resolved}) and is kept on
 * record, so {@code get_responses} can say who answered what and who has not.
 *
 * An approved draft is sent by the bot itself, exactly as written (or as the approver edited it),
 * with no further agent run. Native Discord polls are here too. Prompts and their answers are
 * saved next to the DM inbox.
 */
@Service
public class InteractionService extends ListenerAdapter implements DisposableBean {

    private static final int MAX_PROMPTS = 3000;

    private record Click(String userId, String label, OffsetDateTime at, String extra) {}

    private static final class Prompt {
        String id;
        String kind; // buttons, approval, form
        String guildId; // server whose agent hears about answers; "-" when none
        String channelId;
        String messageId;
        String dmUserId; // set when the prompt was sent as a DM
        List<String> labels = new ArrayList<>();
        String who; // anyone, approvers, or comma-separated user IDs
        boolean once;
        OffsetDateTime at;
        boolean resolved;
        Map<String, String> data = new LinkedHashMap<>();
        List<Click> clicks = new ArrayList<>();
    }

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmInboxService inbox;
    private final ServerDirectoryService directory;
    private final MessageService messages;
    private final UserService users;
    private final ChannelFinder channelFinder;
    private final Path file;
    private final Map<String, Prompt> prompts = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "interaction-worker");
        t.setDaemon(true);
        return t;
    });

    public InteractionService(JDA jda,
                              CompactFormatter compact,
                              DmInboxService inbox,
                              ServerDirectoryService directory,
                              MessageService messages,
                              UserService users,
                              ChannelFinder channelFinder,
                              @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.inbox = inbox;
        this.directory = directory;
        this.messages = messages;
        this.users = users;
        this.channelFinder = channelFinder;
        this.file = inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("interactions.txt");
        load();
        jda.addEventListener(this);
        System.out.println("Interactions: " + prompts.size() + " prompt(s) on record");
    }

    // ---- helpers ----

    private String newId() {
        byte[] b = new byte[5];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private MessageChannel channelOrDm(String channelId, String userId) {
        if (channelId != null && !channelId.isBlank()) {
            // A server channel only: a DM is reached with userId, so the checks on outgoing DMs always apply.
            return channelFinder.require(channelId);
        }
        if (userId != null && !userId.isBlank()) {
            return jda.retrieveUserById(userId.trim()).complete().openPrivateChannel().complete();
        }
        throw new IllegalArgumentException("Give channelId, or userId for a DM");
    }

    private String routeGuild(MessageChannel channel, String dmUserId) {
        if (channel instanceof GuildChannel g) {
            return g.getGuild().getId();
        }
        if (dmUserId != null) {
            try {
                String routed = inbox.dmRouteGuildId(jda.retrieveUserById(dmUserId).complete());
                return routed == null ? "-" : routed;
            } catch (Exception ex) {
                return "-";
            }
        }
        return "-";
    }

    private static List<String> labelsOf(String raw, int max) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String part : raw.split("[,|\\n]")) {
                String label = part.trim();
                if (!label.isEmpty()) {
                    out.add(label.length() > 80 ? label.substring(0, 80) : label);
                }
            }
        }
        if (out.isEmpty() || out.size() > max) {
            throw new IllegalArgumentException("Give 1 to " + max + " button labels, separated by commas");
        }
        return out;
    }

    private static Button button(String id, String label) {
        String l = label.toLowerCase();
        if (l.matches(".*\\b(approve|approved|yes|confirm|accept|acknowledge|agree|i can|cover|done|send)\\b.*")) {
            return Button.success(id, label);
        }
        if (l.matches(".*\\b(deny|denied|no|decline|reject|cancel|can't|cannot|stop)\\b.*")) {
            return Button.danger(id, label);
        }
        return Button.secondary(id, label);
    }

    private static String nameOf(User user, Member member) {
        if (member != null && member.getNickname() != null && !member.getNickname().isBlank()) {
            return member.getNickname();
        }
        return user.getGlobalName() != null ? user.getGlobalName() : user.getName();
    }

    private boolean allowed(Prompt p, User user, Member member) {
        if (p.who == null || p.who.equals("anyone")) {
            return true;
        }
        if (p.who.equals("approvers")) {
            return member != null && directory.isApprover(member);
        }
        for (String id : p.who.split(",")) {
            if (id.trim().equals(user.getId())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> eventFields(Prompt p, User user, Member member) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("promptId", p.id);
        f.put("owner", p.data.get("owner"));
        f.put("messageId", p.messageId);
        f.put("channelId", p.dmUserId == null ? p.channelId : null);
        String channelName = null;
        try {
            GuildChannel c = p.dmUserId == null ? jda.getGuildChannelById(p.channelId) : null;
            channelName = c == null ? null : c.getName();
        } catch (Exception ex) {
            channelName = null;
        }
        f.put("channelName", channelName);
        f.put("userId", user.getId());
        f.put("name", nameOf(user, member));
        f.put("roles", member == null ? List.of() : member.getRoles().stream().map(Role::getName).toList());
        f.put("isApprover", member != null && directory.isApprover(member));
        String text = p.data.getOrDefault("text", "");
        f.put("messageText", text.length() > 300 ? text.substring(0, 300) + "..." : text);
        return f;
    }

    private void push(Prompt p, String type, Map<String, Object> fields) {
        if (p.guildId == null || p.guildId.equals("-")) {
            return;
        }
        try {
            inbox.pushEvent(p.guildId, type, fields);
        } catch (Exception ex) {
            System.err.println("Could not push " + type + ": " + ex.getMessage());
        }
    }

    private String stamp() {
        return compact.time(OffsetDateTime.now());
    }

    // ---- tools ----

    @Tool(name = "send_buttons", description = "Post a message with buttons, so people answer with one tap and you get an exact answer instead of free text to interpret. Good for: a yes/no, picking an option, 'I can cover', acknowledging an announcement. Give channelId (or userId for a DM), the message, and buttons as comma-separated labels (up to 5). who limits who may answer: anyone (default), approvers (Full Access, admins and listed approvers), or comma-separated user IDs. once=true (the default) takes the first answer, shows who chose what on the message and removes the buttons; once=false lets everyone answer, each person's latest answer is kept, and the buttons stay. Each answer reaches the server's agent as a button_clicked event (label, who, roles), and get_responses lists all answers and who has not answered. @Name, @Role and #channel in the message become real tags. To ask several people the same thing privately, give userIds instead of channelId or userId: each person gets the buttons by DM as one shared question, and with once=true the first tap on any copy settles it (a shift to cover, a route to claim): every other copy is closed and its buttons are removed. By default the others are only told it has been filled, not who took it (closedText changes the wording; showNames=true shows the name). slots lets more than one person take it: with slots=3 the first three taps each get a place and it closes after the third, so several open seats need only one message per person. dryRun=true with userIds lists who would get it and sends nothing; use it before a large send. Pass owner (your agent name) when several agents share a server; it comes back in the event. A DM with buttons passes the same checks as send_private_message: someone the roster marks as terminated, resigned or do_not_dm is not sent it; maxContacts skips anyone who has already had that many unprompted DMs today; and during the server's DM quiet hours it is not sent (a message with buttons cannot wait in the queue), so send it after they end or pass urgent=true. With userIds, the people skipped are listed with the reason, in the result and in a dry run. For someone in several servers the quiet hours and clock are those of the server that handles their DMs; pass guildId to use your own server's.", resultConverter = RawTextResult.class)
    public String sendButtons(@ToolParam(description = "The message text") String message,
                              @ToolParam(description = "Button labels, comma-separated, up to 5, e.g. Approve, Deny") String buttons,
                              @ToolParam(description = "Channel ID", required = false) String channelId,
                              @ToolParam(description = "User ID, to send as a DM", required = false) String userId,
                              @ToolParam(description = "anyone (default), approvers, or comma-separated user IDs allowed to answer", required = false) String who,
                              @ToolParam(description = "true (default) = first answer wins and buttons are removed; false = everyone can answer", required = false) String once,
                              @ToolParam(description = "Several user IDs, comma-separated (up to 25): each gets the same buttons by DM as one shared question", required = false) String userIds,
                              @ToolParam(description = "Your agent or reader name; comes back as owner in the button_clicked event, so the right agent picks it up when several share a server", required = false) String owner,
                              @ToolParam(description = "With once=true: how many people can take it before it closes (default 1), e.g. 3 open seats", required = false) String slots,
                              @ToolParam(description = "true = when it closes, show who took it; false = only say it has been filled. Default: false for userIds (private DMs), true for a channel post", required = false) String showNames,
                              @ToolParam(description = "What the others see when it closes without names (default: This has been filled.)", required = false) String closedText,
                              @ToolParam(description = "With userIds: true = list who would get it and show the message, and send nothing", required = false) String dryRun,
                              @ToolParam(description = "For DMs: skip anyone who has already had this many unprompted DMs today, e.g. 2", required = false) String maxContacts,
                              @ToolParam(description = "For DMs: true = time-sensitive, send during DM quiet hours and do not count it as a contact", required = false) String urgent,
                              @ToolParam(description = "For DMs: false = do not count this toward people's unprompted contacts today", required = false) String countsAsContact,
                              @ToolParam(description = "For DMs: your server, whose DM quiet hours and clock apply (default: the server that handles each person's DMs)", required = false) String guildId) {
        String guild = guildId == null || guildId.isBlank() ? null : guildId.trim();
        if (guild != null && jda.getGuildById(guild) == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        return sendButtons(message, buttons, channelId, userId, who, once, userIds, owner, slots, showNames, closedText, dryRun,
                DmGate.options(guild, urgent, countsAsContact, null, maxContacts));
    }

    public String sendButtons(String message, String buttons, String channelId, String userId, String who, String once, String userIds,
                              String owner, String slots, String showNames, String closedText, String dryRun) {
        return sendButtons(message, buttons, channelId, userId, who, once, userIds, owner, slots, showNames, closedText, dryRun,
                DmGate.options(null, null, null, null, null));
    }

    private String sendButtons(String message, String buttons, String channelId, String userId, String who, String once, String userIds,
                               String owner, String slots, String showNames, String closedText, String dryRun, DmGate.Options options) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message cannot be empty");
        }
        MessageSplitter.requireFits(message, "A message with buttons");
        List<String> labels = labelsOf(buttons, 5);
        boolean firstWins = once == null || once.isBlank() || "true".equalsIgnoreCase(once.trim());
        int places = ClaimRules.slots(slots);
        if (places > 1 && !firstWins) {
            throw new IllegalArgumentException("slots only applies with once=true (with once=false everyone can answer)");
        }
        if (closedText != null && closedText.length() > 200) {
            throw new IllegalArgumentException("closedText is at most 200 characters");
        }
        boolean shared = userIds != null && !userIds.isBlank();
        boolean names = showNames == null || showNames.isBlank() ? !shared : "true".equalsIgnoreCase(showNames.trim());
        if (shared) {
            if ((channelId != null && !channelId.isBlank()) || (userId != null && !userId.isBlank())) {
                throw new IllegalArgumentException("Give userIds alone, without channelId or userId");
            }
            return sendSharedButtons(message, labels, userIds, firstWins, owner, places, names, closedText, "true".equalsIgnoreCase(dryRun), options);
        }
        MessageChannel channel = channelOrDm(channelId, userId);
        boolean dm = channelId == null || channelId.isBlank();
        OutreachRules.Verdict verdict = dm ? checkDm(userId.trim(), options) : null;
        if ("true".equalsIgnoreCase(dryRun)) {
            return "Dry run, nothing sent. This would go to " + (dm ? "a DM with user " + userId.trim() : "#" + channel.getName())
                    + " with buttons [" + String.join("] [", labels) + "]:\n" + message;
        }
        Prompt p = new Prompt();
        p.id = newId();
        p.kind = "buttons";
        p.labels = labels;
        p.who = who == null || who.isBlank() ? (dm ? userId.trim() : "anyone") : who.trim().toLowerCase();
        p.once = firstWins;
        p.at = OffsetDateTime.now();
        p.dmUserId = dm ? userId.trim() : null;
        p.guildId = routeGuild(channel, p.dmUserId);
        String text = messages.resolveMentions(channel, message);
        p.data.put("text", message);
        if (owner != null && !owner.isBlank()) {
            p.data.put("owner", owner.trim());
        }
        claimOptions(p, places, names, closedText);
        List<Button> row = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            row.add(button("ix:" + p.id + ":" + i, labels.get(i)));
        }
        Message sent = channel.sendMessage(text).setComponents(ActionRow.of(row)).complete();
        p.channelId = channel.getId();
        p.messageId = sent.getId();
        remember(p);
        String note = dm ? dmSent(userId.trim(), verdict, options, owner) : "";
        return "Posted with buttons [" + String.join("] [", labels) + "]" + (places > 1 ? ", " + places + " places" : "")
                + ". Message ID " + sent.getId()
                + ". Answers arrive as button_clicked events; get_responses with this message ID lists them. Link: " + sent.getJumpUrl() + note;
    }

    /**
     * The checks a DM with buttons or a form passes before it is sent (see {@link DmGate}). Such a
     * message cannot wait in the scheduler, so during DM quiet hours it is refused with the reason
     * instead of held. Returns the verdict for {@link #dmSent}, or null when no checks are set up.
     */
    private OutreachRules.Verdict checkDm(String userId, DmGate.Options options) {
        DmGate gate = users == null ? null : users.gate();
        if (gate == null) {
            return null;
        }
        OutreachRules.Verdict v = gate.check(userId, options);
        String problem = dmProblem(gate, userId, v, options);
        if (problem != null) {
            throw new IllegalArgumentException("Not sent: " + problem + ".");
        }
        return v;
    }

    /** Why this person is not sent a DM right now, or null when it can go. */
    private static String dmProblem(DmGate gate, String userId, OutreachRules.Verdict v, DmGate.Options options) {
        return switch (v.action()) {
            case BLOCKED -> "the roster says " + v.blockedBy() + " (DMs to them are blocked)";
            case SKIP_CAP -> "already had " + v.contactsToday() + " unprompted DM(s) today (maxContacts " + options.maxContacts() + ")";
            case HOLD_QUIET -> gate.quietText(userId, options, v) + "; a message with buttons or a form cannot be held, so send it after that or pass urgent=true";
            default -> null;
        };
    }

    private String dmSent(String userId, OutreachRules.Verdict v, DmGate.Options options, String owner) {
        return v == null ? "" : users.gate().sent(userId, v, options, owner);
    }

    private static void claimOptions(Prompt p, int places, boolean showNames, String closedText) {
        if (places > 1) {
            p.data.put("slots", String.valueOf(places));
        }
        p.data.put("showNames", showNames ? "1" : "0");
        if (closedText != null && !closedText.isBlank()) {
            p.data.put("closedText", closedText.strip());
        }
    }

    private static int slotsOf(Prompt p) {
        try {
            return Math.max(1, Integer.parseInt(p.data.getOrDefault("slots", "1")));
        } catch (NumberFormatException ex) {
            return 1;
        }
    }

    private static final int MAX_SHARED_RECIPIENTS = 25;

    /**
     * One question sent to several people by DM. All copies belong to the same prompt: with
     * {@code firstWins} the first tap on any copy settles it, and every other copy is updated to
     * show who took it and loses its buttons, so nobody else can claim what is already gone.
     */
    private String sendSharedButtons(String message, List<String> labels, String userIds, boolean firstWins, String owner,
                                     int places, boolean showNames, String closedText, boolean dryRun, DmGate.Options options) {
        DmGate gate = users == null ? null : users.gate();
        List<String> ids = new ArrayList<>();
        for (String id : userIds.split(",")) {
            String trimmed = id.trim();
            if (!trimmed.isEmpty() && !ids.contains(trimmed)) {
                ids.add(trimmed);
            }
        }
        if (ids.isEmpty() || ids.size() > MAX_SHARED_RECIPIENTS) {
            throw new IllegalArgumentException("Give 1 to " + MAX_SHARED_RECIPIENTS + " user IDs");
        }
        if (dryRun) {
            List<String> would = new ArrayList<>();
            List<String> problems = new ArrayList<>();
            for (String id : ids) {
                try {
                    User user = jda.retrieveUserById(id).complete();
                    String name = user.getGlobalName() != null ? user.getGlobalName() : user.getName();
                    String problem = gate == null || user.isBot() ? null : dmProblem(gate, id, gate.check(id, options), options);
                    if (user.isBot()) {
                        problems.add(id + " (a bot)");
                    } else if (problem != null) {
                        problems.add(name + " (" + problem + ")");
                    } else {
                        would.add(name + " (" + id + ")");
                    }
                } catch (Exception ex) {
                    problems.add(id + " (" + ex.getMessage() + ")");
                }
            }
            return "Dry run, nothing sent. " + would.size() + " recipient(s): " + String.join(", ", would) + "."
                    + (problems.isEmpty() ? "" : " Would be skipped: " + String.join("; ", problems) + ".")
                    + " Buttons [" + String.join("] [", labels) + "]"
                    + (firstWins ? ", " + places + " place(s); when it closes the others see "
                            + (showNames ? "who took it" : "\"" + ClaimRules.closedLine(false, "", List.of(), closedText, "") + "\"") : ", everyone can answer")
                    + ". Message as it would be sent:\n" + message;
        }
        Prompt p = new Prompt();
        p.id = newId();
        p.kind = "buttons";
        p.labels = labels;
        p.who = String.join(",", ids);
        p.once = firstWins;
        p.at = OffsetDateTime.now();
        p.data.put("text", message);
        if (owner != null && !owner.isBlank()) {
            p.data.put("owner", owner.trim());
        }
        claimOptions(p, places, showNames, closedText);
        List<Button> row = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            row.add(button("ix:" + p.id + ":" + i, labels.get(i)));
        }
        // Registered before sending, so a tap that arrives while the other copies are still going out is known.
        p.dmUserId = ids.get(0);
        p.channelId = "-";
        p.messageId = "-";
        remember(p);
        List<String> copies = new ArrayList<>();
        List<String> reached = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String id : ids) {
            try {
                User user = jda.retrieveUserById(id).complete();
                if (user.isBot()) {
                    failed.add(id + " (a bot)");
                    continue;
                }
                OutreachRules.Verdict verdict = gate == null ? null : gate.check(id, options);
                String problem = verdict == null ? null : dmProblem(gate, id, verdict, options);
                if (problem != null) {
                    failed.add((user.getGlobalName() != null ? user.getGlobalName() : user.getName()) + " (" + problem + ")");
                    continue;
                }
                var channel = user.openPrivateChannel().complete();
                Message sent = channel.sendMessage(message).setComponents(ActionRow.of(row)).complete();
                dmSent(id, verdict, options, owner);
                copies.add(id + ":" + channel.getId() + ":" + sent.getId());
                reached.add(user.getGlobalName() != null ? user.getGlobalName() : user.getName());
                synchronized (prompts) {
                    if (copies.size() == 1) {
                        p.dmUserId = id;
                        p.channelId = channel.getId();
                        p.messageId = sent.getId();
                        p.guildId = routeGuild(channel, id);
                    }
                    p.data.put("copies", String.join(";", copies));
                    save();
                }
            } catch (Exception ex) {
                failed.add(id + " (" + ex.getMessage() + ")");
            }
        }
        if (copies.isEmpty()) {
            synchronized (prompts) {
                prompts.remove(p.id);
                save();
            }
            throw new IllegalArgumentException("Nobody was sent this: " + String.join("; ", failed));
        }
        return "Sent by DM to " + copies.size() + " of " + ids.size() + " (" + String.join(", ", reached) + ") with buttons ["
                + String.join("] [", labels) + "], as one shared question"
                + (firstWins ? (places > 1 ? ": the first " + places + " taps each take a place, then" : ": the first tap settles it and")
                        + " the other copies are closed automatically, " + (showNames ? "showing who took it" : "without saying who took it")
                        : ": everyone can answer") + ". "
                + "Prompt ID " + p.id + " (get_responses takes it, or any copy's message ID). Answers arrive as button_clicked events."
                + (failed.isEmpty() ? "" : " Could not reach: " + String.join("; ", failed) + ".");
    }

    /**
     * Once a shared question is full: shows the outcome on every copy that is still open and
     * removes its buttons. The people who hold a place keep their own confirmation. Runs on the
     * worker thread, one copy after another.
     */
    private void closeOtherCopies(Prompt p, String line) {
        String copies = p.data.get("copies");
        if (copies == null || copies.isBlank()) {
            return;
        }
        String text = p.data.getOrDefault("text", "");
        List<String> holders;
        synchronized (prompts) {
            holders = p.clicks.stream().map(Click::userId).toList();
        }
        for (String copy : copies.split(";")) {
            String[] c = copy.split(":");
            if (c.length != 3 || holders.contains(c[0])) {
                continue;
            }
            try {
                var channel = jda.retrieveUserById(c[0]).complete().openPrivateChannel().complete();
                channel.editMessageById(c[2], text + "\n\n" + line).setComponents(List.of()).complete();
            } catch (Exception ex) {
                System.err.println("Could not close a shared button copy for " + c[0] + ": " + ex.getMessage());
            }
        }
    }

    @Tool(name = "request_approval", description = "Ask a person to approve a message before it goes out, then let the bot send it. You write the draft and say where it should go (toChannelId, or toUserIds for DMs to one or more people); the approver gets it with three buttons: Approve and send, Edit then send (they can change the wording first), and Deny. On approval the bot sends the final text itself, with no further run from you, and you receive an approval_resolved event saying approved, edited or denied, by whom, and what was sent. Send the request to one person by DM (approverUserId) or to a channel (approvalChannelId), where any approver can decide. Use this for anything that needs sign-off: announcements, HR or discipline messages, schedule changes, anything to a whole role. attachmentUrls are attached to the final message: use URLs or Discord message links, not upload: references, since an approval may take hours.", resultConverter = RawTextResult.class)
    public String requestApproval(@ToolParam(description = "The exact message to send once approved (up to 1900 characters)") String draft,
                                  @ToolParam(description = "Channel the approved message goes to", required = false) String toChannelId,
                                  @ToolParam(description = "Comma-separated user IDs the approved message is DMed to", required = false) String toUserIds,
                                  @ToolParam(description = "Person who approves, asked by DM", required = false) String approverUserId,
                                  @ToolParam(description = "Channel to ask in instead; any approver there can decide", required = false) String approvalChannelId,
                                  @ToolParam(description = "One line for the approver: why this is being sent", required = false) String note,
                                  @ToolParam(description = "Files to attach to the final message: URLs or Discord message links", required = false) String attachmentUrls,
                                  @ToolParam(description = "Your agent or reader name; comes back as owner in the approval_resolved event", required = false) String owner) {
        if (draft == null || draft.isBlank()) {
            throw new IllegalArgumentException("draft cannot be empty");
        }
        if (draft.length() > 1900) {
            throw new IllegalArgumentException("draft is " + draft.length() + " characters; the limit is 1900");
        }
        boolean toChannel = toChannelId != null && !toChannelId.isBlank();
        boolean toPeople = toUserIds != null && !toUserIds.isBlank();
        if (toChannel == toPeople) {
            throw new IllegalArgumentException("Give exactly one of toChannelId or toUserIds");
        }
        if (attachmentUrls != null && attachmentUrls.contains(UploadStore.PREFIX)) {
            throw new IllegalArgumentException("upload: references expire; store the file with store_file and pass the message link");
        }
        boolean byDm = approverUserId != null && !approverUserId.isBlank();
        boolean inChannel = approvalChannelId != null && !approvalChannelId.isBlank();
        if (byDm == inChannel) {
            throw new IllegalArgumentException("Give exactly one of approverUserId or approvalChannelId");
        }
        if (byDm && !directory.isApproverUser(approverUserId)) {
            throw new IllegalArgumentException("That person is not an approver. Ask someone who is (an owner, an administrator, or a configured approver), or use approvalChannelId.");
        }
        String target;
        String targetGuild = null;
        if (toChannel) {
            GuildChannel c = jda.getGuildChannelById(toChannelId.trim());
            if (c == null) {
                throw new IllegalArgumentException("toChannelId not found");
            }
            target = c.getGuild().getName() + " #" + c.getName();
            targetGuild = c.getGuild().getId();
        } else {
            List<String> names = new ArrayList<>();
            for (String id : toUserIds.split(",")) {
                if (!id.isBlank()) {
                    User u = jda.retrieveUserById(id.trim()).complete();
                    names.add(u.getGlobalName() != null ? u.getGlobalName() : u.getName());
                }
            }
            target = names.size() <= 6 ? "DM to " + String.join(", ", names)
                    : "DM to " + names.size() + " people (" + String.join(", ", names.subList(0, 5)) + ", ...)";
        }
        MessageChannel channel = channelOrDm(approvalChannelId, approverUserId);
        Prompt p = new Prompt();
        p.id = newId();
        p.kind = "approval";
        p.labels = List.of("Approve and send", "Edit then send", "Deny");
        p.who = byDm ? approverUserId.trim() : "approvers";
        p.once = true;
        p.at = OffsetDateTime.now();
        p.dmUserId = byDm ? approverUserId.trim() : null;
        String route = targetGuild != null ? targetGuild : routeGuild(channel, p.dmUserId);
        p.guildId = route;
        p.data.put("text", draft);
        if (owner != null && !owner.isBlank()) {
            p.data.put("owner", owner.trim());
        }
        p.data.put("target", target);
        if (toChannel) {
            p.data.put("toChannelId", toChannelId.trim());
        } else {
            p.data.put("toUserIds", toUserIds.trim());
        }
        if (attachmentUrls != null && !attachmentUrls.isBlank()) {
            p.data.put("attachments", attachmentUrls.trim());
        }
        String head = "**Approval needed**" + (note == null || note.isBlank() ? "" : ": " + note.strip())
                + "\nTo: " + target + (p.data.containsKey("attachments") ? " (with attachments)" : "") + "\n";
        String quoted = ">>> " + draft;
        if (head.length() + quoted.length() > 1950) {
            quoted = quoted.substring(0, 1950 - head.length() - 40) + "\n(continues: the full text will be sent)";
        }
        p.data.put("head", head + quoted);
        Message sent = channel.sendMessage(head + quoted).setComponents(ActionRow.of(
                Button.success("ix:" + p.id + ":0", "Approve and send"),
                Button.secondary("ix:" + p.id + ":1", "Edit then send"),
                Button.danger("ix:" + p.id + ":2", "Deny"))).complete();
        p.channelId = channel.getId();
        p.messageId = sent.getId();
        remember(p);
        return "Approval requested (" + target + "). You will get an approval_resolved event when it is decided. Request message ID " + sent.getId() + ".";
    }

    @Tool(name = "send_form", description = "Post a message with a button that opens a short form, so people give you exactly the fields you need: a call-out (date, reason), an incident report, a swap request, a parts request. Give channelId (or userId for a DM), the message, the form title and its fields: one per line as 'Label | hint | required or optional | short or long' (only the label is needed; up to 5 fields). Anyone can fill it in, any number of times, unless who narrows it. Each submission reaches the server's agent as a form_submitted event with the answers and who sent it; the person sees a private 'got it', and nothing is posted in the channel. get_responses lists every submission.", resultConverter = RawTextResult.class)
    public String sendForm(@ToolParam(description = "The message shown above the button") String message,
                           @ToolParam(description = "Form title, up to 45 characters") String title,
                           @ToolParam(description = "Fields, one per line: Label | hint | required/optional | short/long") String fields,
                           @ToolParam(description = "Channel ID", required = false) String channelId,
                           @ToolParam(description = "User ID, to send as a DM", required = false) String userId,
                           @ToolParam(description = "Text on the button (default: Open form)", required = false) String buttonLabel,
                           @ToolParam(description = "anyone (default), approvers, or comma-separated user IDs allowed to submit", required = false) String who,
                           @ToolParam(description = "Your agent or reader name; comes back as owner in the form_submitted event", required = false) String owner) {
        if (message == null || message.isBlank() || title == null || title.isBlank()) {
            throw new IllegalArgumentException("message and title are required");
        }
        MessageSplitter.requireFits(message, "A message with a form button");
        List<String[]> parsed = parseFields(fields);
        MessageChannel channel = channelOrDm(channelId, userId);
        boolean dm = channelId == null || channelId.isBlank();
        DmGate.Options options = DmGate.options(null, null, null, null, null);
        OutreachRules.Verdict verdict = dm ? checkDm(userId.trim(), options) : null;
        Prompt p = new Prompt();
        p.id = newId();
        p.kind = "form";
        String label = buttonLabel == null || buttonLabel.isBlank() ? "Open form" : buttonLabel.trim();
        p.labels = List.of(label.length() > 80 ? label.substring(0, 80) : label);
        p.who = who == null || who.isBlank() ? "anyone" : who.trim().toLowerCase();
        p.once = false;
        p.at = OffsetDateTime.now();
        p.dmUserId = dm ? userId.trim() : null;
        p.guildId = routeGuild(channel, p.dmUserId);
        p.data.put("text", message);
        if (owner != null && !owner.isBlank()) {
            p.data.put("owner", owner.trim());
        }
        p.data.put("title", title.trim().length() > 45 ? title.trim().substring(0, 45) : title.trim());
        p.data.put("fields", fields);
        Message sent = channel.sendMessage(messages.resolveMentions(channel, message))
                .setComponents(ActionRow.of(Button.primary("ix:" + p.id + ":0", p.labels.get(0)))).complete();
        p.channelId = channel.getId();
        p.messageId = sent.getId();
        remember(p);
        String note = dm ? dmSent(userId.trim(), verdict, options, owner) : "";
        return "Form posted with " + parsed.size() + " field(s). Message ID " + sent.getId()
                + ". Submissions arrive as form_submitted events; get_responses lists them. Link: " + sent.getJumpUrl() + note;
    }

    /** Each field as {label, hint, required ("true"/"false"), long ("true"/"false")}. */
    private static List<String[]> parseFields(String raw) {
        List<String[]> out = new ArrayList<>();
        if (raw != null) {
            for (String line : raw.split("[\\n;]")) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\\|");
                String label = parts[0].trim();
                if (label.isEmpty()) {
                    continue;
                }
                String hint = parts.length > 1 ? parts[1].trim() : "";
                boolean required = parts.length <= 2 || !parts[2].trim().toLowerCase().startsWith("opt");
                boolean longText = parts.length > 3 && parts[3].trim().toLowerCase().startsWith("long");
                out.add(new String[] {label.length() > 45 ? label.substring(0, 45) : label,
                        hint.length() > 100 ? hint.substring(0, 100) : hint, String.valueOf(required), String.valueOf(longText)});
            }
        }
        if (out.isEmpty() || out.size() > 5) {
            throw new IllegalArgumentException("Give 1 to 5 fields, one per line: Label | hint | required/optional | short/long");
        }
        return out;
    }

    @Tool(name = "get_responses", description = "List the answers to a message sent with send_buttons, send_form or request_approval: who answered, what, and when. Give the messageId. To see who has NOT answered, also give the people expected: guildId with role (role ID or exact name), or expectedUserIds. This is the record for acknowledgements: post a policy or schedule with an 'I acknowledge' button (once=false) and check here who has and has not tapped it. A form sent by DM passes the same checks as send_private_message (roster block, DM quiet hours). For a form people can open themselves at any time, without a message from you, use define_command.", resultConverter = RawTextResult.class)
    public String getResponses(@ToolParam(description = "ID of the message with the buttons or form") String messageId,
                               @ToolParam(description = "Server of the expected role", required = false) String guildId,
                               @ToolParam(description = "Role (ID or exact name) whose members are expected to answer", required = false) String role,
                               @ToolParam(description = "Comma-separated user IDs expected to answer", required = false) String expectedUserIds) {
        Prompt p = byMessage(messageId);
        if (p == null) {
            throw new IllegalArgumentException("No buttons, form or approval on record for that message ID");
        }
        StringBuilder out = new StringBuilder();
        String text = p.data.getOrDefault("text", "");
        out.append(p.kind).append(" sent ").append(compact.time(p.at)).append(": ")
           .append(text.length() > 150 ? text.substring(0, 150) + "..." : text).append("\n");
        Set<String> answered = new LinkedHashSet<>();
        synchronized (prompts) {
            if (p.kind.equals("buttons") && p.once && slotsOf(p) > 1) {
                out.append("Places: ").append(p.clicks.size()).append(" of ").append(slotsOf(p)).append(" taken")
                   .append(p.resolved ? " (closed)" : "").append("\n");
            }
            if (p.clicks.isEmpty()) {
                out.append("No answers yet.\n");
            }
            for (Click c : p.clicks) {
                answered.add(c.userId());
                out.append("- ").append(compact.time(c.at())).append("  ").append(displayName(c.userId(), guildOf(p)))
                   .append(": ").append(c.label());
                if (c.extra() != null && !c.extra().isBlank()) {
                    out.append("\n    ").append(c.extra().replace("\n", "\n    "));
                }
                out.append("\n");
            }
        }
        Set<String> expected = new LinkedHashSet<>();
        if (expectedUserIds != null && !expectedUserIds.isBlank()) {
            for (String id : expectedUserIds.split(",")) {
                if (!id.isBlank()) {
                    expected.add(id.trim());
                }
            }
        }
        if (role != null && !role.isBlank()) {
            Guild guild = guildId != null && !guildId.isBlank() ? jda.getGuildById(guildId.trim()) : guildOf(p);
            if (guild == null) {
                throw new IllegalArgumentException("guildId is needed to look up the role");
            }
            Role found = null;
            try {
                found = guild.getRoleById(role.trim());
            } catch (Exception ex) {
                found = null;
            }
            if (found == null) {
                List<Role> byName = guild.getRolesByName(role.trim(), true);
                found = byName.size() == 1 ? byName.get(0) : null;
            }
            if (found == null) {
                throw new IllegalArgumentException("Role not found (or more than one has that name): " + role.trim());
            }
            for (Member m : guild.getMembersWithRoles(found)) {
                if (!m.getUser().isBot()) {
                    expected.add(m.getId());
                }
            }
        }
        if (!expected.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (String id : expected) {
                if (!answered.contains(id)) {
                    missing.add(displayName(id, guildOf(p)) + " (" + id + ")");
                }
            }
            out.append(expected.size() - missing.size()).append(" of ").append(expected.size()).append(" expected have answered.");
            if (!missing.isEmpty()) {
                out.append(" Not yet: ").append(String.join(", ", missing));
            }
            out.append("\n");
        }
        return out.append("(times ").append(compact.zone().getId()).append(")").toString();
    }

    private Guild guildOf(Prompt p) {
        return p.guildId == null || p.guildId.equals("-") ? null : jda.getGuildById(p.guildId);
    }

    private String displayName(String userId, Guild guild) {
        if (guild != null) {
            Member m = guild.getMemberById(userId);
            if (m != null) {
                return nameOf(m.getUser(), m);
            }
        }
        User u = jda.getUserById(userId);
        return u == null ? userId : (u.getGlobalName() != null ? u.getGlobalName() : u.getName());
    }

    private Prompt byMessage(String messageId) {
        if (messageId == null) {
            return null;
        }
        synchronized (prompts) {
            for (Prompt p : prompts.values()) {
                if (messageId.trim().equals(p.messageId) || messageId.trim().equals(p.id)) {
                    return p;
                }
                String copies = p.data.get("copies");
                if (copies != null && (";" + copies + ";").contains(":" + messageId.trim() + ";")) {
                    return p;
                }
            }
        }
        return null;
    }

    @Tool(name = "send_poll", description = "Post a native Discord poll: a question with up to 10 answers that people vote on, with live results everyone can see. Give channelId, the question and the answers (comma-separated). hours is how long it stays open (default 24, up to 768); multiple=true lets people pick more than one. Read the outcome with get_poll_results. For a private or tracked answer use send_buttons or send_form instead.", resultConverter = RawTextResult.class)
    public String sendPoll(@ToolParam(description = "Channel ID") String channelId,
                           @ToolParam(description = "The question, up to 300 characters") String question,
                           @ToolParam(description = "Answers, comma-separated, 2 to 10") String answers,
                           @ToolParam(description = "Hours the poll stays open (default 24)", required = false) String hours,
                           @ToolParam(description = "true = allow more than one choice", required = false) String multiple) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question cannot be empty");
        }
        List<String> options = labelsOf(answers, 10);
        if (options.size() < 2) {
            throw new IllegalArgumentException("A poll needs at least 2 answers");
        }
        long h = 24;
        if (hours != null && !hours.isBlank()) {
            try {
                h = Math.max(1, Math.min(768, Long.parseLong(hours.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("hours must be a number");
            }
        }
        MessageChannel channel = channelOrDm(channelId, null);
        MessagePollBuilder builder = MessagePollData.builder(question.trim().length() > 300 ? question.trim().substring(0, 300) : question.trim())
                .setDuration(Duration.ofHours(h))
                .setMultiAnswer("true".equalsIgnoreCase(multiple));
        for (String option : options) {
            builder.addAnswer(option.length() > 55 ? option.substring(0, 55) : option);
        }
        Message sent = channel.sendMessagePoll(builder.build()).complete();
        return "Poll posted, open for " + h + " hour(s). Message ID " + sent.getId() + ". Link: " + sent.getJumpUrl();
    }

    @Tool(name = "get_poll_results", description = "Read a Discord poll's current or final results: each answer with its vote count, and whether voting has ended. Give the channelId and the poll's messageId.", resultConverter = RawTextResult.class)
    public String getPollResults(@ToolParam(description = "Channel ID") String channelId,
                                 @ToolParam(description = "Message ID of the poll") String messageId) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId cannot be empty");
        }
        Message message = channelOrDm(channelId, null).retrieveMessageById(messageId.trim()).complete();
        MessagePoll poll = message.getPoll();
        if (poll == null) {
            throw new IllegalArgumentException("That message is not a poll");
        }
        StringBuilder out = new StringBuilder(poll.getQuestion().getText()).append("\n");
        int total = 0;
        for (MessagePoll.Answer a : poll.getAnswers()) {
            total += a.getVotes();
        }
        for (MessagePoll.Answer a : poll.getAnswers()) {
            out.append("- ").append(a.getText()).append(": ").append(a.getVotes()).append("\n");
        }
        out.append("(").append(total).append(" vote(s); ").append(poll.isExpired() ? "voting ended" : "still open")
           .append(poll.isFinalizedVotes() ? ", counts final" : "").append(")");
        return out.toString();
    }

    // ---- answers ----

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String id = event.getComponentId();
        if (!id.startsWith("ix:")) {
            return;
        }
        try {
            String[] parts = id.split(":");
            Prompt p;
            synchronized (prompts) {
                p = prompts.get(parts[1]);
            }
            int index = Integer.parseInt(parts[2]);
            User user = event.getUser();
            Member member = event.getMember();
            if (p == null) {
                event.reply("This is no longer active.").setEphemeral(true).queue();
                return;
            }
            if (!allowed(p, user, member)) {
                event.reply("This one is not for you to answer.").setEphemeral(true).queue();
                return;
            }
            String who = nameOf(user, member);
            switch (p.kind) {
                case "form" -> event.replyModal(formModal(p)).queue();
                case "approval" -> approvalClick(event, p, index, user, member, who);
                default -> buttonClick(event, p, index, user, member, who);
            }
        } catch (Exception ex) {
            System.err.println("Button click failed: " + ex.getMessage());
            try {
                event.reply("Something went wrong recording that. Please tell a manager.").setEphemeral(true).queue();
            } catch (Exception ignored) {
                // the interaction was already answered
            }
        }
    }

    private void buttonClick(ButtonInteractionEvent event, Prompt p, int index, User user, Member member, String who) {
        String label = p.labels.get(Math.max(0, Math.min(index, p.labels.size() - 1)));
        if (!p.once) {
            int total;
            synchronized (prompts) {
                p.clicks.removeIf(c -> c.userId().equals(user.getId()));
                p.clicks.add(new Click(user.getId(), label, OffsetDateTime.now(), ""));
                total = p.clicks.size();
                save();
            }
            event.reply("Recorded: " + label).setEphemeral(true).queue();
            Map<String, Object> f = eventFields(p, user, member);
            f.put("label", label);
            f.put("once", false);
            f.put("answersSoFar", total);
            push(p, "button_clicked", f);
            return;
        }
        // First come, first served, for as many places as the question has.
        int slots = slotsOf(p);
        boolean showNames = !"0".equals(p.data.get("showNames"));
        String closedText = p.data.get("closedText");
        ClaimRules.Result result;
        int position;
        List<String> names;
        synchronized (prompts) {
            result = ClaimRules.decide(p.clicks.stream().map(Click::userId).toList(), user.getId(), slots, p.resolved);
            if (result == ClaimRules.Result.CLAIMED || result == ClaimRules.Result.CLAIMED_AND_FULL) {
                p.clicks.add(new Click(user.getId(), label, OffsetDateTime.now(), ""));
                String before = p.data.getOrDefault("claimNames", "");
                p.data.put("claimNames", before.isEmpty() ? who : before + "\n" + who);
                if (result == ClaimRules.Result.CLAIMED_AND_FULL) {
                    p.resolved = true;
                }
                save();
            }
            position = p.clicks.size();
            names = List.of(p.data.getOrDefault("claimNames", "").split("\n"));
        }
        if (result == ClaimRules.Result.ALREADY_FULL) {
            event.reply(ClaimRules.closedLine(false, label, List.of(), closedText, stamp())).setEphemeral(true).queue();
            return;
        }
        if (result == ClaimRules.Result.ALREADY_CLAIMED) {
            event.reply("You already answered this.").setEphemeral(true).queue();
            return;
        }
        boolean full = result == ClaimRules.Result.CLAIMED_AND_FULL;
        String own = ClaimRules.ownLine(label, who, stamp(), position, slots);
        String closing = ClaimRules.closedLine(showNames, label, names, closedText, stamp());
        if (p.data.containsKey("copies")) {
            // A shared question by DM: the person's own copy confirms their place and loses its buttons;
            // the copies still open are closed once the last place is taken.
            event.editMessage(event.getMessage().getContentRaw() + "\n\n" + own).setComponents(List.of()).queue();
            if (full) {
                worker.submit(() -> closeOtherCopies(p, closing));
            }
        } else if (showNames) {
            // One message everyone sees: each taker is added to it, and the buttons go when it is full.
            var edit = event.editMessage(event.getMessage().getContentRaw() + (position == 1 ? "\n\n" : "\n") + own);
            if (full) {
                edit = edit.setComponents(List.of());
            }
            edit.queue();
        } else if (full) {
            event.editMessage(event.getMessage().getContentRaw() + "\n\n" + closing).setComponents(List.of()).queue();
        } else {
            event.reply("Recorded: " + label + " (" + position + " of " + slots + ")").setEphemeral(true).queue();
        }
        Map<String, Object> f = eventFields(p, user, member);
        f.put("label", label);
        f.put("once", true);
        f.put("answersSoFar", position);
        f.put("slots", slots);
        f.put("slotsFilled", position);
        f.put("closed", full);
        push(p, "button_clicked", f);
    }

    private void approvalClick(ButtonInteractionEvent event, Prompt p, int index, User user, Member member, String who) {
        synchronized (prompts) {
            if (p.resolved) {
                event.reply("This was already decided.").setEphemeral(true).queue();
                return;
            }
            if (index == 1) {
                // decided when the edit form comes back
            } else {
                p.resolved = true;
                p.clicks.add(new Click(user.getId(), index == 0 ? "approved" : "denied", OffsetDateTime.now(), ""));
                save();
            }
        }
        String head = p.data.getOrDefault("head", event.getMessage().getContentRaw());
        if (index == 1) {
            String draft = p.data.getOrDefault("text", "");
            TextInput input = TextInput.create("text", TextInputStyle.PARAGRAPH)
                    .setRequired(true).setMaxLength(1900).setValue(draft).build();
            event.replyModal(Modal.create("ixe:" + p.id, "Edit, then send").addComponents(Label.of("Message", input)).build()).queue();
            return;
        }
        if (index == 2) {
            event.editMessage(head + "\n\n\u274C Denied by " + who + ", " + stamp()).setComponents(List.of()).queue();
            Map<String, Object> f = eventFields(p, user, member);
            f.put("decision", "denied");
            f.put("target", p.data.get("target"));
            push(p, "approval_resolved", f);
            return;
        }
        event.editMessage(head + "\n\n\u23F3 Approved by " + who + ", sending...").setComponents(List.of()).queue();
        String text = p.data.getOrDefault("text", "");
        worker.submit(() -> finishApproval(p, text, false, user, member, who));
    }

    /** Sends the approved text, updates the request message, and tells the agent. Runs off the event thread. */
    private void finishApproval(Prompt p, String text, boolean edited, User user, Member member, String who) {
        String result;
        boolean sent = true;
        try {
            String files = p.data.get("attachments");
            if (p.data.containsKey("toChannelId")) {
                messages.sendMessage(p.data.get("toChannelId"), text, files, null, null);
                result = "Sent to " + p.data.get("target") + ".";
            } else {
                String ids = p.data.get("toUserIds");
                // A person approved this now, so it is not held for DM quiet hours; the roster block still applies.
                DmGate.Options approved = new DmGate.Options(null, false, true, null, null, true);
                String owner = p.data.get("owner");
                if (ids.contains(",")) {
                    result = users.sendBulkPrivateMessage(ids, null, null, text, files, null, null, approved, owner);
                } else {
                    String outcome = users.sendPrivateMessage(ids.trim(), text, files, null, null, approved, owner);
                    result = outcome != null && !outcome.startsWith("Message sent") ? outcome : "Sent to " + p.data.get("target") + ".";
                }
            }
        } catch (Exception ex) {
            sent = false;
            result = "Could not send: " + ex.getMessage();
        }
        try {
            MessageChannel channel = channelOrDm(p.dmUserId == null ? p.channelId : null, p.dmUserId);
            String head = p.data.getOrDefault("head", "");
            String line = (sent ? "\u2705 Approved" : "\u26A0\uFE0F Approved") + (edited ? " with edits" : "") + " by " + who + ", " + stamp() + ". " + result;
            String content = head + "\n\n" + line;
            channel.editMessageById(p.messageId, content.length() > 2000 ? content.substring(0, 2000) : content)
                    .setComponents(List.of()).queue();
        } catch (Exception ex) {
            System.err.println("Could not update the approval message: " + ex.getMessage());
        }
        Map<String, Object> f = eventFields(p, user, member);
        f.put("decision", sent ? (edited ? "approved_with_edits" : "approved") : "approved_but_send_failed");
        f.put("target", p.data.get("target"));
        f.put("result", result.length() > 500 ? result.substring(0, 500) : result);
        if (edited) {
            f.put("sentText", text.length() > 600 ? text.substring(0, 600) + "..." : text);
        }
        push(p, "approval_resolved", f);
    }

    private Modal formModal(Prompt p) {
        List<String[]> fields = parseFields(p.data.get("fields"));
        Modal.Builder modal = Modal.create("ixm:" + p.id, p.data.getOrDefault("title", "Form"));
        for (int i = 0; i < fields.size(); i++) {
            String[] f = fields.get(i);
            boolean longText = Boolean.parseBoolean(f[3]);
            TextInput.Builder input = TextInput.create("f" + i, longText ? TextInputStyle.PARAGRAPH : TextInputStyle.SHORT)
                    .setRequired(Boolean.parseBoolean(f[2]))
                    .setMaxLength(longText ? 1000 : 200);
            if (!f[1].isEmpty()) {
                input.setPlaceholder(f[1]);
            }
            modal.addComponents(Label.of(f[0], input.build()));
        }
        return modal.build();
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        String id = event.getModalId();
        if (!id.startsWith("ixm:") && !id.startsWith("ixe:")) {
            return;
        }
        try {
            Prompt p;
            synchronized (prompts) {
                p = prompts.get(id.substring(4));
            }
            User user = event.getUser();
            Member member = event.getMember();
            String who = nameOf(user, member);
            if (p == null) {
                event.reply("This is no longer active.").setEphemeral(true).queue();
                return;
            }
            if (!allowed(p, user, member)) {
                event.reply("This one is not for you to answer.").setEphemeral(true).queue();
                return;
            }
            if (id.startsWith("ixe:")) {
                String text = event.getValue("text") == null ? "" : event.getValue("text").getAsString();
                synchronized (prompts) {
                    if (p.resolved) {
                        event.reply("This was already decided.").setEphemeral(true).queue();
                        return;
                    }
                    if (text.isBlank()) {
                        event.reply("The message cannot be empty.").setEphemeral(true).queue();
                        return;
                    }
                    p.resolved = true;
                    p.clicks.add(new Click(user.getId(), "approved with edits", OffsetDateTime.now(), text));
                    save();
                }
                event.reply("Sending your edited version.").setEphemeral(true).queue();
                worker.submit(() -> finishApproval(p, text, true, user, member, who));
                return;
            }
            List<String[]> fields = parseFields(p.data.get("fields"));
            List<String> answers = new ArrayList<>();
            for (int i = 0; i < fields.size(); i++) {
                String value = event.getValue("f" + i) == null ? "" : event.getValue("f" + i).getAsString();
                if (!value.isBlank()) {
                    answers.add(fields.get(i)[0] + ": " + value.strip());
                }
            }
            synchronized (prompts) {
                p.clicks.add(new Click(user.getId(), "submitted", OffsetDateTime.now(), String.join("\n", answers)));
                save();
            }
            event.reply("Thanks, got it.").setEphemeral(true).queue();
            Map<String, Object> f = eventFields(p, user, member);
            f.put("formTitle", p.data.get("title"));
            f.put("answers", answers);
            push(p, "form_submitted", f);
        } catch (Exception ex) {
            System.err.println("Form submission failed: " + ex.getMessage());
            try {
                event.reply("Something went wrong recording that. Please tell a manager.").setEphemeral(true).queue();
            } catch (Exception ignored) {
                // the interaction was already answered
            }
        }
    }

    // ---- persistence ----

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    private void remember(Prompt p) {
        synchronized (prompts) {
            prompts.put(p.id, p);
            while (prompts.size() > MAX_PROMPTS) {
                prompts.remove(prompts.keySet().iterator().next());
            }
            save();
        }
    }

    /** Must be called with the prompts lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>(prompts.size());
            for (Prompt p : prompts.values()) {
                StringBuilder data = new StringBuilder();
                for (Map.Entry<String, String> e : p.data.entrySet()) {
                    data.append(e.getKey()).append('=').append(b64(e.getValue())).append('\n');
                }
                StringBuilder clicks = new StringBuilder();
                for (Click c : p.clicks) {
                    clicks.append(c.userId()).append('|').append(b64(c.label())).append('|').append(c.at()).append('|').append(b64(c.extra())).append('\n');
                }
                lines.add(String.join("\t", p.id, p.kind, p.guildId == null ? "-" : p.guildId, p.channelId, p.messageId,
                        p.dmUserId == null ? "-" : p.dmUserId, b64(String.join("\n", p.labels)), b64(p.who), p.once ? "1" : "0",
                        p.at.toString(), p.resolved ? "1" : "0", b64(data.toString()), b64(clicks.toString())));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save interactions to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                if (f.length < 13) {
                    continue;
                }
                Prompt p = new Prompt();
                p.id = f[0];
                p.kind = f[1];
                p.guildId = f[2];
                p.channelId = f[3];
                p.messageId = f[4];
                p.dmUserId = f[5].equals("-") ? null : f[5];
                String labels = unb64(f[6]);
                p.labels = labels.isEmpty() ? new ArrayList<>() : new ArrayList<>(List.of(labels.split("\n")));
                p.who = unb64(f[7]);
                p.once = "1".equals(f[8]);
                p.at = OffsetDateTime.parse(f[9]);
                p.resolved = "1".equals(f[10]);
                for (String entry : unb64(f[11]).split("\n")) {
                    int eq = entry.indexOf('=');
                    if (eq > 0) {
                        p.data.put(entry.substring(0, eq), unb64(entry.substring(eq + 1)));
                    }
                }
                for (String entry : unb64(f[12]).split("\n")) {
                    String[] c = entry.split("\\|", -1);
                    if (c.length == 4) {
                        p.clicks.add(new Click(c[0], unb64(c[1]), OffsetDateTime.parse(c[2]), unb64(c[3])));
                    }
                }
                prompts.put(p.id, p);
            }
        } catch (Exception ex) {
            System.err.println("Could not load interactions from " + file + ": " + ex.getMessage());
        }
    }

    @Override
    public void destroy() {
        worker.shutdown();
    }
}
