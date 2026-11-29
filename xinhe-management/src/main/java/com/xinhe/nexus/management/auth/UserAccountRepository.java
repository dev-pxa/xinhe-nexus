package com.xinhe.nexus.management.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;

@Repository
public class UserAccountRepository {
    private final JdbcTemplate jdbcTemplate;
    private final String headquartersCode;

    public UserAccountRepository(JdbcTemplate jdbcTemplate,
                                 @Value("${xinhe.bootstrap.headquarters-code:XINHE}") String headquartersCode) {
        this.jdbcTemplate = jdbcTemplate;
        this.headquartersCode = headquartersCode;
    }

    public UserAccount findByUsername(String username) {
        List<UserAccount> users = jdbcTemplate.query(
                """
                SELECT id, username, password_hash, display_name, user_type, status,
                       must_change_password, login_failed_count, locked_until, auth_version
                FROM sys_user WHERE username = ? AND (username_login_enabled=1 OR username IN ('root','admin')) AND deleted_at IS NULL
                """, this::mapAccount, username);
        return users.isEmpty() ? null : users.get(0);
    }

    public List<UserAccount> findByPhone(String phone) {
        return jdbcTemplate.query("""
                SELECT id, username, password_hash, display_name, user_type, status,
                       must_change_password, login_failed_count, locked_until, auth_version
                FROM sys_user WHERE phone=? AND deleted_at IS NULL ORDER BY id
                """, this::mapAccount, phone);
    }

    public UserAccount findById(long id) {
        List<UserAccount> users = jdbcTemplate.query(
                """
                SELECT id, username, password_hash, display_name, user_type, status,
                       must_change_password, login_failed_count, locked_until, auth_version
                FROM sys_user WHERE id = ? AND deleted_at IS NULL
                """, this::mapAccount, id);
        return users.isEmpty() ? null : users.get(0);
    }

    public ManagementUser toManagementUser(UserAccount account) {
        return toManagementUser(account, null);
    }

    public ManagementUser toManagementUser(UserAccount account, Long companyId) {
        if ("PLATFORM_ADMIN".equals(account.userType())) {
            if (companyId != null) return null;
            return new ManagementUser(
                    account.id(), null, null, account.username(), account.displayName(),
                    List.of("PLATFORM_ADMIN"), List.of("*"),
                    account.mustChangePassword(), account.authVersion());
        }
        List<CompanyMembership> memberships = jdbcTemplate.query(
                """
                SELECT uc.company_id, c.company_name, c.company_code, uc.is_company_admin
                FROM sys_user_company uc
                JOIN sys_company c ON c.id = uc.company_id AND c.deleted_at IS NULL
                WHERE uc.user_id = ? AND uc.status = 'ENABLED' AND uc.deleted_at IS NULL
                  AND c.status = 'ENABLED' AND (? IS NULL OR uc.company_id = ?)
                ORDER BY uc.is_company_admin DESC, uc.id LIMIT 1
                """,
                (rs, rowNum) -> new CompanyMembership(
                        rs.getLong("company_id"), rs.getString("company_name"),
                        rs.getBoolean("is_company_admin"), rs.getString("company_code")), account.id(), companyId, companyId);
        if (memberships.isEmpty()) {
            return null;
        }
        CompanyMembership membership = memberships.get(0);
        List<String> roles = membership.companyAdmin()
                ? List.of("COMPANY_ADMIN") : List.of("COMPANY_USER");
        List<String> permissions = membership.companyAdmin()
                ? List.of("*")
                : jdbcTemplate.queryForList(
                        """
                        SELECT permission_code FROM (
                            SELECT p.permission_code
                            FROM sys_user_position up
                            JOIN sys_position pos ON pos.id = up.position_id
                                AND pos.company_id = up.company_id
                                AND pos.status = 'ENABLED' AND pos.deleted_at IS NULL
                            JOIN sys_position_permission pp ON pp.position_id = pos.id
                                AND pp.company_id = pos.company_id
                            JOIN sys_permission p ON p.id = pp.permission_id
                                AND p.status = 'ENABLED' AND p.deleted_at IS NULL
                            WHERE up.user_id = ? AND up.company_id = ?
                              AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                            UNION
                            SELECT p.permission_code
                            FROM sys_user_permission uperm
                            JOIN sys_permission p ON p.id = uperm.permission_id
                                AND p.status = 'ENABLED' AND p.deleted_at IS NULL
                            WHERE uperm.user_id = ? AND uperm.company_id = ?
                        ) effective_permissions
                        ORDER BY permission_code
                        """, String.class, account.id(), membership.companyId(), account.id(), membership.companyId());
        return new ManagementUser(
                account.id(), membership.companyId(), membership.companyName(),
                account.username(), account.displayName(), roles, permissions,
                account.mustChangePassword(), account.authVersion(),
                headquartersCode.equalsIgnoreCase(membership.companyCode()));
    }

    public List<SwitchAccount> switchAccounts(ManagementUser current) {
        if (current.companyId() == null) {
            return List.of(new SwitchAccount(current.id(), null, "平台管理", "平台管理员"));
        }
        return jdbcTemplate.query("""
                SELECT target.id, membership.company_id, company.company_name,
                       COALESCE(position.position_name, IF(membership.is_company_admin=1, '公司管理员', NULL)) AS position_name
                FROM sys_user source
                JOIN sys_user target ON (target.id=source.id OR target.account_link_id=source.account_link_id)
                    AND target.user_type='COMPANY_USER' AND target.status='ENABLED' AND target.deleted_at IS NULL
                JOIN sys_user_company membership ON membership.user_id=target.id
                    AND membership.status='ENABLED' AND membership.deleted_at IS NULL
                JOIN sys_company company ON company.id=membership.company_id
                    AND company.status='ENABLED' AND company.deleted_at IS NULL
                LEFT JOIN sys_user_position assignment ON assignment.user_id=target.id
                    AND assignment.company_id=membership.company_id AND assignment.status='ENABLED'
                    AND assignment.deleted_at IS NULL
                LEFT JOIN sys_position position ON position.id=assignment.position_id
                    AND position.company_id=membership.company_id AND position.status='ENABLED'
                    AND position.deleted_at IS NULL
                WHERE source.id=? AND source.auth_version=? AND source.status='ENABLED' AND source.deleted_at IS NULL
                    AND (target.id<>source.id OR membership.company_id=?)
                ORDER BY (target.id=source.id) DESC, company.company_name, target.id
                """, (rs, row) -> new SwitchAccount(rs.getLong("id"), rs.getLong("company_id"),
                rs.getString("company_name"), rs.getString("position_name")),
                current.id(), current.authVersion(), current.companyId());
    }

    /** All active memberships of this identity, including legacy multi-company user records. */
    public List<ManagementUser> approvalAccounts(ManagementUser current) {
        if (current.companyId() == null) return List.of();
        var memberships = jdbcTemplate.query("""
                SELECT DISTINCT t.id, m.company_id FROM sys_user s
                JOIN sys_user t ON (t.id=s.id OR t.account_link_id=s.account_link_id)
                JOIN sys_user_company m ON m.user_id=t.id AND m.status='ENABLED' AND m.deleted_at IS NULL
                JOIN sys_company c ON c.id=m.company_id AND c.status='ENABLED' AND c.deleted_at IS NULL
                WHERE s.id=? AND s.auth_version=? AND s.status='ENABLED' AND s.deleted_at IS NULL
                AND t.user_type='COMPANY_USER' AND t.status='ENABLED' AND t.deleted_at IS NULL
                ORDER BY m.company_id,t.id
                """, (rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)}, current.id(), current.authVersion());
        return memberships.stream().map(key -> {
            var account = findById(key[0]);
            return account == null ? null : toManagementUser(account, key[1]);
        }).filter(java.util.Objects::nonNull).toList();
    }

    public boolean canSwitch(ManagementUser source, ManagementUser target) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM sys_user source JOIN sys_user target ON target.id=?
                    JOIN sys_user_company membership ON membership.user_id=target.id
                        AND membership.company_id=? AND membership.status='ENABLED' AND membership.deleted_at IS NULL
                    JOIN sys_company company ON company.id=membership.company_id
                        AND company.status='ENABLED' AND company.deleted_at IS NULL
                    WHERE source.id=? AND source.auth_version=? AND target.auth_version=?
                      AND source.user_type='COMPANY_USER' AND target.user_type='COMPANY_USER'
                      AND source.status='ENABLED' AND target.status='ENABLED'
                      AND source.deleted_at IS NULL AND target.deleted_at IS NULL
                      AND source.account_link_id=target.account_link_id
                )
                """, Boolean.class, target.id(), target.companyId(), source.id(), source.authVersion(), target.authVersion()));
    }

    public record SwitchAccount(long accountId, Long companyId, String companyName, String positionName) {
    }

    public void recordLoginSuccess(long id) {
        jdbcTemplate.update(
                "UPDATE sys_user SET login_failed_count = 0, locked_until = NULL, last_login_at = NOW() WHERE id = ?",
                id);
    }

    public void recordLoginFailure(long id) {
        jdbcTemplate.update("UPDATE sys_user SET login_failed_count = login_failed_count + 1 WHERE id = ?", id);
    }

    @Transactional
    public boolean updatePassword(long id, String currentHash, String passwordHash) {
        UserPhone.lock(jdbcTemplate);
        return jdbcTemplate.update(
                """
                UPDATE sys_user
                SET password_hash = ?, must_change_password = 0, password_changed_at = NOW(),
                    auth_version = auth_version + 1, version = version + 1
                WHERE deleted_at IS NULL AND id IN (
                    SELECT account_id FROM (
                        SELECT peer.id AS account_id FROM sys_user source JOIN sys_user peer
                            ON peer.id=source.id OR (peer.account_link_id=source.account_link_id AND peer.phone=source.phone)
                        WHERE source.id=? AND source.password_hash=? AND source.deleted_at IS NULL
                    ) accounts
                )
                """, passwordHash, id, currentHash) > 0;
    }

    public PersonalProfile findProfile(long id) {
        List<PersonalProfile> profiles = jdbcTemplate.query(
                """
                SELECT u.display_name, u.phone, u.email,
                       EXISTS(SELECT 1 FROM sys_user peer WHERE peer.phone=u.phone
                           AND peer.id<>u.id AND peer.deleted_at IS NULL) AS phone_locked
                FROM sys_user u WHERE u.id = ? AND u.deleted_at IS NULL
                """,
                (rs, rowNum) -> new PersonalProfile(
                        null, rs.getString("display_name"),
                        rs.getString("phone"), rs.getString("email"), rs.getBoolean("phone_locked")), id);
        return profiles.isEmpty() ? null : profiles.get(0);
    }

    @Transactional
    public void updateProfile(long id, String displayName, String phone, String email) {
        phone = UserPhone.validate(jdbcTemplate, phone, id);
        jdbcTemplate.update(
                """
                UPDATE sys_user
                SET auth_version=auth_version+IF(phone <=> ?, 0, 1),
                    display_name = ?, phone = ?, email = ?, version = version + 1,
                    updated_by = ?, updated_at = NOW()
                WHERE id = ? AND deleted_at IS NULL
                """, phone, displayName, phone, email, id, id);
        // 账号基础资料与人员档案中的同名字段保持同一事务内同步。
        jdbcTemplate.update(
                """
                UPDATE hr_employee_profile
                SET candidate_name = ?, phone = ?, email = ?, updated_at = NOW()
                WHERE user_id = ? AND deleted_at IS NULL
                """, displayName, phone, email, id);
    }

    private UserAccount mapAccount(ResultSet rs, int rowNum) throws SQLException {
        return new UserAccount(
                rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"),
                rs.getString("display_name"), rs.getString("user_type"), rs.getString("status"),
                rs.getBoolean("must_change_password"), rs.getInt("login_failed_count"),
                rs.getTimestamp("locked_until") == null ? null : rs.getTimestamp("locked_until").toLocalDateTime(),
                rs.getLong("auth_version"));
    }

    private record CompanyMembership(long companyId, String companyName, boolean companyAdmin, String companyCode) {
    }
}
