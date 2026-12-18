package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/ai/usage")
class UsageController {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;

    UsageController(JdbcTemplate db) {
        this.db = db;
        this.sql = new NamedParameterJdbcTemplate(db);
    }

    record Filter(
            LocalDate from,
            LocalDate to,
            Long company,
            Long dept,
            Long employee,
            List<String> actions,
            String model,
            String device,
            String result,
            String issue,
            Boolean retry,
            boolean requests,
            int page,
            boolean hourly) {}

    record Limit(long company, BigDecimal amount, int warning) {}

    private static Long scope(ManagementUser u, Long requested) {
        if (!u.mustChangePassword()) {
            if (u.roles().contains("PLATFORM_ADMIN")) return requested;
            if (u.roles().contains("COMPANY_ADMIN")
                    && u.companyId() != null
                    && u.companyId() > 0
                    && (requested == null || requested.equals(u.companyId()))) return u.companyId();
        }
        throw new ManagementException(HttpStatus.FORBIDDEN, "无权查看此范围的用量");
    }

    // Model identity follows the usage snapshot. Price-only revisions share the same model.
    private static final String MODEL_KEY = "SHA2(JSON_ARRAY(profile_id,provider,model_name),256)";
    private static final String MODEL_LABEL = "CONCAT(provider,' · ',model_name)";
    private static final String TOTAL =
            """
COUNT(*) requests, COUNT(DISTINCT run_id) turns, COUNT(DISTINCT task_id) jobs, COUNT(DISTINCT company_id,user_id) people,
SUM(input_tokens) inputTokens,SUM(output_tokens) outputTokens,SUM(cache_tokens) cached,
SUM(IF(cache_tokens IS NULL,NULL,input_tokens)) cacheBase,
COUNT(cache_tokens) cacheKnown,COUNT(IF(cache_tokens>0,1,NULL)) hits,
SUM(fee) fee,SUM(savings) savings,COUNT(*)-COUNT(fee) unpriced,
COUNT(*)-COUNT(input_tokens+output_tokens) missing,SUM(result='成功') successes,
SUM(retry) retries, SUM(duration_ms) duration,
COALESCE(SUM(COALESCE(input_tokens,0)+COALESCE(output_tokens,0)),0) tokens
""";
    // Keep transport success separate from metering quality. A request has at most one
    // primary issue, even if a failed request also has no usage or fee.
    private static final String ISSUE =
            """
CASE WHEN result='超时' THEN '请求超时'
     WHEN result<>'成功' THEN result
     WHEN input_tokens IS NULL AND output_tokens IS NULL THEN '模型未返回 Token'
     WHEN input_tokens IS NULL OR output_tokens IS NULL THEN 'Token 用量不完整'
     WHEN cache_tokens IS NULL THEN '缓存用量缺失或异常'
     WHEN fee IS NULL THEN '费用无法核算'
END
""";
    private static final String DETAIL =
            """
id,task_id task,run_id run,DATE_FORMAT(occurred,'%Y-%m-%d %H:%i:%s') moment,
company_name company,dept_name dept,user_name employee,action_name actionName,device,
model_name model,provider,revision,input_price inputPrice,output_price outputPrice,cache_price cachePrice,
input_tokens inputTokens,output_tokens outputTokens,cache_tokens cached,fee,savings,duration_ms duration,result,retry,
""" + ISSUE + " AS issue";

    private final class Query {
        final Map<String, Object> args = new HashMap<>();
        String where = " FROM ai_usage WHERE occurred>=:start AND occurred<:end";

        Query(LocalDate start, LocalDate end, Long company) {
            args.put("start", start.atStartOfDay());
            args.put("end", end.plusDays(1).atStartOfDay());
            eq("company_id", company);
        }

        void eq(String column, Object v) {
            if (v == null || "".equals(v)) return;
            args.put(column, v);
            where += " AND " + column + "=:" + column;
        }

        List<Map<String, Object>> group(String column, String name) {
            return sql.queryForList(
                    "SELECT "
                            + column
                            + " id,MAX("
                            + name
                            + ") label,"
                            + TOTAL
                            + where
                            + " GROUP BY "
                            + column
                            + " ORDER BY tokens DESC,id",
                    args);
        }

        List<Map<String, Object>> options(String column, String name) {
            return sql.queryForList(
                    "SELECT "
                            + column
                            + " id,MAX("
                            + name
                            + ") label"
                            + where
                            + " GROUP BY "
                            + column
                            + " ORDER BY label,id",
                    args);
        }

        Map<String, Object> total() {
            return sql.queryForMap("SELECT " + TOTAL + where, args);
        }
    }

    @SuppressWarnings("unchecked")
    private void identifyDuplicates(Map<String, Object> result, String key) {
        var rows = (List<Map<String, Object>>) result.get(key);
        var names = new HashSet<String>();
        var duplicates = new HashSet<String>();
        for (var row : rows) {
            String label = row.get("label").toString();
            if (!names.add(label)) duplicates.add(label);
        }
        for (var row : rows)
            if (duplicates.contains(row.get("label"))) {
                String id = String.valueOf(row.get("id"));
                if (key.equals("models") || key.equals("modelStats")) id = id.substring(0, Math.min(8, id.length()));
                row.put("label", row.get("label") + " · " + id);
            }
    }

    @PostMapping
    @Transactional(readOnly = true)
    ApiResponse<?> overview(
            @RequestAttribute("currentUser") ManagementUser u, @RequestBody Filter f) {
        Long company = scope(u, f.company());
        if (f.from() == null
                || f.to() == null
                || f.to().isBefore(f.from())
                || f.to().isAfter(f.from().plusDays(365))
                || f.page() < 0
                || f.page() > 1000000
                || company == null && (f.dept() != null || f.employee() != null))
            throw new IllegalArgumentException("请选择公司及一年以内的有效日期");
        var out = new LinkedHashMap<String, Object>();
        boolean platform = u.roles().contains("PLATFORM_ADMIN");
        out.put("platform", platform);
        out.put("scope", company);
        var q = new Query(f.from(), f.to(), company);
        if (platform)
            out.put(
                    "companies",
                    db.queryForList(
                            """
SELECT id,company_name COLLATE utf8mb4_unicode_ci label FROM sys_company WHERE deleted_at IS NULL
UNION SELECT company_id,MAX(company_name) FROM ai_usage WHERE company_id NOT IN
  (SELECT id FROM sys_company WHERE deleted_at IS NULL) GROUP BY company_id ORDER BY label
"""));
        else out.put("companies", List.of(Map.of("id", company, "label", u.companyName())));
        out.put("departments", company == null ? List.of() : q.options("dept_id", "dept_name"));
        q.eq("dept_id", f.dept());
        out.put("employees", company == null ? List.of() : q.options("user_id", "user_name"));
        q.eq("user_id", f.employee());
        out.put("actions", q.options("action_name", "action_name"));
        out.put("models", q.options(MODEL_KEY, MODEL_LABEL));
        if (f.actions() != null && !f.actions().isEmpty()) {
            q.where += " AND action_name IN (:actions)";
            q.args.put("actions", f.actions());
        }
        if (f.model() != null && !f.model().isBlank()) {
            q.where += " AND " + MODEL_KEY + "=:model";
            q.args.put("model", f.model());
        }
        q.eq("device", f.device());
        q.eq("result", f.result());
        q.eq("retry", f.retry());
        if (f.issue() != null && !f.issue().isBlank()) {
            q.where += " AND (" + ISSUE + ") = :issue";
            q.args.put("issue", f.issue());
        }
        var total = q.total();
        out.put("total", total);
        long days = java.time.temporal.ChronoUnit.DAYS.between(f.from(), f.to()) + 1;
        var previous = new HashMap<>(q.args);
        previous.put("start", f.from().minusDays(days).atStartOfDay());
        LocalDateTime now = LocalDateTime.now(UsageMeter.ZONE);
        previous.put(
                "end",
                f.to().equals(now.toLocalDate()) ? now.minusDays(days) : f.from().atStartOfDay());
        out.put("previous", sql.queryForMap("SELECT " + TOTAL + q.where, previous));
        String interval =
                f.hourly() && f.from().equals(f.to())
                        ? "DATE_FORMAT(occurred,'%H')"
                        : "DATE_FORMAT(occurred,'%Y-%m-%d')";
        out.put(
                "trend",
                sql.queryForList(
                        "SELECT bucket id,"
                                + TOTAL
                                + ",MAX(IF(rn=CEIL(n*0.5),duration_ms,NULL)) p50,"
                                + " MAX(IF(rn=CEIL(n*0.95),duration_ms,NULL)) p95 FROM (SELECT "
                                + interval
                                + " bucket,task_id,run_id,company_id,user_id,input_tokens,output_tokens,cache_tokens,fee,savings,result,retry,duration_ms,ROW_NUMBER()"
                                + " OVER (PARTITION BY "
                                + interval
                                + " ORDER BY duration_ms) rn,COUNT(*) OVER (PARTITION BY "
                                + interval
                                + ") n"
                                + q.where
                                + ") per_bucket GROUP BY bucket ORDER BY bucket",
                        q.args));
        out.put(
                "groups",
                company == null
                        ? q.group("company_id", "company_name")
                        : f.dept() == null && f.employee() == null
                                ? q.group("dept_id", "dept_name")
                                : q.group("user_id", "user_name"));
        if (company != null) {
            identifyDuplicates(out, "employees");
            if (f.dept() != null || f.employee() != null) identifyDuplicates(out, "groups");
        }
        identifyDuplicates(out, "models");
        out.put("features", q.group("action_name", "action_name"));
        out.put("modelStats", q.group(MODEL_KEY, MODEL_LABEL));
        identifyDuplicates(out, "modelStats");
        out.put("results", q.group("result", "result"));
        out.put(
                "issues",
                q.group(ISSUE, ISSUE).stream().filter(row -> row.get("id") != null).toList());
        out.put(
                "latency",
                sql.queryForMap(
                        """
SELECT MAX(IF(rn=CEIL(n*0.5),duration_ms,NULL)) p50, MAX(IF(rn=CEIL(n*0.95),duration_ms,NULL)) p95
FROM (SELECT duration_ms,ROW_NUMBER() OVER (ORDER BY duration_ms) rn, COUNT(*) OVER () n
"""
                                + q.where
                                + ") ranked",
                        q.args));
        String list =
                f.requests()
                        ? "SELECT " + DETAIL + q.where + " ORDER BY occurred DESC,id"
                        : """
SELECT task_id task,DATE_FORMAT(MAX(occurred),'%Y-%m-%d %H:%i:%s') moment,
MAX(company_name) company,MAX(dept_name) dept,MAX(user_name) employee,MAX(action_name) actionName,
IF(SUM(result<>'成功')=0,'成功','含异常') result,
"""
                                + TOTAL
                                + q.where
                                + " GROUP BY task_id ORDER BY MAX(occurred) DESC,task_id";
        out.put("records", sql.queryForList(list + " LIMIT 10 OFFSET " + (10 * f.page()), q.args));
        out.put("budget", budget(company));
        return ApiResponse.success(out);
    }

    @GetMapping("/tasks/{id}")
    ApiResponse<?> task(
            @RequestAttribute("currentUser") ManagementUser u,
            @PathVariable String id,
            @RequestParam(required = false) Long company) {
        Long allowed = scope(u, company);
        var rows =
                allowed == null
                        ? db.queryForList(
                                "SELECT "
                                        + DETAIL
                                        + " FROM ai_usage WHERE task_id=? ORDER BY occurred,id",
                                id)
                        : db.queryForList(
                                "SELECT "
                                        + DETAIL
                                        + " FROM ai_usage WHERE task_id=? AND company_id=? ORDER BY"
                                        + " occurred,id",
                                id,
                                allowed);
        if (rows.isEmpty()) throw new ManagementException(HttpStatus.NOT_FOUND, "没有可查看的办理记录");
        return ApiResponse.success(rows);
    }

    private Map<String, Object> budget(Long company) {
        LocalDate now = LocalDate.now(UsageMeter.ZONE);
        var q = new Query(now.withDayOfMonth(1), now, company);
        var result =
                new LinkedHashMap<>(
                        sql.queryForMap(
                                "SELECT SUM(fee) used,COUNT(*)-COUNT(fee) pending" + q.where,
                                q.args));
        var rows =
                db.queryForList(
                        "SELECT monthly_limit amount,warn_percent warning FROM ai_budget WHERE"
                                + " scope_id=?",
                        company == null ? -1 : company);
        if (!rows.isEmpty()) result.putAll(rows.getFirst());
        if (company == null)
            result.put(
                    "allocations",
                    sql.queryForList(
                            """
SELECT c.id,c.company_name label,b.monthly_limit amount,b.warn_percent warning,t.used,COALESCE(t.pending,0) pending
FROM sys_company c LEFT JOIN ai_budget b ON b.scope_id=c.id
LEFT JOIN (SELECT company_id,SUM(fee) used,COUNT(*)-COUNT(fee) pending
"""
                                    + q.where
                                    + " GROUP BY company_id) t ON t.company_id=c.id WHERE"
                                    + " c.deleted_at IS NULL ORDER BY c.id",
                            q.args));
        return result;
    }

    @PutMapping("/budget")
    ApiResponse<?> setBudget(
            @RequestAttribute("currentUser") ManagementUser u, @RequestBody Limit c) {
        AiModelSettings.check(u);
        if (c.amount() == null
                || c.amount().signum() <= 0
                || c.amount().scale() > 2
                || c.amount().precision() - c.amount().scale() > 14
                || c.warning() < 1
                || c.warning() > 100
                || c.company() != -1
                        && db.queryForObject(
                                        "SELECT COUNT(*) FROM sys_company WHERE id=? AND deleted_at"
                                                + " IS NULL",
                                        Integer.class,
                                        c.company())
                                != 1) throw new IllegalArgumentException("请检查公司、预算和提醒比例");
        db.update(
                """
INSERT INTO ai_budget(scope_id,monthly_limit,warn_percent,updated_by) VALUES (?,?,?,?) AS v
ON DUPLICATE KEY UPDATE monthly_limit=v.monthly_limit,warn_percent=v.warn_percent,updated_by=v.updated_by
""",
                c.company(),
                c.amount(),
                c.warning(),
                u.id());
        return ApiResponse.success(true);
    }
}
