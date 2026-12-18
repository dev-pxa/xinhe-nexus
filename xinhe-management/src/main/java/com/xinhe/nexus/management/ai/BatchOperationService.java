package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import java.util.*;

/** Only execution is bounded. The selected snapshot may contain several batches. */
final class BatchOperationService {
    static final int LIMIT = 20;

    record Batch<T>(List<T> current, List<T> remaining) {}

    static <T> Batch<T> partition(List<T> items) {
        int end = Math.min(LIMIT, items.size());
        return new Batch<>(
                List.copyOf(items.subList(0, end)), List.copyOf(items.subList(end, items.size())));
    }

    static Batch<String> select(List<Candidate> candidates, List<String> ids) {
        var wanted = new HashSet<>(ids);
        if (wanted.isEmpty() || wanted.size() != ids.size())
            throw new IllegalArgumentException("请检查所选记录");
        var selected =
                candidates.stream()
                        .filter(c -> c.blocked() == null && wanted.contains(c.id()))
                        .map(Candidate::id)
                        .toList();
        if (selected.size() != ids.size()) throw new BatchCards.StaleBatch("记录或权限已变化，请重新选择");
        return partition(selected);
    }

    static Map<String, Object> progress(int completed, int total) {
        var title = "已完成 " + completed + " / " + total + " 条";
        return block(
                "progress",
                title,
                Map.of(
                        "current",
                        completed,
                        "total",
                        total,
                        "title",
                        title,
                        "description",
                        "剩余 " + (total - completed) + " 条待核对",
                        "appearance",
                        "circle"));
    }

    static String summary(int completed, int count, int remaining) {
        int n = completed + count + remaining;
        return "第 "
                + (completed / LIMIT + 1)
                + " / "
                + ((n + LIMIT - 1) / LIMIT)
                + " 批 · 共 "
                + n
                + " 条，本批 "
                + count
                + " 条，剩余 "
                + remaining
                + " 条";
    }
}
