package com.ameya.invoicetracker.service;

import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Supplies a complete copy of the typeface the invoice was printed in, so replacement text can be
 * written in any word.
 *
 * The fonts embedded in a Tally invoice are subsets holding only the glyphs that invoice happened
 * to use — the one in front of me has no lowercase v, so it cannot spell "Twelve". The typeface
 * itself is named inside the embedded programme (here Verdana and Verdana-Bold), and the installed
 * copy of that typeface has identical metrics, so text written with it sits exactly where Tally
 * would have put it.
 */
class InvoiceSplitFonts {

    private static final File FONT_DIR = new File("C:/Windows/Fonts");

    /** The usual Tally print faces, so the common case needs no directory scan. */
    private static final Map<String, String[]> KNOWN = Map.of(
            "verdana",             new String[]{"verdana.ttf", "verdanab.ttf"},
            "arial",               new String[]{"arial.ttf", "arialbd.ttf"},
            "tahoma",              new String[]{"tahoma.ttf", "tahomabd.ttf"},
            "calibri",             new String[]{"calibri.ttf", "calibrib.ttf"},
            "microsoft sans serif", new String[]{"micross.ttf", "micross.ttf"},
            "times new roman",     new String[]{"times.ttf", "timesbd.ttf"});

    private final PDDocument target;
    private final Map<String, PDFont> cache = new HashMap<>();

    InvoiceSplitFonts(PDDocument target) { this.target = target; }

    /** The full typeface matching one of the source document's fonts. */
    PDFont fullVersionOf(PDFont sourceFont) throws IOException {
        Face face = faceOf(sourceFont);
        String key = face.family.toLowerCase(Locale.ROOT) + "|" + face.bold;
        PDFont cached = cache.get(key);
        if (cached != null) return cached;

        File file = locate(face);
        if (file == null)
            throw new IOException("The invoice is printed in " + face.family
                    + (face.bold ? " Bold" : "") + ", which is not installed on this server, so its"
                    + " text cannot be rewritten. Install the font and try again.");
        PDFont loaded = PDType0Font.load(target, file);
        cache.put(key, loaded);
        return loaded;
    }

    private record Face(String family, boolean bold) { }

    /** Reads the typeface name out of the embedded font programme. */
    private Face faceOf(PDFont font) throws IOException {
        PDFontDescriptor d = font.getFontDescriptor();
        if (d != null) {
            PDStream prog = d.getFontFile2() != null ? d.getFontFile2()
                          : d.getFontFile3() != null ? d.getFontFile3() : d.getFontFile();
            if (prog != null) {
                try (InputStream in = prog.createInputStream()) {
                    TrueTypeFont ttf = new TTFParser(true).parse(in);
                    if (ttf.getNaming() != null && ttf.getNaming().getFontFamily() != null) {
                        String sub = String.valueOf(ttf.getNaming().getFontSubFamily());
                        return new Face(ttf.getNaming().getFontFamily(),
                                sub.toLowerCase(Locale.ROOT).contains("bold"));
                    }
                } catch (Exception ignored) {
                    // fall through to the descriptor's own hints
                }
            }
            if (d.getFontFamily() != null && !d.getFontFamily().isBlank())
                return new Face(d.getFontFamily(), d.getFontWeight() >= 600 || d.isForceBold());
        }
        String name = String.valueOf(font.getName());
        return new Face(name.replaceAll("^[A-Z]{6}\\+", "").replaceAll("[-,].*$", ""),
                name.toLowerCase(Locale.ROOT).contains("bold"));
    }

    private File locate(Face face) {
        String[] known = KNOWN.get(face.family.toLowerCase(Locale.ROOT));
        if (known != null) {
            File f = new File(FONT_DIR, known[face.bold ? 1 : 0]);
            if (f.isFile()) return f;
        }
        File[] all = FONT_DIR.listFiles(f -> f.getName().toLowerCase(Locale.ROOT).endsWith(".ttf"));
        if (all == null) return null;
        for (File f : all) {
            try (InputStream in = new java.io.FileInputStream(f)) {
                TrueTypeFont ttf = new TTFParser(true).parse(in);
                if (ttf.getNaming() == null) continue;
                String fam = String.valueOf(ttf.getNaming().getFontFamily());
                String sub = String.valueOf(ttf.getNaming().getFontSubFamily()).toLowerCase(Locale.ROOT);
                if (fam.equalsIgnoreCase(face.family) && sub.contains("bold") == face.bold) return f;
            } catch (Exception ignored) { }
        }
        return null;
    }
}
