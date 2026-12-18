package com.xinhe.nexus.management.ai;

import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.Pattern;

/** High-confidence signals only. Free-form values are still supplied by the scoped tool call. */
final class WorkflowLanguage {
    private WorkflowLanguage() {}

    private static final Pattern NAMED_COMPLETION =
            Pattern.compile(
                    "^(?:帮我|把)?今天(?:名字|名称)(?:里|中)?(?:有|含有|包含)[“「]([^”」]{1,80})[”」]的(?:那些|这些)?(?:计划|待办)[，,"
                        + " ]*(?:都|全部|全)(?:给我|帮我)?(?:标成|标为|标记为|设为)(?:已)?完成(?:吧|了)?[。！]?$");

    static String route(String text) {
        if (NAMED_COMPLETION.matcher(text).matches()) return "plan_adjust";
        if (text.matches("(?s).*(删除|删掉|不要|不用|别再|取消转交).*")) return null;
        if (text.matches(
                "(?s).*(工作简报|工作总结|写.*汇报|今天.*(干了|做了)些?什么|这周.*做了些?什么|明天.*(怎么安排|排了些什么|有什么安排)).*"))
            return "work_report";
        if (text.matches("(?s).*(从未跟进|没(有)?(跟进|联系|跟过)|未跟进|未联系|没怎么跟|一直没跟).*")
                && !text.contains("计划")) return "customer_inactive";
        if (text.matches("(?s).*(更正.*跟进|跟进.*(更正|写错|记错)|那条.*(写错|记错).*(预算|金额|报价)).*"))
            return "follow_correct";
        if (!text.matches(".*(交给|转交).*一起跟进.*")
                && text.matches("(?s).*(协作人|一起跟|一起负责|都转给|批量转交|都改成.*客户|都算.*客户).*")
                && !text.matches(".*(新建|建档|新增客户|计划|登记客户).*")) return "customer_change";
        if (text.matches(
                "(?s).*(批量完成|都做完了|全标成完成|复制.*(计划|待办)|照着.*(建|来|安排)|计划.*复制|延期|批量改期|(这几件|这几条|这两件|这两条|这批|都).*调成.*优先级|(剩下|没干完|没做完|没弄完|未完成|这批|这些).*(挪|明天|后天|优先级|紧急|重要)|都(移到|挪到|放明天)|明天也.*安排).*"))
            return "plan_adjust";
        if (text.matches("(?s).*(安排.{0,2}回访|约个回访|再(聊|联系).*(放|记|排).*计划|回访.*放计划|帮我记到计划里.*回访).*")
                && !text.matches(".*(登记|跟进记录|记一下跟进).*")) return "follow_schedule";
        return null;
    }

    static LocalDate day(String text, LocalDate today) {
        var iso = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}").matcher(text);
        if (iso.find()) return BatchCards.date(iso.group());
        if (text.contains("后天")) return today.plusDays(2);
        if (text.contains("明天") || text.contains("明早")) return today.plusDays(1);
        var week = Pattern.compile("(下|本|这)?(?:周|星期)([一二三四五六日天])").matcher(text);
        if (week.find()) {
            var d = DayOfWeek.of(Math.min(7, "一二三四五六日天".indexOf(week.group(2)) + 1));
            if ("下".equals(week.group(1))) return today.with(DayOfWeek.MONDAY).plusWeeks(1).with(d);
            return today.with(TemporalAdjusters.nextOrSame(d));
        }
        return text.contains("今天") ? today : null;
    }

    static String appointment(String text, LocalDate today) {
        var date = day(text, today);
        if (date == null) return null;
        var time =
                Pattern.compile(
                                "(上午|下午|晚上|早上)?([一二两三四五六七八九十]|[0-9]{1,2})点(半)?(?![0-9一二三四五六七八九十刻半])")
                        .matcher(text);
        if (!time.find()) return null;
        int hour = Workflows.ordinal(time.group(2));
        if (("下午".equals(time.group(1)) || "晚上".equals(time.group(1))) && hour < 12) hour += 12;
        if (hour < 0 || hour > 23) return null;
        return date.atTime(hour, time.group(3) == null ? 0 : 30).toString();
    }

    static void normalize(String tool, String text, Map<String, String> a, LocalDate today) {
        if (tool.equals("plan_adjust")) {
            var named = NAMED_COMPLETION.matcher(text);
            if (named.matches() && !named.group(1).isBlank()) {
                a.clear();
                a.put("keyword", named.group(1).strip());
                a.put("mode", "finish");
                a.put("sourceDay", today.toString());
                a.put("range", "all");
                return;
            }
            if (text.matches(".*(没(干|做|弄|办)完|未完成|剩下).*")) a.put("completed", "false");
            if (text.matches(".*(批量完成|都做完了|全标成完成).*")) {
                a.put("mode", "finish");
                a.remove("completed");
            }
            if (text.matches(".*(都挪|都移|全部|都做完了|全标成完成).*")) a.put("range", "all");
            if (text.contains("昨天")) a.put("sourceDay", today.minusDays(1).toString());
            if (text.matches(".*(复制|照着|再来一条|再建一份).*")) a.put("mode", "copy");
            else if (text.matches(".*明天也.*安排.*")) {
                a.put("mode", "choose");
                a.put("day", today.plusDays(1).toString());
                if (!text.contains("昨天")) a.put("sourceDay", today.toString());
                var subject =
                        Pattern.compile("^明天也(?:帮我|给我)?安排(?:一下|一条|一个)?([^，。；！？]+)[。！?？]?$")
                                .matcher(text.strip());
                if (subject.matches()
                        && !subject.group(1)
                                .matches(
                                        ".*(这条|那个|计划|待办|这些|全部|一样|一份|关联|客户|完成|昨天|今天|周[一二三四五六日]).*")) {
                    // A literal task subject is not also a customer or status filter.
                    a.put("keyword", subject.group(1).strip());
                    a.remove("customer");
                    a.remove("completed");
                    a.remove("exclude");
                    a.remove("range");
                    a.remove("period");
                }
            } else if (text.matches(".*(挪|改期|延期|移到|放明天|推迟|延后).*")) a.put("mode", "move");
            else if (text.matches(".*(优先级|级别|紧急|重要).*")) a.put("mode", "priority");
            if ("priority".equals(a.get("mode")) && text.matches("^(把)?(明天|后天|今天).*"))
                a.put("sourceDay", day(text, today).toString());
            if ("priority".equals(a.get("mode"))) {
                var pair =
                        Pattern.compile(
                                        "^(?:把)?(明天|今天|后天|昨天)(?:的)?([^，,。；;、]+?)(?:和|跟|、)([^，,。；;、]+?)这(?:两|2)(?:件事?|条计划|项计划)")
                                .matcher(text.strip());
                if (pair.find() && !text.matches(".*(除了|除外|别动|不改|未完成|已完成|没做完|周计划).*")) {
                    a.put("keyword", pair.group(2).strip() + "、" + pair.group(3).strip());
                    a.keySet()
                            .removeAll(
                                    Set.of("customer", "completed", "exclude", "period", "range"));
                }
            }
            if (!a.containsKey("day") && day(text, today) != null)
                a.put("day", day(text, today).toString());
        }
        if (tool.equals("customer_change")) {
            if (text.matches(".*(都改成|都算|都转给|这几家都|这两家都).*") && a.containsKey("customer"))
                a.put("range", "all");
            if (text.matches(".*(都转给|转交|负责人改成).*")) a.put("mode", "transfer");
            else if (text.matches(".*(加|增加|添加).*(一起跟|协作人).*")) a.put("mode", "add");
        }
        if (tool.equals("follow_correct")) {
            var change =
                    Pattern.compile(
                                    "(?:(?:下次|下回)(?:回访|联系|跟进)(?:的?(?:时间|日期))?|(?:回访|联系|跟进)的?(?:时间|日期))(?:改到|改为|调整到|改成|推到|挪到)([^，。；]+)")
                            .matcher(text);
            if (change.find()
                    && change.group(1)
                            .matches(".*(?:周.|星期.|明天|后天|今天|[0-9]+月|[0-9]{4}-|点|[0-9]:[0-9]).*")) {
                a.put("field", "when");
                var at = appointment(change.group(1), today);
                if (at != null) a.put("replacement", at);
                else if (!a.getOrDefault("replacement", "")
                        .matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[ T][0-9]{2}:[0-9]{2}(:[0-9]{2})?"))
                    a.remove("replacement");
                if (text.substring(0, change.start()).matches(".*(上回|上次|最近).*"))
                    a.remove("sourceDay");
            }
            if (text.matches(".*昨天(?:的)?那(一)?条.*"))
                a.put("sourceDay", today.minusDays(1).toString());
            else if (text.matches(".*前天(?:的)?那(一)?条.*"))
                a.put("sourceDay", today.minusDays(2).toString());
        }
        if (tool.equals("customer_inactive")) {
            if (text.contains("从未") || text.contains("一直没")) a.put("range", "never");
            if (text.contains("一个月"))
                a.put(
                        "days",
                        ""
                                + java.time.temporal.ChronoUnit.DAYS.between(
                                        today.minusMonths(1), today));
            if (text.contains("半个月")) a.put("days", "15");
        }
        if (tool.equals("work_report")) {
            boolean week = text.matches(".*(本周|这周|周报|这星期).*");
            if (text.matches(".*(发群|发到.*群|汇报|写.*段|写短).*"))
                a.put("scope", week ? "weeklyReport" : "report");
            else if (week) a.put("scope", "week");
            else if (text.contains("明天")) a.put("scope", "tomorrow");
            else if (!Set.of("report", "today", "week", "weeklyReport", "tomorrow")
                    .contains(a.getOrDefault("scope", ""))) a.put("scope", "today");
        }
    }
}
