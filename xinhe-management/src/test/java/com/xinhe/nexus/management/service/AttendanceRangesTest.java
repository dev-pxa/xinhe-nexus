package com.xinhe.nexus.management.service;

import static org.junit.jupiter.api.Assertions.*;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.AttendanceRanges.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

class AttendanceRangesTest {
    private static Site site(String name, double metres, int radius) {
        return new Site(name,"",0d,Math.toDegrees(metres/6371008.8),radius,true);
    }

    @Test void edgesAndMultipleSites() {
        var config = new Config(1,true,List.of(site("总部",0,200)),null,null);
        for (double m : new double[]{199.9,200,200.1}) {
            assertEquals(m<=200?"INSIDE":"OUTSIDE",
                    AttendanceRanges.classify(config,0,Math.toDegrees(m/6371008.8)).rangeStatus());
        }
        var sites = List.of(site("近中心",300,100),site("近边界",400,350),
                new Site("停用","",0d,0d,100,false));
        var result = AttendanceRanges.classify(new Config(2,true,sites,null,null),0,0);
        assertEquals("近边界",result.siteName());
        assertEquals("OUTSIDE",result.rangeStatus());
        assertEquals("近中心",AttendanceRanges.classify(new Config(2,true,sites,null,null),
                0,Math.toDegrees(301/6371008.8)).siteName());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="XINHE_LEAVE_TEST_JDBC_URL", matches=".+")
    void settingsPunchReplayFilterAndHistoricalRecalculation() {
        var source = new DriverManagerDataSource(System.getenv("XINHE_LEAVE_TEST_JDBC_URL"),
                System.getenv("XINHE_LEAVE_TEST_DB_USER"),System.getenv("XINHE_LEAVE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var ranges = new AttendanceRanges(db);
        var svc = new AttendanceService(db,event -> {});
        var admin = new ManagementUser(89401,89400L,"测试","admin","管理员",List.of("COMPANY_ADMIN"),List.of(),false,1L);
        var user = new ManagementUser(89402,89400L,"测试","staff","员工",List.of("COMPANY_USER"),List.of(),false,1L);
        var other = new ManagementUser(89403,89404L,"另一公司","other","管理员",List.of("COMPANY_ADMIN"),List.of(),false,1L);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO sys_company(id,company_code,company_name) VALUES(89400,'RANGE_TEST','测试')");
            db.update("INSERT INTO sys_user(id,username,password_hash,display_name) VALUES(89401,'geo-admin','test','管理员'),(89402,'geo-staff','test','员工')");
            db.update("INSERT INTO sys_user_company(company_id,user_id,is_company_admin) VALUES(89400,89401,1),(89400,89402,0)");
            var sites = List.of(site("总部",0,200));
            var input = new Input(0,true,sites);
            assertThrows(ManagementException.class,()->ranges.save(user,input));
            assertThrows(ManagementException.class,()->ranges.save(admin,new Input(0,true,List.of())));
            assertThrows(ManagementException.class,()->ranges.save(admin,new Input(0,true,List.of(site("小",0,49)))));
            assertEquals(1,ranges.save(admin,input).version());
            assertEquals(0,ranges.read(other).version());
            // Use distinct days to avoid depending on subsecond timing in backdated punches.
            db.update("UPDATE oa_attendance_range SET effective_at='2025-01-01' WHERE company_id=89400 AND revision=1");
            assertThrows(ManagementException.class,()->ranges.save(admin,input));
            var inside = new AttendanceService.PunchInput(BigDecimal.ZERO,BigDecimal.ZERO,null,"BROWSER_GPS",null,null,"IN","in");
            var outside = new AttendanceService.PunchInput(BigDecimal.ONE,BigDecimal.ZERO,null,"BROWSER_GPS",null,null,"OUT","out");
            assertEquals("UNKNOWN",svc.preview(other,inside,null).rangeStatus());
            assertEquals("UNKNOWN",svc.preview(user,inside,"2020-01-01T08:00").rangeStatus());
            assertEquals("INSIDE",svc.preview(user,inside,null).rangeStatus());
            svc.punch(user,null,null,inside);
            var day = LocalDate.now(ZoneId.of("Asia/Shanghai"));
            assertEquals(1L,svc.listAll(admin,null,day,day,null,null,null,1,20,"INSIDE").get("total"));
            svc.punch(user,null,null,outside);
            var replay = svc.punch(user,null,null,outside);
            assertEquals(2,((Number)replay.get("punchCount")).intValue());
            assertEquals(1,((Number)replay.get("outsideCount")).intValue());
            ranges.save(admin,new Input(1,false,sites));
            assertEquals("UNKNOWN",svc.preview(user,inside,null).rangeStatus());
            assertEquals(1,((Number)svc.recalculateDay(89400,89402,day).get("outsideCount")).intValue());
            assertEquals(1L,svc.listAll(admin,null,day,day,null,null,null,1,20,"OUTSIDE").get("total"));
            assertEquals(0L,svc.listAll(admin,null,day,day,null,null,null,1,20,"INSIDE").get("total"));
            assertEquals("OUTSIDE",svc.listMyPunches(user,day).getLast().get("rangeStatus"));
            db.update("""
                    INSERT INTO oa_attendance_correction_request
                    (id,company_id,user_id,approver_user_id,attendance_date,punch_type,requested_punch_time,
                     latitude,longitude,location_source,reason)
                    VALUES (89405,89400,89402,89401,'2025-01-10','IN','2025-01-10 08:00:00',1,0,'ADDRESS_SEARCH','补卡测试')
                    """);
            var correctionDay = LocalDate.of(2025,1,10);
            assertTrue(svc.listMyPunches(user,correctionDay).isEmpty());
            svc.decideCorrection(admin,89405,true,"同意");
            var corrected = svc.listMyPunches(user,correctionDay).getFirst();
            assertEquals("CORRECTION",corrected.get("source"));
            assertEquals("OUTSIDE",corrected.get("rangeStatus"));
            assertEquals(1,corrected.get("rangeRevision"));
            svc.adminPunch(admin,89400L,89402,"2020-01-01T08:00",null,null,null);
            assertEquals(1L,svc.listAll(admin,null,LocalDate.of(2020,1,1),LocalDate.of(2020,1,1),
                    null,null,null,1,20,"UNKNOWN").get("total"));
        });
    }
}
