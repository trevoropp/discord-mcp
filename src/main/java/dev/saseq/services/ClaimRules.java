package dev.saseq.services;

import java.util.List;

/**
 * The rules for a first-come question with a set number of places: a shift to cover, routes to
 * claim. Each person can hold one place; once the places are gone the question is closed. Kept
 * free of Discord so the rules can be tested alone.
 */
public final class ClaimRules {

    private ClaimRules() {}

    public static final int MAX_SLOTS = 25;
    public static final String DEFAULT_CLOSED_TEXT = "This has been filled.";

    public enum Result {
        /** The tap takes a place and places remain. */
        CLAIMED,
        /** The tap takes the last place: the question closes. */
        CLAIMED_AND_FULL,
        /** Every place was already taken. */
        ALREADY_FULL,
        /** This person already holds a place. */
        ALREADY_CLAIMED
    }

    /** {@code holders}: the people who already hold a place, in the order they took it. */
    public static Result decide(List<String> holders, String userId, int slots, boolean closed) {
        if (holders.contains(userId)) {
            return Result.ALREADY_CLAIMED;
        }
        if (closed || holders.size() >= slots) {
            return Result.ALREADY_FULL;
        }
        return holders.size() + 1 >= slots ? Result.CLAIMED_AND_FULL : Result.CLAIMED;
    }

    /** How many places a question has: 1 unless told otherwise, at most {@link #MAX_SLOTS}. */
    public static int slots(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        int n;
        try {
            n = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("slots must be a number");
        }
        if (n < 1 || n > MAX_SLOTS) {
            throw new IllegalArgumentException("slots must be between 1 and " + MAX_SLOTS);
        }
        return n;
    }

    /** What the person who tapped sees on their own copy, or what a public post shows for them. */
    public static String ownLine(String label, String who, String time, int position, int slots) {
        return "**" + label + "**: " + who + ", " + time + (slots > 1 ? " (" + position + " of " + slots + ")" : "");
    }

    /**
     * What everyone else sees once the places are gone. By default it does not say who took them
     * (a coworker's schedule is theirs to share); with {@code showNames} it lists them.
     */
    public static String closedLine(boolean showNames, String label, List<String> names, String closedText, String time) {
        if (showNames && !names.isEmpty()) {
            return "**" + label + "**: " + String.join(", ", names) + ", " + time;
        }
        return closedText == null || closedText.isBlank() ? DEFAULT_CLOSED_TEXT : closedText.strip();
    }
}
