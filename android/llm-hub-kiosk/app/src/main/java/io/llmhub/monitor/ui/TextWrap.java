package io.llmhub.monitor.ui;

import android.graphics.Paint;

import java.util.ArrayList;
import java.util.List;

/**
 * The greedy word wrap for the canvas text blocks (R2 phase 2): the
 * provisioning hint and the scanner hint wrap like the old centered
 * TextViews did. Computed at data-update / size-change time — never
 * per frame (the zero-allocation rule of §13.4).
 */
final class TextWrap {

    private TextWrap() {
    }

    /** Wraps {@code text} to {@code maxWidth} with the given paint. */
    static List<String> wrap(String text, Paint p, float maxWidth) {
        List<String> lines = new ArrayList<String>();
        if (text == null || text.isEmpty()) {
            lines.add("");
            return lines;
        }
        String[] words = text.split(" ");
        StringBuilder line = new StringBuilder();
        for (String word : words) {
            if (line.length() == 0) {
                line.append(word);
                continue;
            }
            float candidate = p.measureText(line + " " + word, 0,
                    line.length() + 1 + word.length());
            if (candidate <= maxWidth) {
                line.append(' ').append(word);
            } else {
                lines.add(line.toString());
                line.setLength(0);
                line.append(word);
            }
        }
        if (line.length() > 0) {
            lines.add(line.toString());
        }
        return lines;
    }
}
