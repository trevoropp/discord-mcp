package dev.saseq.services;

import java.util.ArrayList;
import java.util.List;

/**
 * The text rules behind slash-command forms, kept apart from Discord so they can be tested
 * directly: what a command may be called, how its fields are written, and how a submission is
 * shown. A field is one line: {@code Label | hint | required or optional | kind}, where kind is
 * {@code short} (one line of text, the default), {@code long} (a paragraph),
 * {@code choice: A, B, C} (pick one from a list) or {@code file} (attach up to three files).
 */
public final class CommandForms {

    public static final int MAX_FIELDS = 5;
    public static final int MAX_CHOICES = 25;

    public enum Kind { SHORT, LONG, CHOICE, FILE }

    public record Field(String label, String hint, boolean required, Kind kind, List<String> choices) {}

    private CommandForms() {
    }

    /** A command name as Discord accepts it: lower case, 1 to 32 letters, digits, hyphens or underscores. A leading slash and spaces are tidied. */
    public static String commandName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("name is required, for example callout");
        }
        String name = raw.strip().toLowerCase().replaceAll("^/+", "").replaceAll("\\s+", "-");
        if (!name.matches("[a-z0-9_-]{1,32}")) {
            throw new IllegalArgumentException("A command name is 1 to 32 lower-case letters, digits, hyphens or underscores, for example callout or shift-change");
        }
        return name;
    }

    public static List<Field> parse(String raw) {
        List<Field> out = new ArrayList<>();
        if (raw != null) {
            for (String line : raw.split("[\\n;]")) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\\|", -1);
                String label = parts[0].strip();
                if (label.isEmpty()) {
                    continue;
                }
                String hint = parts.length > 1 ? parts[1].strip() : "";
                boolean required = parts.length <= 2 || !parts[2].strip().toLowerCase().startsWith("opt");
                String kindText = parts.length > 3 ? parts[3].strip() : "";
                String lower = kindText.toLowerCase();
                Kind kind = Kind.SHORT;
                List<String> choices = List.of();
                if (lower.startsWith("long")) {
                    kind = Kind.LONG;
                } else if (lower.startsWith("file")) {
                    kind = Kind.FILE;
                } else if (lower.startsWith("choice")) {
                    kind = Kind.CHOICE;
                    int colon = kindText.indexOf(':');
                    List<String> found = new ArrayList<>();
                    if (colon >= 0) {
                        for (String c : kindText.substring(colon + 1).split(",")) {
                            String choice = c.strip();
                            if (!choice.isEmpty() && !found.contains(choice)) {
                                found.add(choice.length() > 100 ? choice.substring(0, 100) : choice);
                            }
                        }
                    }
                    if (found.size() < 2 || found.size() > MAX_CHOICES) {
                        throw new IllegalArgumentException("A choice field lists 2 to " + MAX_CHOICES + " options, for example: Request | | required | choice: Add a shift, Drop a shift, Swap a shift");
                    }
                    choices = List.copyOf(found);
                }
                out.add(new Field(label.length() > 45 ? label.substring(0, 45) : label,
                        hint.length() > 100 ? hint.substring(0, 100) : hint, required, kind, choices));
            }
        }
        if (out.isEmpty() || out.size() > MAX_FIELDS) {
            throw new IllegalArgumentException("Give 1 to " + MAX_FIELDS + " fields, one per line: Label | hint | required/optional | short, long, choice: A, B, C or file");
        }
        return out;
    }

    /** One line of a submission as the agent and the person see it, or null when the field was left empty. */
    public static String answerLine(Field field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return field.label() + ": " + value.strip();
    }

    /** What the person sees after submitting: the title, their answers, and the closing line. */
    public static String receipt(String title, List<String> answers, String confirmation) {
        StringBuilder sb = new StringBuilder("**").append(title).append("** received:\n");
        for (String a : answers) {
            sb.append("> ").append(a.replace("\n", "\n> ")).append("\n");
        }
        sb.append(confirmation == null || confirmation.isBlank() ? "Thanks, this has been passed along." : confirmation.strip());
        String text = sb.toString();
        return text.length() > 1900 ? text.substring(0, 1900) + "..." : text;
    }
}
