package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
class FeishuBindings {
    private final JdbcTemplate db;
    private final FeishuOAuth provider;
    private final UserAccountRepository accounts;

    FeishuBindings(JdbcTemplate db, FeishuOAuth provider, UserAccountRepository accounts) {
        this.db = db;
        this.provider = provider;
        this.accounts = accounts;
    }

    List<ManagementUser> choices(FeishuOAuth.Identity subject) {
        if (!subject.openId().isBlank()) {
            try {
                db.update(
                        """
                        UPDATE sys_feishu_identity SET feishu_user_id=?, app_id=NULL, open_id=NULL
                        WHERE tenant_key=? AND feishu_user_id IS NULL AND app_id=? AND open_id=?
                        """,
                        subject.userId(),
                        provider.tenant,
                        provider.appId,
                        subject.openId());
            } catch (DuplicateKeyException conflict) {
                throw new ManagementException(HttpStatus.CONFLICT, "新旧飞书绑定冲突，请联系平台管理员核实");
            }
        }
        var ids =
                db.queryForList(
                        "SELECT user_id FROM sys_feishu_identity WHERE tenant_key=? AND"
                            + " feishu_user_id=?",
                        Long.class,
                        provider.tenant,
                        subject.userId());
        if (ids.isEmpty()) return List.of();
        var account = accounts.findById(ids.getFirst());
        if (account == null || !"ENABLED".equals(account.status())) throw denied("账号已停用，请联系平台管理员");
        var user = accounts.toManagementUser(account);
        if (user == null) throw denied("暂无可访问的公司，请联系平台管理员");
        var choices = user.companyId() == null ? List.of(user) : accounts.approvalAccounts(user);
        if (choices.isEmpty()) throw denied("暂无可访问的公司，请联系平台管理员");
        return choices;
    }

    @Transactional
    public void bind(FeishuOAuth.Identity identity, long accountId, long version) {
        var account = accounts.findById(accountId);
        if (account == null
                || !"ENABLED".equals(account.status())
                || account.authVersion() != version) throw denied("账号状态已变更，请重新验证");
        var user = accounts.toManagementUser(account);
        if (user == null) throw denied("暂无可访问的公司");
        try {
            int changed =
                    db.update(
                            """
INSERT INTO sys_feishu_identity(tenant_key,feishu_user_id,feishu_name,user_id,identity_group)
SELECT ?,?,?,id,COALESCE(account_link_id,id) FROM sys_user
WHERE id=? AND status='ENABLED' AND deleted_at IS NULL AND auth_version=?
""",
                            provider.tenant,
                            identity.userId(),
                            identity.name(),
                            user.id(),
                            user.authVersion());
            if (changed != 1) throw denied("账号状态已变更，请重新验证");
            audit(user, "BIND", user.id());
        } catch (DuplicateKeyException ex) {
            throw new ManagementException(HttpStatus.CONFLICT, "飞书身份或芯河账号已绑定，请联系平台管理员核实");
        }
    }

    private static ManagementException denied(String message) {
        return new ManagementException(HttpStatus.FORBIDDEN, message);
    }

    private void admin(ManagementUser actor) {
        if (!actor.roles().contains("PLATFORM_ADMIN")) throw denied("仅平台管理员可管理飞书绑定");
    }

    Map<String, Object> search(ManagementUser actor, String keyword, String status, int page) {
        admin(actor);
        String from =
                """
 FROM sys_user u LEFT JOIN (
    SELECT i.*,a.account_link_id AS current_group FROM sys_feishu_identity i
    JOIN sys_user a ON a.id=i.user_id WHERE i.tenant_key=?
 ) b ON (b.user_id=u.id OR b.current_group=u.account_link_id)
 WHERE (u.deleted_at IS NULL OR b.id IS NOT NULL)
 AND (u.username LIKE ? OR u.phone LIKE ? OR u.display_name LIKE ? OR b.feishu_name LIKE ?)
""";
        from +=
                switch (status) {
                    case "bound" -> " AND b.id IS NOT NULL";
                    case "unbound" -> " AND b.id IS NULL";
                    default -> "";
                };
        String q = "%" + keyword.strip() + "%";
        long total =
                db.queryForObject(
                        "SELECT COUNT(*)" + from, Long.class, provider.tenant, q, q, q, q);
        var rows =
                db.queryForList(
                        """
SELECT u.id,COALESCE(u.username,u.phone) AS username,u.display_name AS name,b.id AS bindingId,b.feishu_name AS feishuName,
    RIGHT(COALESCE(b.feishu_user_id,b.open_id),6) AS identitySuffix,DATE_FORMAT(b.bound_at,'%Y-%m-%d %H:%i') AS boundAt,
    (SELECT GROUP_CONCAT(DISTINCT c.company_name ORDER BY c.company_name SEPARATOR '、')
     FROM sys_user peer JOIN sys_user_company m ON m.user_id=peer.id
     JOIN sys_company c ON c.id=m.company_id WHERE (peer.id=u.id OR peer.account_link_id=u.account_link_id)
       AND peer.deleted_at IS NULL AND peer.status='ENABLED' AND m.deleted_at IS NULL AND m.status='ENABLED'
       AND c.deleted_at IS NULL AND c.status='ENABLED') AS companies
"""
                                + from
                                + " ORDER BY u.id LIMIT 25 OFFSET ?",
                        provider.tenant,
                        q,
                        q,
                        q,
                        q,
                        25L * (Math.max(page, 1) - 1));
        return Map.of("total", total, "rows", rows);
    }

    @Transactional
    public void unlink(ManagementUser actor, long bindingId) {
        admin(actor);
        var ids =
                db.queryForList(
                        "SELECT user_id FROM sys_feishu_identity WHERE id=? AND"
                                + " tenant_key=? FOR UPDATE",
                        Long.class,
                        bindingId,
                        provider.tenant);
        if (ids.isEmpty()) throw new ManagementException(HttpStatus.CONFLICT, "绑定记录已变更，请刷新列表");
        db.update("DELETE FROM sys_feishu_identity WHERE id=?", bindingId);
        audit(actor, "UNBIND", ids.getFirst());
    }

    private void audit(ManagementUser actor, String action, long accountId) {
        db.update(
                "INSERT INTO"
                    + " sys_operation_log(company_id,user_id,username,module_code,operation_type,target_type,target_id)"
                    + " VALUES(?,?,?,'SYSTEM',?,'FEISHU_BINDING',?)",
                actor.companyId(),
                actor.id(),
                actor.username() == null ? String.valueOf(actor.id()) : actor.username(),
                action,
                String.valueOf(accountId));
    }
}
