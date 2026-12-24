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
import java.util.ArrayList;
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
 * phone photo costs the model about as much as a small screenshot. {@code view_attachment_sheet}
 * puts all of a message's pictures, or a PDF's pages, into one numbered picture. PDFs are read
 * as text by {@code read_attachment_text} and shown page by page by {@code view_attachment}.
 */
@Service
public class FileToolsService {

    private static final long MAX_IMAGE_BYTES = 12L * 1024 * 1024;
    private static final long MAX_TEXT_BYTES = 2L * 1024 * 1024;
    private static final long MAX_PDF_BYTES = 25L * 1024 * 1024;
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
        List<Message.Attachment> files = attachments(channelId, userId, messageId);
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

    private static boolean isPdf(Message.Attachment file) {
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        return "pdf".equalsIgnoreCase(file.getFileExtension()) || type.contains("pdf");
    }

    private static boolean isPicture(Message.Attachment file) {
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        return file.isImage() || type.startsWith("image/");
    }

    private byte[] pdfBytes(Message.Attachment file) {
        try {
            return get(file.getUrl(), MAX_PDF_BYTES);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not load " + file.getFileName() + ": " + ex.getMessage());
        }
    }

    private static int tileSize(String size, int small, int medium, int large) {
        if (size == null || size.isBlank()) {
            return medium;
        }
        return switch (size.trim().toLowerCase()) {
            case "small" -> small;
            case "medium" -> medium;
            case "large" -> large;
            default -> throw new IllegalArgumentException("size must be small, medium or large");
        };
    }

    private List<Message.Attachment> attachments(String channelId, String userId, String messageId) {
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
        return files;
    }

    /** A picture attachment shrunk to about {@code target} pixels on its longer side, or null when it cannot be read. */
    private BufferedImage loadPicture(Message.Attachment file, int target) {
        try {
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
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(
                    get(sized + (sized.contains("?") ? "&" : "?") + "format=jpeg", MAX_IMAGE_BYTES)));
            if (image == null) {
                image = ImageIO.read(new ByteArrayInputStream(get(sized, MAX_IMAGE_BYTES)));
            }
            return image;
        } catch (Exception ex) {
            return null;
        }
    }

    @Tool(name = "view_attachment_sheet", description = "See all the pictures on one message at once, or the pages of a PDF, as a single numbered picture: one call instead of one per photo. Use it first on a post with several photos (van walk-arounds, service photos, receipts), then open any one at full size with view_attachment and its number as index. Give messageId with channelId for a server message, or with userId for a DM. With no index it shows the message's pictures, up to 12; the number on each tile is that file's position on the message. To page through a PDF, give index (the PDF's position on the message): the tiles are its pages, and view_attachment with index and page opens one at full size. numbers picks which pictures or pages (for example 1-6 or 2,4,9; default the first 12). size is small, medium (default) or large tiles.", resultConverter = RawTextResult.class)
    public String viewAttachmentSheet(@ToolParam(description = "Discord message ID") String messageId,
                                      @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                                      @ToolParam(description = "User ID (for a DM)", required = false) String userId,
                                      @ToolParam(description = "Position of a PDF on the message, to show its pages", required = false) String index,
                                      @ToolParam(description = "Which pictures or pages: 1-6, or 2,4,9 (default the first 12)", required = false) String numbers,
                                      @ToolParam(description = "small, medium (default) or large tiles", required = false) String size) {
        List<Message.Attachment> files = attachments(channelId, userId, messageId);
        int tile = tileSize(size, 256, 384, 512);
        List<BufferedImage> pictures = new ArrayList<>();
        List<Integer> labels = new ArrayList<>();
        try {
            Message.Attachment pdf = null;
            if (index != null && !index.isBlank()) {
                Message.Attachment chosen = attachment(channelId, userId, messageId, index);
                if (!isPdf(chosen)) {
                    throw new IllegalArgumentException(chosen.getFileName() + " is not a PDF. Leave index out to see the message's pictures, "
                            + "or use view_attachment for one picture.");
                }
                pdf = chosen;
            } else if (files.stream().noneMatch(FileToolsService::isPicture)) {
                pdf = files.stream().filter(FileToolsService::isPdf).findFirst().orElse(null);
                if (pdf == null) {
                    throw new IllegalArgumentException("That message has no pictures or PDFs. Use read_attachment_text or get_attachment.");
                }
            }
            if (pdf != null) {
                byte[] data = pdfBytes(pdf);
                labels = Visuals.numbers(numbers, Visuals.pdfPageCount(data), Visuals.MAX_TILES);
                pictures = Visuals.pdfPages(data, labels, tile);
            } else {
                for (int position : Visuals.numbers(numbers, files.size(), files.size())) {
                    Message.Attachment file = files.get(position - 1);
                    if (!isPicture(file) || pictures.size() >= Visuals.MAX_TILES) {
                        continue;
                    }
                    BufferedImage picture = loadPicture(file, tile);
                    // A picture that cannot be read keeps its place as an empty tile, so the numbers still match.
                    pictures.add(picture != null ? picture : new BufferedImage(tile, tile, BufferedImage.TYPE_INT_RGB));
                    labels.add(position);
                }
                if (pictures.isEmpty()) {
                    throw new IllegalArgumentException("None of the chosen files is a picture");
                }
            }
            return Base64.getEncoder().encodeToString(Visuals.jpeg(Visuals.contactSheet(pictures, labels, tile)));
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalArgumentException("Could not build the sheet: " + ex.getMessage());
        }
    }

    @Tool(name = "view_attachment", description = "Look at a picture someone posted. Returns the image itself, so you can see it the way a person in Discord would: a photo of van damage, a screenshot, a receipt, a schedule. Give messageId with channelId for a server message, or with userId for a DM. A message with several pictures: index picks which one (1 = first; the read tools list the file names in order). size is small (512 px), medium (1024 px, the default) or large (1600 px, for fine print). Works on old messages too. It also shows a PDF one page at a time (page picks which, default 1), which is how to read a scanned document such as a doctor's note; read_attachment_text gets a PDF's text, and view_attachment_sheet shows several pictures or pages in one call. For a text or CSV file use read_attachment_text; for a file's link and details use get_attachment.", resultConverter = RawTextResult.class)
    public String viewAttachment(@ToolParam(description = "Discord message ID") String messageId,
                                 @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                                 @ToolParam(description = "User ID (for a DM)", required = false) String userId,
                                 @ToolParam(description = "Which file on the message, starting at 1 (default 1)", required = false) String index,
                                 @ToolParam(description = "small, medium (default) or large", required = false) String size,
                                 @ToolParam(description = "For a PDF: which page to show (default 1)", required = false) String page) {
        Message.Attachment file = attachment(channelId, userId, messageId, index);
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        if (isPdf(file)) {
            int number = 1;
            if (page != null && !page.isBlank()) {
                try {
                    number = Integer.parseInt(page.trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("page must be a number");
                }
            }
            try {
                return Base64.getEncoder().encodeToString(
                        Visuals.jpeg(Visuals.pdfPage(pdfBytes(file), number, tileSize(size, 768, 1200, 1800))));
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalArgumentException("Could not show page " + number + " of " + file.getFileName() + ": " + ex.getMessage()
                        + ". read_attachment_text may still read its text; get_attachment gives the link.");
            }
        }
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

    @Tool(name = "read_attachment_text", description = "Read the contents of a text file someone posted: .txt, .csv, .json, .md, .log and similar. Give messageId with channelId for a server message, or with userId for a DM; index picks the file when there are several (1 = first). Returns up to maxChars characters (default 20000) and says if the file was longer. PDFs are read too: you get the text page by page (pages picks which, for example 3 or 2-5), and it says when a PDF has little or no text because it is a scan, in which case look at it with view_attachment and page. For pictures use view_attachment. Office files and other binary formats cannot be read here: use get_attachment for the link and open the file in your own workspace.", resultConverter = RawTextResult.class)
    public String readAttachmentText(@ToolParam(description = "Discord message ID") String messageId,
                                     @ToolParam(description = "Channel ID (for a server message)", required = false) String channelId,
                                     @ToolParam(description = "User ID (for a DM)", required = false) String userId,
                                     @ToolParam(description = "Which file on the message, starting at 1 (default 1)", required = false) String index,
                                     @ToolParam(description = "Max characters to return (default 20000, max 100000)", required = false) String maxChars,
                                     @ToolParam(description = "For a PDF: which pages, e.g. 3 or 2-5 (default all)", required = false) String pages) {
        Message.Attachment file = attachment(channelId, userId, messageId, index);
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        String ext = file.getFileExtension() == null ? "" : file.getFileExtension().toLowerCase();
        if (isPdf(file)) {
            return pdfText(file, pages, maxChars);
        }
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

    private String pdfText(Message.Attachment file, String pages, String maxChars) {
        int max = 20_000;
        if (maxChars != null && !maxChars.isBlank()) {
            try {
                max = Math.max(500, Math.min(100_000, Integer.parseInt(maxChars.trim())));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("maxChars must be a number");
            }
        }
        try {
            byte[] data = pdfBytes(file);
            int from = 1;
            int to = Integer.MAX_VALUE;
            if (pages != null && !pages.isBlank()) {
                List<Integer> chosen = Visuals.numbers(pages, Visuals.pdfPageCount(data), Visuals.MAX_PDF_PAGES_TEXT);
                from = chosen.get(0);
                to = chosen.get(chosen.size() - 1);
            }
            Visuals.PdfText result = Visuals.pdfText(data, from, to);
            String text = result.text();
            StringBuilder out = new StringBuilder();
            out.append(file.getFileName()).append(": ").append(result.pages()).append(" page(s)\n");
            if (text.length() > max) {
                out.append(text, 0, max).append("\n(first ").append(max).append(" of ").append(text.length())
                   .append(" characters shown; pass a larger maxChars, or pages to read part of it)");
            } else {
                out.append(text);
            }
            if (result.looksScanned()) {
                out.append("\n(This PDF has little or no selectable text, so it is probably a scan or a photo. "
                        + "Look at it with view_attachment and page, or view_attachment_sheet with index for all pages at once.)");
            }
            return out.toString();
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalArgumentException("Could not read " + file.getFileName() + ": " + ex.getMessage()
                    + ". It may be password-protected or damaged; get_attachment gives the link.");
        }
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
