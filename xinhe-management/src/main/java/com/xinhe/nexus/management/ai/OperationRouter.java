package com.xinhe.nexus.management.ai;

import org.springframework.ai.tool.definition.DefaultToolDefinition;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * Project only this user's MCP catalogue into a single forced choice. The model cannot submit,
 * resume, select an internal ID or supply server-side state.
 */
final class OperationRouter {
    static final String ROUTE = "choose_operation";
    private final Map<String, JsonNode> offered = new LinkedHashMap<>();
    private final String fixed;
    private final ObjectMapper json;

    OperationRouter(ObjectMapper json, JsonNode tools, String fixed) {
        this.json = json;
        this.fixed = fixed;
        for (var t : tools) {
            String name = t.path("name").asString();
            if (!"submit_action".equals(name) && (fixed == null || fixed.equals(name)))
                offered.put(name, t);
        }
    }

    Set<String> names() {
        return Set.copyOf(offered.keySet());
    }

    boolean empty() {
        return offered.isEmpty();
    }

    private JsonNode fields(String tool) {
        return offered.get(tool).path("inputSchema").path("properties");
    }

    AiView.Progress progress(String tool) {
        boolean read = offered.get(tool).path("annotations").path("readOnlyHint").asBoolean(false);
        return new AiView.Progress(read ? "query" : "preview", read ? "正在查询相关记录" : "正在准备核对内容");
    }

    String title(String tool) {
        return offered.get(tool).path("description").asString().split("。", 2)[0];
    }

    // Keep chart labels independent of the natural language instructions sent to the model.
    String usageLabel(String tool) {
        return switch (tool) {
            case "team_plans" -> "团队计划查询";
            case "team_progress" -> "团队计划进度";
            case "plan_assigned" -> "指派计划查询";
            case "plan_list" -> "查询计划待办";
            case "plan_batch" -> "批量创建计划";
            case "plan_adjust" -> "批量调整计划";
            case "customer_filter" -> "筛选客户";
            case "customer_change" -> "批量修改客户";
            case "customer_transfer" -> "客户转交";
            case "customer_inactive" -> "查询未跟进客户";
            case "follow_due" -> "查询待跟进客户";
            case "follow_plan" -> "跟进并建计划";
            case "follow_correct" -> "更正跟进记录";
            case "follow_schedule" -> "安排回访计划";
            case "oa_review" -> "审批办理";
            case "oa_attendance" -> "考勤异常查询";
            case "oa_leave" -> "请假申请";
            case "oa_correction" -> "补卡申请";
            case "work_summary" -> "工作汇总";
            case "work_report" -> "工作简报";
            case "system_help" -> "系统使用问答";
            default -> title(tool);
        };
    }

    DefaultToolDefinition definition() {
        if (fixed != null) {
            var t = offered.get(fixed);
            return new DefaultToolDefinition(
                    fixed, t.path("description").asString(), t.path("inputSchema").toString());
        }
        var properties = new LinkedHashMap<String, Object>();
        var operations = new ArrayList<>(offered.keySet());
        operations.addAll(List.of("clarify", "multiple", "unsupported"));
        properties.put("operation", Map.of("type", "string", "enum", operations));
        properties.put(
                "relation",
                Map.of(
                        "type",
                        "string",
                        "enum",
                        List.of("new", "continue"),
                        "description",
                        "补充、纠正当前草稿或仅更改查询条件传 continue。换对象、另建一条、改办别的业务传 new。"));
        properties.put(
                "clear", Map.of("type", "string", "description", "用户明确取消的筛选条件或清空的选填字段，英文键以逗号分隔"));
        if (offered.containsKey("plan_create"))
            properties.put(
                    "parts",
                    Map.of(
                            "type",
                            "array",
                            "minItems",
                            2,
                            "maxItems",
                            20,
                            "items",
                            Map.of("type", "string"),
                            "description",
                            "多个跨日期或不同执行人的独立计划选 multiple，按先后逐字拆分最后一句为 parts，不增删原话，不传编号。"));
        var description = new StringBuilder("选择一项业务并仅填写它允许的字段。业务和可用字段如下。");
        for (String key : offered.keySet()) {
            var names = new ArrayList<String>();
            for (var field : fields(key).properties()) {
                if ("id".equals(field.getKey())) continue;
                names.add(field.getKey());
                properties.putIfAbsent(field.getKey(), field.getValue());
            }
            description
                    .append("\n")
                    .append(key)
                    .append(" ")
                    .append(title(key))
                    .append(" (")
                    .append(String.join(",", names))
                    .append(")");
        }
        return new DefaultToolDefinition(
                ROUTE,
                description.toString(),
                json.writeValueAsString(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                properties,
                                "required",
                                List.of("operation", "relation"),
                                "additionalProperties",
                                false)));
    }

    record Choice(String tool, Map<String, String> args, AiView.Draft prior, String message) {
        static Choice ask(String text) {
            return new Choice(null, Map.of(), null, text);
        }
    }

    static final String CLARIFY = "请再说明一下要办理的事项和对象。已有草稿可以说“继续刚才的草稿”找回。";

    List<String> planParts(String input, String text) {
        if (fixed != null || !offered.containsKey("plan_create") || text.length() > 1000)
            return List.of();
        var data = json.readTree(input);
        if (!"multiple".equals(data.path("operation").asString(""))
                || !data.path("parts").isArray()) return List.of();
        var parts =
                data.path("parts")
                        .valueStream()
                        .map(n -> n.isString() ? n.asString().strip() : "")
                        .toList();
        if (parts.size() < 2 || parts.size() > 20 || parts.stream().anyMatch(String::isBlank))
            return List.of();
        String punctuation = "[，,。；;！、 ]";
        return String.join("", parts)
                        .replaceAll(punctuation, "")
                        .equals(text.replaceAll(punctuation, ""))
                ? parts
                : List.of();
    }

    Choice parse(String input, String text, AiView.Draft previous) {
        var data = json.readTree(input);
        String tool = fixed == null ? data.path("operation").asString("") : fixed;
        if ("multiple".equals(tool)) return Choice.ask("这几件事需要分别核对。想先办哪一件？");
        if ("unsupported".equals(tool)) return Choice.ask("当前账号没有可办理这项业务的工具。");
        if (!offered.containsKey(tool) || !data.isObject()) return Choice.ask(CLARIFY);
        String relation = fixed == null ? data.path("relation").asString("") : "new";
        if (!Set.of("new", "continue").contains(relation)) return Choice.ask(CLARIFY);
        var args = new LinkedHashMap<String, String>();
        var schema = fields(tool);
        for (var entry : data.properties()) {
            String key = entry.getKey();
            if (tool.equals("user_invite") && Set.of("phone", "email").contains(key)) continue;
            if (Set.of("operation", "relation", "clear", "id").contains(key)) continue;
            var value = entry.getValue();
            if (value.isNull() || value.isString() && value.asString().isBlank()) continue;
            if (!schema.has(key) || (value.isObject() || value.isArray()) || key.startsWith("_"))
                return Choice.ask(CLARIFY);
            String raw = value.asString().strip();
            if ("phone".equals(key)
                    && (raw.contains("*")
                            || !text.replaceAll("[- ]", "").contains(raw.replaceAll("[- ]", ""))))
                continue;
            if (!raw.equals("null") && !raw.startsWith("未填写")) args.put(key, raw);
        }
        // Explicitly starting a separate task always takes precedence over a suggested
        // continuation.
        boolean same =
                previous != null
                        && (tool.equals(previous.tool())
                                || tool.startsWith("team_") && previous.tool().startsWith("team_"));
        // A correction of the unsubmitted create card is not an edit of a persisted row.
        if (previous != null
                && (previous.tool().endsWith("_create")
                                && tool.equals(previous.tool().replace("_create", "_edit"))
                        || previous.tool().equals("user_invite") && tool.equals("user_edit"))
                && offered.containsKey(previous.tool())
                && !TurnIntent.separate(text)
                && !text.matches("(?s).*(编号|已保存|另一|列表|数据库|之前建|已建|第.{1,3}条).*")
                && (relation.equals("continue")
                        || text.matches("(?s).*(说错|改主意|填错|改一下|其他不变|草稿|其他内容).*"))) {
            args.keySet().removeIf(k -> !fields(previous.tool()).has(k));
            return merge(previous.tool(), args, data, text, previous);
        }
        if (same
                && tool.equals("customer_create")
                && !TurnIntent.separate(text)
                && text.matches("(?s).*(电话|手机号|地址|来源|介绍|分类|工程类|零售类).*")
                && !text.matches("(?s).*(另|再建|新建|再来|新来|新增|新客户).*")) {
            if (!text.matches(".*(?:名字|名称|改名).*")) args.remove("name");
            return merge(tool, args, data, text, previous);
        }
        if (same
                && tool.equals("customer_filter")
                && text.matches(".*(?:这里面|其中|换成|只看|不管|还是|改看|工程类的).*"))
            return merge(tool, args, data, text, previous);
        if (!same || !relation.equals("continue") || TurnIntent.separate(text))
            return new Choice(tool, args, null, null);
        return merge(tool, args, data, text, previous);
    }

    private Choice merge(
            String tool,
            Map<String, String> args,
            JsonNode data,
            String text,
            AiView.Draft previous) {
        var schema = fields(tool);
        var saved = new LinkedHashMap<>(previous.args());
        if (tool.equals("customer_filter")) {
            for (var k : List.of("owner", "category"))
                if (saved.containsKey("_" + k + "Label"))
                    saved.put(k, saved.get("_" + k + "Label"));
        }
        for (String k : data.path("clear").asString("").split("[,，、]")) {
            String key = k.strip();
            if (!schema.has(key)
                    || !Set.of(
                                    "completed",
                                    "member",
                                    "team",
                                    "owner",
                                    "category",
                                    "favorite",
                                    "keyword",
                                    "priority",
                                    "remark",
                                    "collaborator",
                                    "content",
                                    "assignee",
                                    "customer",
                                    "partners",
                                    "email",
                                    "feedback",
                                    "nextAction",
                                    "nextActionAt")
                            .contains(key)) continue;
            if (key.equals("category") && !text.matches(".*(?:分类|类别|类型|工程类|所有类|全部类).*")) continue;
            if (key.equals("owner") && !text.matches(".*(?:负责人|所有人|全部人|不限人|谁的|所有成员).*")) continue;
            if (!Set.of(
                                    "plan_list",
                                    "team_plans",
                                    "team_progress",
                                    "plan_assigned",
                                    "customer_filter",
                                    "customer_list",
                                    "user_list")
                            .contains(tool)
                    && !text.matches("(?s).*(清空|不看|不限|不用|不要|取消|去掉|移除|全部|所有|都看|不筛|不分|不管|留空|都要).*"))
                continue;
            saved.remove(key);
            args.remove(key);
            if (key.equals("member")) saved.remove("employee");
            if (key.equals("owner") || key.equals("category")) saved.remove(key + "Id");
        }
        // Internal state never becomes a model-controlled argument. Rehydrate only actual tool
        // fields.
        if (!DeskTools.supports(tool)
                || StaffCards.supports(tool)
                || Set.of("oa_leave", "oa_correction").contains(tool)
                || Set.of(
                                "team_plans",
                                "team_progress",
                                "plan_assigned",
                                "customer_filter",
                                "follow_due",
                                "work_summary",
                                "customer_transfer",
                                "follow_plan")
                        .contains(tool)) {
            saved.forEach(
                    (k, v) -> {
                        if (!schema.has(k) || k.equals("page") || k.equals("id")) return;
                        String next = args.get(k);
                        if (next == null
                                || next.contains("*")
                                || k.equals("phone") && !text.contains(next)) args.put(k, v);
                    });
        }
        return new Choice(
                tool,
                args,
                new AiView.Draft(
                        previous.tool(),
                        saved,
                        previous.version(),
                        previous.day(),
                        previous.selection()),
                null);
    }
}
