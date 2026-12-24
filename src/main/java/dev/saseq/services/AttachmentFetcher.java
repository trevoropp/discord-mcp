package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.utils.FileUpload;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads files from URLs so the send tools can attach them to Discord messages. Discord
 * accepts up to 10 attachments per message; 8 MB each is safe for every server (the limit for
 * a non-boosted server is 10 MB). Discord CDN links, Google Drive share links and any public
 * HTTP(S) URL work; a file that only exists inside an agent's workspace has to be put somewhere
 * with a URL first.
 *
 * A Discord message link (https://discord.com/channels/server/channel/message) is also accepted:
 * it stands for every file attached to that message, fetched fresh each time. Plain Discord file
 * URLs are signed and stop working after about a day; a message link keeps working for as long as
 * the message exists, which is what makes the media channels usable as long-term storage.
 */
@Component
public class AttachmentFetcher {

    private static final int MAX_FILES = 10;
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final Pattern MESSAGE_LINK = Pattern.compile(
            "^https?://(?:\\w+\\.)?discord(?:app)?\\.com/channels/(?:\\d+|@me)/(\\d+)/(\\d+)/?$");

    private final JDA jda;
    private final UploadStore uploads;

    public AttachmentFetcher(JDA jda, UploadStore uploads) {
        this.jda = jda;
        this.uploads = uploads;
    }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** A downloaded file. Build a new FileUpload from it for every message it is attached to. */
    public record Fetched(String name, byte[] data) {
        public FileUpload upload() {
            return FileUpload.fromData(data, name);
        }
    }

    /** Parses a comma- or newline-separated list of URLs and downloads each into a FileUpload. */
    public List<FileUpload> fetch(String urls) {
        return fetchRaw(urls).stream().map(Fetched::upload).toList();
    }

    /** Same as {@link #fetch} but keeps the bytes, so the same files can go to several recipients. */
    public List<Fetched> fetchRaw(String urls) {
        List<Fetched> uploads = new ArrayList<>();
        if (urls == null || urls.isBlank()) {
            return uploads;
        }
        String[] parts = urls.split("[,\\n]");
        List<String> list = new ArrayList<>();
        for (String p : parts) {
            if (p.isBlank()) {
                continue;
            }
            Matcher link = MESSAGE_LINK.matcher(p.trim());
            if (link.matches()) {
                list.addAll(filesOfMessage(link.group(1), link.group(2), p.trim()));
            } else {
                list.add(p.trim());
            }
        }
        if (list.size() > MAX_FILES) {
            throw new IllegalArgumentException("At most " + MAX_FILES + " attachments per message (got " + list.size() + ")");
        }
        for (String url : list) {
            if (url.startsWith(UploadStore.PREFIX)) {
                // A file the agent sent to the bot's /files endpoint.
                UploadStore.Stored stored = this.uploads.get(url);
                uploads.add(new Fetched(stored.name(), stored.data()));
            } else {
                uploads.add(download(url));
            }
        }
        return uploads;
    }

    /** Fresh download URLs of every file attached to the linked message. */
    private List<String> filesOfMessage(String channelId, String messageId, String link) {
        MessageChannel channel = jda.getChannelById(MessageChannel.class, channelId);
        if (channel == null) {
            channel = jda.getPrivateChannelById(channelId);
        }
        if (channel == null) {
            throw new IllegalArgumentException("The bot cannot see the channel of this message link: " + link);
        }
        Message message;
        try {
            message = channel.retrieveMessageById(messageId).complete();
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not open the message behind " + link + ": " + ex.getMessage());
        }
        List<String> urls = message.getAttachments().stream().map(Message.Attachment::getUrl).toList();
        if (urls.isEmpty()) {
            throw new IllegalArgumentException("That message has no files attached: " + link);
        }
        return urls;
    }

    private Fetched download(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Not a valid URL: " + url);
        }
        if (uri.getScheme() == null || !(uri.getScheme().equals("https") || uri.getScheme().equals("http"))) {
            throw new IllegalArgumentException("Attachment URLs must be http(s): " + url);
        }
        HttpRequest request = HttpRequest.newBuilder(normalizeDriveLink(uri))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        // The body is read as a stream and cut off just past the limit, so a link to a huge file
        // cannot fill the bot's memory before the size check.
        HttpResponse<java.io.InputStream> response;
        byte[] data;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream in = response.body()) {
                if (response.statusCode() >= 300) {
                    throw new IllegalArgumentException("Could not download " + shown(url) + ": HTTP " + response.statusCode()
                            + expiredHint(uri, response.statusCode()));
                }
                long declared = response.headers().firstValueAsLong("content-length").orElse(-1);
                if (declared > MAX_BYTES) {
                    throw new IllegalArgumentException("Attachment is " + (declared / (1024 * 1024)) + " MB; the limit is 8 MB: " + shown(url));
                }
                data = in.readNBytes((int) MAX_BYTES + 1);
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not download " + shown(url) + ": " + ex.getMessage());
        }
        String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase();
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase();
        if (contentType.startsWith("text/html") && !path.endsWith(".html") && !path.endsWith(".htm")) {
            // A share link that needs sign-in, a Google Doc (not a file), or an error page: not something to attach.
            throw new IllegalArgumentException("URL returned a web page, not a file (is it shared publicly, and is it an uploaded file rather than a Google Doc?): " + url);
        }
        if (data.length == 0) {
            throw new IllegalArgumentException("Downloaded file is empty: " + url);
        }
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("Attachment is over the 8 MB limit: " + shown(url));
        }
        return new Fetched(fileName(uri, response), data);
    }

    /** A URL as shown in an error: without its query string, which for Discord file links is a long signature. */
    static String shown(String url) {
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }

    /** Discord file links are signed and stop working after about a day; the message they came from does not. */
    static String expiredHint(URI uri, int status) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        boolean discordFile = host.endsWith("discordapp.com") || host.endsWith("discordapp.net") || host.endsWith("discord.com");
        if (discordFile && (status == 403 || status == 404)) {
            return ". Discord file links expire after about a day. Pass the link of the message that holds the file instead "
                    + "(https://discord.com/channels/<server>/<channel>/<message>), or get a fresh link with get_attachment.";
        }
        return "";
    }

    /** Turns a Google Drive share link into its direct-download form; other URLs pass through. */
    private static URI normalizeDriveLink(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (host.endsWith("drive.google.com") && path.startsWith("/file/d/")) {
            String id = path.substring("/file/d/".length()).split("/")[0];
            return URI.create("https://drive.google.com/uc?export=download&id=" + id);
        }
        return uri;
    }

    private static String fileName(URI uri, HttpResponse<?> response) {
        String disposition = response.headers().firstValue("content-disposition").orElse("");
        int i = disposition.toLowerCase().indexOf("filename=");
        if (i >= 0) {
            String name = disposition.substring(i + "filename=".length()).trim();
            if (name.startsWith("\"")) {
                int end = name.indexOf('"', 1);
                name = end > 0 ? name.substring(1, end) : name.substring(1);
            } else {
                name = name.split(";")[0].trim();
            }
            if (!name.isBlank()) {
                return name;
            }
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (!last.isBlank() && last.contains(".")) {
            return last;
        }
        String type = response.headers().firstValue("content-type").orElse("").toLowerCase();
        String ext = type.startsWith("image/png") ? ".png" : type.startsWith("image/jpeg") ? ".jpg"
                : type.startsWith("image/gif") ? ".gif" : type.startsWith("application/pdf") ? ".pdf"
                : type.startsWith("text/") ? ".txt" : "";
        return (last.isBlank() ? "attachment" : last) + ext;
    }
}
