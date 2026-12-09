package com.fenix.tracker.usps;

import com.fenix.tracker.util.Mask;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** Redacts pages before they are written to disk (parse-failure samples, fixtures). */
public final class Redactor {
    private Redactor() {}

    /** Removes scripts/pixels/forms and replaces the tracking number (also grouped by spaces) with a masked token. */
    public static String redact(String html, String trackingNumber) {
        Document doc = Jsoup.parse(html);
        doc.select("script, noscript, iframe, img, link, meta[http-equiv], form, input, svg, style").remove();
        String out = doc.outerHtml();
        if (trackingNumber != null && !trackingNumber.isBlank()) {
            String masked = Mask.tracking(trackingNumber);
            out = out.replace(trackingNumber, masked);
            StringBuilder spaced = new StringBuilder();
            for (int i = 0; i < trackingNumber.length(); i++) {
                if (i > 0 && i % 4 == 0) spaced.append(' ');
                spaced.append(trackingNumber.charAt(i));
            }
            out = out.replace(spaced.toString(), masked);
        }
        return out;
    }

    /** Saves a redacted copy for debugging; file name uses the masked number only. */
    public static Path saveParseFailure(Path dir, String html, String trackingNumber, Instant at) {
        try {
            Files.createDirectories(dir);
            String name = at.toString().replace(':', '-') + "_" + Mask.tracking(trackingNumber).replace('*', 'x') + ".html";
            Path p = dir.resolve(name);
            Files.writeString(p, redact(html, trackingNumber), StandardCharsets.UTF_8);
            return p;
        } catch (IOException e) {
            return null;
        }
    }
}
