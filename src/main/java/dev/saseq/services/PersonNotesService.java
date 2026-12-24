package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Short notes about people, kept by the bot so every agent works from the same memory of a
 * person instead of each agent keeping its own. A note belongs to one server (or to "all"), and
 * the notes for the routed server ride along with each webhook push as {@code senderNotes}, so
 * an agent sees them without asking.
 *
 * Scoping is a convention, not access control: a server's agent passes its own guildId and gets
 * that server's notes plus the shared ones, while a coordinator can ask for everything. Notes are
 * saved to {@code NOTES_FILE}, or next to the DM inbox when that is not set.
 */
@Service
public class PersonNotesService {

    public static final String ALL = "all";
    private static final int MAX_NOTE_LENGTH = 500;
    private static final String HEADER = "# discord-mcp person notes v1";

    private record Note(long id, String userId, String guildId, OffsetDateTime at, String text) {}

    private final JDA jda;
    private final CompactFormatter compact;
    private final Path file;
    private final List<Note> notes = new ArrayList<>();
    private long nextId = 1;

    public PersonNotesService(JDA jda,
                              CompactFormatter compact,
                              @Value("${NOTES_FILE:}") String notesFilePath,
                              @Value("${INBOX_FILE:}") String inboxFilePath) {
        this.jda = jda;
        this.compact = compact;
        if (notesFilePath != null && !notesFilePath.isBlank()) {
            this.file = Path.of(notesFilePath.trim());
        } else if (inboxFilePath != null && !inboxFilePath.isBlank()) {
            this.file = Path.of(inboxFilePath.trim()).resolveSibling("person-notes.txt");
        } else {
            this.file = null;
        }
        load();
        System.out.println("Person notes: " + notes.size() + " note(s) loaded"
                + (file == null ? " (memory only: set INBOX_FILE or NOTES_FILE to keep them)" : " from " + file));
    }

    /** Most recent notes about a person for one server (plus shared ones), newest last, ready to show. */
    public List<String> notesFor(String userId, String guildId, int max) {
        List<String> out = new ArrayList<>();
        synchronized (notes) {
            for (Note n : notes) {
                if (n.userId().equals(userId) && (n.guildId().equals(ALL) || n.guildId().equals(guildId))) {
                    out.add(compact.time(n.at()) + ": " + n.text());
                }
            }
        }
        return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
    }

    private String scopeName(String guildId) {
        if (ALL.equals(guildId)) {
            return "all servers";
        }
        Guild guild = jda.getGuildById(guildId);
        return guild == null ? guildId : guild.getName();
    }

    @Tool(name = "save_person_note", description = "Save a short, lasting note about a person so every agent remembers it: a preference, a commitment they made, a warning they were given, context for next time. Notes for the routed server arrive with every webhook push from that person as senderNotes, so write them to be useful months later: one fact per note, with the date of the event if it matters. Not for chit-chat or anything already obvious from the DM history (use search_dms for history). Pass your own server's guildId so the note stays with that business; pass guildId=all only for something every business should know.", resultConverter = RawTextResult.class)
    public String savePersonNote(@ToolParam(description = "Discord user ID of the person the note is about") String userId,
                                 @ToolParam(description = "Server the note belongs to, or 'all' for every server") String guildId,
                                 @ToolParam(description = "The note, at most " + MAX_NOTE_LENGTH + " characters") String note) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId cannot be empty");
        }
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("note cannot be empty");
        }
        String text = note.strip();
        if (text.length() > MAX_NOTE_LENGTH) {
            throw new IllegalArgumentException("note is " + text.length() + " characters; the limit is " + MAX_NOTE_LENGTH);
        }
        String scope = scope(guildId, true);
        Note saved;
        synchronized (notes) {
            saved = new Note(nextId++, userId.trim(), scope, OffsetDateTime.now(), text);
            notes.add(saved);
            save();
        }
        return "Saved note #" + saved.id() + " about " + userId.trim() + " for " + scopeName(scope) + ".";
    }

    @Tool(name = "get_person_notes", description = "Read the saved notes about a person. Pass your server's guildId to get that server's notes plus the shared ones (what a server agent should do); omit guildId or pass 'all' to see every note about them across all servers (for a coordinator or the owner). Each line starts with the note number, used by delete_person_note.", resultConverter = RawTextResult.class)
    public String getPersonNotes(@ToolParam(description = "Discord user ID") String userId,
                                 @ToolParam(description = "Only notes for this server plus shared ones; omit or 'all' for every note", required = false) String guildId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId cannot be empty");
        }
        String scope = scope(guildId, false);
        List<String> lines = new ArrayList<>();
        synchronized (notes) {
            for (Note n : notes) {
                if (!n.userId().equals(userId.trim())) {
                    continue;
                }
                if (scope.equals(ALL) || n.guildId().equals(ALL) || n.guildId().equals(scope)) {
                    lines.add("- #" + n.id() + " [" + scopeName(n.guildId()) + "] " + compact.time(n.at()) + ": " + n.text());
                }
            }
        }
        return lines.isEmpty() ? "No notes saved about " + userId.trim() + "." : String.join("\n", lines);
    }

    @Tool(name = "delete_person_note", description = "Delete one saved note by its number (shown by get_person_notes), for a note that is wrong or no longer true. To correct a note, delete it and save a new one.", resultConverter = RawTextResult.class)
    public String deletePersonNote(@ToolParam(description = "Note number, e.g. 12") String noteId) {
        long id;
        try {
            id = Long.parseLong(noteId == null ? "" : noteId.trim().replace("#", ""));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("noteId must be a number");
        }
        synchronized (notes) {
            boolean removed = notes.removeIf(n -> n.id() == id);
            if (!removed) {
                throw new IllegalArgumentException("No note #" + id);
            }
            save();
        }
        return "Deleted note #" + id + ".";
    }

    private String scope(String guildId, boolean required) {
        if (guildId == null || guildId.isBlank()) {
            if (required) {
                throw new IllegalArgumentException("guildId is required: a server ID, or 'all'");
            }
            return ALL;
        }
        String g = guildId.trim();
        if (g.equalsIgnoreCase(ALL)) {
            return ALL;
        }
        if (jda.getGuildById(g) == null) {
            throw new IllegalArgumentException("Server not found by guildId");
        }
        return g;
    }

    // ---- persistence: id, userId, guildId, time, base64(text), tab-separated ----

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t");
                if (f.length < 5) {
                    continue;
                }
                long id = Long.parseLong(f[0]);
                notes.add(new Note(id, f[1], f[2], OffsetDateTime.parse(f[3]),
                        new String(Base64.getDecoder().decode(f[4]), StandardCharsets.UTF_8)));
                nextId = Math.max(nextId, id + 1);
            }
        } catch (Exception ex) {
            System.err.println("Could not load person notes from " + file + ": " + ex.getMessage());
        }
    }

    /** Must be called with the notes lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>(notes.size() + 1);
            lines.add(HEADER);
            for (Note n : notes) {
                lines.add(n.id() + "\t" + n.userId() + "\t" + n.guildId() + "\t" + n.at() + "\t"
                        + Base64.getEncoder().encodeToString(n.text().getBytes(StandardCharsets.UTF_8)));
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            System.err.println("Could not save person notes to " + file + ": " + ex.getMessage());
        }
    }
}
