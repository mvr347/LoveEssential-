package dev.lovelace.loveessential.gui;

import dev.lovelace.lovecore.api.LoveCore;
import dev.lovelace.lovecore.api.content.ContentService;
import org.bukkit.inventory.ItemStack;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LoveCore's content module, asked when it serves the custom items and images itself (no ItemsAdder installed).
 * With ItemsAdder, or without the module, every method says "not mine" and the ItemsAdder code path runs as before.
 */
public final class OwnContent {
    private static final Pattern TOKEN = Pattern.compile("%(?:img|ia)_[a-zA-Z0-9_./:-]+?%");

    private OwnContent() {
    }

    public static boolean active() {
        try {
            return service() != null;
        } catch (LinkageError e) {
            return false; // no LoveCore, or one without the content module
        }
    }

    /** A fresh stack of the item, or null. */
    public static ItemStack item(String id) {
        if (id == null || id.isBlank()) return null;
        try {
            ContentService content = service();
            return content == null ? null : content.item(id.trim()).orElse(null);
        } catch (LinkageError e) {
            return null;
        }
    }

    /** Namespaced id of a custom stack, or null. */
    public static String itemId(ItemStack stack) {
        if (stack == null) return null;
        try {
            ContentService content = service();
            return content == null ? null : content.itemId(stack).orElse(null);
        } catch (LinkageError e) {
            return null;
        }
    }

    /**
     * Replaces every known {@code %img_name%} with its bare glyph, as ItemsAdder does; the caller keeps the colour
     * around it. Unknown names stay as written.
     */
    public static String glyphs(String text) {
        if (text == null || (!text.contains("%img_") && !text.contains("%ia_"))) return text;
        try {
            ContentService content = service();
            if (content == null) return text;
            Matcher tokens = TOKEN.matcher(text);
            StringBuilder out = new StringBuilder();
            while (tokens.find()) {
                String glyph = content.images(tokens.group()).replace("<white>", "").replace("</white>", "");
                tokens.appendReplacement(out, Matcher.quoteReplacement(glyph));
            }
            return tokens.appendTail(out).toString();
        } catch (LinkageError e) {
            return text;
        }
    }

    private static ContentService service() {
        ContentService content = LoveCore.service(ContentService.class).orElse(null);
        return content != null && content.mode() == ContentService.Mode.OWN ? content : null;
    }
}
