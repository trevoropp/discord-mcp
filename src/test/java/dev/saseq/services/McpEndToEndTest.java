package dev.saseq.services;

import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Starts the whole bot the way production does (every service wired, the web server up, the MCP
 * endpoint live) with a stand-in for the Discord connection, and talks to it over HTTP the way an
 * agent's MCP client does. It answers what the other tests cannot: does the application start,
 * are all tools offered, does a call come back as text, does an error reach the caller with its
 * message, and does a picture come back as an image. A framework upgrade that changes any of
 * that fails here, not in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("http")
class McpEndToEndTest {

    /** How many tools the bot offers. Change this when a tool is added or removed on purpose. */
    private static final int TOOLS = 132;
    private static final String CHANNEL = "1564722219232272387";

    private static HttpServer pictures;
    private static byte[] jpeg;

    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS)
    private JDA jda;

    @Value("${local.server.port}")
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicInteger ids = new AtomicInteger(1);

    @DynamicPropertySource
    static void dataFiles(DynamicPropertyRegistry registry) throws Exception {
        Path dir = Files.createTempDirectory("mcp-e2e");
        registry.add("INBOX_FILE", () -> dir.resolve("dm-inbox.txt").toString());
        registry.add("logging.file.name", () -> dir.resolve("logs/bot.log").toString());
    }

    @BeforeAll
    static void servePictures() throws Exception {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.ORANGE);
        g.fillRect(0, 0, 64, 64);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        jpeg = out.toByteArray();
        pictures = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pictures.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, jpeg.length);
            exchange.getResponseBody().write(jpeg);
            exchange.close();
        });
        pictures.start();
    }

    @AfterAll
    static void stopPictures() {
        if (pictures != null) {
            pictures.stop(0);
        }
    }

    /** One JSON-RPC request to the MCP endpoint; returns the "result" object. */
    private Map<String, Object> rpc(String method, String paramsJson) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":" + ids.getAndIncrement() + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), method + " answered: " + response.body());
        String text = response.body().strip();
        if (!text.startsWith("{")) {
            // a server-sent-events frame: the JSON is on its data line
            String data = null;
            for (String line : text.split("\n")) {
                if (line.startsWith("data:")) {
                    data = line.substring(5).strip();
                }
            }
            text = data == null ? text : data;
        }
        Map<String, Object> answer = MiniJson.object(text);
        assertTrue(answer.containsKey("result"), method + " answered without a result: " + text);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) answer.get("result");
        return result;
    }

    private Map<String, Object> call(String tool, String argumentsJson) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + argumentsJson + "}");
    }

    private static Map<?, ?> firstContent(Map<String, Object> result) {
        List<?> content = (List<?>) result.get("content");
        assertTrue(content != null && !content.isEmpty(), "no content in " + result);
        return (Map<?, ?>) content.get(0);
    }

    @Test
    void aClientCanIntroduceItselfTheWayRealClientsDo() throws Exception {
        Map<String, Object> hello = rpc("initialize",
                "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}");
        assertEquals("discord-mcp-server", ((Map<?, ?>) hello.get("serverInfo")).get("name"));
        assertTrue(((Map<?, ?>) hello.get("capabilities")).containsKey("tools"), String.valueOf(hello));
        // the "I am ready" note every client sends next has no answer, and must not be an error
        HttpRequest ready = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .build();
        int status = http.send(ready, HttpResponse.BodyHandlers.ofString()).statusCode();
        assertTrue(status >= 200 && status < 300, "notifications/initialized answered " + status);
    }

    @Test
    void theHealthCheckAndTheFileUploadAnswer() throws Exception {
        // the container's health check: a failing one stops a deploy
        HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode(), health.body());
        assertTrue(health.body().contains("\"status\":\"UP\""), health.body());
        // an agent sending a file from its workspace: curl -T file <bot>/files/name
        HttpResponse<String> upload = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/files/chart.png"))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(jpeg)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, upload.statusCode(), upload.body());
        assertTrue(upload.body().startsWith(UploadStore.PREFIX), upload.body());
    }

    @Test
    void everyToolIsOffered() throws Exception {
        List<?> tools = (List<?>) rpc("tools/list", "{}").get("tools");
        List<String> names = tools.stream().map(t -> String.valueOf(((Map<?, ?>) t).get("name"))).sorted().toList();
        assertEquals(TOOLS, names.size(), "tools offered: " + names);
        assertEquals(TOOLS, names.stream().distinct().count(), "a tool name is offered twice");
        for (String expected : List.of("send_message", "send_private_message", "read_messages", "view_attachment",
                "define_command", "get_dm_last_messages", "set_wake_options", "get_tool_usage")) {
            assertTrue(names.contains(expected), expected + " is missing from " + names);
        }
        for (Object t : tools) {
            Map<?, ?> tool = (Map<?, ?>) t;
            assertTrue(tool.get("description") != null && !String.valueOf(tool.get("description")).isBlank(), tool.get("name") + " has no description");
            assertTrue(tool.get("inputSchema") instanceof Map, tool.get("name") + " has no input schema");
        }
    }

    @Test
    void aToolIsDescribedToAgentsTheWayItAlwaysWas() throws Exception {
        List<?> tools = (List<?>) rpc("tools/list", "{}").get("tools");
        Map<?, ?> send = (Map<?, ?>) tools.stream().filter(t -> "send_message".equals(((Map<?, ?>) t).get("name"))).findFirst().orElseThrow();
        assertTrue(String.valueOf(send.get("description")).startsWith("Send a message to a specific channel"), String.valueOf(send.get("description")));
        Map<?, ?> schema = (Map<?, ?>) send.get("inputSchema");
        assertEquals("object", schema.get("type"), String.valueOf(schema));
        // only the channel is required; everything else is optional text with its own description
        assertEquals(List.of("channelId"), schema.get("required"), String.valueOf(schema));
        Map<?, ?> properties = (Map<?, ?>) schema.get("properties");
        assertEquals(java.util.Set.of("channelId", "message", "attachmentUrls", "replyToMessageId", "silent"), properties.keySet(), String.valueOf(schema));
        for (Object value : properties.values()) {
            Map<?, ?> property = (Map<?, ?>) value;
            assertEquals("string", property.get("type"), String.valueOf(schema));
            assertTrue(property.get("description") != null && !String.valueOf(property.get("description")).isBlank(), String.valueOf(schema));
        }
        assertEquals(Boolean.FALSE, schema.get("additionalProperties"), String.valueOf(schema));
    }

    @Test
    void aToolCallComesBackAsItsPlainText() throws Exception {
        Map<String, Object> result = call("list_scheduled", "{}");
        Map<?, ?> content = firstContent(result);
        assertEquals("text", content.get("type"));
        // exactly the tool's words: not wrapped in quotes, no escaped line breaks
        assertEquals("Nothing is scheduled.", content.get("text"));
        assertNotEquals(Boolean.TRUE, result.get("isError"));
    }

    @Test
    void argumentsAnAgentWritesLooselyAreStillAccepted() throws Exception {
        // a number and a boolean where the tool takes text
        Map<String, Object> usage = call("get_tool_usage", "{\"days\":1,\"reset\":false}");
        assertNotEquals(Boolean.TRUE, usage.get("isError"), String.valueOf(usage));
        assertTrue(String.valueOf(firstContent(usage).get("text")).startsWith("Tool usage since"), String.valueOf(usage));
        // an argument the tool does not have, and one left null
        Map<String, Object> scheduled = call("list_scheduled", "{\"guildId\":null,\"somethingNew\":\"x\"}");
        assertNotEquals(Boolean.TRUE, scheduled.get("isError"), String.valueOf(scheduled));
        assertEquals("Nothing is scheduled.", firstContent(scheduled).get("text"));
    }

    @Test
    void aToolErrorReachesTheCallerWithItsMessage() throws Exception {
        Map<String, Object> result = call("read_messages", "{\"channelId\":\"PLACEHOLDER\"}");
        assertEquals(Boolean.TRUE, result.get("isError"), String.valueOf(result));
        String text = String.valueOf(firstContent(result).get("text"));
        assertTrue(text.contains("is not a Discord ID"), text);
    }

    @Test
    void aPictureComesBackAsAnImageNotAsText() throws Exception {
        String url = "http://127.0.0.1:" + pictures.getAddress().getPort() + "/van.jpg";
        Message.Attachment picture = mock(Message.Attachment.class, Answers.RETURNS_DEEP_STUBS);
        when(picture.isImage()).thenReturn(true);
        when(picture.getContentType()).thenReturn("image/jpeg");
        when(picture.getFileName()).thenReturn("van.jpg");
        when(picture.getWidth()).thenReturn(64);
        when(picture.getHeight()).thenReturn(64);
        when(picture.getProxy().getUrl(anyInt(), anyInt())).thenReturn(url);
        Message message = mock(Message.class);
        when(message.getAttachments()).thenReturn(List.of(picture));
        MessageChannel channel = mock(MessageChannel.class, Answers.RETURNS_DEEP_STUBS);
        when(channel.retrieveMessageById("42").complete()).thenReturn(message);
        doReturn(channel).when(jda).getChannelById(MessageChannel.class, CHANNEL);

        Map<String, Object> result = call("view_attachment", "{\"messageId\":\"42\",\"channelId\":\"" + CHANNEL + "\"}");
        assertNotEquals(Boolean.TRUE, result.get("isError"), String.valueOf(result));
        Map<?, ?> content = firstContent(result);
        assertEquals("image", content.get("type"), "a picture must not come back as text: " + String.valueOf(content).substring(0, Math.min(200, String.valueOf(content).length())));
        assertEquals("image/jpeg", content.get("mimeType"));
        byte[] data = Base64.getDecoder().decode(String.valueOf(content.get("data")));
        assertEquals((byte) 0xFF, data[0]);
        assertEquals((byte) 0xD8, data[1]);
    }
}
