package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ApprovalCenterService;
import com.xinhe.nexus.management.service.ApprovalCenterService.*;

import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

final class OaReviews extends BatchCards {
    private static final String TOOL = "oa_review";
    private static final Map<Kind, String> TYPES =
            Map.of(
                    Kind.LEAVE,
                    "请假申请",
                    Kind.CORRECTION,
                    "补卡申请",
                    Kind.PROFILE,
                    "资料变更",
                    Kind.EXPENSE,
                    "费用报销");
    private static final Map<String, String> NODES =
            Map.of(
                    "PENDING_MANAGER",
                    "首轮审批",
                    "PENDING_FINAL",
                    "终审",
                    "SINGLE_ADMIN",
                    "管理员审批",
                    "PENDING",
                    "待审批",
                    "REVIEWING",
                    "复审");
    private static final List<Option> RESULTS = List.of(opt("yes", "同意"), opt("no", "驳回"));
    private final ApprovalCenterService service;

    OaReviews(ApprovalCenterService service, Clock clock) {
        super(null, clock);
        this.service = service;
    }

    // A decision can only prefill a single authorized record. Only the explicit
    // confirm action below can write, after reloading its node and version.
    private static final Pattern INDEX = Pattern.compile("第([一二两三四五1-5])(?:条|个|份|张|笔)");
    private static final Pattern DECISION =
            Pattern.compile(
                    "^(?:(?:好的?|行|可以|没问题|这条|这份|这个|我|给[他她]|帮我)[，,"
                            + " ]*)*(同意|通过|批准|批了|驳回|退回去?|不同意)(?:了|吧)?(?:[，,。：:！! ]+(.*))?$");
    private static final Pattern SWITCH =
            Pattern.compile("(?:看看|看下|看一下|换成|换到|查一下)([一-龥a-zA-Z]{2,12})的[吧。？?]*$");

    private static String reason(String text) {
        return text.strip().replaceFirst("^(?:备注|意见|原因|理由)(?:写|一下|是|为)?[：: ]*", "");
    }

    Reply follow(ManagementUser u, Draft d, String text) {
        if (text.length() > 500 || TurnIntent.compound(text)) return null;
        var a = new LinkedHashMap<>(d.args());
        String q = text.strip();
        var change = SWITCH.matcher(q);
        if (change.find() && !change.group(1).matches(".*(审批|审核|请假|补卡|报销|申请|自己|我的).*")) {
            var next = new LinkedHashMap<String, String>();
            next.put("applicant", change.group(1));
            next.put("_actor", a.get("_actor"));
            return list(u, next);
        }
        var m = INDEX.matcher(q);
        if (m.find()
                && q.matches(
                        "(?:那|先|帮我|我想|就|请|再|打开|看看|看下|看一下|处理)*第[一二两三四五1-5](?:条|个|份|张|笔)(?:的|申请|详情|呢|改了哪些东西|改了什么|都改了什么|吧|[。！？?!])*")) {
            String key = "inspect:" + (Workflows.ordinal(m.group(1)) - 1);
            if (!a.containsKey(key)) return Reply.say("这一页没有这条申请，请重新选择。");
            return render(u, a, key, EMPTY);
        }
        if (q.matches("(?:他|她|这条|这个|这张|那条).*(?:哪天|几号|什么时间|几点|改了什么|改了哪些).*")) return selected(u, a);
        for (int i = 0; i < 5; i++) {
            String name = a.get("name:" + i);
            if (name != null
                    && q.startsWith(name)
                    && q.substring(name.length())
                            .matches("(?:那个|那条|那份|的|我|想|先|看一下|看看|看下|打开|详情|吧|[。！？?!])+")) {
                if (a.entrySet().stream()
                                        .filter(
                                                x ->
                                                        x.getKey().startsWith("name:")
                                                                && name.equals(x.getValue()))
                                        .count()
                                == 1
                        && !a.containsKey("_more")) return render(u, a, "inspect:" + i, EMPTY);
                var filters = new LinkedHashMap<String, String>();
                filters.put("_actor", a.get("_actor"));
                filters.put("applicant", name);
                if (a.containsKey("application")) filters.put("application", a.get("application"));
                return list(u, filters);
            }
        }
        var decision =
                DECISION.matcher(
                        q.replaceFirst("^这张补卡(?=驳回|退回)", "这条")
                                .replaceFirst("^(?:这人|他|她)[^，,]{0,32}[，,] *(?=给[他她]退回)", ""));
        if (decision.matches() && !q.matches(".*(先别|不要|别给|不用|不想|不退|换成|另外|[?？]).*")) {
            String op = decision.group(1);
            return decide(
                    u,
                    a,
                    op.matches("驳回|退回去?|不同意") ? "no" : "yes",
                    reason(Objects.toString(decision.group(2), ""))
                            .replaceFirst("^让[他她](?=把|补|写|核|重)", "请"));
        }
        if ("no".equals(a.get("decision"))
                && !a.containsKey("ready")
                && q.matches("(?:原因|理由|因为|意见|他填|她填|时间|资料|金额|票据|信息|申请|请重新|让[他她]).*")
                && !q.matches(".*(查询|看看|审批|同意|通过|取消|[?？]).*")) return decide(u, a, "no", reason(q));
        return null;
    }

    private Reply selected(ManagementUser u, Map<String, String> a) {
        if (!a.containsKey("_target")) {
            if (!a.containsKey("inspect:0") || a.containsKey("inspect:1") || a.containsKey("_more"))
                return list(u, a);
            a.put("_target", a.get("inspect:0"));
        }
        return render(u, a, "review", EMPTY);
    }

    private Reply decide(ManagementUser u, Map<String, String> a, String decision, String opinion) {
        if (!a.containsKey("_target") && (a.containsKey("inspect:1") || a.containsKey("_more")))
            return list(u, a);
        a.put("decision", decision);
        a.put("opinion", opinion);
        return selected(u, a);
    }

    private static String stamp(Map<String, Object> row) {
        return str(row, "type") + ":" + key(row) + ":" + str(row, "node");
    }

    private static String human(Object x) {
        return Objects.toString(x, "未填写")
                .replaceFirst("(?<=\\d)T(?=\\d)", " ")
                .replaceFirst("(:\\d{2}):\\d{2}(?:\\.\\d+)?$", "$1");
    }

    @SuppressWarnings("unchecked")
    private Reply list(ManagementUser u, Map<String, String> a) {
        String filter = a.get("application");
        String request = a.remove("reviewRequest");
        if (request != null
                && request.matches(
                        ".*(?:我自己|我本人|我提交|我发起|我申请)的?(?:那张|那个|那份|那条)?(?:请假|补卡|资料|报销|申请).*(?:批|同意|通过|审批).*"))
            return Reply.say("不能审批本人提交的申请，请等待指定审批人处理。");
        var kind =
                TYPES.keySet().stream()
                        .filter(k -> k.name().equals(filter) || TYPES.get(k).equals(filter))
                        .findFirst()
                        .orElse(null);
        if (filter != null && kind == null) return Reply.say("支持查询请假、补卡、资料变更和费用报销的待审批申请。");
        var result = service.myOaTasks(u, kind, a.get("applicant"), page(a) + 1, 5);
        int total = ((Number) result.get("total")).intValue();
        var c = new Cards("待我审批", Icon.approval, total + " 条");
        boolean batch = request != null && OaLanguage.batchReview(request);
        if (batch) c.info("审批需要逐单查看和确认，请先选择一条申请。", Icon.approval);
        var items = new ArrayList<Item>();
        a.keySet()
                .removeIf(
                        k ->
                                k.startsWith("inspect:")
                                        || k.startsWith("name:")
                                        || k.equals("_more"));
        if (total > 5) a.put("_more", "true");
        if (total > 1 && a.containsKey("applicant")) c.info("找到多条申请，请按部门和日期选择具体单据。", Icon.approval);
        if (total == 0 && a.containsKey("applicant"))
            c.info("请核对申请人全名，或确认该申请是否由你审批。", Icon.approval);
        for (var row : (List<Map<String, Object>>) result.get("items")) {
            var type = Kind.valueOf(str(row, "type"));
            check(
                    TYPES.containsKey(type)
                            && mine(u, row.get("accountId"))
                            && u.companyId().equals(ref(row, "companyId")),
                    "审批范围已变化，请刷新。");
            var action = "inspect:" + items.size();
            a.put(action, stamp(row));
            a.put("name:" + items.size(), str(row, "applicantName"));
            String dept = str(row, "applicantDept"), date = str(row, "eventDate");
            String label =
                    String.join(
                            " · ",
                            java.util.stream.Stream.of(
                                            dept,
                                            date.isBlank()
                                                    ? ""
                                                    : (type == Kind.LEAVE ? "请假 " : "补卡 ") + date,
                                            str(row, "documentNo").isBlank()
                                                    ? "提交 " + human(row.get("submittedAt"))
                                                    : str(row, "documentNo"))
                                    .filter(x -> !x.isBlank())
                                    .toList());
            items.add(
                    new Item(
                            str(row, "applicantName") + " · " + TYPES.get(type),
                            label,
                            c.command(action, "查看详情", "secondary", null, false)));
        }
        if (!batch
                && request != null
                && total == 1
                && items.size() == 1
                && request.contains(a.get("name:0"))
                && a.get("name:0").equals(a.get("applicant"))) {
            if (request.matches(".*(驳回|退回去?|不同意)[吧了。！]*$")
                    && !request.matches(".*(不退|不驳|别|不要|不用).*")) return decide(u, a, "no", "");
            if (request.matches(".*(?:我同意了|给[她他]批了|我批准了)[吧。！]*$")
                    && !request.matches(".*(不同意|不要|不用|别).*")) return decide(u, a, "yes", "");
            if (request.matches(".*(看看|看下|看一下|拿出来|打开|详情|是不是|哪天|有没有).*")) return selected(u, a);
        }
        c.list(items, "list", "当前没有符合条件的待审批申请。");
        pages(c, a, total, 5);
        return c.build(items.isEmpty() ? null : draft(TOOL, a));
    }

    @SuppressWarnings("unchecked")
    Reply render(ManagementUser u, Map<String, String> a, String cmd, AiInputs.Forms forms) {
        boolean commit = cmd.equals("confirm");
        if (commit) check(truth(a, "ready") && a.containsKey("_target"), "请先核对审批结果。");
        else a.remove("ready");
        if (cmd.startsWith("inspect:")) {
            check(a.containsKey(cmd), "该申请不在当前页。");
            a.put("_target", a.get(cmd));
            a.remove("decision");
            a.remove("_version");
            a.remove("opinion");
        }
        if (cmd.equals("back")) {
            a.remove("_target");
            a.remove("opinion");
            a.remove("decision");
            a.remove("_version");
        }
        if (!a.containsKey("_target")) return list(u, a);
        var parts = a.get("_target").split(":");
        Kind kind = Kind.valueOf(parts[0]);
        long id = Long.parseLong(parts[1]);
        check(TYPES.containsKey(kind), "该业务暂不支持在此审批。");
        var doc = service.detail(u, u.companyId(), u.id(), kind, id);
        var task = (Map<String, Object>) doc.get("task");
        var data = (Map<String, Object>) doc.get("data");
        check(
                stamp(task).equals(a.get("_target"))
                        && u.companyId().equals(ref(task, "companyId")),
                "审批节点已变化，请刷新。");
        Integer version = kind == Kind.EXPENSE ? version(data) : null;
        if (version != null) {
            var old = a.putIfAbsent("_version", version.toString());
            check(old == null || old.equals(version.toString()), "报销单已变化，请重新查看。");
        }
        if (cmd.equals("review") && forms.data().containsKey("review")) {
            a.remove("opinion");
            a.putAll(forms.form("review"));
        }
        String decision = a.getOrDefault("decision", "");
        boolean approve = decision.equals("yes");
        String opinion = a.getOrDefault("opinion", "").strip();
        check(opinion.length() <= 500, "审批意见请控制在 500 字以内。");
        boolean ready = approve || decision.equals("no") && !opinion.isEmpty();
        String action = approve ? "同意" : "驳回";
        String applicant = str(task, "applicantName"), title = TYPES.get(kind);
        if (commit) {
            check(ready, "请填写审批意见。");
            service.decide(
                    u,
                    u.companyId(),
                    u.id(),
                    kind,
                    id,
                    new Decision(approve, opinion, version, parts[2]));
            var receipt = new Cards(title, Icon.approval, applicant);
            receipt.facts(
                    List.of(
                            fact("本次决定", action),
                            fact("审批意见", opinion.isEmpty() ? "未填写" : opinion)));
            return receipt.receipt("当前审批环节已处理");
        }
        var c =
                new Cards(
                        ready ? "核对审批决定" : title,
                        Icon.approval,
                        NODES.getOrDefault(parts[2], "待审批"));
        var facts = new ArrayList<Map<String, Object>>();
        facts.add(fact("申请人", applicant));
        if (!str(task, "applicantDept").isBlank() && kind != Kind.EXPENSE)
            facts.add(fact("申请部门", task.get("applicantDept")));
        if (ready) facts.add(fact("申请类型", title));
        facts.add(fact("提交时间", human(task.get("submittedAt"))));
        switch (kind) {
            case LEAVE -> {
                facts.add(fact("假种", label(OaCards.LEAVES, str(data, "leaveType"))));
                facts.add(
                        fact(
                                "请假日期",
                                OaCards.span(
                                        date(str(data, "startDate")), date(str(data, "endDate")))));
                facts.add(fact("工作日", str(data, "leaveDays") + " 天"));
                facts.add(fact("请假原因", data.get("reason")));
                if (data.get("attachmentName") != null)
                    facts.add(fact("附件", data.get("attachmentName")));
            }
            case CORRECTION -> {
                facts.add(fact("补卡时间", human(data.get("requestedPunchTime"))));
                facts.add(
                        fact(
                                "打卡类型",
                                switch (str(data, "punchType")) {
                                    case "IN" -> "上班";
                                    case "OUT" -> "下班";
                                    default -> "普通打卡";
                                }));
                facts.add(fact("申请原因", data.get("reason")));
            }
            case EXPENSE -> {
                facts.add(fact("报销单号", task.get("documentNo")));
                facts.add(fact("报销总额", "¥" + str(data, "totalAmount")));
                facts.add(fact("申请部门", data.get("applicantOrgName")));
            }
            case PROFILE -> facts.add(fact("变更项目", changes(data)));
            default -> throw new IllegalArgumentException("仅支持 OA 审批");
        }
        if (ready) {
            facts.add(fact("审批决定", action));
            facts.add(fact("审批意见", opinion.isEmpty() ? "未填写" : opinion));
            c.facts(facts);
            a.put("ready", "true");
            c.review(
                    "确认" + action + applicant + "的" + title + "？",
                    "将以" + u.companyName() + " · " + u.name() + "的身份提交当前审批决定。",
                    "确认" + action);
        } else {
            c.facts(facts);
            c.buttons(
                    c.route(
                            "approval.detail",
                            Map.of(
                                    "company",
                                    u.companyId().toString(),
                                    "account",
                                    "" + u.id(),
                                    "type",
                                    kind.name(),
                                    "id",
                                    "" + id),
                            "查看原单"),
                    c.change("back", "返回列表"));
            if (decision.equals("no")) c.notice("驳回时请填写原因。");
            c.form(
                    "review",
                    List.of(
                            Field.select("decision", "审批决定", RESULTS, "rows"),
                            new Field(
                                    "opinion",
                                    "审批意见（驳回必填）",
                                    "textarea",
                                    false,
                                    List.of(),
                                    "",
                                    false)),
                    Map.of("decision", decision, "opinion", opinion));
            c.buttons(c.next("review", "核对决定", "review"), c.change("cancel", "取消"));
        }
        return c.build(draft(TOOL, a));
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String changes(Map<String, Object> data) {
        var labels =
                Map.of(
                        "gender",
                        "性别",
                        "birthDate",
                        "出生日期",
                        "idType",
                        "证件类型",
                        "idNumber",
                        "证件号码",
                        "address",
                        "居住地址",
                        "emergencyContactName",
                        "紧急联系人",
                        "emergencyContactRelation",
                        "联系人关系",
                        "emergencyContactPhone",
                        "联系人电话",
                        "educations",
                        "教育经历");
        try {
            var before = JSON.readTree(str(data, "beforeData"));
            var after = JSON.readTree(str(data, "afterData"));
            var fields =
                    labels.keySet().stream()
                            .filter(k -> !Objects.equals(before.get(k), after.get(k)))
                            .map(labels::get)
                            .sorted()
                            .toList();
            if (!fields.isEmpty()) return String.join("、", fields);
        } catch (tools.jackson.core.JacksonException ignored) {
        }
        return "请查看原单核对";
    }
}
