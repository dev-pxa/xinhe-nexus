package com.xinhe.nexus.management.ai;

import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.Pattern;

/** Short corrections apply only to a pending daily creation, never to a persisted plan. */
final class PlanDraftChanges {
    private static final String PERIOD = "上午|早上|一早|下午|中午|晚上";
    private static final Pattern DATE = Pattern.compile(
            "^(?:(?:哦?不对|算了|改一下)[，, ]*)?(?:[今明后]天我?(?:要开会|没空|有事|来不及)[，, ]+)?"
            + "(?:还是|改成|改到|换到|挪到)?(今天|明天|后天|周[一二三四五六日天])(" + PERIOD + ")?"
            + "(?:再?去|吧)?(?:[，, ]+[今明后]天(?:估计|可能)?(?:来不及|有事|没空))?$");
    private static final Pattern TIME = Pattern.compile(
            "^(?:时间也?改一下[，, ]*|[他她我]|那就|改成|改到|换成)?(" + PERIOD + ")?"
            + "([一二两三四五六七八九十]|1[0-9]|2[0-3]|[0-9])?点?(?:再去|才有空|有空|吧)?$");
    private static final Pattern PREFIX = Pattern.compile(
            "^(?:今天|明天|后天|周[一二三四五六日天]|明儿)?(明早|" + PERIOD + ")?(?:[零一二两三四五六七八九十0-9]+点半?|[0-9]{1,2}:[0-9]{2})?");
    private static final Pattern QUANTITY = Pattern.compile(
            "^(?:不对[，, ]*|数量)?(?:是|改成|改为)([一二两三四五六七八九十百0-9]+)(箱|件|份|套|个|包)$");
    private static final Pattern PLACE = Pattern.compile(
            "^(?:仓库|地点|地址)(?:搞错了|错了|改了)[，, ]*(?:改去|去|换成)([一-龥]{1,6}仓(?:库)?)$");

    static String weekday(String label, LocalDate today) {
        int number = 1 + "一二三四五六日".indexOf(label.replace('天','日').charAt(1));
        return today.with(TemporalAdjusters.nextOrSame(DayOfWeek.of(number))).toString();
    }

    static Map<String, String> revise(AiView.Draft draft, String input, LocalDate today) {
        if (draft == null || !draft.tool().equals("plan_create") || draft.flow() != null
                || !"daily".equals(draft.args().get("period")) || input.length() > 120) return null;
        String q = input.strip().replaceFirst("[。？！!?]+$", "");
        var a = new LinkedHashMap<>(draft.args());
        var date = DATE.matcher(q);
        var time = TIME.matcher(q);
        var count = QUANTITY.matcher(q);
        var place = PLACE.matcher(q);
        var partner = Pattern.compile("^(?:让|叫)([一-龥]{2,4})跟我一起(?:去)?$").matcher(q);
        if ((date.matches() || time.matches()) && input.matches(".*[?？]$")) return null;
        if (date.matches() || time.matches() && (time.group(1) != null || q.contains("点") && time.group(2) != null)) {
            boolean changeDay = date.matches();
            if (changeDay) {
                var label = date.group(1);
                a.put("day", label.startsWith("周")
                        ? weekday(label,today)
                        : TaskPlanner.day(label, today));
            }
            String period = changeDay ? date.group(2) : time.group(1);
            String hour = changeDay ? null : time.group(2);
            String previous = a.getOrDefault("name", "") + a.getOrDefault("content", "");
            if (hour != null) {
                int h = Character.isDigit(hour.charAt(0)) ? Integer.parseInt(hour)
                        : 1 + "一二三四五六七八九十".indexOf(hour.replace('两','二'));
                if (period == null && previous.matches(".*(?:下午|晚上|中午).*")) period = "下午";
                if (h < 12 && Set.of("下午","晚上","中午").contains(Objects.toString(period,""))) h += 12;
                period = String.format(Locale.ROOT, "%02d:00", h);
            }
            for (String k : List.of("name","content")) {
                String v = a.get(k);
                if (v == null) continue;
                var prefix = PREFIX.matcher(v);
                if (!prefix.find()) continue;
                String value = period == null
                        ? prefix.group().replaceFirst("^明早", "早上").replaceFirst("^(?:今天|明天|后天|周[一二三四五六日天]|明儿)", "")
                        : period;
                a.put(k, value + v.substring(prefix.end()));
            }
        } else if (count.matches() || place.matches()) {
            var pattern = count.matches()
                    ? Pattern.compile("[一二两三四五六七八九十百0-9]+" + count.group(2))
                    : Pattern.compile("(?<=去|到|往)[一-龥]{1,6}?仓库?");
            var replacement = count.matches() ? count.group(1) + count.group(2) : place.group(1);
            var old = new HashSet<String>();
            for (String k : List.of("name","content"))
                pattern.matcher(a.getOrDefault(k, "")).results().forEach(m -> old.add(m.group()));
            if (old.size() != 1) return null;
            for (String k : List.of("name","content"))
                a.computeIfPresent(k, (key,v) -> v.replace(old.iterator().next(), replacement));
        } else if (partner.matches()) {
            a.put("collaborator", partner.group(1));
        } else if (q.matches("(?:算了[，, ]*)?(?:[他她]不用去了[，, ]*)?(?:还是)?我(?:自己)?去")) {
            a.remove("assignee");
            a.remove("collaborator");
        } else if (q.matches("不用叫别人|不用协助人了|取消协助人")) {
            a.remove("collaborator");
        } else if (q.endsWith("不用带") && ("带" + q.substring(0,q.length()-3)).equals(a.get("remark"))) {
            a.remove("remark");
        } else if (!q.matches("(?:给我)?(?:看看|看下)(?:现在|刚才)?(?:的草稿|怎么写的|怎么安排的)|(?:刚才)?说的是哪天(?:来着)?|[^，,]{1,8}照拿[，, ]*客户别换")) {
            return null;
        }
        return a;
    }
}
