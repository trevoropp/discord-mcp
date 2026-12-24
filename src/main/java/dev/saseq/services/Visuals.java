package dev.saseq.services;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Picture and PDF work that needs no Discord: a contact sheet that puts several pictures in one
 * numbered grid, the text of a PDF, and a PDF page as a picture. The numbers on a sheet are
 * drawn with a tiny built-in digit font, so nothing here depends on fonts being installed on
 * the machine the bot runs on.
 */
public final class Visuals {

    private Visuals() {}

    public static final int MAX_TILES = 12;
    public static final int MAX_PDF_PAGES_TEXT = 300;

    /** 3x5 pixel digits, row by row, one bit per pixel. */
    private static final int[][] DIGITS = {
            {0b111, 0b101, 0b101, 0b101, 0b111}, {0b010, 0b110, 0b010, 0b010, 0b111}, {0b111, 0b001, 0b111, 0b100, 0b111},
            {0b111, 0b001, 0b111, 0b001, 0b111}, {0b101, 0b101, 0b111, 0b001, 0b001}, {0b111, 0b100, 0b111, 0b001, 0b111},
            {0b111, 0b100, 0b111, 0b101, 0b111}, {0b111, 0b001, 0b010, 0b010, 0b010}, {0b111, 0b101, 0b111, 0b101, 0b111},
            {0b111, 0b101, 0b111, 0b001, 0b111}};

    /** How many columns a sheet of {@code n} tiles uses. */
    public static int columns(int n) {
        return n <= 1 ? 1 : n <= 4 ? 2 : n <= 9 ? 3 : 4;
    }

    /**
     * One picture holding all the given pictures as numbered tiles, left to right, top to bottom.
     * {@code numbers} are the labels drawn on the tiles (a file's position on the message, or a
     * PDF page number). Each picture is fitted inside its tile without cropping.
     */
    public static BufferedImage contactSheet(List<BufferedImage> pictures, List<Integer> numbers, int tile) {
        if (pictures.isEmpty() || pictures.size() != numbers.size() || pictures.size() > MAX_TILES) {
            throw new IllegalArgumentException("A sheet takes 1 to " + MAX_TILES + " pictures");
        }
        int gap = Math.max(4, tile / 48);
        int cols = columns(pictures.size());
        int rows = (pictures.size() + cols - 1) / cols;
        int width = cols * tile + (cols + 1) * gap;
        int height = rows * tile + (rows + 1) * gap;
        BufferedImage sheet = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        try {
            g.setColor(new Color(32, 32, 32));
            g.fillRect(0, 0, width, height);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            int scale = Math.max(3, tile / 64);
            for (int i = 0; i < pictures.size(); i++) {
                BufferedImage p = pictures.get(i);
                int x = gap + (i % cols) * (tile + gap);
                int y = gap + (i / cols) * (tile + gap);
                g.setColor(new Color(56, 56, 56));
                g.fillRect(x, y, tile, tile);
                double fit = Math.min((double) tile / p.getWidth(), (double) tile / p.getHeight());
                int w = Math.max(1, (int) Math.round(p.getWidth() * fit));
                int h = Math.max(1, (int) Math.round(p.getHeight() * fit));
                g.drawImage(p, x + (tile - w) / 2, y + (tile - h) / 2, w, h, null);
                drawNumber(g, numbers.get(i), x, y, scale);
            }
        } finally {
            g.dispose();
        }
        return sheet;
    }

    /** A black badge with the number in white, in the tile's top-left corner. */
    private static void drawNumber(Graphics2D g, int number, int x, int y, int scale) {
        String digits = String.valueOf(Math.max(0, number));
        int pad = scale;
        int w = digits.length() * 4 * scale - scale + 2 * pad;
        int h = 5 * scale + 2 * pad;
        g.setColor(Color.BLACK);
        g.fillRect(x, y, w, h);
        g.setColor(Color.WHITE);
        for (int d = 0; d < digits.length(); d++) {
            int[] glyph = DIGITS[digits.charAt(d) - '0'];
            for (int row = 0; row < 5; row++) {
                for (int col = 0; col < 3; col++) {
                    if ((glyph[row] >> (2 - col) & 1) == 1) {
                        g.fillRect(x + pad + d * 4 * scale + col * scale, y + pad + row * scale, scale, scale);
                    }
                }
            }
        }
    }

    /** Encodes as JPEG, flattening any transparency onto white. */
    public static byte[] jpeg(BufferedImage image) throws Exception {
        BufferedImage rgb = image;
        if (image.getType() != BufferedImage.TYPE_INT_RGB) {
            rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
                g.drawImage(image, 0, 0, null);
            } finally {
                g.dispose();
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(rgb, "jpg", out)) {
            throw new IllegalStateException("no JPEG encoder available");
        }
        return out.toByteArray();
    }

    // ---- PDFs ----

    /** What a PDF says: its page count, the text asked for, and whether it looks scanned (little or no text). */
    public record PdfText(int pages, String text, boolean looksScanned) {}

    public static int pdfPageCount(byte[] pdf) throws Exception {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return doc.getNumberOfPages();
        }
    }

    /** The text of pages {@code from} to {@code to} (1-based, inclusive), each under a "--- page N ---" line. */
    public static PdfText pdfText(byte[] pdf, int from, int to) throws Exception {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            int pages = doc.getNumberOfPages();
            int first = Math.max(1, from);
            int last = Math.min(pages, Math.min(to, first + MAX_PDF_PAGES_TEXT - 1));
            StringBuilder out = new StringBuilder();
            int letters = 0;
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = first; page <= last; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(doc).strip();
                letters += text.replaceAll("\\s+", "").length();
                out.append("--- page ").append(page).append(" ---\n").append(text).append("\n");
            }
            int shown = Math.max(1, last - first + 1);
            return new PdfText(pages, out.toString().stripTrailing(), letters < 20 * shown);
        }
    }

    /** One page (1-based) as a picture whose longer side is about {@code target} pixels. */
    public static BufferedImage pdfPage(byte[] pdf, int page, int target) throws Exception {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return renderPage(doc, page, target);
        }
    }

    /** Several pages as pictures, for a sheet. */
    public static List<BufferedImage> pdfPages(byte[] pdf, List<Integer> pages, int target) throws Exception {
        List<BufferedImage> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (int page : pages) {
                out.add(renderPage(doc, page, target));
            }
        }
        return out;
    }

    private static BufferedImage renderPage(PDDocument doc, int page, int target) throws Exception {
        int pages = doc.getNumberOfPages();
        if (page < 1 || page > pages) {
            throw new IllegalArgumentException("That PDF has " + pages + " page(s); page must be 1 to " + pages);
        }
        var box = doc.getPage(page - 1).getCropBox();
        float longer = Math.max(box.getWidth(), box.getHeight());
        // PDF sizes are in points (72 per inch); scale so the longer side lands near the target, within sane limits.
        float scale = Math.max(0.2f, Math.min(4f, target / Math.max(1f, longer)));
        return new PDFRenderer(doc).renderImage(page - 1, scale, ImageType.RGB);
    }

    /** Reads "3", "2-5" or "1,4,6" into page or file numbers, at most {@code max} of them, each within 1..limit. */
    public static List<Integer> numbers(String raw, int limit, int max) {
        List<Integer> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            for (int i = 1; i <= Math.min(limit, max); i++) {
                out.add(i);
            }
            return out;
        }
        try {
            for (String part : raw.split(",")) {
                String p = part.trim();
                if (p.isEmpty()) {
                    continue;
                }
                int dash = p.indexOf('-');
                int a = Integer.parseInt(dash > 0 ? p.substring(0, dash).trim() : p);
                int b = dash > 0 ? Integer.parseInt(p.substring(dash + 1).trim()) : a;
                for (int i = Math.min(a, b); i <= Math.max(a, b) && out.size() < max; i++) {
                    if (i >= 1 && i <= limit && !out.contains(i)) {
                        out.add(i);
                    }
                }
            }
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Give numbers like 3, 2-5 or 1,4,6");
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("Nothing in range: there are " + limit + " to choose from");
        }
        return out;
    }
}
