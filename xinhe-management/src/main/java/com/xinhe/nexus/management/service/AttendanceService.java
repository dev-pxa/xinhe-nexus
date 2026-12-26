package com.xinhe.nexus.management.service;

import org.springframework.context.ApplicationEventPublisher;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;
import com.xinhe.nexus.management.auth.ManagementUser;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AttendanceService {
    public static final class PendingCorrection extends ManagementException {
        public PendingCorrection(){ super(HttpStatus.BAD_REQUEST,"该日期已有待审批的补打卡申请"); }
    }
    private static final ZoneId SYSTEM_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;

    private final ApplicationEventPublisher events;

    public AttendanceService(JdbcTemplate jdbcTemplate, ApplicationEventPublisher events) {
        this.events = events;
        this.jdbcTemplate = jdbcTemplate;
    }

    public AttendanceRanges.Result preview(ManagementUser user, PunchInput input, String forTime) {
        ensureCompanyUser(user);
        validateLocation(input, true);
        return AttendanceRanges.evaluate(jdbcTemplate, user.companyId(),
                forTime == null ? LocalDateTime.now(SYSTEM_ZONE) : parsePunchTime(forTime), input);
    }

    @Transactional
    public Map<String, Object> punch(ManagementUser user, String ip, String userAgent, PunchInput input) {
        ensureCompanyUser(user);
        validateLocation(input, true);
        if (input.requestId() != null && !input.requestId().matches("[a-zA-Z0-9_-]{1,64}"))
            throw bad("打卡请求编号无效");
        LocalDateTime now = LocalDateTime.now(SYSTEM_ZONE);
        LocalDate date = now.toLocalDate();
        return appendPunch(user.companyId(), user.id(), null, date, now, punchType(input == null ? null : input.punchType()), "WEB", ip, userAgent, input, null);
    }

    public List<Map<String, Object>> listMine(ManagementUser user, LocalDate from, LocalDate to) {
        ensureCompanyUser(user);
        validateRange(from, to);
        return listSummaries(user.companyId(), user.id(), from, to, null, 10000, 0);
    }

    public List<Map<String, Object>> listMyPunches(ManagementUser user, LocalDate date) {
        ensureCompanyUser(user);
        if (date == null) throw new IllegalArgumentException("请选择日期");
        return jdbcTemplate.queryForList("SELECT id,punch_time punchTime,punch_type punchType,source,latitude,longitude,location_accuracy locationAccuracy,location_source locationSource,range_status rangeStatus,site_name siteName,distance_m distanceM,radius_m radiusM,range_revision rangeRevision,remark,created_at createdAt FROM oa_attendance_punch WHERE company_id=? AND user_id=? AND punch_date=? ORDER BY punch_time,id", user.companyId(), user.id(), date);
    }

    public List<Map<String, Object>> listPunches(ManagementUser user, Long companyId, long userId, LocalDate date) {
        requireAllView(user);
        if (date == null) throw new IllegalArgumentException("请选择日期");
        Long targetCompany = "PLATFORM_ADMIN".equals(role(user)) ? companyId : user.companyId();
        if (targetCompany == null) throw new IllegalArgumentException("请选择公司");
        if (!"PLATFORM_ADMIN".equals(role(user)) && !targetCompany.equals(user.companyId())) throw new ManagementException(HttpStatus.FORBIDDEN, "不能查看其他公司的打卡记录");
        return jdbcTemplate.queryForList("SELECT id,punch_time punchTime,punch_type punchType,source,latitude,longitude,location_accuracy locationAccuracy,location_source locationSource,range_status rangeStatus,site_name siteName,distance_m distanceM,radius_m radiusM,range_revision rangeRevision,remark,created_at createdAt FROM oa_attendance_punch WHERE company_id=? AND user_id=? AND punch_date=? ORDER BY punch_time,id", targetCompany, userId, date);
    }

    public Map<String, Object> listAll(
            ManagementUser user, Long companyId, LocalDate from, LocalDate to, Long userId, Long orgUnitId, String keyword, int page, int pageSize) {
        return listAll(user,companyId,from,to,userId,orgUnitId,keyword,page,pageSize,null);
    }

    public Map<String, Object> listAll(ManagementUser user, Long companyId, LocalDate from, LocalDate to,
            Long userId, Long orgUnitId, String keyword, int page, int pageSize, String locationFilter) {
        requireAllView(user);
        validateRange(from, to);
        page = Math.max(page, 1); pageSize = Math.min(Math.max(pageSize, 1), 100);
        Long scopeCompany = "PLATFORM_ADMIN".equals(role(user)) ? companyId : user.companyId();
        if (!"PLATFORM_ADMIN".equals(role(user)) && companyId != null && !companyId.equals(user.companyId())) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "不能查看其他公司的打卡记录");
        }
        Filter filter = new Filter(orgUnitId, keyword, locationFilter);
        List<Map<String,Object>> rows = listSummaries(scopeCompany, userId, from, to, filter, pageSize, (page - 1) * pageSize);
        long total = countSummaries(scopeCompany, userId, from, to, filter);
        return Map.of("data", rows, "total", total, "page", page, "pageSize", pageSize);
    }

    @Transactional
    public Map<String, Object> adminPunch(
            ManagementUser operator, Long companyId, long userId, String punchTime, String ip, String userAgent, AdminPunchInput input) {
        requirePermission(operator, "oa:attendance:admin-punch");
        Long targetCompany = "PLATFORM_ADMIN".equals(role(operator)) ? companyId : operator.companyId();
        if (targetCompany == null) {
            throw new IllegalArgumentException("请选择公司");
        }
        if (!"PLATFORM_ADMIN".equals(role(operator)) && !targetCompany.equals(operator.companyId())) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "不能为其他公司录入打卡");
        }
        Integer enabled = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM sys_user_company uc
                JOIN sys_user u ON u.id = uc.user_id AND u.deleted_at IS NULL AND u.status = 'ENABLED'
                WHERE uc.company_id = ? AND uc.user_id = ? AND uc.status = 'ENABLED' AND uc.deleted_at IS NULL
                """, Integer.class, targetCompany, userId);
        if (enabled == null || enabled == 0) {
            throw new IllegalArgumentException("指定用户不属于当前公司或账号已停用");
        }
        LocalDateTime parsedTime = parsePunchTime(punchTime);
        validateLocation(input, false);
        PunchInput punchInput = input == null ? new PunchInput(null,null,null,"ADMIN_ENTRY",null,null) : new PunchInput(input.latitude(), input.longitude(), input.accuracy(), input.locationSource(), input.capturedAt(), input.remark(), input.punchType());
        return appendPunch(targetCompany, userId, operator.id(), parsedTime.toLocalDate(), parsedTime, punchType(input == null ? null : input.punchType()), "ADMIN", ip, userAgent, punchInput, null);
    }

    private List<Map<String, Object>> listSummaries(
            Long companyId, Long userId, LocalDate from, LocalDate to, Filter filter, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.company_id AS companyId, s.user_id AS userId,
                       u.username, u.display_name AS displayName, MAX(o.org_name) AS orgName,
                       DATE_FORMAT(s.punch_date, '%Y-%m-%d') AS punchDate, s.first_punch_time AS firstPunchTime,
                       s.last_punch_time AS lastPunchTime, s.punch_count AS punchCount,
                       s.outside_count AS outsideCount, COALESCE(s.unknown_count,s.punch_count) AS unknownCount, s.day_type AS dayType, s.status, s.leave_type AS leaveType, s.is_late AS late, s.is_early AS early
                FROM oa_attendance_day_summary s
                JOIN sys_user u ON u.id = s.user_id AND u.deleted_at IS NULL
                LEFT JOIN sys_user_company uc ON uc.user_id = s.user_id
                    AND uc.company_id = s.company_id AND uc.deleted_at IS NULL
                LEFT JOIN sys_user_position up ON up.user_id = s.user_id
                    AND up.company_id = s.company_id AND up.status = 'ENABLED' AND up.deleted_at IS NULL
                LEFT JOIN sys_position p ON p.id = up.position_id
                    AND p.company_id = s.company_id AND p.status = 'ENABLED' AND p.deleted_at IS NULL
                LEFT JOIN sys_org_unit o ON o.id = p.org_unit_id
                    AND o.company_id = s.company_id AND o.deleted_at IS NULL
                WHERE s.punch_date BETWEEN ? AND ?
                """);
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        args.add(from);
        args.add(to);
        if (companyId != null) {
            sql.append(" AND s.company_id = ?");
            args.add(companyId);
        }
        if (userId != null) {
            sql.append(" AND s.user_id = ?");
            args.add(userId);
        }
        if (filter != null && filter.orgUnitId() != null) {
            sql.append(" AND o.id = ?");
            args.add(filter.orgUnitId());
        }
        if (filter != null && filter.keyword() != null && !filter.keyword().isBlank()) {
            sql.append(" AND (u.phone LIKE ? OR u.display_name LIKE ?)");
            String keyword = "%" + filter.keyword().trim() + "%";
            args.add(keyword);
            args.add(keyword);
        }
        if (filter != null) sql.append(filter.condition());
        sql.append(" GROUP BY s.id, s.company_id, s.user_id, u.username, u.display_name,");
        sql.append(" s.punch_date, s.first_punch_time, s.last_punch_time, s.punch_count, s.outside_count, s.unknown_count, s.day_type, s.status, s.leave_type, s.is_late, s.is_early");
        sql.append(" ORDER BY s.punch_date DESC, u.display_name, s.user_id LIMIT ? OFFSET ?");
        args.add(limit); args.add(offset);
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    @Transactional
    public Map<String,Object> recalculateDay(long companyId,long userId,LocalDate date){
        return withDayLock(companyId, userId, date, () -> recalculateDayInternal(companyId, userId, date));
    }

    private Map<String,Object> recalculateDayInternal(long companyId,long userId,LocalDate date){
        AttendanceCalendar calendar = AttendanceCalendar.load(jdbcTemplate, companyId, userId, date, date);
        AttendanceCalendar.DayType dayType = calendar.dayType(date);
        var punches = jdbcTemplate.queryForMap("""
                SELECT MIN(punch_time) firstPunchTime, MAX(punch_time) lastPunchTime, COUNT(*) punchCount,
                       COUNT(CASE WHEN range_status='OUTSIDE' THEN 1 END) outsideCount,
                       COUNT(CASE WHEN range_status='UNKNOWN' THEN 1 END) unknownCount
                FROM oa_attendance_punch WHERE company_id=? AND user_id=? AND punch_date=?
                """, companyId, userId, date);
        int count = ((Number) punches.get("punchCount")).intValue();
        String leaveType = null;
        if (calendar.configured() && dayType == AttendanceCalendar.DayType.WORKDAY) {
            // Read the current approval after taking the membership lock, even in an older settlement transaction.
            leaveType = jdbcTemplate.query("""
                    SELECT r.leave_type FROM oa_attendance_leave_day d
                    JOIN oa_attendance_leave_request r ON r.id=d.request_id AND r.status='APPROVED'
                    WHERE d.company_id=? AND d.applicant_id=? AND d.leave_date=? AND d.reserved=1
                    FOR SHARE
                    """, rs -> rs.next() ? rs.getString(1) : null, companyId, userId, date);
        }
        String status = calendar.configured()
                ? resolveStatus(dayType == AttendanceCalendar.DayType.COMPANY_HOLIDAY,
                        dayType == AttendanceCalendar.DayType.PERSONAL_HOLIDAY, count, leaveType)
                : "RULE_MISSING";
        boolean late = false;
        boolean early = false;
        if (calendar.configured() && dayType == AttendanceCalendar.DayType.WORKDAY && leaveType == null) {
            var rule = AttendanceTimeRules.load(jdbcTemplate, calendar.ruleId(), calendar.revision()).stream()
                    .filter(r -> !date.isBefore(r.startDate()) && !date.isAfter(r.endDate())).findFirst();
            if (rule.isPresent()) {
                var dayPunches = jdbcTemplate.query("""
                        SELECT punch_time,punch_type FROM oa_attendance_punch
                        WHERE company_id=? AND user_id=? AND punch_date=? ORDER BY punch_time,id
                        """, (rs, row) -> new AttendanceDayEvaluation.Punch(
                        rs.getObject(1, LocalDateTime.class), rs.getString(2)), companyId, userId, date);
                var result = AttendanceDayEvaluation.evaluate(date, LocalDate.now(SYSTEM_ZONE), rule.get(), dayPunches);
                status = result.status();
                late = result.late();
                early = result.early();
            }
        }
        jdbcTemplate.update("""
                INSERT INTO oa_attendance_day_summary(
                    company_id,user_id,punch_date,first_punch_time,last_punch_time,punch_count,
                    day_type,status,leave_type,rule_year_id,rule_revision,is_late,is_early,outside_count,unknown_count,calculated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW())
                ON DUPLICATE KEY UPDATE first_punch_time=VALUES(first_punch_time),
                    last_punch_time=VALUES(last_punch_time),punch_count=VALUES(punch_count),
                    day_type=VALUES(day_type),status=VALUES(status),leave_type=VALUES(leave_type),
                    rule_year_id=VALUES(rule_year_id),rule_revision=VALUES(rule_revision),
                    is_late=VALUES(is_late),is_early=VALUES(is_early),
                    outside_count=VALUES(outside_count),unknown_count=VALUES(unknown_count),calculated_at=NOW(),version=version+1
                """, companyId, userId, date, punches.get("firstPunchTime"), punches.get("lastPunchTime"),
                count, dayType.name(), status, leaveType, calendar.ruleId(), calendar.revision(), late, early,
                punches.get("outsideCount"), punches.get("unknownCount"));
        return findSummary(companyId,userId,date);
    }

    static String resolveStatus(boolean companyHoliday, boolean personalHoliday, int punchCount, String leaveType) {
        if (companyHoliday) return "COMPANY_HOLIDAY";
        if (personalHoliday) return "PERSONAL_HOLIDAY";
        if (leaveType != null) return "ON_LEAVE";
        if (punchCount == 0) return "ABSENT";
        return punchCount == 1 ? "SINGLE" : "NORMAL";
    }

    @Transactional
    protected Map<String, Object> appendPunch(Long companyId, long userId, Long operatorUserId, LocalDate date,
            LocalDateTime punchTime, String punchType, String source, String ip, String userAgent,
            PunchInput input, Long correctionRequestId) {
        String validType = punchType(punchType);
        return withDayLock(companyId, userId, date, () -> {
            String requestId = input == null ? null : input.requestId();
            if (requestId != null) {
                var existing = jdbcTemplate.query("""
                        SELECT punch_date,range_status,range_revision,site_name,distance_m,radius_m FROM oa_attendance_punch
                        WHERE company_id=? AND user_id=? AND request_id=? FOR UPDATE
                        """, (rs,i) -> Map.entry(rs.getObject(1, LocalDate.class),
                        new AttendanceRanges.Result(rs.getString(2),rs.getObject(3,Integer.class),rs.getString(4),
                                rs.getObject(5,Double.class),rs.getObject(6,Integer.class))),companyId,userId,requestId);
                if (!existing.isEmpty()) {
                    var row = existing.getFirst();
                    return punchResponse(findSummary(companyId,userId,row.getKey()), row.getValue());
                }
            }
            var result = AttendanceRanges.evaluate(jdbcTemplate,companyId,punchTime,input);
            jdbcTemplate.update("""
                    INSERT INTO oa_attendance_punch
                        (company_id, user_id, operator_user_id, correction_request_id, punch_date, punch_time, punch_type, source,
                         client_ip, user_agent, latitude, longitude, location_accuracy, location_source, client_captured_at, timezone, remark,
                         range_status,range_revision,site_name,distance_m,radius_m,request_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, companyId, userId, operatorUserId, correctionRequestId, date, punchTime.withNano(0), validType, source,
                    ip, truncate(userAgent, 512), input == null ? null : input.latitude(), input == null ? null : input.longitude(),
                    input == null ? null : input.accuracy(), input == null ? null : input.locationSource(),
                    input == null ? null : parseCapturedAt(input.capturedAt()), SYSTEM_ZONE.getId(), input == null ? null : truncate(input.remark(), 255),
                    result.rangeStatus(),result.rangeRevision(),result.siteName(),result.distanceM(),result.radiusM(),requestId);
            return punchResponse(recalculateDayInternal(companyId,userId,date),result);
        });
    }

    private Map<String,Object> punchResponse(Map<String,Object> summary, AttendanceRanges.Result result) {
        var response = new java.util.LinkedHashMap<>(summary);
        response.put("locationResult",result);
        return response;
    }

    private <T> T withDayLock(long companyId, long userId, LocalDate date, Supplier<T> action) {
        // The membership row is stable for historical employees and its row lock is held until
        // the surrounding transaction commits. This serializes punch + summary calculation across
        // normal punch, admin entry, correction approval and the nightly repair job.
        jdbcTemplate.queryForList("""
                SELECT id FROM sys_user_company
                WHERE company_id=? AND user_id=?
                ORDER BY id LIMIT 1 FOR UPDATE
                """, companyId, userId);
        return action.get();
    }

    private long countSummaries(Long companyId, Long userId, LocalDate from, LocalDate to, Filter filter) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(DISTINCT s.id) FROM oa_attendance_day_summary s JOIN sys_user u ON u.id=s.user_id AND u.deleted_at IS NULL LEFT JOIN sys_user_position up ON up.user_id=s.user_id AND up.company_id=s.company_id AND up.status='ENABLED' AND up.deleted_at IS NULL LEFT JOIN sys_position p ON p.id=up.position_id AND p.company_id=s.company_id AND p.status='ENABLED' AND p.deleted_at IS NULL LEFT JOIN sys_org_unit o ON o.id=p.org_unit_id AND o.company_id=s.company_id AND o.deleted_at IS NULL WHERE s.punch_date BETWEEN ? AND ?");
        java.util.ArrayList<Object> args = new java.util.ArrayList<>(List.of(from, to));
        if(companyId!=null){sql.append(" AND s.company_id=?");args.add(companyId);} if(userId!=null){sql.append(" AND s.user_id=?");args.add(userId);}
        if(filter!=null&&filter.orgUnitId()!=null){sql.append(" AND o.id=?");args.add(filter.orgUnitId());}
        if(filter!=null&&filter.keyword()!=null&&!filter.keyword().isBlank()){sql.append(" AND (u.phone LIKE ? OR u.display_name LIKE ?)");String key="%"+filter.keyword().trim()+"%";args.add(key);args.add(key);}
        if (filter != null) sql.append(filter.condition());
        Long count=jdbcTemplate.queryForObject(sql.toString(),Long.class,args.toArray()); return count==null?0:count;
    }

    private Map<String, Object> findSummary(long companyId, long userId, LocalDate date) {
        List<Map<String, Object>> rows = listSummaries(companyId, userId, date, date, null, 1, 0);
        return rows.isEmpty() ? Map.of("punchDate", date, "punchCount", 0, "status", "NO_RECORD") : rows.get(0);
    }

    @Transactional
    public List<Map<String,Object>> createCorrection(ManagementUser user, CorrectionInput input) {
        ensureCompanyUser(user);
        if(input==null||input.requestedPunchTime()==null||input.requestedPunchTime().isBlank())throw bad("请输入补打卡时间");
        if(input.reason()==null||input.reason().isBlank())throw bad("请填写补打卡原因");
        LocalDateTime time=parsePunchTime(input.requestedPunchTime()); var candidates=OrganizationApprovers.nearestAll(jdbcTemplate,user.companyId(),user.id(),"oa:attendance:correction:review");
        if(candidates.isEmpty()) throw bad("本部门及上级组织未找到有效且有补卡审批权限的负责人，请联系管理员配置");
        long approver=((Number)candidates.getFirst().get("id")).longValue();
        validateLocation(input, false);
        Integer duplicate=jdbcTemplate.queryForObject("SELECT COUNT(*) FROM oa_attendance_correction_request WHERE company_id=? AND user_id=? AND attendance_date=? AND status='PENDING'",Integer.class,user.companyId(),user.id(),time.toLocalDate());
        if(duplicate!=null&&duplicate>0)throw new PendingCorrection();
        try {
            var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbcTemplate.update(connection -> {
                var statement = connection.prepareStatement("INSERT INTO oa_attendance_correction_request(company_id,user_id,approver_user_id,attendance_date,punch_type,requested_punch_time,latitude,longitude,location_accuracy,location_source,location_address,reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", java.sql.Statement.RETURN_GENERATED_KEYS);
                Object[] fields = {user.companyId(),user.id(),approver,time.toLocalDate(),punchType(input.punchType()),time,input.latitude(),input.longitude(),input.accuracy(),input.locationSource(),trim(input.locationAddress()),input.reason().trim()};
                for (int i = 0; i < fields.length; i++) statement.setObject(i + 1, fields[i]);
                return statement;
            }, key);
            OrganizationApprovers.snapshot(jdbcTemplate,user.companyId(),"CORRECTION",key.getKey().longValue(),user.id(),
                    candidates,"oa:attendance:correction:review");
            ApprovalCopies.save(jdbcTemplate, user, "CORRECTION", key.getKey().longValue(), 0, input.ccUserIds());
            events.publishEvent(new ApprovalReminder(user.companyId(), Kind.CORRECTION, key.getKey().longValue(), "PENDING", ApprovalReminder.Trigger.AUTOMATIC));
        } catch (org.springframework.dao.DuplicateKeyException exception) {
            throw new PendingCorrection();
        }
        return listMyCorrections(user);
    }

    public List<Map<String,Object>> listMyCorrections(ManagementUser user) {
        ensureCompanyUser(user);
        return ApprovalCopies.withRecipients(jdbcTemplate,user,"CORRECTION",
                jdbcTemplate.queryForList("SELECT id,attendance_date attendanceDate,punch_type punchType,requested_punch_time requestedPunchTime,latitude,longitude,location_address locationAddress,status,reason,review_comment reviewComment,reviewed_at reviewedAt,(SELECT display_name FROM sys_user WHERE id=reviewed_by) reviewerName FROM oa_attendance_correction_request WHERE company_id=? AND user_id=? ORDER BY id DESC",user.companyId(),user.id()));
    }

    public List<Map<String,Object>> listPendingCorrections(ManagementUser user){requirePermission(user,"oa:attendance:correction:review");ensureCompanyUser(user);return jdbcTemplate.queryForList("SELECT r.id,r.user_id userId,u.display_name userName,r.attendance_date attendanceDate,r.punch_type punchType,r.requested_punch_time requestedPunchTime,r.latitude,r.longitude,r.location_address locationAddress,r.reason,r.status FROM oa_attendance_correction_request r JOIN sys_user u ON u.id=r.user_id WHERE r.company_id=? AND "+OrganizationApprovers.scope("CORRECTION","r",String.valueOf(user.id()),"r.approver_user_id="+user.id())+" AND r.status='PENDING' ORDER BY r.created_at",user.companyId());}

    @Transactional public Map<String,Object> decideCorrection(ManagementUser user,long id,boolean approve,String comment){requirePermission(user,"oa:attendance:correction:review");ensureCompanyUser(user);Map<String,Object> r=jdbcTemplate.queryForMap("SELECT * FROM oa_attendance_correction_request WHERE company_id=? AND id=? FOR UPDATE",user.companyId(),id);
        if (!OrganizationApprovers.accepts(jdbcTemplate,user.companyId(),"CORRECTION",id,user.id(),
                ((Number)r.get("approver_user_id")).longValue()==user.id()))
            throw new ManagementException(HttpStatus.FORBIDDEN,"申请已处理或您不在当前审批名单中");
        if(((Number)r.get("user_id")).longValue()==user.id())throw bad("申请人不能审批自己的补卡申请");if(!"PENDING".equals(r.get("status")))throw bad("申请不在待审批状态");if(!approve&& (comment==null||comment.isBlank()))throw bad("请填写驳回理由");String status=approve?"APPROVED":"REJECTED";jdbcTemplate.update("UPDATE oa_attendance_correction_request SET status=?,review_comment=?,reviewed_by=?,approver_user_id=?,reviewed_at=NOW(),version=version+1 WHERE company_id=? AND id=? AND status='PENDING'",status,trim(comment),user.id(),user.id(),user.companyId(),id);if(approve){long target=((Number)r.get("user_id")).longValue();LocalDate date=(r.get("attendance_date") instanceof java.sql.Date d)?d.toLocalDate():LocalDate.parse(r.get("attendance_date").toString());LocalDateTime time=toLocalDateTime(r.get("requested_punch_time"));PunchInput input=new PunchInput((BigDecimal)r.get("latitude"),(BigDecimal)r.get("longitude"),(BigDecimal)r.get("location_accuracy"), (String)r.get("location_source"),null,(String)r.get("reason"));appendPunch(user.companyId(),target,user.id(),date,time,(String)r.get("punch_type"),"CORRECTION",null,null,input,id);}
        if (approve) ApprovalCopies.approved(jdbcTemplate, user.companyId(), "CORRECTION", id);
        events.publishEvent(new ApprovalReminder(user.companyId(), Kind.CORRECTION, id, status, ApprovalReminder.Trigger.RESULT, 0));
        return Map.of("id",id,"status",status);
    }

    private LocalDateTime toLocalDateTime(Object value){if(value instanceof java.sql.Timestamp timestamp)return timestamp.toLocalDateTime();if(value instanceof LocalDateTime dateTime)return dateTime;if(value instanceof java.util.Date date)return date.toInstant().atZone(SYSTEM_ZONE).toLocalDateTime();return LocalDateTime.parse(String.valueOf(value).replace(' ','T'));}

    private void ensureCompanyUser(ManagementUser user) {
        if (user == null || user.companyId() == null) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "平台账号不能进行个人打卡");
        }
    }

    private void ensureAdmin(ManagementUser user) {
        if (user == null || (!user.roles().contains("PLATFORM_ADMIN") && !user.roles().contains("COMPANY_ADMIN"))) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅管理员可以查看全部打卡记录");
        }
    }

    private void requireAllView(ManagementUser user) {
        requirePermission(user, "oa:attendance:all:view");
    }

    private String role(ManagementUser user) {
        return user.roles().contains("PLATFORM_ADMIN") ? "PLATFORM_ADMIN" : "COMPANY_ADMIN";
    }

    private void validateRange(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) {
            throw new IllegalArgumentException("日期范围不正确");
        }
        if (to.toEpochDay() - from.toEpochDay() > 366) {
            throw new IllegalArgumentException("查询范围不能超过一年");
        }
    }

    private String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    private LocalDateTime parsePunchTime(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("请输入打卡时间");
        }
        try {
            return LocalDateTime.parse(value.trim().replace(' ', 'T'));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("打卡时间格式不正确");
        }
    }

    private LocalDateTime parseCapturedAt(String value) {
        if(value==null||value.isBlank())return null;
        try{return java.time.OffsetDateTime.parse(value.trim()).toLocalDateTime();}catch(RuntimeException ignored){}
        try{return LocalDateTime.parse(value.trim().replace(' ','T'));}catch(RuntimeException exception){return null;}
    }

    private void validateLocation(PunchInput input, boolean required) {
        if(input==null){if(required)throw bad("请允许定位后再打卡");return;}
        if(input.latitude()==null||input.longitude()==null){if(required)throw bad("请允许定位后再打卡");return;}
        if(input.latitude().compareTo(BigDecimal.valueOf(-90))<0||input.latitude().compareTo(BigDecimal.valueOf(90))>0||input.longitude().compareTo(BigDecimal.valueOf(-180))<0||input.longitude().compareTo(BigDecimal.valueOf(180))>0)throw bad("定位坐标无效");
        if(input.accuracy()!=null&&(input.accuracy().signum()<=0||input.accuracy().compareTo(BigDecimal.valueOf(10000))>0))throw bad("定位精度无效");
    }
    private void validateLocation(AdminPunchInput input, boolean required) { validateLocation(input==null?null:new PunchInput(input.latitude(),input.longitude(),input.accuracy(),input.locationSource(),input.capturedAt(),input.remark()),required); }
    private void validateLocation(CorrectionInput input, boolean required) { validateLocation(input==null?null:new PunchInput(input.latitude(),input.longitude(),input.accuracy(),input.locationSource(),null,input.reason()),required); }

    private String punchType(String value) {
        String type = value == null ? "NORMAL" : value;
        if (!List.of("NORMAL", "IN", "OUT").contains(type)) throw bad("请选择有效的上班或下班打卡类型");
        return type;
    }

    private ManagementException bad(String message){return new ManagementException(HttpStatus.BAD_REQUEST,message);}
    private String trim(String value){return value==null||value.isBlank()?null:value.trim();}
    private void requirePermission(ManagementUser user,String permission){if(user==null||user.companyId()==null)throw new ManagementException(HttpStatus.FORBIDDEN,"账号未关联公司");if(user.roles().contains("PLATFORM_ADMIN")||user.roles().contains("COMPANY_ADMIN")||user.permissions().contains("*")||user.permissions().contains(permission))return;throw new ManagementException(HttpStatus.FORBIDDEN,"当前岗位未配置操作权限："+permission);}
    public record PunchInput(BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String capturedAt,String remark,String punchType,String requestId) {
        public PunchInput(BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String capturedAt,String remark,String punchType) {
            this(latitude,longitude,accuracy,locationSource,capturedAt,remark,punchType,null);
        }
        public PunchInput(BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String capturedAt,String remark) {
            this(latitude,longitude,accuracy,locationSource,capturedAt,remark,null);
        }
    }
    public record AdminPunchInput(BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String capturedAt,String remark,String punchType) {
        public AdminPunchInput(BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String capturedAt,String remark) {
            this(latitude,longitude,accuracy,locationSource,capturedAt,remark,null);
        }
    }
    public record CorrectionInput(String requestedPunchTime,String punchType,BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String locationAddress,String reason, List<Long> ccUserIds) {
        public CorrectionInput(String requestedPunchTime,String punchType,BigDecimal latitude,BigDecimal longitude,BigDecimal accuracy,String locationSource,String locationAddress,String reason) {
            this(requestedPunchTime, punchType, latitude, longitude, accuracy, locationSource, locationAddress, reason, null);
        }
    }

    private record Filter(Long orgUnitId, String keyword, String locationFilter) {
        String condition() {
            return switch (locationFilter == null ? "" : locationFilter) {
                case "" -> "";
                case "OUTSIDE" -> " AND s.outside_count>0";
                case "INSIDE" -> " AND s.punch_count>0 AND s.outside_count=0 AND s.unknown_count=0";
                case "UNKNOWN" -> " AND COALESCE(s.unknown_count,s.punch_count)>0";
                default -> throw new IllegalArgumentException("无效的地点筛选条件");
            };
        }
    }
}
