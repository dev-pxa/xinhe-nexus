package com.xinhe.nexus.management.ai;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Align extracted fields with explicit user constraints. Never infer database identifiers. */
final class TurnArguments {
    private static final Pattern WHEN =
            Pattern.compile(
                    "(?:凌晨|一早|早上|上午|中午|下午|傍晚|晚上|下班前)(?:[一二两三四五六七八九十0-9]+[点时](?:半|[0-9]+分)?)?");
    private static final Pattern TIME_PREFIX =
            Pattern.compile(
                    "^(?:(?:(?:明天|明儿|今天)?(?:一早|明早|早上|上午|中午|下午|晚上|午饭后|吃完饭后?|吃饭后|饭后|午后|傍晚)|[一二两三四五六七八九十0-9]+点半?)["
                        + " ，,]*)+");

    static boolean timeOnly(String text) {
        return text != null && WHEN.matcher(text).matches();
    }

    static String retime(String original, String time) {
        var prefix = TIME_PREFIX.matcher(original);
        if (prefix.find()
                && time.matches("[一二两三四五六七八九1-9]点半?")
                && prefix.group().matches(".*(午饭|吃完饭|饭后|下午|中午|午后).*")) time = "下午" + time;
        String body = prefix.replaceFirst("").replaceFirst("^[ ，,：:]+", "").strip();
        return body.isEmpty() ? time : time + "，" + body;
    }

    static void apply(
            String tool, String text, Map<String, String> a, AiView.Draft prior, LocalDate today) {
        String last = prior == null ? "" : prior.tool();
        var old = prior == null ? Map.<String, String>of() : prior.args();
        if (Set.of(
                        "team_plans",
                        "team_progress",
                        "plan_assigned",
                        "plan_list",
                        "plan_create",
                        "plan_batch")
                .contains(tool)) {
            if (text.matches("(?s).*(明儿|明早|明天).*")
                    && !text.matches("(?s).*(别|不|不是|不用)(算|放|要)?明(儿|早|天).*")
                    && !text.contains("后天")) a.put("day", today.plusDays(1).toString());
            if (!tool.equals("plan_batch")
                    && text.matches("(?s).*(这礼拜|这周|本周|周计划).*")
                    && !text.contains("每日")) a.put("period", "weekly");
            if (!tool.equals("team_progress")
                    && !tool.equals("plan_create")
                    && !tool.equals("plan_batch")
                    && text.matches("(?s).*没(做|办|弄)完.*")) a.put("completed", "false");
        }
        if (Set.of("plan_list", "plan_assigned", "team_plans").contains(tool)
                && text.matches("(?s).*(做完|完成|办完|弄完).{0,5}(也|一起|一块|都)(?:.{0,8})(看|列|包括|算|显示).*"))
            a.remove("completed");
        if (tool.equals("team_plans") && last.startsWith("team_")) {
            for (var key : List.of("team", "day", "period"))
                if (old.containsKey(key)) a.putIfAbsent(key, old.get(key));
            var person = Pattern.compile("^([一-龥]{2,4})呢[?？]").matcher(text);
            if (person.find()
                    && !person.group(1).matches("[他她](?:今天|明天|后天|这周|本周)")
                    && !person.group(1)
                            .matches("他们|今天|明天|本周|其他人|后天|昨天|下周|这周|还有|那明天|那后天|那今天|已完成|未完成|全部|其他"))
                a.put("member", person.group(1));
        }
        if (tool.equals("work_summary") && text.matches(".*(也算|一起|都算|包括).*")) a.put("scope", "all");
        if (tool.equals("team_progress") || tool.equals("team_plans")) {
            var group = Pattern.compile("^(.{1,12}(?:组|部|科))(?:今天|明天|这周|本周)?忙不忙").matcher(text);
            if (group.find()) a.put("team", group.group(1));
        }
        if (tool.equals("team_plans")) {
            var member =
                    Pattern.compile(
                                    "^(?:帮我)?(?:看看|查查|看下|看一下)([一-龥]{2,4}?)(?:今天|明天|后天)(?:有什么安排|有啥安排|安排了什么)")
                            .matcher(text);
            if (member.find()) {
                a.put("member", member.group(1));
                a.remove("team");
            }
        }
        if (tool.equals("plan_list") && text.contains("仓库")) a.put("keyword", "仓");
        if (tool.equals("plan_assigned")) {
            if (text.matches(".*(交代出去|分出去|我指派的).*")) a.put("direction", "out");
            if (text.matches(".*(别人交给我|指派给我|分配给我).*")) a.put("direction", "in");
            if (last.equals(tool)
                    && text.contains("反过来")
                    && old.containsKey("completed")
                    && !text.matches(".*(全部|已完成).*")) a.put("completed", old.get("completed"));
        }
        if (tool.equals("follow_due")) {
            if (text.matches(".*(落下|漏掉|逾期).*") && text.matches(".*(今天|今日).*也.*"))
                a.put("due", "all");
            else if (text.matches(".*(已经晚了|只看逾期).*")) a.put("due", "overdue");
        }
        if (tool.equals("customer_filter") && text.matches(".*(点过星|我收藏里|只看.*收藏).*"))
            a.put("favorite", "true");
        if (tool.equals("customer_favorite") || tool.equals("customer_unfavorite")) {
            var company =
                    Pattern.compile("(?:翻|查|看|把|给)([一-龥]{2,16}?)(?:那家|这家)(?:的|先|[，,])")
                            .matcher(text);
            if (company.find()) a.put("customer", company.group(1));
            else if (!text.contains(a.getOrDefault("customer", ""))) a.remove("customer");
        }
        if (tool.equals("customer_create")) {
            var surname = Pattern.compile("(?:^|[，, ])姓([一-龥])(?:[，,。 ]|$)").matcher(text);
            if (surname.find() && !text.matches(".*(先生|女士|小姐|师傅).*")) {
                var name = surname.group(1);
                a.replaceAll(
                        (key, val) ->
                                Set.of("name", "contact", "contactName").contains(key)
                                        ? val.replaceAll(name + "(?:先生|女士|小姐|师傅)", name)
                                        : val);
            }
            if (text.matches(".*朋友(?:介绍|推荐).*") && !text.contains("老客户")) {
                a.put("source", "其他");
                if (!a.getOrDefault("remark", "").contains("朋友"))
                    a.merge("remark", "朋友介绍", (v, w) -> v + "，" + w);
            }
        }
        if (tool.equals("customer_transfer")) {
            var roles =
                    Pattern.compile(
                                    "(?:交给|转给|转交给?)([一-龥]{2,4}?)(?:吧|负责)?[，,、"
                                            + " ]+([一-龥]{2,4}?)(?:也|一起跟|协作)")
                            .matcher(text);
            if (roles.find()) {
                a.put("owner", roles.group(1));
                a.put("partners", roles.group(2));
            }
            if (last.equals(tool))
                for (var k : List.of("customer", "partners", "owner"))
                    if (old.containsKey(k)) a.putIfAbsent(k, old.get(k));
            var m =
                    Pattern.compile("([一-龥]{2,10}(?:组|部|科|处))(?:的|那个|那位)+([一-龥]{2,4})(?:[。，、]|$)")
                            .matcher(text);
            if (m.find())
                a.put("owner", m.group(2) + " · " + m.group(1).replaceFirst("^.*(?:交给|转给)", ""));
        }
        if (tool.equals("plan_create")) {
            var weekday = Pattern.compile("^(?:帮我|我)?(周[一二三四五六日天])(?=去|要去|上午|下午|早上|晚上)").matcher(text);
            if (weekday.find() && !text.matches(".*(?:周计划|每周|下周|这周).*")) {
                a.put("day",PlanDraftChanges.weekday(weekday.group(1),today));
                a.put("period","daily");
            }
            if (text.contains("明早") && !text.contains("后天"))
                a.put("day", today.plusDays(1).toString());
            if (text.matches("(?:我|帮我)?(?:今天|明天)?(?:还得|要|想|再)?加个事儿?[。！]?")) {
                a.remove("name");
                a.remove("content");
            }
            var time = WHEN.matcher(text.replace("明早", "明天早上"));
            if (a.containsKey("name") && time.find()) {
                String slot = time.group();
                String body = a.getOrDefault("content", a.get("name"));
                boolean morning = slot.matches("早上|上午|一早");
                boolean priority = text.matches(".*(第一件事|头一件事|第一件).*");
                boolean present =
                        morning
                                ? (a.get("name") + body).matches(".*(早上|一早|上午|明早).*")
                                : (a.get("name") + body).contains(slot);
                if (priority && a.get("name").matches("^(?:早上|上午|明早|一早).+"))
                    a.put(
                            "name",
                            a.get("name").replaceFirst("^(?:早上|上午|明早|一早)(?:第一件事)?[，,：: ]*", ""));
                if (!present || priority && !(a.get("name") + body).contains("第一件事"))
                    body = retime(body, slot + (priority ? "第一件事" : ""));
                a.put("content", body.replaceAll("(早上|上午|明早|一早)[，, ]*(早上|上午|一早)", "$1"));
            }
        }
        if (tool.equals("plan_completion")) {
            if (text.matches(".*(勾了吧|勾上|做完了.*勾一下).*")) a.put("completed", "true");
            if (text.matches(".*(放回去|恢复成未完成).*")) a.put("completed", "false");
        }
        if (tool.equals("plan_edit")) {
            var shift =
                    Pattern.compile(
                                    "(?:改到|挪到|移到|推迟到)((?:上午|中午|下午|晚上)(?:[一二两三四五六七八九十0-9]+点半?)?)[吧。！]*$")
                            .matcher(text);
            if (shift.find() && !text.matches(".*(改名|名称|标题|改日期).*")) {
                a.remove("day");
                a.remove("name");
                if (!text.contains("备注")) a.remove("remark");
                if (!text.matches(".*(级别|紧急|重要|优先).*")) a.remove("priority");
                if (!text.matches(".*(协助|帮忙).*")) a.remove("collaborator");
                a.put("content", shift.group(1));
            }
        }
        if (tool.equals("follow_plan") || tool.equals("follow_add")) {
            if (!text.matches(".*(跟进时间|昨天|前天|早上|上午|下午|晚上|[0-9]点|[0-9]月|[0-9]:).*"))
                a.remove("occurredAt");
            if (tool.equals("follow_add")) {
                boolean noReminder = text.matches("(?s).*(别再|不用|不要|就行|只记|仅记录).*");
                if (!text.matches("(?s).*(承诺|答应|保证|同意).*") && !old.containsKey("commitment"))
                    a.remove("commitment");
                if (noReminder || !text.matches("(?s).*(下次|下一步|下回|提醒|安排.*跟进|届时联系|再联系|再回访).*")) {
                    for (String field : List.of("nextAction", "nextActionAt")) {
                        if (!noReminder && last.equals(tool) && old.containsKey(field))
                            a.put(field, old.get(field));
                        else if (last.equals(tool)
                                && prior.selection() != null
                                && !prior.selection().selected().isEmpty()
                                && old.containsKey(field)) a.put(field, "");
                        else a.remove(field);
                    }
                }
            }
            if (text.contains("微信")) a.put("method", "ONLINE");
            else if (!text.matches(".*(电话|拜访|线上|线下|上门|面谈|当面|视频|短信|邮件).*")
                    && (prior == null
                            || !old.containsKey("method")
                            || !Set.of("VISIT", "ONLINE", "PHONE", "OTHER")
                                    .contains(old.get("method")))) a.put("method", "OTHER");
            else if (text.matches(".*(通完电话|打完电话|电话沟通|电话联系|电话里).*")) {
                a.put("method", "PHONE");
                if (a.containsKey("content") && !a.get("content").contains("电话"))
                    a.put("content", "电话沟通，" + a.get("content"));
            }
        }
    }
}
