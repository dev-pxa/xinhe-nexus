package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.management.service.ManagementException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/** All account phone writes share a transaction lock, including writes for different companies. */
public final class UserPhone {
    private UserPhone() {}

    public static boolean isMobile(String value) {
        return value != null && value.matches("^1[3-9][0-9]{9}$");
    }

    public static void lock(JdbcTemplate db) {
        db.queryForList("SELECT id FROM sys_user_phone_guard WHERE id=1 FOR UPDATE");
    }

    public static String normalize(String value) {
        String phone = value == null ? "" : value.strip();
        if (!isMobile(phone)) throw new IllegalArgumentException("手机号格式不正确，请填写11位大陆手机号");
        return phone;
    }

    public static String validate(JdbcTemplate db, String value, Long userId) {
        lock(db);
        String phone = value == null || value.isBlank() ? null : normalize(value);
        if (userId != null) {
            var current = db.query("SELECT phone FROM sys_user WHERE id=? AND deleted_at IS NULL FOR UPDATE",
                    (rs, row) -> rs.getString("phone"), userId);
            if (!current.isEmpty()) {
                String oldPhone = current.getFirst();
                if (java.util.Objects.equals(oldPhone, phone)) return phone;
                if (oldPhone != null && hasOtherAccount(db, oldPhone, userId)) {
                    throw new ManagementException(HttpStatus.CONFLICT, "跨公司账号的登录手机号请联系平台管理员修改");
                }
                if (phone == null) throw new IllegalArgumentException("请输入手机号");
            }
        }
        if (phone != null && hasOtherAccount(db, phone, userId)) {
            throw new ManagementException(HttpStatus.CONFLICT, "该手机号已存在。如需添加任职公司，请联系平台管理员。");
        }
        return phone;
    }

    public static boolean hasOtherAccount(JdbcTemplate db, String phone, Long userId) {
        return !db.queryForList("""
                SELECT id FROM sys_user
                WHERE phone=? AND deleted_at IS NULL AND (? IS NULL OR id<>?) FOR UPDATE
                """, phone, userId, userId).isEmpty();
    }
}
