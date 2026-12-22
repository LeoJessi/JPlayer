package top.jessi.videoplayer.extend.subtitle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

import top.jessi.videoplayer.extend.subtitle.model.Subtitle;

/** Immutable interval index built off the main thread. */
final class SubtitleIndex {
    final List<Subtitle> subtitles;
    private final int[] maxEnds;

    SubtitleIndex(TreeMap<Integer, Subtitle> captions) {
        List<Subtitle> sorted = new ArrayList<>();
        for (Subtitle item : captions.values()) {
            if (item != null && item.start != null && item.end != null
                    && item.end.mseconds > item.start.mseconds) sorted.add(item);
        }
        Collections.sort(sorted, (a, b) -> Integer.compare(a.start.mseconds, b.start.mseconds));
        subtitles = Collections.unmodifiableList(sorted);
        maxEnds = new int[Math.max(1, sorted.size() * 4)];
        if (!sorted.isEmpty()) build(1, 0, sorted.size());
    }

    private int build(int node, int left, int right) {
        if (right - left == 1) return maxEnds[node] = subtitles.get(left).end.mseconds;
        int middle = left + (right - left) / 2;
        return maxEnds[node] = Math.max(build(node * 2, left, middle), build(node * 2 + 1, middle, right));
    }

    List<Subtitle> findAll(long position) {
        List<Subtitle> active = new ArrayList<>();
        if (!subtitles.isEmpty()) find(1, 0, subtitles.size(), position, active);
        return active;
    }

    private void find(int node, int left, int right, long position, List<Subtitle> active) {
        if (maxEnds[node] <= position || subtitles.get(left).start.mseconds > position) return;
        if (right - left == 1) {
            active.add(subtitles.get(left));
            return;
        }
        int middle = left + (right - left) / 2;
        find(node * 2, left, middle, position, active);
        find(node * 2 + 1, middle, right, position, active);
    }
}
