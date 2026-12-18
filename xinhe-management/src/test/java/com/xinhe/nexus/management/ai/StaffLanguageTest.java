package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class StaffLanguageTest {
    @Test
    void onboardingUsesInvitationsOnly() {
        for (String request :
                java.util.List.of(
                        "新人入职",
                        "给张三办理入职",
                        "生成入职链接",
                        "新建入职人员",
                        "创建用户李四",
                        "新建员工账号",
                        "给小李开个号",
                        "给张三办理一下入职"))
            assertEquals("user_invite", TurnIntent.tool(request, null), request);
        for (String request : java.util.List.of("查看入职链接", "取消新人入职", "复制入职链接", "怎么生成入职链接"))
            assertNotEquals("user_invite", StaffLanguage.route(request), request);
    }

    @Test
    void rolesAndMovesAreSeparate() {
        assertEquals("staff_position", TurnIntent.tool("把小王从销售一部调到销售二部", null));
        assertEquals("staff_access", TurnIntent.tool("给小刘加一下销售员权限", null));
        assertEquals("staff_manager", TurnIntent.tool("以后广州销售部让张三负责", null));
        assertEquals("user_invite", TurnIntent.tool("新来的张伟安排到销售部，给他开个账号，分配销售员角色", null));
        assertEquals("staff_directory", TurnIntent.tool("李明的账号是不是停用了？", null));
        assertEquals("staff_directory", TurnIntent.tool("帮我看看公司有哪些员工和岗位", null));
        assertNull(StaffLanguage.route("今天让周宁跟进客户，计划调到明天。"));
        assertNull(StaffLanguage.route("把明天的会调到周五。"));
        assertNotNull(StaffLanguage.validate("staff_status", "小李账号停用了吗？", Map.of(), null));
    }

    @Test
    void onboardingRequiresExplicitCandidateAndJob() {
        var args = new HashMap<>(Map.of("name", "张三", "department", "财务部", "position", "123"));
        assertNull(StaffLanguage.validate("user_invite", "新人入职，张三", args, null));
        assertEquals(Map.of("name", "张三"), args);
        assertNotNull(StaffLanguage.validate("user_edit", "新员工张三入职", args, null));
        assertNotNull(StaffLanguage.validate("user_invite", "取消入职", args, null));
        assertNotNull(StaffLanguage.validate("user_invite", "复制张三的入职链接", args, null));
    }

    @Test
    void neverInferDeleteOrPrivileges() {
        assertNotNull(StaffLanguage.validate("user_delete", "小王离职了，账号先停用。", Map.of(), null));
        assertNotNull(StaffLanguage.validate("staff_access", "给小王加公司管理员权限", Map.of(), null));
        assertNotNull(StaffLanguage.validate("staff_status", "所有账号都停用", Map.of(), null));
        assertNotNull(StaffLanguage.validate("staff_status", "小王先别停用", Map.of(), null));
        assertNotNull(
                StaffLanguage.validate(
                        "staff_position", "把小王调到销售部", Map.of("position", "总经理"), null));
    }

    @Test
    void statusFollowsExplicitRequest() {
        var args = new HashMap<>(Map.of("member", "小李", "state", "enable"));
        assertNull(StaffLanguage.validate("staff_status", "小李离职了，把他的账号停了", args, null));
        assertEquals("disable", args.get("state"));
        assertNull(StaffLanguage.validate("staff_status", "帮小李恢复账号", args, null));
        assertEquals("enable", args.get("state"));
    }
}
