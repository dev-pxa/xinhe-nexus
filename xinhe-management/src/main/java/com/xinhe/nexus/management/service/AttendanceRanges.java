package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.ManagementUser;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AttendanceRanges {
    private final JdbcTemplate db;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public AttendanceRanges(JdbcTemplate db) { this.db = db; }

    public record Site(String name, String address, Double latitude, Double longitude, int radius, boolean enabled) {}
    public record Input(int version, boolean enabled, List<Site> sites) {}
    public record Config(int version, boolean enabled, List<Site> sites, LocalDateTime effectiveAt, String updatedBy) {}
    public record Result(String rangeStatus, Integer rangeRevision, String siteName, Double distanceM, Integer radiusM) {}
    private record Revision(int version, boolean enabled, LocalDateTime time, String operator) {}

    private long admin(ManagementUser user) {
        if (user.companyId() == null || !user.roles().contains("COMPANY_ADMIN"))
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅公司管理员可设置打卡范围");
        return user.companyId();
    }

    public Config read(ManagementUser user) {
        return configuration(db, admin(user), null);
    }

    @Transactional
    public Config save(ManagementUser user, Input input) {
        long company = admin(user);
        if (input == null || input.sites() == null || input.sites().size() > 100)
            throw invalid("请配置打卡地点，最多支持100处");
        for (Site s : input.sites()) {
            if (s == null || s.name() == null || s.name().isBlank() || s.name().length() > 64
                    || s.address() == null || s.address().length() > 512
                    || s.latitude() == null || s.longitude() == null || !Double.isFinite(s.latitude())
                    || !Double.isFinite(s.longitude()) || Math.abs(s.latitude()) > 90 || Math.abs(s.longitude()) > 180
                    || s.radius() < 50 || s.radius() > 2000)
                throw invalid("请检查地点名称、地址、定位及半径（50–2000 米）");
        }
        if (input.enabled() && input.sites().stream().noneMatch(Site::enabled))
            throw invalid("启用范围时至少保留一个有效地点");
        db.queryForObject("SELECT id FROM sys_company WHERE id=? FOR UPDATE", Long.class, company);
        int current = db.queryForObject("SELECT COALESCE(MAX(revision),0) FROM oa_attendance_range WHERE company_id=?",
                Integer.class, company);
        if (input.version() != current)
            throw new ManagementException(HttpStatus.CONFLICT, "范围已被其他管理员修改，请重新加载");
        int revision = current + 1;
        db.update("INSERT INTO oa_attendance_range(company_id,revision,enabled,effective_at,updated_by) VALUES(?,?,?,?,?)",
                company, revision, input.enabled(), LocalDateTime.now(ZONE), user.id());
        int ordinal = 0;
        for (Site s : input.sites()) {
            db.update("""
                    INSERT INTO oa_attendance_site(company_id,revision,ordinal_no,site_name,address,latitude,longitude,radius_m,enabled)
                    VALUES(?,?,?,?,?,?,?,?,?)
                    """, company, revision, ordinal++, s.name().trim(), s.address().trim(), s.latitude(), s.longitude(),
                    s.radius(), s.enabled());
        }
        return read(user);
    }

    private static ManagementException invalid(String message) {
        return new ManagementException(HttpStatus.BAD_REQUEST, message);
    }

    private static Config configuration(JdbcTemplate db, long company, LocalDateTime at) {
        String timeCondition = at == null ? "" : " AND r.effective_at<=?";
        var headers = db.query("""
                SELECT r.revision,r.enabled,r.effective_at,u.display_name FROM oa_attendance_range r
                LEFT JOIN sys_user u ON u.id=r.updated_by WHERE r.company_id=?
                """ + timeCondition + " ORDER BY r.revision DESC LIMIT 1",
                (rs,i) -> new Revision(rs.getInt(1), rs.getBoolean(2), rs.getObject(3,LocalDateTime.class), rs.getString(4)),
                at == null ? new Object[]{company} : new Object[]{company,at});
        if (headers.isEmpty()) return new Config(0,false,List.of(),null,null);
        var h = headers.getFirst();
        List<Site> sites = at != null && !h.enabled() ? List.of() : db.query("""
                SELECT site_name,address,latitude,longitude,radius_m,enabled FROM oa_attendance_site
                WHERE company_id=? AND revision=? ORDER BY ordinal_no
                """, (rs,i) -> new Site(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4),
                rs.getInt(5), rs.getBoolean(6)),company,h.version());
        return new Config(h.version(),h.enabled(),sites,h.time(),h.operator());
    }

    static Result evaluate(JdbcTemplate db, long company, LocalDateTime at, AttendanceService.PunchInput input) {
        if (input == null || input.latitude() == null || input.longitude() == null)
            return new Result("UNKNOWN",null,null,null,null);
        return classify(configuration(db,company,at),input.latitude().doubleValue(),input.longitude().doubleValue());
    }

    // Both browser geolocation and the OpenStreetMap picker use WGS84.
    static Result classify(Config config, double lat, double lon) {
        Result best = new Result("UNKNOWN",config.version(),null,null,null);
        if (!config.enabled()) return best;
        boolean matched = false;
        double score = Double.POSITIVE_INFINITY;
        for (Site s : config.sites()) {
            if (!s.enabled()) continue;
            double a = Math.pow(Math.sin(Math.toRadians(s.latitude()-lat)/2),2)
                    + Math.cos(Math.toRadians(lat))*Math.cos(Math.toRadians(s.latitude()))
                    * Math.pow(Math.sin(Math.toRadians(s.longitude()-lon)/2),2);
            double distance = 2 * 6371008.8 * Math.asin(Math.sqrt(Math.min(1,a)));
            boolean inside = distance <= s.radius();
            // All matches outrank misses. Within matches prefer nearest centre, otherwise nearest edge.
            double rank = inside ? distance : distance - s.radius();
            if ((inside && !matched) || (inside == matched && rank < score)) {
                matched = inside;
                score = rank;
                best = new Result(inside ? "INSIDE" : "OUTSIDE",config.version(),s.name(),distance,s.radius());
            }
        }
        return best;
    }
}
