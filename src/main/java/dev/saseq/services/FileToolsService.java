package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Lets an agent open what people post: {@code view_attachment} returns a picture as an image the
 * model can actually look at, and {@code read_attachment_text} returns the contents of a text
 * file. Both work on server messages and on DMs, and need only the message ID, so they work
 * however old the message is (the file link is fetched fresh each time).
 *
 * Pictures are shrunk by Discord's own image proxy before download and sent as JPEG, so a 4 MB
 * phone photo costs the model about as much as a small screenshot.
 */
@Service
public class FileToolsService {

    private static final long MAX_IMAGE_BYTES = 12L * 1024 * 1024;
    private static final long MAX_TEXT_BYTES = 2L * 1024 * 1024;
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "csv", "tsv", "json", "md", "log", "xml",
            "html", "htm", "yml", "yaml", "ics", "srt", "sql", "ini", "conf", "py", "js", "java");

    private final JDA jda;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public FileToolsService(JDA jda) {
        this.jda = jda;
        System.setProperty("java.awt.headless", "true");
    }

    private Message.Attachment attachment(String channelId, String userId, String messageId, String index) {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId cannot be empty");
        }
        MessageChannel channel;
        if (channelId != null && !channelId.isBlank()) {
            channel = jda.getChannelById(MessageChannel.class, channelId.trim());
            if (channel == null) {
                channel = jda.getPrivateChannelById(channelId.trim());
            }
            if (channel == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
        } else if (userId != null && !userId.isBlank()) {
            channel = jda.retrieveUserById(userId.trim()).complete().openPrivateChannel().complete();
        } else {
            throw new IllegalArgumentException("Give channelId for a server message, or userId for a DM");
        }
        Message message = channel.retrieveMessageById(messageId.trim()).complete();
        List<Message.Attachment> files = message.getAttachments();
        if (files.isEmpty()) {
            throw new IllegalArgumentException("That message has no files attached");
        }
        int n = 1;
        if (index != null && !index.isBlank()) {
            try {
                n = Integer.parseInt(index.trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("index must be a number");
            }
        }
        if (n < 1 || n > files.size()) {
            throw new IllegalArgumentException("That message has " + files.size() + " file(s); index must be 1 to " + files.size());
        }
        return files.get(n - 1);
    }

    @Tool(name = "view_attachment", description = "Look at a picture someone posted. Returns the image itself, so you can see it the way a person in Discord would: a photo of van damage, a screenshot, a receipt, a schedule. Give messageId with channelId for a server message, or with userId for a DM. A message with several pictures: index picks which one (1 = first; the read tools list the file names in order). size is small (512 px), medium (1024 px, the default) or large (1600 px, for fine print). Works on old messages too. For a text or CSV file use read_attachment_text; for a file's link and details use get_attachment.", resultConverter = RawTextResult.class)
    public String viewAttachment(@ToolParam(description = "Discord message ID") String messageId,
                                 @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                                 @ToolParam(description = "User ID (for a DM)", required = false) String userId,
                                 @ToolParam(description = "Which file on the message, starting at 1 (default 1)", required = false) String index,
                                 @ToolParam(description = "small, medium (default) or large", required = false) String size) {
        Message.Attachment file = attachment(channelId, userId, messageId, index);
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        if (!file.isImage() && !contentType.startsWith("image/")) {
            throw new IllegalArgumentException(file.getFileName() + " is not a picture (" + file.getContentType()
                    + "). Use read_attachment_text for text files, or get_attachment for its link.");
        }
        int target = 1024;
        if (size != null && !size.isBlank()) {
            switch (size.trim().toLowerCase()) {
                case "small" -> target = 512;
                case "medium" -> target = 1024;
                case "large" -> target = 1600;
                default -> throw new IllegalArgumentException("size must be small, medium or large");
            }
        }
        int w = file.getWidth();
        int h = file.getHeight();
        if (w > 0 && h > 0) {
            double scale = Math.min(1.0, (double) target / Math.max(w, h));
            w = Math.max(1, (int) Math.round(w * scale));
            h = Math.max(1, (int) Math.round(h * scale));
        } else {
            w = target;
            h = target;
        }
        String sized = file.getProxy().getUrl(w, h);
        try {
            // Ask Discord's proxy for a resized JPEG; if it answers in another format, convert here.
            byte[] data = get(sized + (sized.contains("?") ? "&" : "?") + "format=jpeg", MAX_IMAGE_BYTES);
            if (!isJpeg(data) || data.length > 1_500_000) {
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(data));
                if (image == null) {
                    image = ImageIO.read(new ByteArrayInputStream(get(sized, MAX_IMAGE_BYTES)));
                }
                if (image == null) {
                    throw new IllegalArgumentException(file.getFileName() + " is in a picture format the bot cannot convert. Use get_attachment for its link.");
                }
                data = toJpeg(image, target);
            }
            return Base64.getEncoder().encodeToString(data);
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not load " + file.getFileName() + ": " + ex.getMessage());
        }
    }

    @Tool(name = "read_attachment_text", description = "Read the contents of a text file someone posted: .txt, .csv, .json, .md, .log and similar. Give messageId with channelId for a server message, or with userId for a DM; index picks the file when there are several (1 = first). Returns up to maxChars characters (default 20000) and says if the file was longer. For pictures use view_attachment. PDFs, Office files and other binary formats cannot be read here: use get_attachment for the link and open the file in your own workspace.", resultConverter = RawTextResult.class)
    public String readAttachmentText(@ToolParam(description = "Discord message ID") String messageId,
                                     @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                                     @ToolParam(description = "User ID (for a DM)", required = false) String userId,
                                     @ToolParam(description = "Which file on the message, starting at 1 (default 1)", required = false) String index,
                                     @ToolParam(description = "Max characters to return (default 20000, max 100000)", required = false) String maxChars) {
        Message.Attachment file = attachment(channelId, userId, messageId, index);
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        String ext = file.getFileExtension() == null ? "" : file.getFileExtension().toLowerCase();
        if (!type.startsWith("text/") && !type.contains("json") && !type.contains("xml") && !TEXT_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException(file.getFileName() + " is not a text file (" + (type.isEmpty() ? "unknown type" : type)
                    + "). Use view_attachment for pictures, or get_attachment for its link.");
        }
        int max = 20_000;
        if (maxChars != null && !maxChars.isBlank()) {
            try {
                max = Math.max(500, Math.min(100_000, Integer.parseInt(maxChars.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("maxChars must be a number");
            }
        }
        String text;
        try {
            text = new String(get(file.getUrl(), MAX_TEXT_BYTES), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not load " + file.getFileName() + ": " + ex.getMessage());
        }
        if (text.length() > max) {
            return text.substring(0, max) + "\n(" + file.getFileName() + ": first " + max + " of " + text.length()
                    + " characters shown; pass a larger maxChars for more)";
        }
        return text;
    }

    private byte[] get(String url, long maxBytes) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + response.statusCode());
            }
            byte[] data = in.readNBytes((int) maxBytes + 1);
            if (data.length > maxBytes) {
                throw new IllegalStateException("the file is larger than " + (maxBytes / 1024 / 1024) + " MB");
            }
            return data;
        }
    }

    private static boolean isJpeg(byte[] data) {
        return data.length > 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF;
    }

    /** Flattens onto white (JPEG has no transparency), shrinks to the target size if needed, and encodes. */
    private static byte[] toJpeg(BufferedImage source, int target) throws Exception {
        int w = source.getWidth();
        int h = source.getHeight();
        double scale = Math.min(1.0, (double) target / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage rgb = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, nw, nh);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, nw, nh, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(rgb, "jpg", out)) {
            throw new IllegalStateException("no JPEG encoder available");
        }
        return out.toByteArray();
    }
}
