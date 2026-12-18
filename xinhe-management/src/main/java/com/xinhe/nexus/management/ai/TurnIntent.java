package com.xinhe.nexus.management.ai;

import java.util.Map;
import java.util.regex.Pattern;

/** Explicit operations constrain tool selection; ambiguous conversation stays with the agent. */
final class TurnIntent {
    private static final Pattern ASSIGN =
            Pattern.compile("(?:指派|分配|交给|安排给)(?:给|员工|同事|由)?[：:：\\s]*[「“\"]?([^，。；、！？\\s”」\"]*)");
    private static final Pattern SELF =
            Pattern.compile("(?:我自己|自己负责|自己完成|由我负责|指派给我(?:自己)?(?:[，。！\\s]|$))");

    static boolean separate(String text) {
        return text.matches(
                "(?s).*(另外|再来一[个家条]|另[一建开加]|再[建开创记]|再加(?:一|个|条|家)|重新[建开创]|换[一个家位]|新的一[个条家]|先放一放).*");
    }

    static boolean compound(String text) {
        return text.matches("(?s).*(然后|接着|顺便|同时|再帮我|另外|再给|并且|还要|以及|再查|[，。；、].*还得|(?<!明天)也帮).*");
    }

    static String tool(String text, AiView.Draft prior) {

        if (text.matches("(?s).*(?:怎么|如何|怎样).*(?:入职|开账号|创建用户|新建用户).*")) return "system_help";
        String entity =
                text.matches("(?s).*(计划|待办).*")
                        ? "plan"
                        : text.contains("跟进")
                                ? "follow"
                                : text.matches("(?s).*(员工|系统账号|用户|同事).*")
                                        ? "user"
                                        : text.contains("客户") ? "customer" : null;
        if (entity != null && text.matches("(?s).*(怎么|如何|怎样).*(创建|新建|修改|指派|操作|使用|删除|查询).*"))
            return "system_help";
        // Keep only high-confidence shortcuts. Resolve incomplete phrases against
        // the authorized catalogue instead of inferring a tool from the last noun.
        if (text.matches("(?s).*(别|不必|不要|不用|先不)(再|帮我)?(删|改|建|转交|收藏|指派|勾).*")) return null;
        if (text.matches("(?s).*(收工|下班|未处理|没处理|待办|没办完).*(要我批|待批|审批|等我批|审核).*(算|包括|一起|也).*"))
            return "work_summary";
        if (text.matches(".*(?:交给|转给|转交).*(?:一起跟|协作|一起负责).*")
                && !text.matches(".*(全部|批量|这几家|计划).*")) return "customer_transfer";
        if (text.matches(".*(?:这周|本周|这礼拜).*(?:老客户|回访|联系).*(?:安排上|安排一下|排上|排个计划).*"))
            return "plan_create";
        if (text.matches(".*(?:明天|后天|明早|下周.).*(?:打个?电话|回个?电话|打给|回电).*")
                && !text.matches(".*(刚刚|刚才|通完|记一下|登记|跟进记录|再给|关联|查询|改到|删).*")
                && !text.matches(".*看看.*(?:明天|后天|明早|下周.|打个?电话|回个?电话|打给|回电).*"))
            return "plan_create";
        if (text.matches(".*(?:那条|那个|那项).*(?:改到|挪到|移到)(?:上午|早上|下午|晚上|中午).*")) return "plan_edit";
        if (text.matches(
                "^(?:帮我)?(?:看看|查查|看一下|看下)[一-龥]{2,4}(?:今天|明天|后天)(?:有什么安排|有啥安排|安排了什么)[。？！?]*$"))
            return "team_plans";
        if (text.matches(".*(?:组|部门|团队)(?:今天|明天|这周|本周)?(?:忙不忙|忙吗).*")) return "team_progress";
        if (text.matches(".*(?:刚说|刚发|刚刚说|刚聊|刚来电|刚跟).*(?:记一下|记下来|记个跟进|登记一下).*")
                && !text.matches(".*(?:安排|排到|建.*计划|再联系|回访|排进|加.*计划|登记客户).*")) return "follow_add";
        if (text.matches(".*(?:点个星|点颗星|加个星标)[吧。！!]*$")) return "customer_favorite";
        var staff = StaffLanguage.route(text);
        if (staff != null) return staff;
        var oa = OaLanguage.route(text);
        if (oa != null) return oa;
        var flow = WorkflowLanguage.route(text);
        if (flow != null) return flow;
        if (text.matches("(?s).*(点过星|收藏里.*(看|哪)|只看.*收藏|查.*收藏|收藏.*(哪几|哪些|有没有)).*")
                || text.contains("客户")
                        && text.matches("(?s).*(名下|手上|负责的|分类|类别).*")
                        && text.matches("(?s).*(查|看|哪|找|列|筛).*")
                        && !text.matches("(?s).*(新建|转交|改成|修改).*")) return "customer_filter";
        if (text.matches("(?s).*(取消星标|星.*去掉).*")) return "customer_unfavorite";
        if (text.matches("(?s).*(点个星|加个星|标个星).*")) return "customer_favorite";
        if (text.matches("(?s).*(要我批|等我批|待审核|还有什么没处理).*")) return "work_summary";
        if (text.matches("(?s).*(组|部门|团队).*(做完多少|完成多少|进度如何).*")) return "team_progress";
        if (text.matches("(?s).*(交代出去|别人交给我|别人分给我).*(哪|多少|啥|什么).*")) return "plan_assigned";
        if (text.matches("(?s).*(团队|组|部门).*排了(些|点)?(什么|哪些).*")) return "team_plans";
        if (text.matches("(?s).*(加个事儿?|加件事|记一笔|记到这周|放明天).*")
                && (entity == null || "plan".equals(entity))) return "plan_create";
        if (text.matches("(?s).*(让|交给).*(排到|排在|安排到).*(今天|明天|后天).*")) return "plan_create";
        if (text.matches("(?s).*(地址).*(错|改成|改为).*")) return "customer_edit";
        if (text.matches("(?s).*(记一下|登记|记录|记下来|记跟进|通完电话).*(排到|排进|安排到).*计划.*")) return "follow_plan";
        if (text.matches("(?s).*(电话|待办|计划).*(改到|挪到|移到|推迟到).*")) return "plan_edit";
        if (text.matches("(?s).*(今天|今日).*(哪些事.*处理|工作汇总|待办汇总|待处理事项).*")) return "work_summary";
        if (text.matches("(?s).*(计划.*(完成得|完成率|进度|完成情况)|团队完成率).*")) return "team_progress";
        if (text.matches("(?s).*(我分出去|指派给我|我指派的|我分配的|分配给我的).*(哪些|计划|记录|没做).*")
                && !text.contains("创建")) return "plan_assigned";
        if (text.matches("(?s).*(团队|组|部门).*(安排了什么|计划列表|有哪些计划|谁.*计划|计划查询|计划清单).*"))
            return "team_plans";
        if (text.matches("(?s).*(登记跟进|记录跟进|记.{0,3}跟进|聊了|跟进记录|记一下).*(建.*计划|加.*计划|安排.*计划).*"))
            return "follow_plan";
        if (text.matches("(?s).*(批量.*计划|记[两二三四五六七八九十2-9][件项条]事|建[两二三四五六七八九十2-9][条项个].*计划).*")
                && !text.matches("(?s).*建[一1][条项个].*")) return "plan_batch";
        if (text.matches("(?s).*(负责|分类|找|查).*客户.*收藏.*|.*(筛选客户|收藏的客户|负责的.*客户).*"))
            return "customer_filter";
        if (text.matches("(?s).*(取消收藏|移出收藏|不再收藏).*")) return "customer_unfavorite";
        if (text.matches("(?s).*(加到.*收藏|帮我收藏|收藏一下|收藏起来).*")) return "customer_favorite";
        if (text.matches("(?s).*(转交|交给.+负责|转给.+跟进).*") && !text.contains("计划"))
            return "customer_transfer";
        if (text.matches("(?s).*(该联系|待跟进|逾期.*(回访|跟进)|漏掉的.*客户).*")) return "follow_due";
        if (text.matches("(?s).*(勾掉|做完了.*勾一下|放回待办|标为|标记为|设为.*完成|恢复.*待办).*"))
            return "plan_completion";
        if (text.matches("(?s).*(上次|之前|最近).*(怎么说|说了什么|跟进).*")) return "follow_list";
        if (text.matches("(?s).*(哪几件事没做|都安排了啥|哪些.*没做|查我的待办).*")
                || "plan".equals(entity) && text.contains("还有哪")) return "plan_list";
        if (entity == null && text.matches("(?s).*(回访|电话).*删.*")) entity = "plan";
        if (entity == null && text.contains("地址") && text.matches("(?s).*(错|改).*"))
            entity = "customer";
        if (entity != null && !text.matches("(?s).*(不要|暂不|别|不用)(创建|新建|删除|修改).*")) {
            if (text.matches(
                    "(?s).*(新建|新增|创建|建一[条个份项]|帮我建|添加|加个|加到|记到|安排个|档案建起来|开个.*账号|记一下.*跟进).*"))
                return entity.equals("user")
                        ? "user_invite"
                        : entity.equals("follow") ? "follow_add" : entity + "_create";
            if (text.matches("(?s).*(删除|删了|删掉).*")) return entity + "_delete";
            if (text.matches("(?s).*(改为|修改|改名|改成|改一下).*") && !entity.equals("follow"))
                return entity + "_edit";
            if (("customer".equals(entity) || "plan".equals(entity))
                    && text.matches("(?s).*(详情|档案|资料).*")) return entity + "_detail";
            if (text.matches("(?s).*(查|看看|有哪些|哪些.*没|安排了).*")) return entity + "_list";
        }
        return prior != null && text.matches("^(名称|名字|电话|手机号|地址|来源|分类)(是|为|改成|选).*")
                ? prior.tool()
                : null;
    }

    static String confirmation(String text) {
        String value = text.replaceAll("[，。！!、,\\s]", "");
        if (value.matches(".*(?:做完|办完|完成|客户|相关|有关|关联)的.*(?:别删|先别删|不删)(?:了|吧)?")) return null;
        if (value.matches("(?:算了|等等|先)?(?:一条|一个|一项)?(?:都|全都)?(?:别删|不要删|不用删|不删)(?:了|吧)?")
                || text.matches("^(?:算了[，, ]*)?(?:不用了|不要了|不办了|取消吧)[，,。 ].*(?:自己|不用|不必|不需要|不用我).*"))
            return "取消";
        if (value.matches("(?:等一下|等下|等等|算了|先等等)?.{0,24}?(?:先别删|先别转|先别提交|别删了|别转了|不转了|不删了)(?:了|吧)?")
                || value.matches("算了留着(?:吧|我.*|下午.*|明天.*)?")) return "取消";
        if (value.matches("(?:那|算了|那算了)?先?不(?:批|审批|请假|请|补卡)了[吧]?")) return "取消";
        return switch (value) {
            case "取消", "先别办了", "别办了", "不办了", "算了", "算了留着吧", "留着吧", "先不办了", "不用了" -> "取消";
            case "对记上吧", "记上吧", "确认", "确认提交", "确认删除", "确认创建" ->
                    value.startsWith("确认") ? value : "确认";
            default -> null;
        };
    }

    static void assignee(String text, Map<String, String> args, AiView.Draft prior) {
        // A model-supplied ID or department must never settle an ambiguous name.
        String extracted = args.remove("assignee");
        var m = ASSIGN.matcher(text);
        if (text.matches("(?s).*(不用|不需(?:要)?|不必|无需|不要|取消)指派.*")) return;
        String raw = null;
        while (m.find()) raw = m.group(1);
        var before =
                Pattern.compile("(?:给|让)([^，。\\s]{2,12}?)(?:安排|负责|办理|下班前|上班前|今天|明天|下午|上午)")
                        .matcher(text);
        if (raw == null && before.find() && !before.group(1).matches("他|她|他们|她们"))
            raw = before.group(1);
        if (extracted != null
                && (prior == null || !extracted.equals(prior.args().get("assignee")))
                && extracted.matches("[一-龥]{2,8}")
                && text.contains(extracted)
                && !extracted.matches("本人|自己|他们|同事|员工")
                && (raw == null || raw.startsWith(extracted))) raw = extracted;
        if (raw != null) {
            if (!raw.matches("我(自己)?|本人|自己")) args.put("assignee", raw.isBlank() ? "请选择员工" : raw);
        } else if (prior != null && !SELF.matcher(text).find()) {
            var saved = prior.args().get("assignee");
            if (saved != null) {
                var department =
                        Pattern.compile(
                                        "([^，。\\s]{1,24}?(?:组|部|科|处))(?:的|那个|那位)*"
                                                + "(?:"
                                                + Pattern.quote(saved)
                                                + "|(?=[，。！？]|$))")
                                .matcher(text);
                args.put(
                        "assignee",
                        department.find() ? saved + " · " + department.group(1) : saved);
            }
        }
    }
}
