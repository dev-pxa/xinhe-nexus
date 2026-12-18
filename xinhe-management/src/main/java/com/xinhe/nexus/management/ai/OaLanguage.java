package com.xinhe.nexus.management.ai;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

final class OaLanguage {
    private OaLanguage() {}

    static String unsupported(String q) {
        if (q.matches(
                "(?s).*(加班申请|(?:申请|提交|申报|提个|报个|帮我报).{0,10}加班|加班.{0,18}(提一下|提个|提单|申请|报一下|报个|审批)|报加班).*"))
            return "暂不支持加班申请，未提交任何申请。";
        if (q.matches("(?s).*(代替|代|帮|替|给)(?!我|忙|本人|自己)[一-龥a-zA-Z]{2,6}(?:申请请假|申请补卡|请一天假|请事假|请病假).*")
                && !q.matches(".*(同意|审批|审核|驳回|批准).*")) return "只能为当前登录员工申请请假或补卡，请由本人发起。";
        if (q.matches("(?s).*(审批|审核|都通过|都批|全批|驳回|批了|都同意).*")
                && q.matches("(?s).*(全部|批量|全都|都通过|都同意|全批|都批|都驳回).*")
                && !q.matches(".*(看看|查|列出).*")) return "审批需要逐单查看和确认，请先打开一条待审批申请。";
        if (q.matches("(?s).*(请假|请.{0,12}假|事假|病假|调休).*")
                && q.matches(".*(半天|半日|小时|上午请|下午请).*")
                && !q.matches(".*(审批|审核|驳回).*")) return "目前只支持整日请假，不能按半天或小时提交。";
        return null;
    }

    private static final Pattern OWNER =
            Pattern.compile(
                    "^(?:请|先|帮我|麻烦|让我|我想|我来|我要|我(?=看|查)|看看|看下|看一下|查查|查一下|查看|查询|把|待我审批的|等我审批的){0,6}([一-龥]{2,4}?)(?:(?:的|那个|那张|那条|那份|是不是又?|又)(?:申请)?|(?=请假的那个|请假的那条))(?:请假|补卡|补打卡|报销|病假|事假|资料变更)");

    private static String owner(String q) {
        var m = OWNER.matcher(q);
        if (!m.find()
                || m.group(1)
                        .matches(
                                ".*(我|自己|本人|上个月|这个月|明日|今日|今天|昨天|明天|前天|最近|本周|这周|上周|忘|下班|上班|帮忙|需要|有没有|看看|查看|申请|审批|他|她|我的).*"))
            return null;
        return m.group(1);
    }

    static boolean batchReview(String q) {
        return q.matches(".*(?:申请|单子|待批|审批|报销|补卡|请假).*(?:都|批量|全部|全给我|一起).*(?:通过|同意|批准|批了|驳回).*");
    }

    static String route(String q) {
        if (batchReview(q)) return "oa_review";
        if (!q.matches(".*(计划|跟进|撤销|撤回|进度).*")
                && (owner(q) != null
                        || q.matches(
                                ".*(退回|批了|通过|同意|驳回|审核|审批).*(请假|补卡|报销|资料).*|.*(请假|补卡|报销|资料).*(同意|退回|通过|驳回|审核|审批).*|.*(没批的|待批的|单子.*没处理|交了个申请.*没看到).*")))
            return "oa_review";
        if (q.contains("全勤")) return "oa_attendance";
        if (q.matches(".*(?:早上|上午|上班|下班).*忘.*打卡了[。！!]*$") && !q.matches(".*(?:是不是|有没有|查询|看看).*"))
            return "oa_correction";
        if (q.matches(
                        "(?s).*(审批|审核|待我批|要我批|我来批|等我批|等着我批|我批的|驳回|批准|同意.*(假|报销|补卡)|通过.*(假|报销|补卡)|批一下|帮我批|批了).*")
                && !q.matches(".*(我的.*进度|审批人是谁|帮我建.*计划).*")) return "oa_review";
        if (q.matches(".*(?:忘|漏|没).*打(?:上班|下班)?卡.*(?:补到|补一下|补个|补打|补卡|申请补).*"))
            return "oa_correction";
        if (q.matches("(?s).*(考勤|迟到|早退|缺勤|缺卡|漏卡|没打卡|(?:忘|漏|没).*打(?:上班|下班)?卡).*")
                && !q.matches(".*(补一下|补个|补打|补卡|申请补).*")) return "oa_attendance";
        if (q.matches("(?s).*(补卡|补打卡|补个卡|补一下.*卡|忘.*打卡.*补|漏.*卡.*补).*")) return "oa_correction";
        if (q.matches("(?s).*(请假|请.{0,10}(事假|病假|假)|申请调休).*")
                && !q.matches(".*(撤销|撤回|销假|进度|记录|查一下|查询|帮我建.*计划).*")) return "oa_leave";
        return null;
    }

    static void normalize(
            String tool, String q, Map<String, String> a, AiView.Draft prior, LocalDate today) {
        if (tool.equals("oa_review")) {
            a.put("reviewRequest", q);
            if (batchReview(q)) {
                a.remove("applicant");
                a.remove("application");
            }
            String applicant = owner(q);
            if (applicant != null) a.put("applicant", applicant);
            else if (a.containsKey("applicant")
                    && (!q.contains(a.get("applicant"))
                            || a.get("applicant").matches("我|本人|自己|有人|谁|大家|第一.*")))
                a.remove("applicant");
            var alias = Pattern.compile("(?:^|看看|查看|帮我看一下)([小老][一-龥])(?:昨天|今天|说|提交|交了)").matcher(q);
            if (alias.find()) a.put("applicant", alias.group(1));
            if (q.contains("请假") || q.contains("病假") || q.contains("事假"))
                a.put("application", "LEAVE");
            else if (q.contains("补卡") || q.contains("补打卡")) a.put("application", "CORRECTION");
            else if (q.matches(".*(资料变更|个人资料|改了资料).*")) a.put("application", "PROFILE");
            else if (q.contains("报销")) a.put("application", "EXPENSE");
            else if (prior == null) a.remove("application");
            return;
        }
        if (tool.equals("oa_attendance")) {
            if (q.contains("上个月") || q.contains("上月")) {
                a.put("fromDate", today.minusMonths(1).withDayOfMonth(1).toString());
                a.put("toDate", today.withDayOfMonth(1).minusDays(1).toString());
            } else if (q.matches(".*(这月|这个月|本月|这周|本周).*")) {
                a.put(
                        "fromDate",
                        (q.contains("周") ? today.with(DayOfWeek.MONDAY) : today.withDayOfMonth(1))
                                .toString());
                a.put("toDate", today.toString());
            } else if (q.contains("前天") || q.contains("昨天")) {
                String date = today.minusDays(q.contains("前天") ? 2 : 1).toString();
                a.put("fromDate", date);
                a.put("toDate", date);
            } else if (prior != null
                    && prior.tool().equals(tool)
                    && !q.matches(".*(月|周|天|日|号|星期|[0-9]).*")) {
                for (String key : List.of("fromDate", "toDate"))
                    if (prior.args().containsKey(key)) a.put(key, prior.args().get(key));
            }
            if (q.contains("缺勤")) a.put("anomaly", "absent");
            else if (q.matches(".*(缺卡|漏卡|没打卡|漏打|忘.*打.*卡).*")) a.put("anomaly", "missing");
            else if (q.contains("迟到") && !q.contains("早退")) a.put("anomaly", "late");
            else if (q.contains("早退") && !q.contains("迟到")) a.put("anomaly", "early");
            return;
        }
        if (a.containsKey("reason") && !q.contains(a.get("reason"))) {
            if (prior != null && prior.tool().equals(tool) && prior.args().containsKey("reason"))
                a.put("reason", prior.args().get("reason"));
            else a.remove("reason");
        }
        String literal = reason(q, tool.equals("oa_leave"));
        if (literal != null) a.put("reason", literal);
        else if (prior != null
                && prior.tool().equals(tool)
                && prior.args().containsKey("reason")
                && !q.matches(".*(原因|事由|理由|因为).*")) a.put("reason", prior.args().get("reason"));
        else if (a.getOrDefault("reason", "").matches("病假|事假|其他|调休|请假|补卡|忘了")) a.remove("reason");
        if (tool.equals("oa_leave")) {
            // Do not invent dates for an undated request such as “我想请一天假”.
            if (prior == null
                    && !q.matches("(?s).*(今天|昨天|后天|明天|明早|明日|今日|星期|礼拜|周|[0-9]+[月号日/-]).*")) {
                a.remove("fromDate");
                a.remove("toDate");
            }

            if ((prior == null || !prior.args().containsKey("leaveType"))
                    && !q.matches(".*(病假|事假|调休|其他假).*")) a.remove("leaveType");
            if (q.contains("病假")) a.put("leaveType", "SICK");
            if (q.contains("事假")) a.put("leaveType", "PERSONAL");
            if (q.contains("调休")) a.put("leaveType", "COMPENSATORY");
            if (a.containsKey("fromDate") && q.matches(".*(一天|1天|一整天).*"))
                a.put("toDate", a.get("fromDate"));
        }
        if (tool.equals("oa_correction")) {
            if (prior != null
                    && prior.tool().equals(tool)
                    && prior.args().containsKey("punchType")
                    && !q.matches(".*(上下班|上班|下班|签到|签退).*"))
                a.put("punchType", prior.args().get("punchType"));
            if (q.contains("下班")) a.put("punchType", "OUT");
            else if (q.contains("上班")) a.put("punchType", "IN");
            if (prior == null && !q.matches(".*(?:[一二三四五六七八九十两0-9][点时]|[0-9][:：][0-9]).*"))
                a.remove("punchAt");
            if (prior == null && !q.matches(".*(上班|下班|签到|签退|早上|上午).*")) a.remove("punchType");
            if (!q.contains("下班") && q.matches(".*(早上|上午).*")) a.put("punchType", "IN");
            if (prior != null
                    && prior.tool().equals(tool)
                    && prior.args().containsKey("punchAt")
                    && !q.matches(".*([点时]|[:：][0-9]|昨天|前天|星期|周[一二三四五六日]).*"))
                a.put("punchAt", prior.args().get("punchAt"));
        }
    }

    // Only copy verbatim reasons. A date, type or time on its own is not a justification.
    static String reason(String text, boolean leave) {
        var explicit = Pattern.compile("(?:原因|事由|理由)(?:改成|写成|填写|写|是|为)?[：: ]*(.+)").matcher(text);
        if (explicit.find()) return explicit.group(1).strip();
        for (String clause : text.split("[，,。！!；;]")) {
            if (clause.matches(".*(确认提交|怎么补|咋补|查一下|改成请|改到|改成后天).*")) continue;
            String part =
                    clause.replaceFirst(
                                    "^(?:今天|昨天|前天|明天|后天|上周[一二三四五六日]|下周[一二三四五六日](?:到周[一二三四五六日])?|我要|我|想|得|因为|早上|上午)+",
                                    "")
                            .replaceFirst("(?:帮我|麻烦|请[一两二三1-3]天|要请假|补个|帮忙).*", "")
                            .strip();
            if (leave && part.matches(".*(家里.*事|有点事|陪诊|医院|复查|体检|看病|办事|办点事|休息一天|身体不舒服|发烧|搬家).*"))
                return part;
            if (!leave
                    && part.matches(".*(忘.*打.*卡|没打.*卡|漏打.*卡|开会|见客户|拜访客户|外出|出差|设备故障|打卡失败).*")
                    && !part.contains("是不是")) return part;
        }
        return null;
    }
}
