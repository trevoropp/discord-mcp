package dev.saseq.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Member join and leave events wait here until the next real push for that server.
 * They are never sent as a wake of their own.
 */
public final class HeldMemberEvents {

    public record Event(String type, Map<String, Object> fields) {
        public Event {
            fields = fields == null ? Map.of() : Map.copyOf(fields);
        }
    }

    private final Map<String, List<Event>> byGuild = new ConcurrentHashMap<>();

    public void hold(String guildId, String type, Map<String, Object> fields) {
        if (guildId == null || guildId.isBlank() || !WakePolicy.holdMemberEvent(type)) {
            return;
        }
        byGuild.compute(guildId, (id, existing) -> {
            List<Event> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
            next.add(new Event(type, fields == null ? Map.of() : new LinkedHashMap<>(fields)));
            return next;
        });
    }

    /** Removes and returns every held member event for this server, oldest first. */
    public List<Event> drain(String guildId) {
        if (guildId == null) {
            return List.of();
        }
        List<Event> held = byGuild.remove(guildId);
        return held == null ? List.of() : List.copyOf(held);
    }

    public boolean hasHeld(String guildId) {
        List<Event> held = guildId == null ? null : byGuild.get(guildId);
        return held != null && !held.isEmpty();
    }
}
