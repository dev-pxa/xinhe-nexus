package com.xinhe.nexus.management.ai;

import org.springframework.ai.chat.messages.*;

import java.util.*;
import java.util.regex.Pattern;

/** Model context is a bounded description. IDs and editable fields stay on the server. */
final class TurnContext {
    private static final Pattern RESUME =
            Pattern.compile(
                    "^(?:帮我|那就|现在|接着)?(?:继续|恢复|接着办|回到|接着填|接着弄)(?:一下)?(?:刚才|之前|上次|前面|刚刚)?的?(?:那|这)?(?:个|份|条|件)?(客户|计划|员工|用户|跟进|审批|请假|假|补卡)?(?:的)?(?:草稿|申请|表单|资料|事项|那件事|那个|办理)?(?:吧|了)?[。！!]?$");

    static String resumeDomain(String text) {
        String t = text.replaceFirst("^(?:(?:对了|行|好[了的]?|那就?|现在)[，, ]*)+", "");
        if (t.matches("(?:接着|继续)(?:刚才|刚刚|之前)(?:的)?那(?:个|件事|一条)[吧。！!]*")
                || t.matches(
                        "(?:刚刚|刚才|之前)的?那[个件]还没(?:弄|办|填|处理)完的事[，, ]*(?:接着|继续)(?:来|办|弄|处理)?[吧。！!]*"))
            return "";
        if (t.matches("(?:刚才|之前|前面)的?那[个家]客户[，, ]*(?:接着|继续)(?:弄|填|办)[吧。！!]*")) return "customer_create";
        if (t.matches("(?:回到|继续)(?:最开始|最早|一开始)的?那[个条项](?:安排|计划)[吧。！!]*")) return "plan_create";
        if (t.matches("(?:刚才那个)?客户[，, ]*接着填[吧。！!]*|继续填客户[吧。！!]*")) return "customer_";
        if (t.matches("(?:客户也?先放着[，, ]*)?(?:我想)?先?把刚才的计划(?:弄|办)完[吧。！!]*")) return "plan_";
        if (t.matches(
                "(?:请|帮我)?(?:再|重新)?(?:接着|继续|恢复|找回)(?:填|办|处理|弄)?(?:一下)?(?:刚才|刚刚|之前)?的?(?:那[份个条])?草稿[了吧。！!]*"))
            return "";
        var m = RESUME.matcher(t);
        if (!m.matches()) return null;
        return switch (Objects.toString(m.group(1), "")) {
            case "请假", "假" -> "oa_leave";
            case "补卡" -> "oa_correction";
            case "审批" -> "oa_review";
            case "客户" -> "customer_";
            case "计划" -> "plan_";
            case "员工", "用户" -> "user_";
            case "跟进" -> "follow_";
            default -> "";
        };
    }

    static String namedDraft(String text) {
        var m =
                Pattern.compile(
                                "^(?:再)?(?:切回|回到|换回|继续填)(?:刚才|之前|前面)?(?:的)?([^，。？！,"
                                        + " ]{2,32}?)(?:那家|那个|那份|的草稿|的资料)(?:吧)?[。！!]*$")
                        .matcher(text);
        return m.matches() && !m.group(1).matches("刚才|刚刚|之前|前面|上次") ? m.group(1) : null;
    }

    static boolean pause(String text) {
        return text.matches(
                "^(?:这个|这件事|这条|草稿)?(?:先)?(?:等等|不提交|暂停|放一放|放一下|放一边|搁一下|等等再办|存个草稿|保存草稿|晚点再填)(?:一下|吧)?[。！!]?$");
    }

    // Reject literal credentials before the first write or model call. Allow questions about
    // resetting a password and viewing token usage.
    private static final Pattern CREDENTIAL =
            Pattern.compile(
                    "(?iu)(?:(?:密码|口令|密钥|(?<![a-z0-9])(?:password|passwd|api[_ -]?key|(?:access[_ -]?)?token|cookie))"
                            + "[\\x22']?\\s*(?:[：:=]|是(?!什么|多少|否|哪|怎么|怎样)|为(?!什么)|设为|设置为|改为|改成)\\s*[\\x22']?[^\\s，。；,;\\x22']"
                            + "|(?:密码|口令|密钥|password|passwd|api[_ -]?key|token|bearer)\\s+[a-z0-9_./+=@!-]{4,}"
                            + "|(?:密码|口令)[a-z0-9_@!.-]{4,}|\\bsk-[a-z0-9_-]{12,})");

    static void checkMessage(String text) {
        if (CREDENTIAL.matcher(text).find())
            throw new IllegalArgumentException("请移除密码、密钥或登录凭证后再发送。新人请通过入职链接自行填写密码。");
    }

    static String mask(String text) {
        return text.replaceAll("(?<![0-9])([0-9]{3})[0-9]{3,5}([0-9]{4})(?![0-9])", "$1***$2")
                .replaceAll("(?i)(密码|口令|api[_ -]?key|token)\\s*[：:=是为]*\\s*[^，。\\s]+", "$1***");
    }

    static String describe(AiView.Draft d) {
        var info = new StringJoiner("，", "卡片 " + d.tool() + " ", "");
        for (var key :
                List.of(
                        "period",
                        "day",
                        "targetDate",
                        "completed",
                        "direction",
                        "member",
                        "department",
                        "sourceTeam",
                        "position",
                        "state",
                        "team",
                        "_ownerLabel",
                        "_categoryLabel",
                        "favorite",
                        "due",
                        "keyword",
                        "scope")) {
            String value = d.args().get(key);
            if (value != null && value.length() <= 80) info.add(key + "=" + value);
        }
        return info.toString();
    }

    static List<Message> bounded(List<Message> messages) {
        int left = 12000;
        int start = messages.size();
        while (start > 0) {
            int length = messages.get(start - 1).getText().length();
            if (length > left) break;
            left -= length;
            start--;
        }
        return new ArrayList<>(messages.subList(start, messages.size()));
    }
}
