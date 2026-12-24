package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns what an agent writes for a reaction into Discord emoji. Any emoji works, exactly as for
 * a person: the emoji character itself, a common name such as {@code thumbsup} or {@code :eyes:},
 * a server's custom emoji by name, or the full custom form {@code <:name:id>}. Several can be
 * given at once, separated by spaces or commas.
 */
public final class EmojiResolver {

    private EmojiResolver() {}

    public static final int MAX_PER_CALL = 6;

    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("eyes", "👀"), Map.entry("seen", "👀"),
            Map.entry("check", "✅"), Map.entry("white_check_mark", "✅"), Map.entry("done", "✅"), Map.entry("yes", "✅"),
            Map.entry("x", "❌"), Map.entry("no", "❌"), Map.entry("cross", "❌"),
            Map.entry("thumbsup", "👍"), Map.entry("+1", "👍"), Map.entry("thumbs_up", "👍"), Map.entry("ok", "👍"),
            Map.entry("thumbsdown", "👎"), Map.entry("-1", "👎"), Map.entry("thumbs_down", "👎"),
            Map.entry("heart", "❤️"), Map.entry("love", "❤️"),
            Map.entry("pray", "🙏"), Map.entry("thanks", "🙏"), Map.entry("folded_hands", "🙏"),
            Map.entry("tada", "🎉"), Map.entry("party", "🎉"), Map.entry("congrats", "🎉"),
            Map.entry("fire", "🔥"), Map.entry("100", "💯"), Map.entry("clap", "👏"),
            Map.entry("raised_hands", "🙌"), Map.entry("muscle", "💪"), Map.entry("star", "⭐"), Map.entry("trophy", "🏆"),
            Map.entry("salute", "🫡"), Map.entry("saluting_face", "🫡"), Map.entry("on_it", "🫡"),
            Map.entry("hourglass", "⏳"), Map.entry("waiting", "⏳"), Map.entry("working", "⏳"),
            Map.entry("question", "❓"), Map.entry("thinking", "🤔"),
            Map.entry("pushpin", "📌"), Map.entry("pin", "📌"), Map.entry("noted", "📝"), Map.entry("memo", "📝"),
            Map.entry("warning", "⚠️"), Map.entry("rotating_light", "🚨"), Map.entry("alert", "🚨"),
            Map.entry("no_entry", "🚫"), Map.entry("stop", "🛑"),
            Map.entry("joy", "😂"), Map.entry("laugh", "😂"), Map.entry("smile", "😊"), Map.entry("grin", "😁"),
            Map.entry("wink", "😉"), Map.entry("sunglasses", "😎"), Map.entry("cry", "😢"), Map.entry("sad", "😢"),
            Map.entry("hug", "🫂"), Map.entry("handshake", "🤝"), Map.entry("wave", "👋"), Map.entry("point_up", "☝️"),
            Map.entry("ok_hand", "👌"), Map.entry("shaka", "🤙"), Map.entry("call_me", "🤙"),
            Map.entry("truck", "🚚"), Map.entry("package", "📦"), Map.entry("wrench", "🔧"), Map.entry("coffee", "☕"),
            Map.entry("calendar", "📅"), Map.entry("clock", "🕒"), Map.entry("camera", "📷"), Map.entry("phone", "📞"),
            Map.entry("money", "💵"), Map.entry("bulb", "💡"), Map.entry("rocket", "🚀"), Map.entry("sparkles", "✨"));

    /** The emoji named in the input, in order. Throws with a clear message when a name is not known. */
    public static List<Emoji> parse(String input, Guild guild, JDA jda) {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("emoji cannot be empty");
        }
        List<Emoji> out = new ArrayList<>();
        for (String token : input.trim().split("[\\s,]+")) {
            if (token.isEmpty()) {
                continue;
            }
            if (token.matches("<a?:\\w+:\\d+>")) {
                out.add(Emoji.fromFormatted(token));
                continue;
            }
            String name = token;
            if (name.length() > 2 && name.startsWith(":") && name.endsWith(":")) {
                name = name.substring(1, name.length() - 1);
            }
            String known = NAMES.get(name.toLowerCase());
            if (known != null) {
                out.add(Emoji.fromUnicode(known));
                continue;
            }
            if (name.matches("[A-Za-z0-9_]{2,32}")) {
                List<RichCustomEmoji> custom = guild != null ? guild.getEmojisByName(name, true) : jda.getEmojisByName(name, true);
                if (custom.isEmpty() && guild != null) {
                    custom = jda.getEmojisByName(name, true);
                }
                if (custom.isEmpty()) {
                    throw new IllegalArgumentException("Unknown emoji name '" + token
                            + "'. Use the emoji character itself (any emoji works), or list_emojis for this server's custom ones.");
                }
                out.add(custom.get(0));
                continue;
            }
            out.add(Emoji.fromUnicode(token));
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("emoji cannot be empty");
        }
        if (out.size() > MAX_PER_CALL) {
            throw new IllegalArgumentException("At most " + MAX_PER_CALL + " emoji per call");
        }
        return out;
    }
}
