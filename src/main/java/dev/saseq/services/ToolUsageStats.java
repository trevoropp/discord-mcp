package dev.saseq.services;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Counts every MCP tool call: how many times each tool ran, how many bytes it returned, and how
 * long it took. The point is to give the agents a true, server-side measure of what their tool
 * use costs in context instead of estimating it from their own side. One log line is written per
 * call, and {@code get_tool_usage} returns the totals for the last days. The counts are kept per
 * day on disk ({@link UsageLedger}), so a restart or a deploy does not reset them.
 */
@Service
public class ToolUsageStats implements DisposableBean {

    private final UsageLedger ledger;
    private final ZoneId zone;
    private final ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tool-usage-saver");
        t.setDaemon(true);
        return t;
    });

    public ToolUsageStats(@Value("${INBOX_FILE:}") String inboxFilePath,
                          @Value("${DISPLAY_TIMEZONE:${DM_LOG_TIMEZONE:Pacific/Honolulu}}") String timezone) {
        this.ledger = new UsageLedger(inboxFilePath == null || inboxFilePath.isBlank() ? null
                : Path.of(inboxFilePath.trim()).resolveSibling("tool-usage.txt"));
        ZoneId z;
        try {
            z = ZoneId.of(timezone == null || timezone.isBlank() ? "Pacific/Honolulu" : timezone.trim());
        } catch (Exception ex) {
            z = ZoneId.of("Pacific/Honolulu");
        }
        this.zone = z;
        saver.scheduleWithFixedDelay(this::save, 2, 2, TimeUnit.MINUTES);
    }

    private String today() {
        return LocalDate.now(zone).toString();
    }

    private void save() {
        try {
            ledger.save(LocalDate.now(zone).minusDays(UsageLedger.DAYS_KEPT - 1L).toString());
        } catch (Exception ex) {
            System.err.println("Could not save tool usage: " + ex.getMessage());
        }
    }

    @Override
    public void destroy() {
        save();
        saver.shutdownNow();
    }

    /** Wraps a tool callback so every call is measured and logged. */
    public ToolCallback wrap(ToolCallback inner) {
        String name = inner.getToolDefinition().name();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return inner.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return inner.getToolMetadata();
            }

            @Override
            public String call(String toolInput) {
                return measured(name, () -> inner.call(toolInput));
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return measured(name, () -> inner.call(toolInput, toolContext));
            }
        };
    }

    private interface Call {
        String run();
    }

    private String measured(String name, Call call) {
        long start = System.nanoTime();
        try {
            String result = call.run();
            long ms = (System.nanoTime() - start) / 1_000_000;
            long size = result == null ? 0 : result.getBytes(StandardCharsets.UTF_8).length;
            ledger.add(today(), name, size, ms, false);
            System.out.println("tool " + name + " " + size + " bytes " + ms + " ms");
            return result;
        } catch (RuntimeException ex) {
            long ms = (System.nanoTime() - start) / 1_000_000;
            ledger.add(today(), name, 0, ms, true);
            System.out.println("tool " + name + " error " + ms + " ms: " + ex.getMessage());
            throw ex;
        }
    }

    @Tool(name = "get_tool_usage", description = "Server-side usage of every MCP tool over the last days: calls, total and average bytes returned (what lands in your context), largest single response, average duration and error count, plus a total per day. The figures are kept on disk, so a restart or deploy of the bot does not reset them (up to 35 days). days picks the window (default 7; 1 = today only). Use this to measure and reduce your own token cost. Pass reset=true to erase everything on record after reading it.", resultConverter = RawTextResult.class)
    public String getToolUsage(@ToolParam(description = "How many days back, 1-35 (default 7; 1 = today)", required = false) String days,
                               @ToolParam(description = "true = erase the record after returning it (default false)", required = false) String reset) {
        int n = 7;
        if (days != null && !days.isBlank()) {
            try {
                n = Math.max(1, Math.min(UsageLedger.DAYS_KEPT, Integer.parseInt(days.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("days must be a number");
            }
        }
        String from = LocalDate.now(zone).minusDays(n - 1L).toString();
        Map<String, long[]> totals = ledger.totals(from);
        if (totals.isEmpty()) {
            return "No tool calls recorded since " + from + "." + (ledger.firstDay() == null ? "" : " The record starts " + ledger.firstDay() + ".");
        }
        long totalCalls = totals.values().stream().mapToLong(c -> c[0]).sum();
        long totalBytes = totals.values().stream().mapToLong(c -> c[1]).sum();
        String rows = totals.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[1]).reversed())
                .map(e -> {
                    long[] c = e.getValue();
                    long ok = Math.max(1, c[0] - c[3]);
                    return String.format("- %s: %d calls, %,d bytes total, %,d avg, %,d max, %d ms avg%s",
                            e.getKey(), c[0], c[1], c[1] / ok, c[4], c[2] / Math.max(1, c[0]),
                            c[3] > 0 ? ", " + c[3] + " error(s)" : "");
                })
                .collect(Collectors.joining("\n"));
        String perDay = ledger.byDay(from).entrySet().stream()
                .map(d -> d.getKey().substring(5) + ": " + String.format("%,d", d.getValue()[1]) + " bytes in " + d.getValue()[0] + " calls")
                .collect(Collectors.joining("; "));
        String out = "Tool usage since " + from + " (" + n + " day(s), " + zone.getId() + "; the record starts " + ledger.firstDay() + "): "
                + totalCalls + " calls, " + String.format("%,d", totalBytes) + " bytes returned, roughly "
                + String.format("%,d", totalBytes / 4) + " tokens.\nBy day: " + perDay + "\n" + rows;
        if ("true".equalsIgnoreCase(reset)) {
            ledger.clear();
            out += "\n(record erased)";
        }
        return out;
    }
}
