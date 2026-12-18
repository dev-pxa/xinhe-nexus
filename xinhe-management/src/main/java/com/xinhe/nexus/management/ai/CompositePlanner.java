package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;

import org.springframework.ai.tool.definition.DefaultToolDefinition;

import tools.jackson.databind.*;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Extract source spans, not executable arguments. Resolve all identifiers and dependencies locally.
 */
final class CompositePlanner {
    static final String PROMPT =
            """
你是办理规划器。调用 choose_operation 一次，按用户原话先后拆为 tasks。每段 source 逐字摘自本轮，所有段落拼合后必须完整覆盖本轮（可略标点），不可省略日期、人员、否定或例外。不得返回数据库编号或审批决定。
建档和资料归 customer_create，新客户协作人归 customer_change，回访归 plan_create。把回访加到计划只是同一个动作。不同时间、执行人和不同工作逐项分开，即使同一天也要分开。给别人安排的计划把原文人名填入 assignee，本人省略。涉及客户的未完成计划改期归 plan_adjust。请假归 oa_leave，随后查看申请归 oa_review。原话不清、超出权限或含无法安全处理的操作返回空 tasks。
""";
    static final Set<String> SUPPORTED =
            Set.of(
                    "customer_create",
                    "customer_change",
                    "plan_create",
                    "plan_adjust",
                    "oa_leave",
                    "oa_review");
    static final Pattern PERIOD = Pattern.compile("上午|下午|晚上|中午|早上|一早|傍晚");
    static final Pattern DATE = Pattern.compile("今天|明天|明早|明儿|后天");

    static boolean matches(String text) {
        if (text.length() > 1000 || text.matches("(?s).*(怎么|如何|为什么|[?？]|加班申请|转交|删除|停用).*"))
            return false;
        // “今天入职，叫…” gives a name, not a second assignment.
        if ("user_invite".equals(StaffLanguage.route(text))) return false;
        boolean customer =
                text.matches("(?s).*(客户|建档|登记).*")
                        && text.matches("(?s).*(新建|建档|登记|新增|资料建|录入|建个|建一|建下).*")
                        && text.matches("(?s).*(回访|联系|拜访|量尺寸|打电话|上门|送样|测量).*");
        boolean move = text.matches("(?s).*客户.*(挪到|改到|移到|放到|推到|延到).*") && text.contains("今天");
        boolean oa = text.matches("(?s).*(事假|病假|调休假).*(补卡|审批|批了|通过|驳回|报销).*");
        boolean plans =
                (DATE.matcher(text).results().map(r -> r.group()).distinct().count() >= 2
                                || PERIOD.matcher(text)
                                                .results()
                                                .map(r -> r.group())
                                                .distinct()
                                                .count()
                                        >= 2
                                || text.matches(
                                        ".*(?:今天|明天|后天).*[，,；、].*(?:让|叫|安排给|交给)(?!他|她|我|你|咱)[一-龥]{2,}.*"))
                        && text.matches("(?s).*(，|,|；|、|然后|接着|再去|顺便|另外|还有|还要).*")
                        && !text.matches(
                                ".*(改到|改成|挪|延期|移至|推迟|查询|请假|补卡|审批|签到|打卡|转给|取消|查一下|有哪些|复制|移到|计划都|把.*改).*");
        return customer || move || oa || plans || text.matches(".*(?:不建|别建|不要建|不用建).*客户.*只.*计划.*");
    }

    static DefaultToolDefinition schema(ObjectMapper json, Set<String> offered) {
        var tools = offered.stream().filter(SUPPORTED::contains).sorted().toList();
        var fields =
                Map.of(
                        "operation",
                        Map.of("type", "string", "enum", tools),
                        "source",
                        Map.of("type", "string"),
                        "assignee",
                        Map.of("type", "string"));
        var items =
                Map.of(
                        "type",
                        "object",
                        "required",
                        List.of("operation", "source"),
                        "properties",
                        fields,
                        "additionalProperties",
                        false);
        return new DefaultToolDefinition(
                OperationRouter.ROUTE,
                "拆分本轮事项，不能提交操作。",
                json.writeValueAsString(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tasks",
                                        Map.of("type", "array", "items", items, "maxItems", 20)),
                                "required",
                                List.of("tasks"),
                                "additionalProperties",
                                false)));
    }

    record Clause(String operation, String source, String assignee) {}

    static String normalize(String s) {
        return s.replaceAll("[，,。；;！、\\s]", "");
    }

    static List<Clause> parse(JsonNode root, String text, Set<String> offered) {
        var items = root.path("tasks");
        if (!items.isArray() || items.isEmpty() || items.size() > 20 || root.size() != 1)
            return List.of();
        var clauses = new ArrayList<Clause>();
        var original = new StringBuilder();
        for (var item : items) {
            String op = item.path("operation").asString(""),
                    source = item.path("source").asString("").strip(),
                    who = item.path("assignee").asString("").strip();
            if (!SUPPORTED.contains(op)
                    || !offered.contains(op)
                    || source.isEmpty()
                    || !Set.of("operation", "source", "assignee").containsAll(item.propertyNames())
                    || !who.isEmpty()
                            && (!who.matches("[一-龥]{2,6}")
                                    || !source.contains(who)
                                    || !"plan_create".equals(op))) return List.of();
            original.append(source);
            clauses.add(new Clause(op, source, who));
        }
        if (!normalize(text).equals(normalize(original.toString()))) return List.of();
        return clauses;
    }

    static Reply resolve(
            BusinessTools tools,
            ManagementUser user,
            String raw,
            Draft previous,
            List<Clause> clauses) {
        var today = LocalDate.parse(tools.today());
        // Scope, negations and associations come from the full utterance, never an isolated model
        // clause.
        if (raw.matches("(?s).*(不要|不用|先别|不建|别给|暂时别|不需要|取消|作废).*")) {
            if (raw.matches(".*(?:不建|别建|先别建|不要建|不用建).*客户.*只.*计划.*")
                    && tools.writable(user, "plan_create")) {
                var rest = raw.substring(raw.lastIndexOf("只"));
                var date = DATE.matcher(rest);
                var args = new LinkedHashMap<String, String>();
                if (date.find()) args.put("day", TaskPlanner.day(date.group(), today));
                var title =
                        rest.replaceFirst("^.*?计划[，,：: ]*", "").replaceFirst("[。！]+$", "").strip();
                if (!title.isBlank() && !title.matches(".*(?:让|安排给|不要|取消|[，,；;]|明天|今天|后天).*"))
                    args.put("name", title);
                return tools.prepare(user, "plan_create", args);
            }
            return Reply.say("我先不提交。请说明需要保留的事项和日期，其他事项会排除。");
        }
        if (raw.matches(".*客户.*(挪到|改到|移到|放到|推到|延到).*")) {
            if (raw.matches(".*(除了|以外|其中|只挪|不动客户|第一|第二|仅限).*")) return null;
            if (raw.matches(".*今天.*(?:没做完|未完成|没完成|没办完|没干完|没做的|还没做|没弄完|没做完).*")
                    && raw.matches(".*客户(?:有关|相关|关联|有关系|挂钩).*明天.*")
                    && tools.writable(user, "plan_adjust"))
                return tools.moveCustomerPlans(user, today);
            return null;
        }
        var oa = TaskPlanner.leaveAndReview(raw, today);
        if (!oa.isEmpty()) return TaskFlow.start(tools, user, oa);
        if (raw.matches(".*(补卡|事假|审批|病假|调休|报销).*")) return null;
        var parts =
                Arrays.stream(raw.split("[，,。；;！、\n]+"))
                        .map(String::strip)
                        .filter(s -> !s.isBlank())
                        .toList();
        if (raw.matches(".*(?:建档|登记|新建客户|客户叫|新增客户|资料建|录入|建个客户|建一个客户).*")) {
            var steps = TaskPlanner.customer(raw, parts, today);
            if (steps.isEmpty()
                    && !clauses.isEmpty()
                    && clauses.getFirst().operation.equals("customer_create"))
                steps =
                        TaskPlanner.customer(
                                raw, clauses.stream().map(Clause::source).toList(), today);
            if (steps.isEmpty()
                    || raw.matches(".*(?:一起跟进|协作人).*")
                            && steps.stream().noneMatch(s -> s.tool().equals("customer_change")))
                return null;
            if (steps.stream().filter(s -> s.tool().equals("plan_create")).count()
                    < PERIOD.matcher(raw.replaceAll("(?:今天)?(?:上午|下午|早上)来了?", ""))
                            .results()
                            .count()) return null;
            if (parts.stream()
                    .anyMatch(p -> p.matches(".*(?:还要|另外|顺便|再帮我).*(?:仓库|库存|采购|请假|合同|报销|补卡).*")))
                return null;
            return TaskFlow.start(tools, user, steps);
        }
        if (raw.matches(".*(除外|不含|不动|不改|下周|今天或|明天或|查询|调整|改期|改到|指派给谁|建客户).*")) return null;
        var steps = TaskPlanner.plans(parts, today, false);
        if (clauses.size() > 1
                && clauses.stream().allMatch(c -> "plan_create".equals(c.operation))) {
            var candidate = new ArrayList<TaskFlow.Step>();
            String day = null;
            for (var c : clauses) {
                var piece =
                        c.source
                                .replaceAll("^[，。；、, ]+|[，。；、, ]+$", "")
                                .replaceFirst("^(?:然后|接着|顺便|另外|还有|再帮我|再|帮我|我去|还要)+", "");
                var date = DATE.matcher(piece);
                if (date.find()) {
                    day = TaskPlanner.day(date.group(), today);
                    piece = date.replaceFirst(date.group().equals("明早") ? "早上" : "");
                }
                if (day == null
                        || DATE.matcher(piece).find()
                        || PERIOD.matcher(piece).results().count() > 1) {
                    candidate.clear();
                    break;
                }
                var a = new LinkedHashMap<String, String>();
                if (!c.assignee.isEmpty()) {
                    if (!piece.matches(".*(?:请|让|叫|安排给|交给|指派给|由)" + c.assignee + ".*")) {
                        candidate.clear();
                        break;
                    }
                    a.put("assignee", c.assignee);
                    piece = piece.replaceFirst("(?:请|让|叫|安排给|交给|指派给|由)" + c.assignee, "");
                }
                if (piece.length() < 2
                        || piece.length() > 100
                        || piece.matches(".*(?:叫|让|交给|指派给|不要|别给|取消|[，,、；]).*")) {
                    candidate.clear();
                    break;
                }
                a.put("day", day);
                a.put("period", "daily");
                a.put("name", piece);
                candidate.add(
                        new TaskFlow.Step(
                                "plan_create",
                                day + " · " + a.getOrDefault("assignee", "本人") + " · " + piece,
                                a));
            }
            if (candidate.size() > 1
                    && candidate.size() >= steps.size()
                    && candidate.size() >= parts.size()) steps = candidate;
        }
        if (steps.size() < 2
                || steps.size() < PERIOD.matcher(raw).results().count()
                || steps.size() < DATE.matcher(raw).results().count()
                || steps.stream().map(TaskFlow.Step::args).distinct().count() != steps.size())
            return null;
        return TaskFlow.start(tools, user, steps);
    }
}
