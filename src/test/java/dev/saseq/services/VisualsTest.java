package dev.saseq.services;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Photo sheets and PDF reading, on a PDF made here so the test needs no files. */
class VisualsTest {

    @Test
    void aPdfGivesItsTextPageByPage() throws Exception {
        byte[] pdf = FileSmoke.samplePdf();
        assertEquals(2, Visuals.pdfPageCount(pdf));
        Visuals.PdfText all = Visuals.pdfText(pdf, 1, Integer.MAX_VALUE);
        assertEquals(2, all.pages());
        assertTrue(all.text().contains("--- page 1 ---"));
        assertTrue(all.text().contains("Return to work note, page 1"));
        assertTrue(all.text().contains("Return to work note, page 2"));
        assertFalse(all.looksScanned());
        Visuals.PdfText second = Visuals.pdfText(pdf, 2, 2);
        assertFalse(second.text().contains("page 1 ---"));
        assertTrue(second.text().contains("Return to work note, page 2"));
    }

    @Test
    void aPdfPageBecomesAPictureAtTheAskedSize() throws Exception {
        byte[] pdf = FileSmoke.samplePdf();
        BufferedImage page = Visuals.pdfPage(pdf, 2, 1200);
        assertTrue(Math.abs(Math.max(page.getWidth(), page.getHeight()) - 1200) <= 2, page.getWidth() + "x" + page.getHeight());
        assertThrows(IllegalArgumentException.class, () -> Visuals.pdfPage(pdf, 3, 1200));
        assertEquals(2, Visuals.pdfPages(pdf, List.of(1, 2), 384).size());
        assertThrows(Exception.class, () -> Visuals.pdfPageCount("not a pdf".getBytes()));
    }

    @Test
    void aSheetFitsEveryPictureInANumberedGrid() throws Exception {
        List<BufferedImage> pictures = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            pictures.add(new BufferedImage(i % 2 == 0 ? 1200 : 600, 900, BufferedImage.TYPE_INT_RGB));
            numbers.add(i);
        }
        BufferedImage sheet = Visuals.contactSheet(pictures, numbers, 384);
        assertEquals(4, Visuals.columns(11));
        assertEquals(4 * 384 + 5 * 8, sheet.getWidth());  // four tiles and five gaps across
        assertEquals(3 * 384 + 4 * 8, sheet.getHeight()); // three rows for eleven pictures
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(Visuals.jpeg(sheet)));
        assertEquals(sheet.getWidth(), decoded.getWidth());
        // the number badge sits in each tile's top-left corner: black behind, white digits on it
        assertEquals(0x000000, sheet.getRGB(8, 8) & 0xFFFFFF);
        assertEquals(1, Visuals.columns(1));
        assertEquals(2, Visuals.columns(4));
        assertEquals(3, Visuals.columns(9));
        assertThrows(IllegalArgumentException.class, () -> Visuals.contactSheet(List.of(), List.of(), 384));
    }

    @Test
    void pageAndPictureNumbersAreReadFromRanges() {
        assertEquals(List.of(1, 2, 3), Visuals.numbers(null, 3, 12));
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12), Visuals.numbers("", 40, 12));
        assertEquals(List.of(2, 3, 4, 5), Visuals.numbers("2-5", 10, 12));
        assertEquals(List.of(1, 4, 6), Visuals.numbers("1, 4,6", 10, 12));
        assertEquals(List.of(3), Visuals.numbers("3", 10, 12));
        assertEquals(List.of(9, 10), Visuals.numbers("9-14", 10, 12)); // past the end is ignored
        assertThrows(IllegalArgumentException.class, () -> Visuals.numbers("11", 10, 12));
        assertThrows(IllegalArgumentException.class, () -> Visuals.numbers("two", 10, 12));
    }
}
