package dev.saseq.services;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a message that is over Discord's length limit into parts that each fit, the way a
 * person would: at a blank line if there is one, otherwise at a line break, otherwise at a
 * space. A code block that is cut is closed at the end of one part and reopened in the next,
 * so each part still shows correctly. Pure text handling, tested directly.
 */
public final class MessageSplitter {

    public static final int DISCORD_LIMIT = 2000;
    public static final int MAX_PARTS = 10;

    private MessageSplitter() {
    }

    public static List<String> split(String text) {
        return split(text, DISCORD_LIMIT);
    }

    /**
     * For text that has to stay one message (an edit, a message with buttons): refuses it when it
     * is over the limit, with the size and what to do, instead of echoing the whole text back.
     */
    public static void requireFits(String text, String what) {
        if (text != null && text.length() > DISCORD_LIMIT) {
            throw new IllegalArgumentException(what + " can hold " + DISCORD_LIMIT + " characters and this is " + text.length()
                    + ". Shorten it, or keep the first part here and send the rest as a new message.");
        }
    }

    public static List<String> split(String text, int limit) {
        List<String> parts = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return parts;
        }
        if (text.length() <= limit) {
            parts.add(text);
            return parts;
        }
        String rest = text;
        boolean reopen = false; // the previous part was cut inside a ``` block
        while (!rest.isEmpty()) {
            String prefix = reopen ? "```\n" : "";
            int room = limit - prefix.length();
            if (rest.length() <= room) {
                parts.add(prefix + rest);
                break;
            }
            // Leave room to close a code block in case this part ends inside one.
            int budget = room - 4;
            int cut = cutPoint(rest, budget);
            String chunk = rest.substring(0, cut);
            rest = stripLeadingBreaks(rest.substring(cut));
            String piece = prefix + stripTrailing(chunk);
            boolean inside = fences(piece) % 2 == 1;
            if (inside) {
                piece = piece + "\n```";
            }
            if (!piece.isBlank()) {
                parts.add(piece);
            }
            reopen = inside;
        }
        return parts;
    }

    /** The best place at or before {@code budget} to end a part: a blank line, a line break, a space, or the limit itself. */
    static int cutPoint(String text, int budget) {
        int floor = budget / 3; // never cut so early that a part is mostly empty
        int blank = text.lastIndexOf("\n\n", budget);
        if (blank >= floor) {
            return blank;
        }
        int line = text.lastIndexOf('\n', budget);
        if (line >= floor) {
            return line;
        }
        int space = text.lastIndexOf(' ', budget);
        if (space >= floor) {
            return space;
        }
        return budget;
    }

    private static int fences(String text) {
        int count = 0;
        int at = text.indexOf("```");
        while (at >= 0) {
            count++;
            at = text.indexOf("```", at + 3);
        }
        return count;
    }

    private static String stripLeadingBreaks(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == '\n' || s.charAt(i) == '\r')) {
            i++;
        }
        if (i == 0 && !s.isEmpty() && s.charAt(0) == ' ') {
            i = 1; // the space the part was cut at
        }
        return s.substring(i);
    }

    private static String stripTrailing(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r' || s.charAt(end - 1) == ' ')) {
            end--;
        }
        return s.substring(0, end);
    }
}
