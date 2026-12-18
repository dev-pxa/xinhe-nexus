package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import com.xinhe.nexus.management.auth.ManagementUser;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Recognize constrained requests before interpreting free text as one or more actions. */
final class DialogueRules {
    private static final Pattern QUOTE_FIRST = Pattern.compile(
            "(?s)^([^，。,:：]{2,40}?)客户原话(?:是|[：:])?[“\"](.+)[”\"][，, ]*(?:请|帮我)?(?:原样)?(?:记|记录|写)到(?:客户)?跟进里?$");
    private static final Pattern QUOTE_LAST = Pattern.compile(
            "(?s)^(?:帮我)?把(?:这段|下面的)?原话(?:记进|记到|写入)([^，。,:：]{2,40}?)跟进[：:] *(.+?)(?:[，,]只当备注)?$");

    static Map<String, String> quotation(String q) {
        for (var p : List.of(QUOTE_FIRST, QUOTE_LAST)) {
            var m = p.matcher(q);
            if (m.matches()) return Map.of("targetName",m.group(1),"content",m.group(2));
        }
        return null;
    }

    static String explain(String q) {
        if (q.matches(".*(?:账号|帐号|账户).*(?:停|冻结|禁用).*|.*(?:停用|冻结|禁用).*(?:账号|帐号|账户).*")
                && q.matches(".*(?:如果|要是|假如|假设|会不会|还在吗|有什么影响|怎么样|会怎样|会如何|[?？]).*"))
            return "停用会限制该账号登录，已有业务记录会保留。本次没有停用账号。";
        if (q.matches(".*微信.*(?:自己去|你去|你帮我|去微信|读一下|去看|查看).*|.*(?:去|查看|读取)微信.*(?:看看|消息|聊天).*"))
            return "我无法访问微信。请粘贴需要记录的客户原话，并告诉我要记到哪家客户的跟进里。";
        if (q.matches(".*(?:换人了|联系人换了|换个联系人|联系人改成).*(?:以后找|联系|经理|先生|女士).*"))
            return "客户档案没有独立的联系人字段。可将新的对接人记在客户跟进里，客户名称、电话和负责人均未更改。";
        if (q.matches("(?:电话|手机号)(?:不用|不要|先别)改了?")) return "电话保持不变，本次没有修改客户资料。";
        if (q.matches("(?:仓库|仓储|库房)(?:以后|今后)?(?:交给|让|由).+负责吧?"))
            return "请说明要设置负责人的完整部门名称。只能选择该部门成员，这里不会自动调岗。";
        if (q.matches("(?:就是|是)[^，。]{1,12}(?:组|部|中心)那(?:个|位)[一-龥]{2,4}"))
            return "这只说明了员工所属部门。请明确目标部门和该部门的负责人姓名，不会自动调岗或更换其他部门负责人。";
        return null;
    }

    static Reply start(BusinessTools tools, ManagementUser u, String text, Draft prior) {
        String q = text.strip().replaceFirst("[。！!]+$", "");
        var quote = quotation(q);
        if (quote != null) return tools.writable(u,"follow_add")
                ? tools.lookup(u, "follow_add", quote) : Reply.say("没有新增客户跟进的权限。");
        var answer = explain(q);
        if (answer != null && !(prior != null && q.startsWith("就是")
                && Set.of("customer_transfer","plan_create").contains(prior.tool()))) return Reply.say(answer);
        LocalDate today = LocalDate.parse(tools.today());
        var leave = Pattern.compile("^(?:我)?(明天|后天|今天)(?:有事|有点事)?(?:想|要|需要)?请假$").matcher(q);
        if (leave.matches() && tools.writable(u,"oa_leave"))
            return tools.prepare(u,"oa_leave",Map.of("fromDate",TaskPlanner.day(leave.group(1), today)));
        var single = Pattern.compile("^(明儿|明天|明早)(一早|上午|早上|下午)?(?:得|要)?(去[^，,。]{2,80})[，,](?:放|记在|算)明天[，,](?:别|不要)算今天的?$").matcher(q);
        if (single.matches() && tools.writable(u,"plan_create")) {
            String work = Objects.toString(single.group(2), single.group(1).equals("明早") ? "早上" : "") + single.group(3);
            return tools.prepare(u, "plan_create", Map.of("name", work, "period","daily","day",today.plusDays(1).toString()));
        }
        return null;
    }
}
