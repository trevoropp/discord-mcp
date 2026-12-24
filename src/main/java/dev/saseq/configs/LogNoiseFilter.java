package dev.saseq.configs;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Keeps two lines out of the log that say nothing about the bot's health and were most of it.
 * Every MCP client sends a "notifications/..." message when it connects, and newer clients first
 * ask for "server/discover" before falling back to what this server speaks; the MCP layer logs
 * each of those as a missing handler. They are expected and harmless, and with them gone a real
 * warning or error is easy to see.
 */
public class LogNoiseFilter extends Filter<ILoggingEvent> {

    @Override
    public FilterReply decide(ILoggingEvent event) {
        return isNoise(event.getFormattedMessage()) ? FilterReply.DENY : FilterReply.NEUTRAL;
    }

    static boolean isNoise(String message) {
        return message != null
                && (message.startsWith("Missing handler for notification type: notifications/")
                || message.contains("Missing handler for request type: server/discover"));
    }
}
