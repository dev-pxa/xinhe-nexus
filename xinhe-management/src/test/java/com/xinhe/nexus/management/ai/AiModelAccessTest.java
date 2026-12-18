package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;

class AiModelAccessTest {
    private ManagementUser account(String role, boolean initial) {
        return new ManagementUser(
                1L, null, null, "tester", "测试", List.of(role), List.of(), initial, 1L);
    }

    @Test
    void initialPasswordBlocksPlatformAdminWithActionableReason() {
        var ex =
                assertThrows(
                        ManagementException.class,
                        () -> AiModelSettings.check(account("PLATFORM_ADMIN", true)));
        assertEquals(HttpStatus.FORBIDDEN, ex.status());
        assertTrue(ex.getMessage().contains("更改初始密码"));
        assertDoesNotThrow(() -> AiModelSettings.check(account("PLATFORM_ADMIN", false)));
    }

    @Test
    void changingPasswordDoesNotGrantPlatformAccess() {
        for (boolean initial : List.of(false, true)) {
            var ex =
                    assertThrows(
                            ManagementException.class,
                            () -> AiModelSettings.check(account("COMPANY_ADMIN", initial)));
            assertEquals(HttpStatus.FORBIDDEN, ex.status());
            assertEquals("仅平台管理员可以管理模型", ex.getMessage());
        }
    }
}
