package org.morethanheroic.bookhost.search;

import java.util.ArrayList;
import java.util.List;

import org.apache.lucene.search.uhighlight.Passage;
import org.apache.lucene.search.uhighlight.PassageFormatter;
import org.morethanheroic.bookhost.index.IndexFields;
import org.morethanheroic.bookhost.search.SearchModels.Range;
import org.morethanheroic.bookhost.search.SearchModels.Snippet;

/**
 * Turns highlighter passages (one passage = one paragraph, see {@link IndexFields#PARAGRAPH_SEPARATOR})
 * into {@link Snippet}s. Paragraphs longer than {@code maxChars} are cut to a window around the first match.
 */
class ParagraphPassageFormatter extends PassageFormatter {

    private static final String ELLIPSIS = "…";
    private static final String MARK = "**";

    private final int maxChars;

    ParagraphPassageFormatter(int maxChars) {
        this.maxChars = Math.max(100, maxChars);
    }

    @Override
    public List<Snippet> format(Passage[] passages, String content) {
        List<Snippet> snippets = new ArrayList<>(passages.length);
        for (Passage passage : passages) {
            if (passage.getNumMatches() > 0) {
                snippets.add(toSnippet(passage, content));
            }
        }
        return snippets;
    }

    private Snippet toSnippet(Passage passage, String content) {
        int start = passage.getStartOffset();
        int end = Math.min(passage.getEndOffset(), content.length());
        while (start < end && isSpace(content.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(content.charAt(end - 1))) {
            end--;
        }

        int windowStart = start;
        int windowEnd = end;
        if (end - start > maxChars) {
            int firstMatch = passage.getMatchStarts()[0];
            windowStart = Math.max(start, firstMatch - maxChars / 4);
            windowEnd = Math.min(end, windowStart + maxChars);
            if (windowEnd == end) {
                windowStart = Math.max(start, end - maxChars);
            }
            windowStart = snapForward(content, windowStart, start, firstMatch);
            windowEnd = snapBackward(content, windowEnd, end, firstMatch);
        }

        String prefix = windowStart > start ? ELLIPSIS : "";
        String suffix = windowEnd < end ? ELLIPSIS : "";
        String body = content.substring(windowStart, windowEnd).replace(IndexFields.PARAGRAPH_SEPARATOR, ' ');
        String text = prefix + body + suffix;

        List<Range> ranges = mergedRanges(passage, content, windowStart, windowEnd, prefix.length());
        return new Snippet(text, markUp(text, ranges), ranges);
    }

    /**
     * Match ranges relative to the snippet text. Adjacent matches separated only by whitespace (the words of a
     * phrase query) are merged into a single range.
     */
    private static List<Range> mergedRanges(Passage passage, String content, int windowStart, int windowEnd,
                                            int shift) {
        List<Range> ranges = new ArrayList<>();
        int[] starts = passage.getMatchStarts();
        int[] ends = passage.getMatchEnds();
        int previousEnd = -1;
        for (int i = 0; i < passage.getNumMatches(); i++) {
            int matchStart = starts[i];
            int matchEnd = ends[i];
            if (matchStart < windowStart || matchEnd > windowEnd) {
                continue;
            }
            if (!ranges.isEmpty() && matchStart >= previousEnd && isAllSpace(content, previousEnd, matchStart)) {
                Range last = ranges.removeLast();
                ranges.add(new Range(last.start(), matchEnd - windowStart + shift));
            } else if (!ranges.isEmpty() && matchStart < previousEnd) {
                Range last = ranges.removeLast();
                ranges.add(new Range(last.start(), Math.max(last.end(), matchEnd - windowStart + shift)));
            } else {
                ranges.add(new Range(matchStart - windowStart + shift, matchEnd - windowStart + shift));
            }
            previousEnd = Math.max(previousEnd, matchEnd);
        }
        return ranges;
    }

    private static String markUp(String text, List<Range> ranges) {
        StringBuilder sb = new StringBuilder(text.length() + ranges.size() * 4);
        int position = 0;
        for (Range range : ranges) {
            sb.append(text, position, range.start()).append(MARK)
                    .append(text, range.start(), range.end()).append(MARK);
            position = range.end();
        }
        return sb.append(text, position, text.length()).toString();
    }

    /**
     * Moves a cut point forward to the next word boundary, without passing the first match.
     */
    private static int snapForward(String content, int position, int min, int limit) {
        if (position <= min) {
            return min;
        }
        int p = position;
        while (p < limit && !isSpace(content.charAt(p - 1))) {
            p++;
        }
        return p < limit ? p : position;
    }

    /**
     * Moves a cut point back to the previous word boundary, without going before the first match.
     */
    private static int snapBackward(String content, int position, int max, int limit) {
        if (position >= max) {
            return max;
        }
        int p = position;
        while (p > limit && !isSpace(content.charAt(p))) {
            p--;
        }
        return p > limit ? p : position;
    }

    private static boolean isAllSpace(String content, int from, int to) {
        for (int i = from; i < to; i++) {
            if (!isSpace(content.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || c == IndexFields.PARAGRAPH_SEPARATOR || c == '\u00A0';
    }
}
