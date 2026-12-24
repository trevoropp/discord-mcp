package dev.saseq.services;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether a wake led to anything visible. After a message wake is delivered, the bot watches the
 * same channel or DM for ten minutes: if it posts or reacts there, the wake counts as acted on;
 * if not, as no visible action. It is a proxy (an agent may have acted somewhere else, or made a
 * note), but per channel and over days it shows where wakes are spent for nothing.
 */
public final class WakeOutcomes {

    public static final long WINDOW_MILLIS = 10L * 60 * 1000;
    private static final int MAX_PENDING = 2000;

    public record Result(String guildId, String channelLabel, boolean acted) {}

    private record Pending(String guildId, String channelLabel, String placeId, long sentAt) {}

    private final List<Pending> pending = new ArrayList<>();
    /** channel or DM-channel ID -> when the bot last posted or reacted there. */
    private final Map<String, Long> lastBotAction = new ConcurrentHashMap<>();

    public void noteWake(String guildId, String channelLabel, String placeId, long now) {
        if (guildId == null || placeId == null) {
            return;
        }
        synchronized (pending) {
            if (pending.size() < MAX_PENDING) {
                pending.add(new Pending(guildId, channelLabel, placeId, now));
            }
        }
    }

    public void noteBotAction(String placeId, long now) {
        if (placeId != null) {
            lastBotAction.put(placeId, now);
        }
    }

    /** Wakes whose ten minutes are up, each with whether the bot acted in that place since the wake. */
    public List<Result> settle(long now) {
        List<Result> out = new ArrayList<>();
        synchronized (pending) {
            Iterator<Pending> it = pending.iterator();
            while (it.hasNext()) {
                Pending p = it.next();
                if (now - p.sentAt() < WINDOW_MILLIS) {
                    continue;
                }
                Long action = lastBotAction.get(p.placeId());
                out.add(new Result(p.guildId(), p.channelLabel(), action != null && action >= p.sentAt()));
                it.remove();
            }
        }
        lastBotAction.values().removeIf(at -> now - at > 6 * WINDOW_MILLIS);
        return out;
    }
}
