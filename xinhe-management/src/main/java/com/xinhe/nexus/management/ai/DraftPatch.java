package com.xinhe.nexus.management.ai;

import java.util.*;
import java.util.regex.Pattern;

/** A missing field has no effect. Destructive deltas require explicit user intent. */
record DraftPatch(String field, Op op, String value) {
    enum Op {
        APPEND,
        REMOVE_SENTENCE,
        CLEAR
    }

    static final Pattern ADD =
            Pattern.compile(
                    "^(?:把)?(地址|备注|内容)?(?:的)?(?:后面|末尾|最后)?(?:再)?(?:加|补|添|写|追加)(?:上一句|上|个|一句话?|一条)?[，,：:"
                        + " ]*(.+)$");
    static final Pattern DROP =
            Pattern.compile(
                    "^(.{1,24}?)(?:不用带|不用写|不要|不需要|不用|不用提)了?[，,"
                            + " ]*(?:把)?那(?:一)?句(?:话)?(?:去掉|删掉|删除)$");
    static final Pattern CLEAR =
            Pattern.compile("^(?:把)?(备注|内容|地址)(?:都|全部|全)?(?:清空|清掉|删掉|删除|不要了|留空)$");

    static String key(String label) {
        return switch (label) {
            case "地址" -> "address";
            case "内容" -> "content";
            default -> "remark";
        };
    }

    static DraftPatch parse(Map<String, String> fields, String text) {
        var q = text.strip().replaceFirst("^(?:算了|对了|等等)[，, ]*", "").replaceFirst("吧?[。！!]*$", "");
        var clear = CLEAR.matcher(q);
        if (clear.matches()) return new DraftPatch(key(clear.group(1)), Op.CLEAR, "");
        var add = ADD.matcher(q);
        if (add.matches()
                && (add.group(1) != null
                        || q.matches("^(?:再)?(?:加|补|添|写)一句.*") && fields.containsKey("remark")))
            return new DraftPatch(
                    key(Objects.toString(add.group(1), "备注")), Op.APPEND, add.group(2));
        var drop = DROP.matcher(q);
        if (drop.matches() && fields.containsKey("remark"))
            return new DraftPatch("remark", Op.REMOVE_SENTENCE, drop.group(1));
        return null;
    }

    Map<String, String> apply(Map<String, String> old) {
        var out = new LinkedHashMap<>(old);
        var before = old.getOrDefault(field, "");
        switch (op) {
            case CLEAR -> out.remove(field);
            case APPEND ->
                    out.put(
                            field,
                            before
                                    + (before.isBlank() || field.equals("address") ? "" : "，")
                                    + value);
            case REMOVE_SENTENCE -> {
                var phrases = new ArrayList<>(Arrays.asList(before.split("[，,。；;]")));
                if (phrases.stream().filter(s -> s.contains(value)).count() != 1) return null;
                phrases.removeIf(s -> s.contains(value));
                if (phrases.isEmpty()) out.remove(field);
                else out.put(field, String.join("，", phrases));
            }
        }
        return out;
    }
}
