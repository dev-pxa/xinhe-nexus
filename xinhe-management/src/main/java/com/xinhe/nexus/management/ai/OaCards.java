package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class OaCards extends BatchCards {
    private final AttendanceService attendance;
    private final AttendanceLeaveService leave;
    private final OaReviews reviews;
    private final ApprovalCenterService approvals;
    static final List<Option> LEAVES =
            List.of(
                    opt("PERSONAL", "事假"),
                    opt("SICK", "病假"),
                    opt("COMPENSATORY", "调休假"),
                    opt("OTHER", "其他"));
    static final List<Option> PUNCHES = List.of(opt("IN", "上班"), opt("OUT", "下班"));
    private static final Map<String, String> ERRORS =
            Map.of(
                    "ABSENT",
                    "缺勤",
                    "MISSING_IN",
                    "上班缺卡",
                    "MISSING_OUT",
                    "下班缺卡",
                    "SINGLE",
                    "单次打卡",
                    "LATE",
                    "迟到",
                    "EARLY",
                    "早退",
                    "LATE_EARLY",
                    "迟到、早退");

    OaCards(
            ApprovalCenterService service,
            AttendanceService attendance,
            AttendanceLeaveService leave,
            Clock clock) {
        super(null, clock);
        this.approvals = service;
        this.attendance = attendance;
        this.leave = leave;
        reviews = new OaReviews(service, clock);
    }

    static boolean supports(String name) {
        return Set.of("oa_review", "oa_attendance", "oa_correction", "oa_leave").contains(name);
    }

    static String span(LocalDate from, LocalDate to) {
        if (from.equals(to)) return from.toString();
        return from
                + " 至 "
                + (from.getYear() == to.getYear() ? to.toString().substring(5) : to.toString());
    }

    static String actor(ManagementUser u) {
        return u.companyId() + "/" + u.id() + "/" + u.authVersion();
    }

    Reply open(ManagementUser u, String tool, Map<String, String> a) {
        a.remove("ccUserIds"); // Only accept recipients explicitly selected in the form.
        a.put("_actor", actor(u));
        return render(u, tool, a, "open", EMPTY);
    }

    private void guard(ManagementUser u, Draft d) {
        check(
                today().toString().equals(d.day()) && actor(u).equals(d.args().get("_actor")),
                "日期或身份已变化，请重新发起。");
    }

    Reply act(ManagementUser u, Draft d, String cmd, AiInputs.Forms forms) {
        guard(u, d);
        var a = new LinkedHashMap<>(d.args());
        if (cmd.startsWith("page:")) a.put("page", "" + index(cmd));
        return render(u, d.tool(), a, cmd, forms);
    }

    Reply follow(ManagementUser u, Draft d, String q) {
        if (!today().toString().equals(d.day())) return null;
        guard(u, d);
        if (d.tool().equals("oa_review")) return reviews.follow(u, d, q);
        if (d.tool().equals("oa_leave") && d.args().containsKey("fromDate")) {
            var type = Pattern.compile("^(事假|病假|调休假?)[，, ]*(?:就|只请|请)?(?:一|1)天[。！!]*$").matcher(q);
            if (type.matches()) {
                var next = new LinkedHashMap<>(d.args());
                next.put("leaveType", switch (type.group(1)) {
                    case "事假" -> "PERSONAL";
                    case "病假" -> "SICK";
                    default -> "COMPENSATORY";
                });
                next.put("toDate", next.get("fromDate"));
                return render(u,d.tool(),next,"open",EMPTY);
            }
        }
        if (q.length() > 500 || TurnIntent.compound(q)) return null;
        if (d.tool().equals("oa_attendance")) {
            if (q.matches(
                    "(?:那|再|看看|帮我查下|有|有没有|哪几天|都是|分别是|哪些天|几天|呢|了|啊|的|迟到|早退|缺卡|漏卡|缺勤|[？?，。 ])+")) {
                var a = new LinkedHashMap<>(d.args());
                a.remove("page");
                OaLanguage.normalize(d.tool(), q, a, d, today());
                return anomalies(u, a, "open");
            }
            if (q.matches("(?:那|就|麻烦|帮我|给我|请|这条|昨天的|昨天|下班|上班)*(?:补一下|补个卡|申请补卡|补卡|补打卡)[吧。！]*")) {
                if (!d.args().containsKey("fix:0")
                        || d.args().containsKey("fix:1")
                        || d.args().containsKey("page")) return Reply.say("请在考勤列表中选择需要补卡的日期。");
                return act(u, d, "fix:0", EMPTY);
            }
            var m = Pattern.compile(".*第([一二两三四五1-5])(?:条|个|天|项).*(?:补|处理).*").matcher(q);
            if (m.matches()) {
                var key = "fix:" + (Workflows.ordinal(m.group(1)) - 1);
                if (!d.args().containsKey(key)) return Reply.say("请在本页选择需要补卡的那天。");
                return act(u, d, key, EMPTY);
            }
        }
        if (d.tool().equals("oa_correction")
                && d.args().containsKey("punchAt")
                && !q.matches(".*(请假|审批|计划|改成|客户资料|[？?]|几点|[0-9一二三四五六七八九十]点).*")) {
            var reason = OaLanguage.reason(q, false);
            if (reason != null) {
                var a = new LinkedHashMap<>(d.args());
                a.put("reason", reason);
                return render(u, d.tool(), a, "open", EMPTY);
            }
        }
        if (d.tool().equals("oa_leave") && d.args().containsKey("fromDate")) {
            if(d.args().containsKey("leaveType") && d.args().containsKey("toDate") && !d.args().containsKey("reason")
                && !q.matches(".*(改|调整|不请|申请|换|取消|不办|查询|计划|看看|[？?]).*")){
                String reason=OaLanguage.reason(q,true);
                if(reason!=null && !reason.isBlank()){
                    var next=new LinkedHashMap<>(d.args());
                    next.put("reason",reason);
                    return render(u,d.tool(),next,"open",EMPTY);
                }
            }
            var duration =
                    Pattern.compile(
                                    "(?:[^，,。]{0,28}[，,]"
                                        + " *)?(?:那|就)?(?:改成|改为|缩短到|只请|改请)(?:请)?([一二两三四五六七八九十]|[1-9][0-9]?)天[吧了。！]*")
                            .matcher(q);
            if (duration.matches() && !q.matches(".*(假种|事假|病假|调休|开始日期|推迟|提前|改到|换到).*")) {
                var a = new LinkedHashMap<>(d.args());
                var days = Workflows.ordinal(duration.group(1));
                a.put("toDate", date(a.get("fromDate")).plusDays(days - 1).toString());
                return render(u, d.tool(), a, "open", EMPTY);
            }
        }
        if (d.tool().equals("oa_leave")
                && q.matches(
                        "^(?:算了[，,"
                            + " ]*)?(?:改成|改到|换成|换到)(明天|后天|今天|周[一二三四五六日])(?:[，,]原因还是刚才那个)?[吧。！]*$")) {
            var a = new LinkedHashMap<>(d.args());
            LocalDate date = WorkflowLanguage.day(q, today());
            if (date == null) return null;
            long days =
                    a.containsKey("fromDate") && a.containsKey("toDate")
                            ? java.time.temporal.ChronoUnit.DAYS.between(
                                    date(a.get("fromDate")), date(a.get("toDate")))
                            : 0;
            a.put("fromDate", date.toString());
            a.put("toDate", date.plusDays(days).toString());
            return render(u, d.tool(), a, "open", EMPTY);
        }
        return null;
    }

    private Reply render(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            String cmd,
            AiInputs.Forms forms) {
        if (tool.equals("oa_review")) return reviews.render(u, a, cmd, forms);
        if (tool.equals("oa_attendance")) return anomalies(u, a, cmd);
        boolean commit = cmd.equals("confirm");
        if (commit) check(truth(a, "ready"), "请先核对本次申请。");
        else a.remove("ready");
        if (cmd.equals("settings")) {
            a.remove("ccUserIds");
            a.putAll(forms.form("settings"));
        }
        boolean isLeave = tool.equals("oa_leave");
        var options = isLeave ? LEAVES : PUNCHES;
        String kind = isLeave ? "leaveType" : "punchType";
        if (options.stream().noneMatch(o -> o.value().equals(a.get(kind)))) a.remove(kind);
        var fields = new ArrayList<Field>();
        fields.add(Field.select(kind, isLeave ? "假种" : "打卡类型", options, "rows"));
        if (isLeave) {
            fields.add(Field.input("fromDate", "开始日期", "date"));
            fields.add(Field.input("toDate", "结束日期", "date"));
        } else fields.add(Field.input("punchAt", "补卡时间", "datetime"));
        fields.add(Field.input("reason", "申请原因", "textarea"));
        fields.add(new Field("ccUserIds","抄送人（选填）","text",false,List.of(),"",false));
        if (cmd.equals("editCopies") || fields.stream().anyMatch(f -> f.required() && a.getOrDefault(f.key(), "").isBlank())) {
            check(!commit, "申请信息不完整，请重新核对。");
            return editForm(u, tool, a, fields, null);
        }
        var c =
                new Cards(
                        (commit ? "" : "核对") + (isLeave ? "请假申请" : "补卡申请"),
                        Icon.approval,
                        u.name());
        var facts = new ArrayList<Map<String, Object>>();
        String selection = a.getOrDefault("ccUserIds", "");
        check(selection.isEmpty() || selection.matches("[0-9]{1,18}(,[0-9]{1,18})*"), "请重新选择抄送人。");
        var copies = selection.isEmpty() ? List.<Long>of() :
                Arrays.stream(selection.split(",")).map(Long::valueOf).distinct().toList();
        if (!copies.isEmpty()) facts.add(fact("抄送人",String.join("、",approvals.validateCopies(u,copies))));
        String reason = a.get("reason").strip();
        check(reason.length() <= 1000, "申请原因请控制在 1000 字以内。");
        if (isLeave) {
            var start = date(a.get("fromDate"));
            var end = date(a.get("toDate"));
            check(!end.isBefore(start), "结束日期不能早于开始日期。");
            var preview = leave.preview(u, start, end);
            var days =
                    preview.days().stream()
                            .filter(AttendanceLeaveService.Day::workday)
                            .map(AttendanceLeaveService.Day::date)
                            .toList();
            if (days.isEmpty()) return Reply.say("所选日期没有应出勤日，未提交请假申请。");
            if (!preview.conflictDates().isEmpty())
                return editForm(
                        u,
                        tool,
                        a,
                        fields,
                        "以下日期已有待审或已通过的请假申请，未重复提交。"
                                + String.join(
                                        "、",
                                        preview.conflictDates().stream()
                                                .map(Object::toString)
                                                .toList()));
            var route =
                    java.util.stream.Stream.of(preview.managerName(), preview.finalReviewerName())
                            .filter(name -> name != null && !"未配置".equals(name))
                            .filter(s -> !s.isBlank())
                            .collect(Collectors.joining(" → "));
            check(!route.isBlank(), "没有找到审批人。");
            var snapshot = days.toString() + route;
            if (commit) check(snapshot.equals(a.get("_preview")), "工作日或审批人已变化，请重新核对。");
            a.put("_preview", snapshot);
            facts.add(fact("假种", label(LEAVES, a.get(kind))));
            facts.add(fact("请假日期", span(start, end)));
            facts.add(fact("应出勤日", days.size() + " 天"));
            facts.add(fact("审批人", route));
            if (commit)
                leave.create(
                        u, new AttendanceLeaveService.Input(a.get(kind), start, end, reason, copies), null);
        } else {
            var at = time(a.get("punchAt"));
            check(!at.isAfter(LocalDateTime.now(clock)), "补卡时间不能晚于当前时间。");
            check(
                    !a.containsKey("_date") || at.toLocalDate().toString().equals(a.get("_date")),
                    "请核对缺卡日期。");
            facts.add(fact("打卡类型", label(PUNCHES, a.get(kind))));
            facts.add(fact("补卡时间", at.toString().replace('T', ' ')));
            if (commit)
                attendance.createCorrection(
                        u,
                        new AttendanceService.CorrectionInput(
                                at.toString(), a.get(kind), null, null, null, null, null, reason, copies));
        }
        facts.add(fact("申请原因", reason));
        c.facts(facts);
        if (commit) return c.receipt((isLeave ? "请假" : "补卡") + "申请已提交，等待审批");
        a.put("ready", "true");
        c.buttons(c.next("confirm", "确认提交"), c.change("editCopies", "修改抄送人"), c.change("cancel", "取消"));
        return c.build(draft(tool, a));
    }

    private Reply editForm(
            ManagementUser u,
            String tool,
            Map<String, String> a,
            List<Field> fields,
            String warning) {
        boolean isLeave = tool.equals("oa_leave");
        a.remove("ready");
        a.remove("_preview");
        var c = new Cards(isLeave ? "请假申请" : "补卡申请", Icon.clock, u.name());
        if (warning != null) c.notice(warning);
        else if (isLeave) c.info("按整日申请，休息日不计入假期。如需附件，请到请假页面提交。", Icon.schedule);
        else if (a.containsKey("_date"))
            c.info(
                    "考勤日期 "
                            + a.get("_date")
                            + "，"
                            + a.getOrDefault("_label", "考勤异常")
                            + "。如确有漏打，请填写实际打卡时间。",
                    Icon.clock);
        Map<String, String> values = new LinkedHashMap<>();
        for (var f : fields) if (a.containsKey(f.key())) values.put(f.key(), a.get(f.key()));
        c.form("settings", fields, values);
        c.step("settings", "settings");
        return c.build(draft(tool, a));
    }

    private static String anomaly(Map<String, Object> r) {
        String status = str(r, "status"), result = ERRORS.getOrDefault(status, "");
        if (status.startsWith("MISSING_") || status.startsWith("WAITING_")) {
            if (yes(r.get("late"))) result += "、迟到";
            if (yes(r.get("early"))) result += "、早退";
        }
        return result.replaceFirst("^、", "");
    }

    private Reply anomalies(ManagementUser u, Map<String, String> a, String cmd) {
        var from = date(a.getOrDefault("fromDate", today().withDayOfMonth(1).toString()));
        var to = date(a.getOrDefault("toDate", today().toString()));
        a.put("fromDate", from.toString());
        a.put("toDate", to.toString());
        check(!to.isBefore(from), "请核对考勤日期范围。");
        String filter = a.getOrDefault("anomaly", "");
        var rows =
                attendance.listMine(u, from, to).stream()
                        .filter(
                                r -> {
                                    String label = anomaly(r);
                                    return switch (filter) {
                                        case "late" -> label.contains("迟到");
                                        case "early" -> label.contains("早退");
                                        case "absent" -> label.contains("缺勤");
                                        case "missing" -> label.matches(".*(缺卡|缺勤|单次打卡).*");
                                        default -> !label.isBlank();
                                    };
                                })
                        .toList();
        if (cmd.startsWith("fix:")) {
            var ref = a.get(cmd);
            var row =
                    rows.stream()
                            .filter(r -> (str(r, "punchDate") + "/" + str(r, "status")).equals(ref))
                            .findFirst();
            if (row.isEmpty()) return Reply.say("考勤结果已经变化，请重新查询。");
            var next = new LinkedHashMap<String, String>();
            next.put("_date", str(row.get(), "punchDate"));
            next.put("_label", anomaly(row.get()));
            switch (str(row.get(), "status")) {
                case "MISSING_IN" -> next.put("punchType", "IN");
                case "MISSING_OUT" -> next.put("punchType", "OUT");
            }
            return open(u, "oa_correction", next);
        }
        var c = new Cards("我的考勤异常", Icon.clock, rows.size() + " 天");
        c.info(span(from, to) + "，仅统计已有考勤汇总。", Icon.schedule);
        var items = new ArrayList<Item>();
        a.keySet().removeIf(k -> k.startsWith("fix:"));
        for (var row : slice(a, rows, 5)) {
            String day = str(row, "punchDate"), key = "fix:" + items.size();
            a.put(key, day + "/" + str(row, "status"));
            items.add(
                    new Item(day, anomaly(row), c.command(key, "申请补卡", "secondary", null, false)));
        }
        c.list(items, "list", "该时间段的考勤汇总中没有匹配的异常。");
        pages(c, a, rows.size(), 5);
        return c.build(draft("oa_attendance", a));
    }
}
