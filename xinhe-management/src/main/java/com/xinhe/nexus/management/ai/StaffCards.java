package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;
import static com.xinhe.nexus.management.ai.CardSupport.*;
import static com.xinhe.nexus.management.ai.Cards.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;
import com.xinhe.nexus.management.service.ManagementDtos.*;

import org.springframework.http.HttpStatus;

import java.util.*;
import java.util.function.Function;

/** Staff operations use server-resolved employees, departments, jobs and permission sets. */
final class StaffCards {
    static boolean supports(String name) {
        return name.startsWith("staff_");
    }

    static boolean canUse(ManagementUser u, String name) {
        if (u.roles().contains("PLATFORM_ADMIN")) return false;
        if (u.roles().contains("COMPANY_ADMIN")) return true;
        if (name.equals("staff_access")) return false;
        if (u.permissions().contains("*")) return true;
        return u.permissions().contains("system:user:view")
                && switch (name) {
                    case "staff_status" -> u.permissions().contains("system:user:disable");
                    case "staff_manager" -> u.permissions().contains("system:org:view");
                    case "staff_position" -> u.permissions().contains("system:position:view");
                    default -> true;
                };
    }

    private final ManagementSystemService sys;
    private final ManagementUser user;
    private final String today, tool;
    private final Map<String, String> args = new LinkedHashMap<>();
    private final List<Map<String, Object>> orgs;
    private final boolean submit;

    StaffCards(
            ManagementSystemService sys,
            ManagementUser user,
            String today,
            String tool,
            Map<String, String> input,
            String cmd,
            AiInputs.Forms forms) {
        this.sys = sys;
        this.user = user;
        this.today = today;
        this.tool = tool;
        submit = cmd.equals("confirm");
        input.forEach(
                (k, v) -> {
                    if (v != null && !v.isBlank()) args.put(k, v.strip());
                });
        if (submit && !args.containsKey("_review")) throw stale();
        if (cmd.equals("choose")) {
            var key = args.remove("_field");
            var value = forms.form("choice").get("value");
            if (key == null || value == null || value.isBlank()) throw stale();
            args.put(key, value);
        }
        if (cmd.equals("nextPage") || cmd.equals("prevPage"))
            args.put("page", String.valueOf(page() + (cmd.equals("nextPage") ? 1 : -1)));
        orgs = sys.listOrganizations(user, user.companyId());
    }

    private static ManagementException stale() {
        return new ManagementException(HttpStatus.CONFLICT, "员工、部门或权限已有变化，请重新核对");
    }

    private static Long idOf(Map<String, Object> r) {
        return ((Number) r.get("id")).longValue();
    }

    private static String account(Map<String, Object> r) {
        return "ENABLED".equals(r.get("status")) ? "已启用" : "已停用";
    }

    private String arg(String k) {
        return args.getOrDefault(k, "");
    }

    private static String employeeLabel(Map<String, Object> row) {
        var phone = str(row, "phone");
        return str(row, "displayName")
                + " · "
                + Objects.toString(row.get("departmentName"), "未分部门")
                + " · "
                + Objects.toString(row.get("positionName"), "未分岗位")
                + (phone.length() < 4 ? "" : " · 尾号 " + phone.substring(phone.length() - 4));
    }

    private static String jobLabel(Map<String, Object> job) {
        return str(job, "orgName") + " · " + str(job, "positionName");
    }

    private String departmentLabel(Map<String, Object> r) {
        var names = new ArrayDeque<String>();
        var seen = new HashSet<String>();
        while (r != null && seen.add(key(r))) {
            names.addFirst(str(r, "orgName"));
            String parent = str(r, "parentId");
            r = orgs.stream().filter(o -> key(o).equals(parent)).findFirst().orElse(null);
        }
        return String.join(" / ", names);
    }

    private static List<Map<String, Object>> filter(
            List<Map<String, Object>> rows, String field, String phrase) {
        if (phrase.isBlank()) return rows;
        var exact = rows.stream().filter(r -> phrase.equals(str(r, field))).toList();
        return !exact.isEmpty()
                ? exact
                : rows.stream().filter(r -> str(r, field).contains(phrase)).toList();
    }

    private Map<String, Object> selected(
            List<Map<String, Object>> rows, String field, String hint, String label) {
        if (args.containsKey(field))
            return rows.stream()
                    .filter(r -> key(r).equals(arg(field)))
                    .findFirst()
                    .orElseThrow(StaffCards::stale);
        if (rows.size() == 1 && !hint.isBlank() && hint.equals(str(rows.getFirst(), label))) {
            args.put(field, key(rows.getFirst()));
            return rows.getFirst();
        }
        return null;
    }

    private Reply card(Cards c) {
        if (!tool.equals("staff_directory")) c.change("resume", "继续这份草稿");
        return c.build(new Draft(tool, Map.copyOf(args), null, today));
    }

    private Reply choose(String key, String label, List<Option> options, String message) {
        if (submit) throw stale();
        if (options.isEmpty()) return Reply.say(message);
        args.put("_field", key);
        var c = new Cards(label, Icon.employee, user.companyName());
        var fieldLabel =
                switch (key) {
                    case "_person" -> "核对姓名、部门和手机尾号";
                    case "_org" -> "所属组织";
                    case "_job" -> "部门与岗位";
                    default -> "账号状态";
                };
        c.form(
                "choice",
                List.of(
                        Field.select(
                                "value",
                                fieldLabel,
                                options,
                                options.size() <= 8 ? "rows" : "dropdown")),
                Map.of());
        c.step("choose", "choice");
        return card(c);
    }

    private int page() {
        try {
            return Math.min(100000, Math.max(1, Integer.parseInt(arg("page"))));
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    private Reply directory(List<Map<String, Object>> staff, Map<String, Object> org) {
        String scope = org == null ? user.companyName() : departmentLabel(org);
        if (staff.isEmpty()) return Reply.say(scope + "没有找到符合条件的员工。请核对姓名或部门。");
        int total = staff.size(), p = Math.min(page(), (total + 9) / 10);
        args.put("page", String.valueOf(p));
        var c = new Cards("员工查询", Icon.employee, scope + " · 共 " + total + " 人");
        if (org != null
                && (user.roles().contains("COMPANY_ADMIN")
                        || user.permissions().contains("*")
                        || user.permissions().contains("system:org:view"))) {
            var leader = leader(org);
            c.facts(List.of(fact("部门负责人", leader), fact("统计范围", "本部门直属成员")));
        }
        var entries =
                staff.stream()
                        .skip((p - 1) * 10L)
                        .limit(10)
                        .map(
                                row ->
                                        new Item(
                                                str(row, "displayName"),
                                                Objects.toString(row.get("departmentName"), "未分部门")
                                                        + " · "
                                                        + Objects.toString(
                                                                row.get("positionName"), "未分岗位"),
                                                List.of(),
                                                List.of(
                                                        new Tag(
                                                                account(row),
                                                                "ENABLED".equals(row.get("status"))
                                                                        ? "success"
                                                                        : "neutral"))))
                        .toList();
        c.list(entries, "list", "没有匹配员工");
        List<String> nav = new ArrayList<>();
        if (p > 1) nav.add(c.change("prevPage", "上一页"));
        if (p * 10 < total) nav.add(c.change("nextPage", "下一页"));
        if (!nav.isEmpty()) c.buttons(nav.toArray(String[]::new));
        return card(c);
    }

    private static boolean manages(Map<String,Object> org, String position) {
        return !position.isEmpty() && (position.equals(str(org,"managerPositionId")) ||
               org.get("managerPositionIds") instanceof List<?> ids && ids.stream().anyMatch(id -> position.equals(String.valueOf(id))));
    }

    private static String leader(Map<String, Object> org) {
        String name = str(org, "managerName"), role = str(org, "managerPositionName");
        if (org.get("managerPositions") instanceof List<?> jobs && !jobs.isEmpty()) {
            role = jobs.stream().map(j -> String.valueOf(((Map<?,?>)j).get("name"))).collect(java.util.stream.Collectors.joining("、"));
            if (org.get("managers") instanceof Collection<?> members)
                name = members.stream().map(j -> String.valueOf(((Map<?,?>)j).get("name"))).collect(java.util.stream.Collectors.joining("、"));
        }
        if (role.isBlank()) return name.isBlank() ? "未设置" : name;
        return (name.isBlank() ? "" : name + "、") + role + "（岗位）";
    }

    Reply render() {
        boolean read = tool.equals("staff_directory"), manager = tool.equals("staff_manager");
        if (read && submit) throw stale();
        Map<String, Object> org = null;
        if (manager || !arg("department").isBlank() || args.containsKey("_org")) {
            var rows =
                    filter(orgs, "orgName", arg("department")).stream()
                            .filter(r -> read || yes(r.get("effectiveEnabled")))
                            .toList();
            org = selected(rows, "_org", arg("department"), "orgName");
            if (org == null)
                return choose(
                        "_org", "选择部门", options(rows, this::departmentLabel), "没有找到匹配的部门，请核对部门名称。");
        }
        String member = arg("member");
        var users = sys.listUsers(user, user.companyId(), member);
        // A nickname may narrow a list, but never authorizes choosing a person.
        if (users.isEmpty() && member.matches("[小老][一-龥]")) {
            String surname = member.substring(1);
            users =
                    sys.listUsers(user, user.companyId(), surname).stream()
                            .filter(r -> str(r, "displayName").startsWith(surname))
                            .toList();
        } else if (!member.isBlank()) {
            users =
                    users.stream()
                            .filter(
                                    r ->
                                            str(r, "displayName").contains(member)
                                                    || str(r, "phone").equals(member))
                            .toList();
        }
        if ((read || manager) && org != null) {
            String oid = key(org);
            users = users.stream().filter(r -> str(r, "orgUnitId").equals(oid)).toList();
        } else if (!arg("sourceTeam").isBlank()) {
            users =
                    users.stream()
                            .filter(r -> arg("sourceTeam").equals(str(r, "departmentName")))
                            .toList();
        }
        if (read) return directory(users, org);
        var person = selected(users, "_person", arg("member"), "displayName");
        if (person == null)
            return choose(
                    "_person",
                    "选择员工",
                    options(users, StaffCards::employeeLabel),
                    "没有找到符合条件的员工，请核对姓名与所在部门。");
        long uid = idOf(person);
        if (uid == user.id()
                || yes(person.get("companyAdmin"))
                || !"COMPANY_USER".equals(person.get("userType")))
            return Reply.say("不能通过助手变更当前登录账号或管理员账号。");
        boolean enabled = "ENABLED".equals(person.get("status"));
        if (!enabled && !tool.equals("staff_status")) return Reply.say("该员工账号已停用，请先核对账号状态。");
        var changes = new ArrayList<Map<String, Object>>();
        String phone = str(person, "phone");
        String identity =
                str(person, "displayName")
                        + (phone.length() >= 4
                                ? " · 尾号 " + phone.substring(phone.length() - 4)
                                : "");
        changes.add(fact("员工", identity));
        if (tool.equals("staff_access") || tool.equals("staff_status"))
            changes.add(
                    fact(
                            "当前岗位",
                            str(person, "departmentName") + " · " + str(person, "positionName")));
        String title, impact, ok, confirmation;
        Long position = null;
        Runnable apply;
        if (tool.equals("staff_status")) {
            if (!Set.of("enable", "disable").contains(arg("state")))
                return choose(
                        "state",
                        "选择账号操作",
                        List.of(opt(enabled ? "disable" : "enable", enabled ? "停用账号" : "启用账号")),
                        "");
            boolean enable = arg("state").equals("enable");
            if (enable == enabled)
                return Reply.say(str(person, "displayName") + "的账号" + account(person) + "，没有更改。");
            title = enable ? "启用员工账号" : "停用员工账号";
            changes.add(change("账号状态", account(person), enable ? "已启用" : "已停用"));
            impact = enable ? "员工将可以使用原岗位和已有权限登录。" : "该员工将无法登录，已有业务记录会保留。";
            if (!enable
                    && orgs.stream()
                            .anyMatch(
                                    o ->
                                            key(person).equals(str(o, "managerUserId"))
                                                    || manages(o,str(person,"positionId"))))
                impact += "该员工担任部门负责人，请核对审批交接。";
            confirmation = identity + "。";
            ok = enable ? "确认启用" : "确认停用";
            apply =
                    () ->
                            sys.updateUser(
                                    user,
                                    uid,
                                    new UserUpdate(
                                            str(person, "displayName"),
                                            (String) person.get("phone"),
                                            (String) person.get("email"),
                                            enable ? "ENABLED" : "DISABLED",
                                            null,
                                            ((Number) person.get("version")).intValue()));
        } else if (manager) {
            var target = org;
            if (key(person).equals(str(org, "managerUserId"))
                    && str(org, "managerPositionId").isEmpty() && (!(org.get("managerPositionIds") instanceof List<?> ids) || ids.isEmpty())) return Reply.say("该员工已经是部门负责人。");
            position = Long.valueOf(str(person, "positionId"));
            title = "设置部门负责人";
            changes.add(fact("部门", departmentLabel(org)));
            changes.add(change("负责人", leader(org), str(person, "displayName")));
            impact = "由所选员工个人负责，替换原负责人及负责人岗位设置，可能影响管理范围和后续审批。";
            confirmation = "将" + identity + "设为" + str(org, "orgName") + "负责人。";
            ok = "确认设置";
            apply =
                    () ->
                            sys.updateOrganization(
                                    user,
                                    idOf(target),
                                    new OrgSave(
                                            str(target, "orgName"),
                                            null,
                                            uid,
                                            null,
                                            (String) target.get("contactPhone"),
                                            (String) target.get("description"),
                                            str(target, "status"),
                                            ((Number) target.get("version")).intValue(),List.of()));
        } else {
            boolean access = tool.equals("staff_access");
            var allowedOrgs =
                    orgs.stream()
                            .filter(r -> yes(r.get("effectiveEnabled")))
                            .map(CardSupport::key)
                            .toList();
            var jobs =
                    sys
                            .listPositions(user, user.companyId(), org == null ? null : idOf(org))
                            .stream()
                            .filter(
                                    r ->
                                            "ENABLED".equals(r.get("status"))
                                                    && allowedOrgs.contains(str(r, "orgUnitId")))
                            .toList();
            if (!access && org == null && !arg("position").isBlank()) {
                var same =
                        jobs.stream()
                                .filter(
                                        r ->
                                                str(r, "orgUnitId").equals(str(person, "orgUnitId"))
                                                        && arg("position")
                                                                .equals(str(r, "positionName")))
                                .toList();
                if (!same.isEmpty()) jobs = same;
            }
            jobs = filter(jobs, "positionName", arg("position"));
            // A job title alone is not consent to transfer to another department.
            boolean outside =
                    !access
                            && org == null
                            && jobs.size() == 1
                            && !str(jobs.getFirst(), "orgUnitId").equals(str(person, "orgUnitId"));
            var job = selected(jobs, "_job", outside ? "" : arg("position"), "positionName");
            if (job == null)
                return choose(
                        "_job",
                        access ? "选择权限来源岗位" : "选择目标岗位",
                        options(jobs, StaffCards::jobLabel),
                        "没有找到匹配的在用岗位，请核对部门和岗位名称。");
            long jobId = idOf(job);
            position = jobId;
            if (access) {
                var permissions = sys.userPermissions(user, uid);
                var effective = idsOf(permissions.get("effectivePermissionIds"));
                var direct = idsOf(permissions.get("directPermissionIds"));
                var template = sys.positionPermissions(user, jobId);
                var added =
                        sys.listPermissions(user).stream()
                                .filter(
                                        r ->
                                                template.contains(idOf(r))
                                                        && !effective.contains(idOf(r)))
                                .toList();
                if (added.isEmpty()) return Reply.say("没有可追加的权限，当前岗位和权限保持不变。");
                if (added.stream()
                        .anyMatch(
                                p ->
                                        !str(p, "permissionCode")
                                                .matches(
                                                        "(?:crm(?!:sales-order(?:$|:))|oa)(:.*)?")))
                    return Reply.say("该岗位包含其他模块或管理权限，请在用户管理中逐项核对。本次没有授权。");
                title = "追加岗位权限";
                changes.add(fact("权限来源", jobLabel(job)));
                changes.add(
                        change(
                                "有效权限",
                                effective.size() + " 项",
                                (effective.size() + added.size()) + " 项"));
                changes.add(
                        fact(
                                "新增权限",
                                String.join(
                                        "、",
                                        added.stream()
                                                .map(r -> str(r, "permissionName"))
                                                .toList())));
                impact = "只追加上列个人权限，原岗位保持不变。来源岗位后续修改时，个人权限不会自动调整。";
                confirmation = "为" + identity + "追加" + jobLabel(job) + "的权限。";
                ok = "确认授权";
                added.forEach(r -> direct.add(idOf(r)));
                apply = () -> sys.replaceUserPermissions(user, uid, new UserPermissions(direct));
            } else {
                if (key(job).equals(str(person, "positionId"))) return Reply.say("该员工已在此岗位，无需调整。");
                title = "调整部门与岗位";
                changes.add(change("部门", str(person, "departmentName"), str(job, "orgName")));
                changes.add(change("岗位", str(person, "positionName"), str(job, "positionName")));
                var managed =
                        orgs.stream()
                                .filter(
                                        o ->
                                                key(person).equals(str(o, "managerUserId"))
                                                        && !str(job, "orgUnitId").equals(key(o)))
                                .toList();
                if (!managed.isEmpty()) return Reply.say("该员工仍是其他部门的指定负责人，请先完成负责人交接。");
                impact = "每人只有一个岗位，原岗位权限会被替换，个人额外权限保留。";
                if (orgs.stream().anyMatch(o -> manages(o,key(job))))
                    impact += "目标岗位也是部门负责人岗位。";
                confirmation = "将" + identity + "调至" + jobLabel(job) + "。";
                ok = "确认调岗";
                apply =
                        () ->
                                sys.replaceUserPosition(
                                        user, user.companyId(), uid, new UserPosition(jobId));
            }
        }
        var summary =
                impact
                        + changes.stream()
                                .map(
                                        f ->
                                                List.of(
                                                        f.get("label"),
                                                        f.getOrDefault("previous", ""),
                                                        f.get("value")))
                                .toList()
                                .toString();
        var stamp = sys.staffReview(user, uid, position, org == null ? null : idOf(org), submit);
        if (submit) {
            if (!stamp.equals(arg("_review")) || !summary.equals(arg("_changes"))) throw stale();
            apply.run();
            var receipt = new Cards("办理结果", Icon.employee, user.companyName());
            receipt.facts(
                    changes.stream()
                            .map(f -> fact(f.get("label").toString(), f.get("value")))
                            .toList());
            return receipt.receipt("已完成：" + title);
        }
        args.put("_review", stamp);
        args.put("_changes", summary);
        var c =
                new Cards(
                        tool.equals("staff_position") ? "核对调岗信息" : title,
                        Icon.employee,
                        user.companyName());
        c.facts(changes);
        c.notice(impact);
        c.review(title + "？", confirmation + impact, ok);
        return card(c);
    }

    private static List<Long> idsOf(Object values) {
        var ids = new ArrayList<Long>();
        if (values instanceof List<?> list)
            for (var value : list) ids.add(((Number) value).longValue());
        return ids;
    }

    private static List<Option> options(
            List<Map<String, Object>> rows, Function<Map<String, Object>, String> label) {
        return rows.stream().map(r -> opt(key(r), label.apply(r))).toList();
    }

    private static Map<String, Object> change(String label, String before, String after) {
        return Map.of(
                "label", label, "previous", before.isBlank() ? "未设置" : before, "value", after);
    }
}
