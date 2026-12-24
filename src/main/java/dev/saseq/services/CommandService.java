package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.attachmentupload.AttachmentUpload;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Slash commands that open a short form, defined by the agents themselves. An agent describes a
 * command once (its name, the form's title and fields); from then on a person types the command
 * in the server or in their DM with the bot, fills in the form, and the server's agent is woken
 * with the answers as a {@code form_submitted} event. A request that would otherwise take a few
 * free-text messages back and forth arrives complete and structured, started by the person.
 *
 * <p>Each definition belongs to one server and is registered there as a server command. With
 * {@code dm} on, the same name is also registered once for DMs with the bot; the form a person
 * gets in a DM is the one from the server they belong to (they are asked which, in the rare case
 * they belong to several that define it). Nothing appears for anyone until an agent defines a
 * command. Free-text messages keep working exactly as before.
 */
@Service
public class CommandService extends ListenerAdapter {

    private static final int MAX_PER_GUILD = 25;
    private static final int MAX_SUBMISSIONS = 500;

    private static final class Def {
        String guildId;
        String name;
        String description;
        String title;
        String fields;
        String confirmation = "";
        String owner = "";
        boolean dm;
        boolean adminOnly;
        String commandId = "";
        long createdAt;
    }

    private record Submission(String guildId, String name, String userId, String who, long at, String where, String answers) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final DmInboxService inbox;
    private final RosterService roster;
    private final Path file;
    private final Path submissionsFile;
    /** guildId:name -> definition, in the order they were defined. */
    private final Map<String, Def> defs = new LinkedHashMap<>();
    /** command name -> ID of the DM-only registration of that name. */
    private final Map<String, String> dmCommandIds = new HashMap<>();
    private final Deque<Submission> submissions = new ArrayDeque<>();

    public CommandService(JDA jda, CompactFormatter compact, DmInboxService inbox, RosterService roster,
                          @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        this.inbox = inbox;
        this.roster = roster;
        Path base = inboxFilePath == null || inboxFilePath.isBlank() ? null : Path.of(inboxFilePath.trim());
        this.file = base == null ? null : base.resolveSibling("commands.txt");
        this.submissionsFile = base == null ? null : base.resolveSibling("command-responses.txt");
        load();
        jda.addEventListener(this);
        System.out.println("Slash-command forms: " + defs.size() + " defined");
    }

    private static String key(String guildId, String name) {
        return guildId + ":" + name;
    }

    private Guild guild(String guildId) {
        if (guildId == null || guildId.isBlank()) {
            throw new IllegalArgumentException("guildId cannot be empty");
        }
        Guild g = jda.getGuildById(guildId.trim());
        if (g == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        return g;
    }

    private static boolean yes(String raw, boolean fallback) {
        return raw == null || raw.isBlank() ? fallback : "true".equalsIgnoreCase(raw.trim());
    }

    // ---- tools ----

    @Tool(name = "define_command", description = "Create or change a slash command that opens a short form, so people can start a structured request themselves instead of typing it out and being asked follow-up questions. A person types /name in the server (or in their DM with the bot), fills in the form, and the server's agent is woken with a form_submitted event carrying command, formTitle, answers (one 'Label: value' per field), who sent it with their roles and roster fields, where they sent it, and attachments (links to any files they attached; pass them to attachmentUrls or store_file to keep them, the links expire). The person sees a receipt with their answers and your confirmation line; in a DM the receipt stays in the conversation as a record. Free-text messages keep working as before. Give guildId, name (for example callout, shift-change, ticket-request), description (the one line people see in the command list), title (the form's heading, up to 45 characters) and fields, one per line as 'Label | hint | required or optional | kind', up to 5 fields. kind is short (one line, the default), long (a paragraph), 'choice: A, B, C' (pick one of 2 to 25 options, for example the kind of request or the zone) or file (attach up to 3 files, for example a doctor's note or a photo). confirmation is the closing line of the receipt (for example what happens next). owner is your agent name; it comes back in the event. dm=true (the default) also makes the command available in DMs with the bot for members of this server; someone who belongs to several servers that define the same name is asked which one they mean. adminOnly=true shows the command only to server administrators and keeps it out of DMs: use it to try a command before the team sees it, then define it again with adminOnly=false. Calling this again with the same name replaces the definition. The whole server sees a new command at once, so define it when the team has been told what it is for. Up to " + MAX_PER_GUILD + " commands per server. list_commands shows what is defined and the latest submissions; delete_command removes one.", resultConverter = RawTextResult.class)
    public String defineCommand(@ToolParam(description = "Server the command belongs to") String guildId,
                                @ToolParam(description = "Command name: lower-case letters, digits, hyphens; e.g. callout") String name,
                                @ToolParam(description = "One line shown in the command list, up to 100 characters") String description,
                                @ToolParam(description = "Form heading, up to 45 characters") String title,
                                @ToolParam(description = "Fields, one per line: Label | hint | required/optional | short, long, choice: A, B, C or file") String fields,
                                @ToolParam(description = "Closing line of the receipt the person sees, e.g. what happens next", required = false) String confirmation,
                                @ToolParam(description = "Your agent name; comes back as owner in the form_submitted event", required = false) String owner,
                                @ToolParam(description = "true (default) = also available in DMs with the bot for this server's members", required = false) String dm,
                                @ToolParam(description = "true = only server administrators see it (for trying it out); not available in DMs", required = false) String adminOnly) {
        Guild g = guild(guildId);
        String commandName = CommandForms.commandName(name);
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("description is required: the one line people see next to the command");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title is required: the heading of the form");
        }
        List<CommandForms.Field> parsed = CommandForms.parse(fields);
        if (confirmation != null && confirmation.length() > 300) {
            throw new IllegalArgumentException("confirmation is at most 300 characters");
        }
        Def d = new Def();
        d.guildId = g.getId();
        d.name = commandName;
        d.description = description.strip().length() > 100 ? description.strip().substring(0, 100) : description.strip();
        d.title = title.strip().length() > 45 ? title.strip().substring(0, 45) : title.strip();
        d.fields = fields;
        d.confirmation = confirmation == null ? "" : confirmation.strip();
        d.owner = owner == null ? "" : owner.strip();
        d.adminOnly = yes(adminOnly, false);
        d.dm = !d.adminOnly && yes(dm, true);
        d.createdAt = System.currentTimeMillis();
        boolean replacing;
        synchronized (defs) {
            replacing = defs.containsKey(key(d.guildId, d.name));
            long inGuild = defs.values().stream().filter(x -> x.guildId.equals(d.guildId)).count();
            if (!replacing && inGuild >= MAX_PER_GUILD) {
                throw new IllegalArgumentException(g.getName() + " already has " + MAX_PER_GUILD + " commands; delete one first");
            }
        }
        try {
            Command created = g.upsertCommand(Commands.slash(d.name, d.description)
                    .setDefaultPermissions(d.adminOnly ? DefaultMemberPermissions.DISABLED : DefaultMemberPermissions.ENABLED)).complete();
            d.commandId = created.getId();
        } catch (ErrorResponseException ex) {
            if (ex.getErrorResponse() == ErrorResponse.MISSING_ACCESS) {
                throw new IllegalArgumentException("Discord would not let the bot create commands in " + g.getName()
                        + ": it was added to this server without the applications.commands permission. A server administrator "
                        + "needs to authorize the bot again with that scope; nothing else changes for the server.");
            }
            throw new IllegalArgumentException("Discord refused the command: " + ex.getMeaning());
        }
        synchronized (defs) {
            defs.put(key(d.guildId, d.name), d);
            save();
        }
        String dmNote = syncDmCommand(d.name);
        return (replacing ? "Updated /" : "Created /") + d.name + " in " + g.getName() + " with " + parsed.size() + " field(s). "
                + (d.adminOnly ? "Only server administrators can see it for now; define it again with adminOnly=false to open it to everyone. "
                        : "Everyone in the server can use it now" + (d.dm ? ", and its members can use it in a DM with the bot" : "") + ". ")
                + dmNote + "Submissions arrive as form_submitted events with command=/" + d.name + ".";
    }

    @Tool(name = "list_commands", description = "List the slash-command forms defined with define_command: each command's server, fields, who sees it and how many times it has been submitted. Give guildId for one server. Give name as well to see that command's definition in full and its latest submissions (who, when, where and their answers), which is also the record to check if a form_submitted event was missed.", resultConverter = RawTextResult.class)
    public String listCommands(@ToolParam(description = "Only this server", required = false) String guildId,
                               @ToolParam(description = "Show this command in full with its latest submissions", required = false) String name) {
        String only = guildId == null || guildId.isBlank() ? null : guild(guildId).getId();
        String wanted = name == null || name.isBlank() ? null : CommandForms.commandName(name);
        StringBuilder out = new StringBuilder();
        synchronized (defs) {
            for (Def d : defs.values()) {
                if ((only != null && !only.equals(d.guildId)) || (wanted != null && !wanted.equals(d.name))) {
                    continue;
                }
                long count;
                synchronized (submissions) {
                    count = submissions.stream().filter(s -> s.guildId().equals(d.guildId) && s.name().equals(d.name)).count();
                }
                out.append("- /").append(d.name).append(" | ").append(inbox.liveName(d.guildId)).append(" | ").append(d.description)
                   .append(" | ").append(d.adminOnly ? "administrators only" : d.dm ? "server and DMs" : "server only")
                   .append(d.owner.isEmpty() ? "" : " | owner " + d.owner)
                   .append(" | ").append(count).append(" recent submission(s)\n");
                if (wanted != null) {
                    out.append("  Form \"").append(d.title).append("\":\n");
                    for (String line : d.fields.split("[\\n;]")) {
                        if (!line.isBlank()) {
                            out.append("    ").append(line.strip()).append("\n");
                        }
                    }
                    if (!d.confirmation.isEmpty()) {
                        out.append("  Receipt ends with: ").append(d.confirmation).append("\n");
                    }
                    List<Submission> latest = new ArrayList<>();
                    synchronized (submissions) {
                        submissions.descendingIterator().forEachRemaining(s -> {
                            if (latest.size() < 20 && s.guildId().equals(d.guildId) && s.name().equals(d.name)) {
                                latest.add(s);
                            }
                        });
                    }
                    for (Submission s : latest) {
                        out.append("  ").append(compact.time(OffsetDateTime.ofInstant(Instant.ofEpochMilli(s.at()), ZoneOffset.UTC)))
                           .append("  ").append(s.who()).append(" (").append(s.userId()).append("), ").append(s.where()).append(": ")
                           .append(s.answers().replace("\n", " | ")).append("\n");
                    }
                }
            }
        }
        if (out.length() == 0) {
            return wanted != null ? "No command named /" + wanted + " is defined" + (only == null ? "." : " in that server.")
                    : "No slash-command forms are defined" + (only == null ? "" : " in that server") + ". define_command creates one.";
        }
        return out + "(times " + compact.zone().getId() + ")";
    }

    @Tool(name = "delete_command", description = "Remove a slash-command form created with define_command. It disappears from the server's command list at once, and from DMs unless another server still defines the same name.", resultConverter = RawTextResult.class)
    public String deleteCommand(@ToolParam(description = "Server the command belongs to") String guildId,
                                @ToolParam(description = "Command name, e.g. callout") String name) {
        Guild g = guild(guildId);
        String commandName = CommandForms.commandName(name);
        Def d;
        synchronized (defs) {
            d = defs.get(key(g.getId(), commandName));
        }
        if (d == null) {
            throw new IllegalArgumentException("No command named /" + commandName + " is defined in " + g.getName());
        }
        try {
            if (!d.commandId.isEmpty()) {
                g.deleteCommandById(d.commandId).complete();
            }
        } catch (ErrorResponseException ex) {
            if (ex.getErrorResponse() != ErrorResponse.UNKNOWN_COMMAND) {
                throw new IllegalArgumentException("Discord refused to remove the command: " + ex.getMeaning());
            }
        }
        synchronized (defs) {
            defs.remove(key(g.getId(), commandName));
            save();
        }
        String dmNote = syncDmCommand(commandName);
        return "Removed /" + commandName + " from " + g.getName() + ". " + dmNote;
    }

    /**
     * Keeps the DM registration of one command name in step with the definitions: present while
     * at least one server offers that name in DMs, removed when none does. Returns a note for the
     * tool result when something went wrong, otherwise "".
     */
    private String syncDmCommand(String name) {
        Def first = null;
        synchronized (defs) {
            for (Def d : defs.values()) {
                if (d.name.equals(name) && d.dm && !d.adminOnly) {
                    first = d;
                    break;
                }
            }
        }
        try {
            if (first != null) {
                Command created = jda.upsertCommand(Commands.slash(name, first.description)
                        .setContexts(InteractionContextType.BOT_DM)).complete();
                synchronized (defs) {
                    dmCommandIds.put(name, created.getId());
                    save();
                }
            } else {
                String id;
                synchronized (defs) {
                    id = dmCommandIds.remove(name);
                    save();
                }
                if (id != null) {
                    jda.deleteCommandById(id).complete();
                }
            }
            return "";
        } catch (ErrorResponseException ex) {
            if (ex.getErrorResponse() == ErrorResponse.UNKNOWN_COMMAND) {
                return "";
            }
            return "(The DM version of the command could not be updated: " + ex.getMeaning() + ".) ";
        } catch (Exception ex) {
            return "(The DM version of the command could not be updated: " + ex.getMessage() + ".) ";
        }
    }

    // ---- what people do ----

    private Modal modal(Def d) {
        List<CommandForms.Field> fields = CommandForms.parse(d.fields);
        Modal.Builder modal = Modal.create("cmd:" + d.guildId + ":" + d.name, d.title);
        for (int i = 0; i < fields.size(); i++) {
            CommandForms.Field f = fields.get(i);
            String id = "f" + i;
            switch (f.kind()) {
                case CHOICE -> {
                    StringSelectMenu.Builder menu = StringSelectMenu.create(id).setRequired(f.required());
                    if (!f.hint().isEmpty()) {
                        menu.setPlaceholder(f.hint());
                    }
                    for (String choice : f.choices()) {
                        menu.addOption(choice, choice);
                    }
                    modal.addComponents(Label.of(f.label(), menu.build()));
                }
                case FILE -> {
                    AttachmentUpload upload = AttachmentUpload.create(id).setRequired(f.required()).setRequiredRange(1, 3).build();
                    modal.addComponents(f.hint().isEmpty() ? Label.of(f.label(), upload) : Label.of(f.label(), f.hint(), upload));
                }
                default -> {
                    boolean longText = f.kind() == CommandForms.Kind.LONG;
                    TextInput.Builder input = TextInput.create(id, longText ? TextInputStyle.PARAGRAPH : TextInputStyle.SHORT)
                            .setRequired(f.required())
                            .setMaxLength(longText ? 1000 : 200);
                    if (!f.hint().isEmpty()) {
                        input.setPlaceholder(f.hint());
                    }
                    modal.addComponents(Label.of(f.label(), input.build()));
                }
            }
        }
        return modal.build();
    }

    /** The definitions of this name a person can use in a DM: those of servers they belong to. */
    private List<Def> dmChoices(String name, User user) {
        List<Def> out = new ArrayList<>();
        synchronized (defs) {
            for (Def d : defs.values()) {
                if (!d.name.equals(name) || !d.dm || d.adminOnly) {
                    continue;
                }
                Guild g = jda.getGuildById(d.guildId);
                if (g != null && g.getMemberById(user.getId()) != null) {
                    out.add(d);
                }
            }
        }
        return out;
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        try {
            String name = event.getName();
            if (event.isFromGuild()) {
                Def d;
                synchronized (defs) {
                    d = defs.get(key(event.getGuild().getId(), name));
                }
                if (d == null) {
                    event.reply("This command is not set up here any more. Send a message instead.").setEphemeral(true).queue();
                    return;
                }
                event.replyModal(modal(d)).queue();
                return;
            }
            List<Def> choices = dmChoices(name, event.getUser());
            if (choices.isEmpty()) {
                event.reply("This form is not available for you here. Just send your request as a message.").setEphemeral(true).queue();
            } else if (choices.size() == 1) {
                event.replyModal(modal(choices.get(0))).queue();
            } else {
                List<Button> buttons = new ArrayList<>();
                for (Def d : choices.subList(0, Math.min(5, choices.size()))) {
                    String label = inbox.liveName(d.guildId);
                    buttons.add(Button.primary("cmdpick:" + d.guildId + ":" + d.name, label.length() > 80 ? label.substring(0, 80) : label));
                }
                event.reply("Which team is this for?").setComponents(ActionRow.of(buttons)).setEphemeral(true).queue();
            }
        } catch (Exception ex) {
            System.err.println("Slash command /" + event.getName() + " failed: " + ex);
            try {
                event.reply("Something went wrong opening that form. Send your request as a message instead.").setEphemeral(true).queue();
            } catch (Exception ignored) {
                // the interaction was already answered
            }
        }
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String id = event.getComponentId();
        if (!id.startsWith("cmdpick:")) {
            return;
        }
        try {
            String[] parts = id.split(":", 3);
            Def d;
            synchronized (defs) {
                d = defs.get(key(parts[1], parts[2]));
            }
            if (d == null) {
                event.reply("That form is no longer available. Send your request as a message instead.").setEphemeral(true).queue();
                return;
            }
            event.replyModal(modal(d)).queue();
        } catch (Exception ex) {
            System.err.println("Slash command team choice failed: " + ex);
        }
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        String id = event.getModalId();
        if (!id.startsWith("cmd:")) {
            return;
        }
        try {
            String[] parts = id.split(":", 3);
            Def d;
            synchronized (defs) {
                d = defs.get(key(parts[1], parts[2]));
            }
            if (d == null) {
                event.reply("That form is no longer available, so this was not recorded. Send your request as a message instead.").setEphemeral(true).queue();
                return;
            }
            List<CommandForms.Field> fields = CommandForms.parse(d.fields);
            List<String> answers = new ArrayList<>();
            List<String> files = new ArrayList<>();
            for (int i = 0; i < fields.size(); i++) {
                CommandForms.Field f = fields.get(i);
                ModalMapping value = event.getValue("f" + i);
                if (value == null) {
                    continue;
                }
                String text;
                switch (f.kind()) {
                    case CHOICE -> text = String.join(", ", value.getAsStringList());
                    case FILE -> {
                        List<String> names = new ArrayList<>();
                        for (Message.Attachment a : value.getAsAttachmentList()) {
                            names.add(a.getFileName());
                            files.add(a.getUrl());
                        }
                        text = names.isEmpty() ? "" : String.join(", ", names) + " (attached)";
                    }
                    default -> text = value.getAsString();
                }
                String line = CommandForms.answerLine(f, text);
                if (line != null) {
                    answers.add(line);
                }
            }
            User user = event.getUser();
            Guild g = jda.getGuildById(d.guildId);
            Member member = g == null ? null : g.getMemberById(user.getId());
            String who = member != null ? member.getEffectiveName() : user.getGlobalName() != null ? user.getGlobalName() : user.getName();
            boolean inServer = event.isFromGuild();
            String receipt = CommandForms.receipt(d.title, answers, d.confirmation);
            // In a server only the sender sees the receipt; in a DM it stays in the conversation as the record.
            event.reply(receipt).setEphemeral(inServer).queue();

            String where = inServer ? "#" + event.getChannel().getName() : "DM";
            remember(new Submission(d.guildId, d.name, user.getId(), who, System.currentTimeMillis(), where, String.join("\n", answers)));

            Map<String, Object> f = new LinkedHashMap<>();
            f.put("command", "/" + d.name);
            f.put("formTitle", d.title);
            f.put("owner", d.owner.isEmpty() ? null : d.owner);
            f.put("answers", answers);
            f.put("attachments", files);
            f.put("userId", user.getId());
            f.put("name", who);
            f.put("roles", member == null ? List.of() : member.getRoles().stream().map(Role::getName).toList());
            f.put("roster", roster.fieldsOf(user.getId()).entrySet().stream().map(x -> x.getKey() + "=" + x.getValue()).toList());
            f.put("submittedIn", inServer ? "channel" : "dm");
            f.put("channelId", inServer ? event.getChannel().getId() : null);
            f.put("channelName", inServer ? event.getChannel().getName() : null);
            f.put("receiptShown", receipt.length() > 400 ? receipt.substring(0, 400) + "..." : receipt);
            try {
                inbox.pushEvent(d.guildId, "form_submitted", f);
            } catch (Exception ex) {
                System.err.println("Could not push form_submitted for /" + d.name + ": " + ex.getMessage());
            }
        } catch (Exception ex) {
            System.err.println("Slash command form submission failed: " + ex);
            try {
                event.reply("Something went wrong recording that. Please send it as a message instead.").setEphemeral(true).queue();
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

    private void remember(Submission s) {
        synchronized (submissions) {
            submissions.addLast(s);
            while (submissions.size() > MAX_SUBMISSIONS) {
                submissions.removeFirst();
            }
        }
        if (submissionsFile != null) {
            try {
                Files.write(submissionsFile, List.of(String.join("\t", s.guildId(), s.name(), s.userId(), b64(s.who()),
                        String.valueOf(s.at()), b64(s.where()), b64(s.answers()))), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception ex) {
                System.err.println("Could not record a command submission: " + ex.getMessage());
            }
        }
    }

    /** Must be called with the defs lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            for (Def d : defs.values()) {
                lines.add(String.join("\t", "D", d.guildId, d.name, b64(d.description), b64(d.title), b64(d.fields), b64(d.confirmation),
                        b64(d.owner), d.dm ? "1" : "0", d.adminOnly ? "1" : "0", d.commandId, String.valueOf(d.createdAt)));
            }
            for (Map.Entry<String, String> e : dmCommandIds.entrySet()) {
                lines.add(String.join("\t", "G", e.getKey(), e.getValue()));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save slash commands to " + file + ": " + ex.getMessage());
        }
    }

    private void load() {
        try {
            if (file != null && Files.exists(file)) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String[] f = line.split("\t", -1);
                    if (f.length >= 12 && f[0].equals("D")) {
                        Def d = new Def();
                        d.guildId = f[1];
                        d.name = f[2];
                        d.description = unb64(f[3]);
                        d.title = unb64(f[4]);
                        d.fields = unb64(f[5]);
                        d.confirmation = unb64(f[6]);
                        d.owner = unb64(f[7]);
                        d.dm = "1".equals(f[8]);
                        d.adminOnly = "1".equals(f[9]);
                        d.commandId = f[10];
                        d.createdAt = Long.parseLong(f[11]);
                        defs.put(key(d.guildId, d.name), d);
                    } else if (f.length >= 3 && f[0].equals("G")) {
                        dmCommandIds.put(f[1], f[2]);
                    }
                }
            }
            if (submissionsFile != null && Files.exists(submissionsFile)) {
                List<String> lines = Files.readAllLines(submissionsFile, StandardCharsets.UTF_8);
                for (String line : lines.subList(Math.max(0, lines.size() - MAX_SUBMISSIONS), lines.size())) {
                    String[] f = line.split("\t", -1);
                    if (f.length >= 7) {
                        submissions.addLast(new Submission(f[0], f[1], f[2], unb64(f[3]), Long.parseLong(f[4]), unb64(f[5]), unb64(f[6])));
                    }
                }
            }
        } catch (Exception ex) {
            System.err.println("Could not load slash commands: " + ex.getMessage());
        }
    }
}
