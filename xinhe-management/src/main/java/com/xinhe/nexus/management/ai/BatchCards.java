package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.service.CrmService;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/** A server-owned, ordered selection. Only ids offered by an earlier snapshot may be edited. */
abstract class BatchCards extends CardSupport {
    static final int LIMIT = BatchOperationService.LIMIT;

    static final class StaleBatch extends IllegalArgumentException {
        StaleBatch(String message) {
            super(message);
        }
    }

    static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("M 月 d 日");
    static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("M 月 d 日 HH:mm");
    static final AiInputs.Forms EMPTY = new AiInputs.Forms(Map.of());

    BatchCards(CrmService crm, Clock clock) {
        super(crm, clock);
    }

    static long number(Object x) {
        return ((Number) x).longValue();
    }

    static Long ref(Map<String, Object> r, String k) {
        return r.get(k) == null ? null : number(r.get(k));
    }

    static int version(Map<String, Object> r) {
        return ((Number) r.get("version")).intValue();
    }

    static List<String> split(String raw) {
        return raw == null || raw.isBlank()
                ? List.of()
                : Arrays.stream(raw.split("[、,，;；]"))
                        .map(String::strip)
                        .filter(s -> !s.isBlank())
                        .distinct()
                        .toList();
    }

    static String join(Collection<String> items) {
        return String.join(",", items);
    }

    static List<String> selected(Map<String, String> a) {
        return split(a.get("_selected"));
    }

    static void check(boolean ok, String msg) {
        if (!ok) throw new IllegalArgumentException(msg);
    }

    static LocalDate date(String value) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException | NullPointerException e) {
            throw new IllegalArgumentException("请选择有效日期");
        }
    }

    static LocalDateTime time(String value) {
        try {
            return LocalDateTime.parse(value.replace(' ', 'T'));
        } catch (DateTimeException | NullPointerException e) {
            throw new IllegalArgumentException("请补充准确的日期和时间");
        }
    }

    static void table(Cards c, List<String> labels, List<List<String>> rows) {
        List<Column> cols = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++)
            cols.add(new Column("c" + i, labels.get(i), "text"));
        var data = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            Map<String, String> cells = new LinkedHashMap<>();
            for (int i = 0; i < row.size(); i++) cells.put("c" + i, row.get(i));
            data.add(Map.of("id", id(), "cells", cells));
        }
        c.records(cols, data, "table", "没有可修改的记录");
    }

    static String snapshot(List<Candidate> rows) {
        return rows.stream()
                .map(r -> r.id() + ":" + r.version() + ":" + (r.blocked() == null ? "y" : "n"))
                .sorted()
                .collect(Collectors.joining(","));
    }

    static List<Candidate> take(List<Candidate> rows, List<String> ids) {
        var byId = rows.stream().collect(Collectors.toMap(Candidate::id, r -> r));
        check(new HashSet<>(ids).size() == ids.size(), "请勿重复选择同一记录");
        check(!ids.isEmpty() && ids.size() <= LIMIT, "每次请选择 1 至 20 条记录");
        return ids.stream()
                .map(
                        id -> {
                            var r = byId.get(id);
                            check(r != null && r.blocked() == null, "记录或权限已变化，请重新选择");
                            return r;
                        })
                .toList();
    }

    static String stage(Map<String, String> a) {
        return a.getOrDefault("_step", "pick");
    }

    Reply step(Cards c, String tool, Map<String, String> a, String stage) {
        a.put("_step", stage);
        if (stage.equals("preview")) {
            a.put("ready", "true");
            int finished = Integer.parseInt(a.getOrDefault("_finished", "0"));
            int left = split(a.get("_remaining")).size();
            if (finished + left > 0)
                c.notice(BatchOperationService.summary(finished, selected(a).size(), left));
        } else a.remove("ready");
        if (!stage.equals("done") && !stage.equals("sync")) c.change("resume", "继续这份草稿");
        return c.build(draft(tool, a));
    }

    Reply select(
            String tool,
            Map<String, String> a,
            List<Candidate> rows,
            String cmd,
            AiInputs.Forms forms,
            String label,
            Icon icon,
            boolean single) {
        if (rows.isEmpty() && a.containsKey("_snapshot")) throw new StaleBatch("记录已变化，请重新查询核对");
        if (rows.isEmpty()) return Reply.say("没有匹配的记录，请换个日期、客户或关键词再试。");
        String old = a.putIfAbsent("_snapshot", snapshot(rows));
        if (old != null && !old.equals(snapshot(rows)))
            throw new StaleBatch("范围内的记录或权限已变化，请重新查询核对");
        var possible = rows.stream().filter(r -> r.blocked() == null).toList();
        if (possible.isEmpty()) return Reply.say("没有可办理的记录。" + rows.getFirst().blocked());
        var excluded =
                rows.stream()
                        .filter(r -> r.blocked() != null)
                        .map(r -> r.name() + "（" + r.blocked() + "）")
                        .toList();
        if (cmd.equals("pick")) {
            var raw = forms.form("selection").get("ids");
            var chosen = single ? List.of(raw) : ids(raw);
            var batch = BatchOperationService.select(rows, chosen);
            if (a.containsKey("_remaining")) {
                var rest = split(a.get("_remaining"));
                check(chosen.stream().noneMatch(rest::contains), "本批只能办理当前展示的记录");
            }
            a.put("_selected", join(batch.current()));
            if (!batch.remaining().isEmpty()) a.put("_remaining", join(batch.remaining()));
        }
        if (a.containsKey("_selected")) {
            take(rows, selected(a));
            return null;
        }
        boolean all = "all".equals(a.get("range")) && !single;
        var omit = split(a.get("exclude"));
        var preset =
                possible.stream()
                        .filter(r -> omit.stream().noneMatch(r.name()::contains))
                        .map(Candidate::id)
                        .toList();
        boolean unclear =
                omit.stream()
                        .anyMatch(
                                word ->
                                        possible.stream()
                                                        .filter(r -> r.name().contains(word))
                                                        .count()
                                                != 1);
        if (possible.size() == 1 && rows.size() == 1 && omit.isEmpty() && !truth(a, "_choose")) {
            a.put("_selected", possible.getFirst().id());
            return null;
        }
        var c = new Cards(label, icon, "共 " + rows.size() + " 项");
        if (!excluded.isEmpty()) c.info("已排除：" + String.join("、", excluded), Icon.clock);
        if (unclear) c.info("未能唯一识别排除项，请逐项选择。", Icon.filter);
        if (possible.size() > LIMIT && !single) c.notice("每批最多 20 条，勾选后将分批核对，逐批确认。");
        var options = possible.stream().map(r -> opt(r.id(), r.label())).toList();
        c.form(
                "selection",
                List.of(
                        new Field(
                                "ids",
                                single ? "选择一条" : "可办理的记录",
                                "select",
                                true,
                                options,
                                "rows",
                                !single)),
                !single && all && !unclear ? Map.of("ids", preset) : Map.of());
        c.buttons(
                c.next(
                        "pick",
                        tool.equals("plan_adjust") && "move".equals(a.get("mode")) ? "设置日期" : "下一步",
                        "selection"),
                c.change("cancel", "取消"));
        return step(c, tool, a, "pick");
    }

    void exclusions(Cards c, Map<String, String> a, List<Candidate> rows) {
        // Later previews contain only the remainder of the original, already reviewed selection.
        if (a.containsKey("_finished")) return;
        var excluded =
                rows.stream()
                        .filter(r -> r.blocked() != null)
                        .map(r -> r.name() + "（" + r.blocked() + "）")
                        .toList();
        int skipped =
                rows.size()
                        - excluded.size()
                        - selected(a).size()
                        - split(a.get("_remaining")).size();
        if (!excluded.isEmpty()) c.info("已排除：" + String.join("、", excluded), Icon.clock);
        if (skipped > 0) c.info("其余 " + skipped + " 项保持不变。", Icon.filter);
    }

    Reply done(Cards c, String tool, Map<String, String> a, String title) {
        return done(c, tool, a, title, selected(a).size());
    }

    Reply done(Cards c, String tool, Map<String, String> a, String title, int changes) {
        int finished = Integer.parseInt(a.getOrDefault("_finished", "0")) + selected(a).size();
        int skipped = Integer.parseInt(a.getOrDefault("_skipped", "0")) + selected(a).size() - changes;
        if (!a.containsKey("_remaining")) {
            if (a.containsKey("_finished"))
                title += " · 累计核对 " + finished + " 项，已办理 " + (finished - skipped) + " 项，无需修改 " + skipped + " 项";
            return c.receipt(title);
        }
        a.put("_finished", Integer.toString(finished));
        a.put("_skipped", Integer.toString(skipped));
        c.success(title);
        c.progress(finished, finished + split(a.get("_remaining")).size());
        c.buttons(
                c.next("batchNext", "核对下一批（剩余 " + split(a.get("_remaining")).size() + " 项）"),
                c.change("cancel", "结束办理"));
        return step(c, tool, a, "done");
    }

    static void nextBatch(Map<String, String> a, List<Candidate> rows) {
        var rest =
                split(a.remove("_remaining")).stream()
                        .filter(id -> !selected(a).contains(id))
                        .toList();
        check(!rest.isEmpty(), "没有剩余记录");
        var expected = new HashSet<>(split(a.get("_snapshot")));
        for (var id : rest) {
            var row =
                    rows.stream()
                            .filter(r -> r.id().equals(id))
                            .findFirst()
                            .orElseThrow(() -> new StaleBatch("剩余记录已变化，请重新查询"));
            if (!expected.contains(snapshot(List.of(row)))) throw new StaleBatch("剩余记录已变化，请重新查询");
        }
        a.put("_snapshot", snapshot(rows));
        var batch = BatchOperationService.partition(rest);
        a.put("_selected", join(batch.current()));
        if (!batch.remaining().isEmpty()) a.put("_remaining", join(batch.remaining()));
        a.remove("_step");
        a.remove("ready");
    }
}
