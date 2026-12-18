package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.ManagementSystemService;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Resolve user-visible names inside the same company and scope as the normal business pages. */
final class TargetLookup {
    private final CrmService crm;
    private final ManagementSystemService sys;

    TargetLookup(CrmService crm, ManagementSystemService sys) {
        this.crm = crm;
        this.sys = sys;
    }

    static Map<String, String> businessArgs(Map<String, String> source) {
        var out = new LinkedHashMap<>(source);
        out.remove("_staffReview");
        for (String key :
                List.of(
                        "targetName",
                        "targetDate",
                        "targetMode",
                        "targetStatus",
                        "targetDepartment",
                        "targetMine",
                        "targetActivity",
                        "excludeCustomer")) out.remove(key);
        return out;
    }

    static String recordName(Map<String, Object> row) {
        for (String key : List.of("name", "customerName", "displayName"))
            if (row.get(key) != null) return row.get(key).toString();
        return "记录";
    }

    static String entity(String tool) {
        return tool.startsWith("plan_") ? "计划项" : tool.startsWith("user_") ? "员工" : "客户";
    }

    // Clues may only narrow the deletion set. Never use them to select new targets.
    static boolean customerRelated(Map<String, Object> row) {
        if (row.get("customerId") != null
                || !Objects.toString(row.get("customerName"), "").isBlank()) return true;
        return List.of("name", "planName", "contentText", "contentHtml", "content", "remark", "description")
                .stream()
                .map(k -> Objects.toString(row.get(k), ""))
                .anyMatch(v -> v.matches("(?s).*(客户|顾客|业主|报价|回访|跟进|客诉|拜访|回款|尾款|询价|售后).*"));
    }

    static boolean scopedToNewSet(String text) {
        return text.matches("(?s).*(今天|明天|昨天|后天|本周|上周|下周|另一个|换一个|另一家|换一家).*");
    }

    static boolean needsTarget(String name) {
        return Set.of(
                        "plan_detail",
                        "plan_edit",
                        "plan_delete",
                        "plan_completion",
                        "customer_edit",
                        "customer_detail",
                        "follow_add",
                        "follow_list",
                        "user_edit",
                        "user_delete")
                .contains(name);
    }

    // Resolve one ordinal against the immediately preceding page, never against a
    // reordered query or a previous topic. The business tool reloads the chosen row.
    static boolean bindOrdinal(
            String tool,
            Map<String, String> args,
            String text,
            List<org.springframework.ai.chat.messages.Message> history) {
        var m = Pattern.compile("第([一二两三四五六七八九十]|[1-9][0-9]?)(?:个|条|位|项|家|的|行|名)").matcher(text);
        if (!m.find()) return false;
        String index = m.group(1);
        args.remove("targetName");
        args.put("targetMode", "choose");
        if (m.find()
                || all(text)
                || text.matches("(?s).*(除了|不要|不含|别|之外|不是|除外|第.+[和、及]).*")
                || history.size() < 2
                || !(history.get(history.size() - 2)
                        instanceof org.springframework.ai.chat.messages.AssistantMessage last))
            return true;
        var info = last.getMetadata();
        String entity = tool.startsWith("follow_") ? "customer" : tool.split("_")[0];
        int n =
                Character.isDigit(index.charAt(0))
                        ? Integer.parseInt(index)
                        : "一二三四五六七八九十".indexOf(index.replace('两', '二')) + 1;
        if (!entity.equals(info.get("entity"))
                || !(info.get("visibleIds") instanceof List<?> ids)
                || n < 1
                || n > ids.size()) return true;
        String id = Objects.toString(ids.get(n - 1), "");
        if (!id.matches("[1-9][0-9]*")) return true;
        if ("plan".equals(entity))
            args.put("period", Objects.toString(info.get("period"), "daily"));
        args.remove("targetMode");
        args.put("id", id);
        return true;
    }

    /** Only user-specified numbers or a server-issued receipt can identify a record directly. */
    static void bind(
            String tool,
            Map<String, String> args,
            String text,
            Draft prior,
            List<org.springframework.ai.chat.messages.Message> history,
            LocalDate today) {
        args.remove("id");
        args.remove("_continueSelection");
        args.remove("targetMode");
        args.remove("targetMine");
        boolean same = prior != null && tool.equals(prior.tool());
        boolean indirect =
                text.matches("(?s).*(刚才|刚刚|上一个|这条|这家|那家|那个|把它|勾掉|放回待办|放回去|刚那|他上次|她上次|那通电话).*");
        var explicit =
                Pattern.compile("(?:编号|[iI][dD]|#)\\s*[：:]?\\s*([0-9]+)(?![0-9])").matcher(text);
        boolean given = explicit.find();
        if (given) args.put("id", explicit.group(1));
        if (!given && bindOrdinal(tool, args, text, history)) return;
        if (same
                && scopedToNewSet(text)
                && !text.contains(prior.args().getOrDefault("targetName", "")))
            args.remove("targetName");
        String name = args.getOrDefault("targetName", "").strip();
        if (tool.startsWith("follow_") && !given && (name.isBlank() || !text.contains(name))) {
            var subject =
                    Pattern.compile("^([一-龥]{2,12}?)(?:刚刚?|又)(?:又)?(?:说|回|发|打|来)").matcher(text);
            if (subject.find() && !subject.group(1).matches("他们|客户|对方|我们|那家|这家")) {
                name = subject.group(1).replaceFirst("(那边|这边|那家|这家)$", "");
                args.put("targetName", name);
            }
        }
        if (name.isBlank()
                || name.matches("(?:我的|今天的|全部|所有|每日计划|每周计划|计划|客户|员工|编号|全部计划|今天|所有客户)")
                || !text.contains(name) && !(same && name.equals(prior.args().get("targetName"))))
            args.remove("targetName");
        if (args.containsKey("targetDepartment")
                && !text.contains(args.get("targetDepartment"))
                && !(same
                        && args.get("targetDepartment")
                                .equals(prior.args().get("targetDepartment"))))
            args.remove("targetDepartment");
        boolean scoped = text.matches("(?s).*(今天|明天|后天|昨天|本周|下周|上周|全部|所有|全都|全选|自己查编号).*");
        if (tool.equals("customer_detail") && text.matches(".*那通电话.*打给谁.*")) {
            scoped = false;
            args.remove("targetName");
        }
        if (tool.equals("plan_edit") && text.matches(".*刚那通电话.*")) args.remove("targetName");
        if (tool.startsWith("plan_") && !given) {
            var keyword =
                    Pattern.compile("^(?:今天|明天|后天)?(?:去|把)?([一-龥]{2,10}?)(?:这条|那条|的电话|的回访)")
                            .matcher(text);
            if (keyword.find() && !keyword.group(1).matches("刚才|刚刚|今天|明天|我的|全部|所有|计划|每日计划"))
                args.put("targetName", keyword.group(1));
        }
        if (tool.startsWith("plan_")) {
            if (tool.equals("plan_completion") && text.matches(".*(?:的电话|回电话|打电话).*") && !all(text))
                args.put("targetActivity", "电话");
            var date =
                    Pattern.compile("今天|明天|后天|昨天|本周|下周|上周|[0-9]{4}-[0-9]{2}-[0-9]{2}")
                            .matcher(text);
            if (date.find()
                    && !text.substring(0, date.start()).matches("(?s).*(改到|移到|推到|改成|推迟到|改为)$")) {
                String v = date.group();
                String day =
                        switch (v) {
                            case "今天", "本周" -> today.toString();
                            case "昨天" -> today.minusDays(1).toString();
                            case "明天" -> today.plusDays(1).toString();
                            case "后天" -> today.plusDays(2).toString();
                            case "下周" -> today.plusWeeks(1).toString();
                            case "上周" -> today.minusWeeks(1).toString();
                            default -> v;
                        };
                args.put("targetDate", day);
            }
            if (text.contains("每日") || text.contains("日计划")) args.put("period", "daily");
            if (text.matches("(?s).*(每周|周计划|本周|下周|上周).*") && !text.contains("每日"))
                args.put("period", "weekly");
            if (!tool.equals("plan_completion") || text.matches("(?s).*(未完成的|已完成的|没做的).*")) {
                if (text.matches("(?s).*(未完成|没做|待办).*")) args.put("targetStatus", "false");
                else if (text.contains("已完成")) args.put("targetStatus", "true");
                else if (!same) args.remove("targetStatus");
            } else args.remove("targetStatus");
        }
        if (!tool.startsWith("plan_")
                && !tool.startsWith("user_")
                && (text.matches("(?s).*(我的(?:全部|所有)?客户|我负责的(?:全部|所有)?客户|我名下).*")
                        || same
                                && "true".equals(prior.args().get("targetMine"))
                                && !scopedToNewSet(text))) args.put("targetMine", "true");
        if (same
                && prior.selection() != null
                && !prior.selection().selected().isEmpty()
                && !scoped
                && !given
                && !text.matches("(?s).*(另一|换一|另一个).*")
                && (!args.containsKey("targetName")
                        || Objects.equals(
                                prior.args().get("targetName"), args.get("targetName")))) {
            args.put("_continueSelection", "true");
            return;
        }
        if (same
                && prior.selection() == null
                && !scoped
                && !given
                && !args.containsKey("targetName")
                && prior.args().containsKey("id")
                && (indirect || !prior.args().containsKey("targetDate")))
            args.put("id", prior.args().get("id"));
        // A qualified short name can refer to the immediately preceding customer receipt.
        // Keep ordinary name searches and explicit switches on the normal disambiguation path.
        boolean recentCustomer =
                Set.of("customer_edit", "customer_detail", "follow_add", "follow_list")
                                .contains(tool)
                        && args.containsKey("targetName")
                        && args.get("targetName").length() >= 2
                        && text.matches("(?s).*(刚才|刚刚|刚回我|刚说|刚又发|上次怎么说).*")
                        && !text.matches("(?s).*(另一|换一|别的|全部|所有|同名|不是).*");
        if (!given
                && !scoped
                && ((indirect && !args.containsKey("targetName")) || recentCustomer)) {
            String entity = tool.startsWith("follow_") ? "customer" : tool.split("_")[0];
            for (int i = history.size() - 2; i >= 0; i--) {
                if (!(history.get(i)
                        instanceof org.springframework.ai.chat.messages.AssistantMessage m))
                    continue;
                var meta = m.getMetadata();
                if (recentCustomer
                        && !Objects.toString(meta.get("recordName"), "")
                                .startsWith(args.get("targetName"))) break;
                if (Objects.toString(meta.get("entity"), "").isEmpty()) continue;
                if (!entity.equals(meta.get("entity"))) break;
                if ("plan".equals(entity)
                        && args.containsKey("period")
                        && !args.get("period").equals(meta.get("period"))) break;
                String id = Objects.toString(meta.get("recordId"), "");
                if (id.matches("[0-9]+")) {
                    args.put("id", id);
                    if (entity.equals("plan")) args.put("period", meta.get("period").toString());
                }
                break;
            }
        }
        if (text.matches("(?s).*(除了|除外|以外|之外|不含|不要|不用|别删).*")) {
            args.remove("id");
            args.put("targetMode", "choose");
            return;
        }
        if (all(text)) {
            args.remove("id");
            // Only auto-select when all qualifiers have a representation in the actual query.
            String scope = text;
            for (String k : List.of("targetName", "targetDepartment", "targetDate"))
                if (args.containsKey(k)) scope = scope.replace(args.get(k), "");
            scope =
                    scope.replaceAll(
                            "请|麻烦|帮我|帮忙|把|将|我的|我|名下|负责|的|今天|明天|昨天|后天|本周|上周|下周|每日|每周|计划项|计划|客户|员工|账号|未完成|已完成|待办|所有|全部|全都|都|删除|删掉|删了|标记为完成|标为完成|勾掉|全选|一下|吧|[，。！、\\s]",
                            "");
            boolean unsupportedOwner = tool.startsWith("user_") && text.matches(".*(我的|我负责|名下).*");
            args.put("targetMode", scope.isEmpty() && !unsupportedOwner ? "all" : "choose");
        }
    }

    @SuppressWarnings("unchecked")
    List<Candidate> find(ManagementUser u, String tool, Map<String, String> args) {
        String keyword = args.getOrDefault("targetName", "").strip();
        var found = new LinkedHashMap<String, Candidate>();
        if (tool.startsWith("plan_")) {
            var period =
                    "weekly".equals(args.get("period"))
                            ? CrmService.PlanPeriod.WEEKLY
                            : CrmService.PlanPeriod.DAILY;
            LocalDate day = LocalDate.parse(args.get("targetDate"));
            if (period == CrmService.PlanPeriod.WEEKLY) day = day.with(DayOfWeek.MONDAY);
            for (int page = 1; ; page++) {
                var data =
                        crm.planItems(
                                period,
                                u,
                                day.getYear(),
                                day.getMonthValue(),
                                page,
                                100,
                                u.id(),
                                day,
                                args.containsKey("targetStatus")
                                        ? Boolean.valueOf(args.get("targetStatus"))
                                        : null);
                var rows = (List<Map<String, Object>>) data.get("items");
                for (var r : rows) {
                    String name = recordName(r);
                    if (!name.contains(keyword)) continue;
                    String activity = args.get("targetActivity");
                    if (activity != null
                            && !name.contains(activity)
                            && !Objects.toString(r.get("contentText"), "").contains(activity))
                        continue;
                    if ("true".equals(args.get("excludeCustomer"))) {
                        if (customerRelated(r)) continue;
                        // Never treat a partial projection as proof that deletion is safe.
                        if (!r.containsKey("contentText") || !r.containsKey("remark")) {
                            var detail = crm.planItem(period, u, ((Number) r.get("id")).longValue());
                            if (detail.isEmpty() || customerRelated(detail)) continue;
                        }
                    }
                    String label =
                            name
                                    + " · "
                                    + r.get("displayDate")
                                    + " · "
                                    + (truth(r.get("completed")) ? "已完成" : "未完成");
                    if (!Objects.equals(r.get("sourceDate"), r.get("displayDate")))
                        label += " · 转自 " + r.get("sourceDate");
                    String permission =
                            switch (tool) {
                                case "plan_delete" -> "canDelete";
                                case "plan_edit" -> "canEdit";
                                case "plan_completion" -> "canComplete";
                                default -> null;
                            };
                    add(
                            found,
                            r,
                            label,
                            permission != null && !truth(r.get(permission)) ? "当前账号不可办理此项" : null);
                }
                if (rows.isEmpty() || page * 100L >= ((Number) data.get("total")).longValue())
                    break;
            }
        } else if (tool.startsWith("user_")) {
            for (var r : sys.listUsers(u, u.companyId(), keyword)) {
                if (!recordName(r).contains(keyword)
                        && !Objects.toString(r.get("phone"), "").contains(keyword)) continue;
                String department = Objects.toString(r.get("departmentName"), "未设置部门");
                if (!department.contains(args.getOrDefault("targetDepartment", ""))) continue;
                String blocked = null;
                if (tool.equals("user_delete")) {
                    if (u.id() == ((Number) r.get("id")).longValue()) blocked = "不能删除当前登录用户";
                    else if (!"COMPANY_USER".equals(r.get("userType"))) blocked = "不能删除平台管理员账号";
                    else if (truth(r.get("companyAdmin"))
                            && !sys.hasOtherCompanyAdmin(
                                    u.companyId(), ((Number) r.get("id")).longValue()))
                        blocked = "每家公司须保留一名启用的管理员";
                }
                String phone = Objects.toString(r.get("phone"), "");
                String suffix =
                        phone.length() >= 4 ? " · 尾号 " + phone.substring(phone.length() - 4) : "";
                add(
                        found,
                        r,
                        recordName(r)
                                + " · "
                                + department
                                + " · "
                                + Objects.toString(r.get("positionName"), "未设置岗位")
                                + suffix,
                        blocked);
            }
        } else {
            for (var r :
                    crm.customers(
                            u,
                            keyword,
                            null,
                            "true".equals(args.get("targetMine")) ? u.id() : null,
                            null,
                            null)) {
                if (!recordName(r).contains(keyword)) continue;
                add(
                        found,
                        r,
                        recordName(r) + " · " + r.get("customerNo") + " · " + r.get("ownerName"),
                        null);
            }
        }
        return List.copyOf(found.values());
    }

    private static boolean truth(Object v) {
        return Boolean.TRUE.equals(v) || v instanceof Number n && n.intValue() != 0;
    }

    private static void add(
            Map<String, Candidate> out, Map<String, Object> row, String label, String blocked) {
        String id = row.get("id").toString();
        out.put(
                id,
                new Candidate(
                        id,
                        recordName(row),
                        label,
                        ((Number) row.get("version")).intValue(),
                        blocked));
    }

    static Map<String, Object> list(List<Candidate> candidates) {
        var rows =
                candidates.stream()
                        .map(c -> Map.of("id", c.id(), "cells", Map.of("label", c.label())))
                        .toList();
        return block(
                "records",
                "所选记录",
                Map.of("columns", List.of(Map.of("key", "label", "label", "记录")), "rows", rows));
    }

    static Reply picker(Draft d, String title, boolean multiple) {
        var items = d.selection().candidates();
        var available = items.stream().filter(c -> c.blocked() == null).toList();
        var blocks = new ArrayList<Map<String, Object>>();
        var actions = new ArrayList<Map<String, Object>>();
        String label = entity(d.tool()), scope = d.args().getOrDefault("targetDate", "");
        if (!scope.isEmpty()) scope += " ";
        if (items.isEmpty()) blocks.add(text(scope + "没有找到符合条件的" + label + "。可以换个名称或日期再查。"));
        else {
            blocks.add(
                    text(
                            scope
                                    + "查到 "
                                    + items.size()
                                    + " 条"
                                    + label
                                    + "，可办理 "
                                    + available.size()
                                    + " 条。"
                                    + (available.isEmpty() ? "" : "请选择要" + title + "的记录。")));
            if (!available.isEmpty()) {
                var options = new ArrayList<Map<String, String>>();
                for (int i = 0; i < available.size(); i++) {
                    var item = available.get(i);
                    options.add(Map.of("value", item.id(), "label", (i + 1) + "．" + item.label()));
                }
                var field =
                        Map.of(
                                "kind",
                                "select",
                                "key",
                                "targets",
                                "label",
                                "选择" + label,
                                "options",
                                options,
                                "multiple",
                                multiple,
                                "appearance",
                                "rows",
                                "required",
                                true);
                var form =
                        block("form", "选择记录", Map.of("fields", List.of(field), "values", Map.of()));
                blocks.add(form);
                actions.add(
                        action(
                                "chooseTargets",
                                "继续",
                                "primary",
                                List.of(form.get("id").toString())));
            }
            for (var c : items)
                if (c.blocked() != null) blocks.add(text(c.label() + "（" + c.blocked() + "）"));
        }
        actions.add(action("cancel", "取消", "secondary", List.of()));
        blocks.add(buttons(actions));
        return new Reply(blocks, actions, d);
    }

    static boolean all(String text) {
        return text.matches("(?s).*(全部|全选|所有|全都|都删|都勾|都改).*")
                && !text.matches("(?s).*(除了|除外|以外|之外|不含|不要|不用|别|不是|除了|只删|只选|只改).*");
    }

    /** Null starts a new interpretation; empty re-displays the existing snapshot. */
    static List<String> match(Draft d, String raw) {
        String t = raw.strip().replaceAll("[。！!？?，,]$", "");
        var available =
                d.selection().candidates().stream().filter(c -> c.blocked() == null).toList();
        if (t.matches(".*(?:自己|你来|帮我|你去|重新).*(?:查|找).*(?:编号|记录|一下).*") || t.equals("查编号"))
            return List.of();
        if (t.matches(".*(删|勾|标记完成|完成).*")
                && !(d.tool().endsWith("delete") && t.contains("删")
                        || d.tool().equals("plan_completion") && !t.contains("删"))) return null;
        if (d.tool().startsWith("plan_")
                && t.matches("(?:今天|今日)的?全选(?:吧)?")
                && d.day() != null
                && d.day().equals(d.args().get("targetDate"))
                && !"weekly".equals(d.args().get("period")))
            return available.stream().map(Candidate::id).toList();
        if (t.matches("(?:这些|它们)?(?:全部|全选|全都|所有|都)(?:选中|删除|删掉|删了|标记完成|完成|吧|这些)?"))
            return available.stream().map(Candidate::id).toList();
        String choices = t.replaceFirst("^(?:只选|只删|只要|选择|选|删)", "").replaceFirst("吧$", "");
        String number = "(?:[1-9][0-9]{0,6}|[一二三四五六七八九十])";
        String ordinal = "第?(" + number + ")(?:个|条|位|项)";
        if (choices.matches(ordinal + "(?:[、和与及,，]" + ordinal + ")*")) {
            var indexes = Pattern.compile(ordinal).matcher(choices);
            var selected = new LinkedHashSet<String>();
            while (indexes.find()) {
                var n = indexes.group(1);
                int index =
                        Character.isDigit(n.charAt(0))
                                ? Integer.parseInt(n)
                                : "一二三四五六七八九十".indexOf(n) + 1;
                if (index > available.size()) return List.of();
                selected.add(available.get(index - 1).id());
            }
            return List.copyOf(selected);
        }
        if (!d.selection().selected().isEmpty()) return null;
        // Only a positive, unique match may narrow a pending edit. Never select the negated clause.
        if (d.tool().equals("plan_edit") && t.matches(".+那条[，,].+别动")) {
            String include = t.split("那条", 2)[0],
                    exclude = t.split("[，,]", 2)[1].replaceFirst("的?别动$", "");
            var positive =
                    available.stream()
                            .filter(
                                    c ->
                                            c.name().contains(include)
                                                    || include.startsWith("收")
                                                            && include.length() >= 3
                                                            && c.name()
                                                                    .contains(
                                                                            "签收"
                                                                                    + include
                                                                                            .substring(
                                                                                                    1)))
                            .filter(c -> !c.name().contains(exclude))
                            .toList();
            return positive.size() == 1 ? List.of(positive.getFirst().id()) : List.of();
        }
        String phrase =
                t.replaceFirst("^(?:只删|只选|选择|就选|选|我要)", "")
                        .replaceFirst("(?:那条|那个|这条|的那个|吧)$", "")
                        .strip();
        if (phrase.isEmpty()) return null;
        var matches =
                available.stream()
                        .filter(c -> c.label().contains(phrase) || phrase.equals(c.id()))
                        .toList();
        return matches.size() == 1
                ? List.of(matches.getFirst().id())
                : matches.isEmpty() ? null : List.of();
    }
}
