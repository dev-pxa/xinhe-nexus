package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** All changes run in the document's existing transaction. */
public final class ApprovalCopies {
    private ApprovalCopies() {}

    static final String MEMBERS = """
        FROM sys_user u JOIN sys_user_company m ON m.user_id=u.id
        JOIN sys_user a ON a.id=:owner
        WHERE m.company_id=:company AND m.deleted_at IS NULL AND m.status='ENABLED'
          AND u.user_type='COMPANY_USER' AND u.status='ENABLED' AND u.deleted_at IS NULL
          AND u.id<>a.id AND (u.account_link_id IS NULL OR a.account_link_id IS NULL
                              OR u.account_link_id<>a.account_link_id)
        """;

    public static List<Long> ids(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) throw invalid();
        Set<Long> ids = new LinkedHashSet<>();
        for (Object value : list) {
            if (!(value instanceof Long || value instanceof Integer)) throw invalid();
            ids.add(((Number)value).longValue());
        }
        return List.copyOf(ids);
    }

    private static ManagementException invalid() {
        return new ManagementException(HttpStatus.BAD_REQUEST, "抄送人无效，请重新选择本公司其他在职人员");
    }

    public static List<String> validate(JdbcTemplate db, ManagementUser actor, List<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.stream().anyMatch(Objects::isNull)) throw invalid();
        var rows = new NamedParameterJdbcTemplate(db).queryForList(
                "SELECT u.display_name, u.account_link_id " + MEMBERS + " AND u.id IN (:ids) ORDER BY u.id",
                Map.of("company",actor.companyId(),"owner",actor.id(),"ids",ids));
        if (rows.size()!=new HashSet<>(ids).size()) throw invalid();
        Set<Object> links = new HashSet<>();
        for (var row:rows) {
            Object group = row.get("account_link_id");
            if (group != null && !links.add(group)) throw invalid();
        }
        return rows.stream().map(r -> (String)r.get("display_name")).toList();
    }

    static List<Long> selected(JdbcTemplate db, long company, String kind, long id) {
        return db.queryForList("""
                SELECT recipient FROM approval_cc_recipient
                WHERE company_id=? AND kind=? AND document_id=? AND active=1 ORDER BY recipient
                """,Long.class, company,kind,id);
    }

    static List<String> names(JdbcTemplate db, long company, String kind, long id) {
        return db.queryForList("""
                SELECT u.display_name FROM approval_cc_recipient r JOIN sys_user u ON u.id=r.recipient
                WHERE r.company_id=? AND r.kind=? AND r.document_id=? AND r.active=1 ORDER BY r.recipient
                """,String.class,company,kind,id);
    }

    static List<Map<String,Object>> withRecipients(JdbcTemplate db, ManagementUser user, String kind,
                                                     List<Map<String,Object>> documents) {
        if (documents.isEmpty()) return documents;
        var groups=new HashMap<Long,List<Map<String,Object>>>();
        for (var row:db.queryForList("""
                SELECT r.document_id,r.recipient,u.display_name FROM approval_cc_recipient r
                JOIN sys_user u ON u.id=r.recipient
                WHERE r.company_id=? AND r.kind=? AND r.applicant=? AND r.active=1 ORDER BY r.recipient
                """,user.companyId(),kind,user.id())) {
            groups.computeIfAbsent(((Number)row.get("document_id")).longValue(),unused->new ArrayList<>()).add(row);
        }
        for (var doc:documents) {
            var rows=groups.get(((Number)doc.get("id")).longValue());
            if (rows==null) continue;
            doc.put("ccUserIds",rows.stream().map(row->row.get("recipient")).toList());
            doc.put("ccNames",rows.stream().map(row->row.get("display_name")).toList());
        }
        return documents;
    }

    static void save(JdbcTemplate db, ManagementUser actor, String kind, long id, int revision, List<Long> requested) {
        long company = actor.companyId();
        var ids = requested == null ? selected(db,company,kind,id) : requested;
        validate(db,actor,ids);
        db.update("""
                UPDATE approval_cc_recipient SET active=0 WHERE company_id=? AND kind=? AND document_id=?
                AND active=1 AND status='SELECTED' AND revision<>?
                """,company,kind,id,revision);
        db.update("""
                DELETE FROM approval_cc_recipient WHERE company_id=? AND kind=? AND document_id=?
                AND revision=? AND status='SELECTED'
                """,company,kind,id,revision);
        for (Long to:new LinkedHashSet<>(ids))
            db.update("""
                    INSERT INTO approval_cc_recipient(company_id,kind,document_id,revision,recipient,applicant)
                    VALUES(?,?,?,?,?,?)
                    """,company,kind,id,revision,to,actor.id());
    }

    static void approved(JdbcTemplate db, long company, String kind, long id) {
        db.update("""
                UPDATE approval_cc_recipient r JOIN sys_company c ON c.id=r.company_id
                SET r.status=IF(c.approval_feishu_reminders,'READY','DISABLED'),
                    r.approved_at=NOW(3),r.next_attempt=NOW(3)
                WHERE r.company_id=? AND r.kind=? AND r.document_id=? AND r.active=1 AND r.status='SELECTED'
                """,company,kind,id);
    }
}
