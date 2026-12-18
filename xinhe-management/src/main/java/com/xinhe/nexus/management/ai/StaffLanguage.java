package com.xinhe.nexus.management.ai;

import java.util.List;
import java.util.Objects;
import java.util.Map;

/** High-confidence staff intents. Identifiers never come from the model. */
final class StaffLanguage {
    private StaffLanguage() {}

    static String route(String text) {
        if (text.matches("(?s).*(客户|回访|跟进|计划|待办|请假|审批|怎么|如何|考勤|不要|先别|不用).*")) return null;
        if (text.matches(
                ".*(?:有没有|是否|是不是|查查|看一下|查一下).*(?:停用|启用|冻结|账号状态).*|.*账号.*(?:状态|了没|了吗|了嘛).*"))
            return "staff_directory";
        if (!text.matches("(?s).*(?:取消|查询|查看|查一下|过期|撤销|重新生成|复制|失效|是否|怎样|谁|哪些|几人|多少人).*")
                && (text.matches(
                                "(?s).*(?:新建|新增|创建|添加|开通|开个|开一个|建个|建一个|注册).*(?:账号|账户|帐号|用户|员工|同事|入职人员).*")
                        || text.matches(
                                "(?s).*(?:新人入职|入职新人|入职链接|入职邀请|入职表单|新来的.*入职|新(?:人|员工|同事).*(?:入职|报到)|办(?:理)?(?:一下|个)?入职|开个号|开账号|建号).*")))
            return "user_invite";
        if (text.matches(
                ".*(?:停用|禁用|启用|恢复|冻结|解冻|停掉).*(?:账号|账户|帐号).*|.*(?:账号|账户|帐号).*(?:停|禁用|启用|恢复|冻结|解冻).*"))
            return "staff_status";
        if (text.matches(
                ".*(?:部门|部|组|中心).*(?:谁|哪些|几人|几个人|多少人|多少位|都有啥).*|.*(?:在哪个部门|属于哪个部门|在哪个组|什么岗位|哪个岗位|哪些员工|哪些同事).*"))
            return "staff_directory";
        if (text.matches(
                ".*(?:设置|设为|任命|负责|担任|改成|改为|指定|换成).*负责人.*|.*(?:部|组|中心)(?:以后|现在)?(?:让|由|交给).+负责.*|.*负责人.*(?:换成|设为|改为|改成).*"))
            return "staff_manager";
        if (text.matches(".*(?:追加|加上|加个|加一下|开通|给|授予|分配).*(?:角色|权限).*")) return "staff_access";
        if (text.matches(
                ".*(?:调到|调入|转去|转到|调整到|调去|调至|调往|转入).*(?:部|组|岗|中心|团队|车间|公司|门店|分店).*|.*(?:调岗|升任|升主管|换岗|晋升).*|.*(?:部门|岗位).*(?:换成|改为|改成|调整为|调到).*"))
            return "staff_position";
        return null;
    }

    // Update only invitation fields. A phone supplied in chat never binds the new account.
    static Map<String,String> invitePosition(AiView.Draft d, String q) {
        var fields = new java.util.LinkedHashMap<>(d.args());
        String detail = q.replaceFirst("^(?:手机(?:号)?|电话)(?:是)?[ ]*[0-9]{7,15}[，, ]+", "")
                .replaceFirst("[，, ]+(?:手机(?:号)?|电话)(?:是)?[ ]*[0-9]{7,15}$", "");
        var job = java.util.regex.Pattern.compile("^(?:那|就)?(?:选|选择|岗位是|岗位选)([一-龥A-Za-z0-9]{2,24})$").matcher(detail);
        var both = java.util.regex.Pattern.compile("^(?:在|放在|放)([一-龥]{1,20}?(?:组|部|中心))做([一-龥A-Za-z0-9]{2,24})$").matcher(detail);
        var team = java.util.regex.Pattern.compile(
                "^(?:放在?|安排到|分到)([一-龥]{1,20}(?:组|部|中心))(?:[，, ]*(?:跟|和)[一-龥]{2,4}(?:一样的岗位|同岗)(?:就行)?)?$")
                .matcher(detail);
        if (team.matches()) {
            // Never infer or copy another employee's grants or role from a nickname.
            fields.put("department",team.group(1));
            fields.remove("position");
        } else if (job.matches()) fields.put("position",job.group(1));
        else if (both.matches()) {
            fields.put("department",both.group(1));
            fields.put("position",both.group(2));
        } else return null;
        if (validate("user_invite",q,fields,d) != null) return null;
        return fields;
    }

    static String validate(String tool, String text, Map<String, String> args, AiView.Draft prior) {
        if (!StaffCards.supports(tool) && !tool.startsWith("user_")) return null;
        if (text.matches("(?s).*(?:升为|设为|授予|改成|给|开通|创建|新建|加|分配).*(?:管理员|全部权限|所有权限|超管).*")
                && !tool.equals("staff_directory")
                && !tool.equals("user_list")) return "不能通过助手授予管理员身份或全部权限。";
        if (text.matches(
                "(?s).*(?:别|不用|不要|不必|取消|暂不)(?:再|帮我|给他|给她)?(?:停用|禁用|启用|调|改|授|分配|开通|加|设|删).*"))
            return "本次没有变更员工资料或权限。";
        if (tool.equals("user_delete") && !text.matches(".*(?:删除|删掉|移除|注销|删了).*"))
            return "删除和停用账号是不同的操作，请明确要办理哪一项。";
        if (tool.equals("staff_position")
                && text.matches(".*(?:加|开通|赋予|授予|给).*(权限|角色).*")
                && !text.matches(".*(?:调到|调岗|转岗).*")) return "追加个人权限会保留原岗位，请明确要追加的权限来源岗位。";
        if (!tool.equals("user_invite") && "user_invite".equals(route(text)))
            return "新人入职请先新建入职人员并生成入职链接，由本人提交资料后开通账号。";
        if (tool.equals("user_invite") && text.matches(".*(?:停用|禁用|恢复账号|冻结).*"))
            return "请单独说明要启用或停用的员工账号。";
        if (tool.equals("user_invite")) {
            if (text.matches("(?s).*(?:不要|取消|先别|不必|暂不|不用).*(?:入职|生成|创建|建号).*")) return "本次未生成入职链接。";
            if (text.matches(
                    "(?s).*(?:查询|查看|查一下|撤销|重新生成|复制|是否|过期|失效).*入职.*|.*入职(?:邀请|表单|链接).*(?:过期|失效|撤销|复制|重新生成).*"))
                return "请到「人员档案」查看和管理已有入职链接。";
            if (args.getOrDefault("position", "").matches("[0-9]+")
                    && (prior == null
                            || !args.get("position").equals(prior.args().get("position"))))
                args.remove("position");
            for (var key : List.of("name", "department", "position")) {
                String value = args.get(key);
                if (value != null
                        && !text.contains(value)
                        && !(prior != null && value.equals(prior.args().get(key))))
                    args.remove(key);
            }
        }
        if (!StaffCards.supports(tool)) return null;
        if (!tool.equals("staff_directory")
                && text.matches(".*(?:全部|所有人|所有员工|所有账号|批量|这批|都给|一起停用).*"))
            return "员工及权限变更需要逐人核对，请先指定一名员工。";
        for (var k : List.of("member", "department", "position", "sourceTeam")) {
            String value = args.get(k);
            if (value != null
                    && !text.contains(value)
                    && !(prior != null && value.equals(prior.args().get(k))))
                return "请核对员工姓名、部门和岗位后重新说明，本次没有提交。";
        }
        if (tool.equals("staff_manager") && prior != null && prior.tool().equals(tool)
                && prior.args().containsKey("department")
                && !Objects.equals(args.get("department"), prior.args().get("department"))
                && !tool.equals(route(text))) return "请单独说明目标部门和该部门的负责人。";
        if (tool.equals("staff_status")) {
            var explanation = DialogueRules.explain(text);
            if (explanation != null) return explanation;
            if (text.matches(".*(?:是否|是不是|开着吗|了吗|了没|有没有|状态如何).*")) return "请通过员工查询核对账号状态，本次不会改变账号。";
            if (text.matches(".*(?:停用|禁用|冻结|停掉|停了|停一下|关掉).*")) args.put("state", "disable");
            else if (text.matches(".*(?:启用|恢复|解冻|重新开启).*")) args.put("state", "enable");
            else if (prior == null) args.remove("state");
        }
        return null;
    }
}
