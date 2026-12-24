package dev.saseq.services;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * A self-check for the picture and PDF code, run inside the same container image the bot is
 * deployed in before a deploy: it builds a PDF, reads its text back, renders a page, and draws a
 * contact sheet. It fails loudly if the image lacks something these need. Not used by the bot.
 */
public final class FileSmoke {

    private FileSmoke() {}

    /** A small two-page PDF with known text, made with a standard font that is not embedded. */
    public static byte[] samplePdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int n = 1; n <= 2; n++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 18);
                    content.newLineAtOffset(72, 700);
                    content.showText("Return to work note, page " + n);
                    content.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        byte[] pdf = samplePdf();
        Visuals.PdfText text = Visuals.pdfText(pdf, 1, 2);
        if (text.pages() != 2 || !text.text().contains("Return to work note, page 2") || text.looksScanned()) {
            throw new IllegalStateException("PDF text came back wrong: " + text);
        }
        BufferedImage page = Visuals.pdfPage(pdf, 1, 1024);
        if (Math.max(page.getWidth(), page.getHeight()) < 900) {
            throw new IllegalStateException("PDF page rendered at " + page.getWidth() + "x" + page.getHeight());
        }
        // The page must not be blank: the text has to have been drawn.
        int dark = 0;
        for (int y = 0; y < page.getHeight(); y += 2) {
            for (int x = 0; x < page.getWidth(); x += 2) {
                if ((page.getRGB(x, y) & 0xFF) < 128) {
                    dark++;
                }
            }
        }
        if (dark < 50) {
            throw new IllegalStateException("PDF page rendered blank (" + dark + " dark pixels)");
        }
        List<BufferedImage> pictures = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            BufferedImage p = new BufferedImage(300 + i * 40, 200, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = p.createGraphics();
            g.setColor(new Color(40 * i % 255, 120, 200));
            g.fillRect(0, 0, p.getWidth(), p.getHeight());
            g.dispose();
            pictures.add(p);
            numbers.add(i);
        }
        pictures.add(page);
        numbers.add(12);
        BufferedImage sheet = Visuals.contactSheet(pictures, numbers, 384);
        byte[] jpeg = Visuals.jpeg(sheet);
        if (jpeg.length < 2000 || sheet.getWidth() < 3 * 384) {
            throw new IllegalStateException("Contact sheet came out wrong: " + sheet.getWidth() + "x" + sheet.getHeight() + ", " + jpeg.length + " bytes");
        }
        System.out.println("File self-check passed: PDF text and page " + page.getWidth() + "x" + page.getHeight() + " (" + dark
                + " dark samples), sheet " + sheet.getWidth() + "x" + sheet.getHeight() + ", " + jpeg.length + " bytes");
    }
}
