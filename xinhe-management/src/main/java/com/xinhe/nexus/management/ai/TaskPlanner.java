package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.TaskFlow.Step;

import com.xinhe.nexus.management.auth.ManagementUser;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Only assemble write previews from explicit clauses. A model cannot supply a record identifier.
 */
final class TaskPlanner {
    private static final Pattern CUSTOMER =
            Pattern.compile(
                    "(?:新?客户(?:名字|名称|名)?(?:叫|是|为|叫做|[：:])|(?:登记|新建|建|录入|新增)(?:一下|个|一个|一家)?(?:新?客户)["
                            + " ：:]?)([^，,。；;！、]{2,40})");
    private static final Pattern PHONE =
            Pattern.compile("(?:手机(?:号)?|电话)(?:是|为|号码)?[ ：:]*(\\d{7,15})(?!\\d)");
    private static final Pattern COOP =
            Pattern.compile(
                    "(?:让|叫|带上|加上|协作人(?:是|为)?|添加)([一-龥]{2,8}?)(?:一起跟进|一起跟|协作|一起去|同行|协助|当协作人|作为协作人|做协作人|$)");
    private static final Pattern DATE = Pattern.compile("(今天|明天|明早|明儿|后天)");
    private static final Pattern PERSON =
            Pattern.compile(
                    "^(?:请|让|叫|安排)([一-龥]{2,6}?)(?=把|去|负责|来|整理|核对|准备|跟进|清点|盘点|联系|回访|检查|做|送|打|处理|明天|后天|今天)");
    private static final Pattern UNSAFE =
            Pattern.compile("不要|不需要|先别|别给|取消|删|不用|不建|作废|怎么|如何|能不能|请假|审批|驳回|同意|补卡|转交|停用|改密码|[?？]");

    static boolean separateDays(String text) {
        return text.matches("(?:今天|明天|明早|明儿|后天)[^，,。；;]+[，,；;](?:今天|明天|明早|明儿|后天)[^，,。；;]+[。！!]?");
    }

    static Reply tryStart(BusinessTools tools, ManagementUser u, String text, Draft prior) {
        if (text.length() > 1000) return null;
        var oa = leaveAndReview(text, LocalDate.parse(tools.today()));
        if (!oa.isEmpty()) return TaskFlow.start(tools, u, oa);
        if (UNSAFE.matcher(text).find()) return null;
        var day = LocalDate.parse(tools.today());
        if (text.matches(".*(?:跟|和|与|涉及|关联)?客户(?:有关|相关|关联)的.*(?:挪到|改到|放到|移到|延到|安排到|推到)明天.*")
                && (text.matches(".*今天.*(?:没做完|未完成|没完成|没办完|没干完).*")
                        || prior != null
                                && "plan_list".equals(prior.tool())
                                && "false".equals(prior.args().get("completed"))
                                && day.toString().equals(prior.args().get("day"))
                                && "daily".equals(prior.args().get("period"))
                                && !prior.args().containsKey("keyword"))
                && !text.matches(".*(除了|以外|不要动|不动客户|只挪|其中|第[一二三四五六七八九0-9]).*"))
            return tools.moveCustomerPlans(u, day);
        var parts =
                Arrays.stream(text.split("[，,。；;！、\n]+"))
                        .map(String::strip)
                        .filter(s -> !s.isBlank())
                        .toList();
        if (parts.size() < 2) return null;
        var steps = customer(text, parts, day);
        if (steps.isEmpty()) steps = plans(parts, day, false);
        return steps.size() > 1 ? TaskFlow.start(tools, u, steps) : null;
    }

    // Approval is always opened as a read-only lookup first. No decision or opinion
    // is copied from the first task, including when the applicant name is unique.
    static List<Step> leaveAndReview(String text, LocalDate today) {
        if (OaLanguage.unsupported(text) != null || text.matches(".*(?:不|先别|取消|不要|怎么|如何|[？?]).*"))
            return List.of();
        var parts = text.split("[，,。；;]+");
        if (parts.length != 2
                || !parts[0].matches(
                        "^(?:今天|明天|后天)?(?:帮我|我要|我想|我)?(?:今天|明天|后天)?请(?:个|一天|一整天)?(?:事假|病假|调休假)$"))
            return List.of();
        var review = parts[1].replaceFirst("^(?:再|然后|顺便|同时|另外|帮我)+", "");
        if (!review.matches(".*(?:补卡|补打卡|报销|资料变更|请假).*(?:批了|通过|驳回|审批|申请|单).*")) return List.of();
        var date = DATE.matcher(parts[0]);
        if (!date.find()) return List.of();
        var leave = new LinkedHashMap<String, String>();
        var work = new LinkedHashMap<String, String>();
        String start = day(date.group(), today);
        leave.put("fromDate", start);
        leave.put("toDate", start);
        OaLanguage.normalize("oa_leave", parts[0], leave, null, today);
        OaLanguage.normalize("oa_review", review, work, null, today);
        if (!work.containsKey("applicant") || !work.containsKey("application")) return List.of();
        work.remove("reviewRequest");
        return List.of(
                new Step("oa_leave", "请假申请 · " + start, leave),
                new Step("oa_review", "查看待审批申请 · " + work.get("applicant"), work));
    }

    static List<Step> customer(String text, List<String> parts, LocalDate today) {
        var name = CUSTOMER.matcher(text);
        boolean named = name.find();
        if (!text.matches(".*(?:建|登记|录入|新增|留档|建档).*")
                || !named && !text.matches(".*(?:建|登记|录入|新增)(?:个|一个|一家)?(?:新)?客户[，,。；;、].*"))
            return List.of();
        var fields = new LinkedHashMap<String, String>();
        if (named) {
            fields.put(
                    "name",
                    name.group(1).strip().replaceFirst("^(?:名叫|名称为|名字叫|叫做|叫)(?=.{2,})", ""));
            if (name.find()) return List.of();
        }
        var phone = PHONE.matcher(text);
        if (phone.find()) fields.put("phone", phone.group(1));
        var steps = new ArrayList<Step>();
        var future = new ArrayList<Step>();
        String partner = null, assistant = null;
        for (var part : parts) {
            var match = COOP.matcher(part);
            if (match.find() && !part.contains("客户叫")) {
                if (part.matches(".*(一起去|同行|协助)$")) assistant = match.group(1);
                else if (part.matches(".*(协作|跟进|一起跟).*")) partner = match.group(1);
            }
            if (part.matches("^(地址|住在|店在).*") || part.matches("[一-龥]{2,18}(路|街|巷)[0-9]{1,6}号.*"))
                fields.put("address", part.replaceFirst("^(地址[是为在：: ]*|住在|店在)", ""));
            if (part.contains("老客户介绍") || part.contains("老客户推荐")) fields.put("source", "老客户推荐");
            if (part.contains("工程客户")) fields.put("category", "工程客户");
            if (part.contains("零售客户")) fields.put("category", "零售客户");
            var m = DATE.matcher(part);
            if (!m.find()
                    || !part.matches(".*(?:电话|联系|回访|拜访|上门|量尺寸|看样|送样|测量|勘察|报价).*")
                    || part.contains("客户叫")) continue;
            var work =
                    part.substring(m.end())
                            .replaceFirst("^(?:给我|帮我)?(?:安排|加个|提醒我|记得|要)?(?:一下)?", "")
                            .replace("提醒我", "")
                            .replace("记得", "");
            if (m.group().equals("明早")) work = "早上" + work;
            if (work.length() < 2 || DATE.matcher(work).find()) return List.of();
            String date = day(m.group(), today);
            future.add(
                    new Step(
                            "plan_create",
                            date + " · " + work,
                            Map.of("name", work, "day", date, "period", "daily")));
        }
        if (future.isEmpty() || future.size() > 18 || (assistant != null && future.size() != 1))
            return List.of();
        steps.add(
                new Step(
                        "customer_create",
                        fields.containsKey("name") ? "登记客户 · " + fields.get("name") : "登记客户",
                        fields));
        if (partner != null)
            steps.add(
                    new Step(
                            "customer_change",
                            "添加协作人 · " + partner,
                            Map.of("mode", "add", "person", partner)));
        if (assistant != null && future.size() == 1) {
            var task = future.getFirst();
            var a = new LinkedHashMap<>(task.args());
            a.put("collaborator", assistant);
            future.set(0, new Step(task.tool(), task.title() + " · 协助人 " + assistant, a));
        }
        steps.addAll(future);
        return steps;
    }

    static String day(String label, LocalDate today) {
        return today.plusDays(label.equals("今天") ? 0 : label.equals("后天") ? 2 : 1).toString();
    }

    static List<Step> plans(List<String> parts, LocalDate today, boolean explicit) {
        var steps = new ArrayList<Step>();
        String scheduled = null;
        boolean assigned = false;
        for (var raw : parts) {
            if (UNSAFE.matcher(raw).find()
                    || raw.matches(
                            ".*(?:请个|事假|病假|打卡|登记|改成|创建客户|转给|上传|上周|下周|每周|这周|周[一二三四五六日]|昨天要|改到|修改|查一下|看看|帮我查|查询|新建客户|登记客户).*"))
                return List.of();
            String work = raw.strip().replaceFirst("^(?:顺便|再帮我|然后|另外|还有|接着|同时|再|并且|帮我|记得|还要)*", "");
            var date = DATE.matcher(work);
            if (date.find()) {
                if (DATE.matcher(work.substring(date.end())).find()) return List.of();
                scheduled = day(date.group(), today);
                boolean morning = date.group().equals("明早");
                work = date.replaceFirst("").replaceFirst("^(?:帮我|要(?=去))", "");
                if (morning) work = "早上" + work;
            }
            var person = PERSON.matcher(work);
            var params = new LinkedHashMap<String, String>();
            if (person.find()) {
                assigned = true;
                params.put("assignee", person.group(1));
                work = work.substring(person.end());
            } else if (work.matches("^(?:让|叫|安排给|给.{2,4}安排).*")) return List.of();
            if (scheduled == null
                    || work.length() < 2
                    || work.length() > 100
                    || (!explicit
                            && !assigned
                            && !work.matches(
                                    "^(?:一早|上午|早上|下午|晚上|中午|去|回访|联系|整理|跟进|送样|送货|核对|准备|清点|盘点|检查|打电话).*")))
                return List.of();
            if (work.matches(".*(?:让|叫|交给|指派给)[一-龥]{2,5}.*") && !params.containsKey("assignee"))
                return List.of();
            params.put("period", "daily");
            params.put("name", work);
            params.put("day", scheduled);
            steps.add(
                    new Step(
                            "plan_create",
                            scheduled
                                    + " · "
                                    + params.getOrDefault("assignee", "本人")
                                    + " · "
                                    + work,
                            params));
        }
        return (assigned
                                || explicit
                                || steps.stream().map(s -> s.args().get("day")).distinct().count()
                                        > 1)
                        && steps.size() <= 20
                ? steps
                : List.of();
    }
}
