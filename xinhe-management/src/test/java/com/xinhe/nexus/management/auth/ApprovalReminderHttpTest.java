package com.xinhe.nexus.management.auth;

import com.xinhe.nexus.common.tenant.TenantFilter;
import com.xinhe.nexus.management.controller.ApprovalReminderController;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;
import com.xinhe.nexus.management.service.ApprovalReminderService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ApprovalReminderHttpTest {
    @Test
    void reminderEndpointsUseAuthenticatedCompanyWithoutTenantHeader() throws Exception {
        var auth = mock(ManagementAuthService.class);
        var reminders = mock(ApprovalReminderService.class);
        var mapper = new ObjectMapper();
        var mvc = MockMvcBuilders.standaloneSetup(new ApprovalReminderController(reminders))
            .addFilters(new TenantFilter(mapper), new ManagementAuthFilter(auth, mapper)).build();
        String settings = "/api/approval-center/feishu-reminders";
        String nudge = "/api/approval-center/reminders/LEAVE/42";
        mvc.perform(get(settings)).andExpect(status().isUnauthorized());
        mvc.perform(post(nudge).param("node", "PENDING_FINAL")).andExpect(status().isUnauthorized());
        var actor = new ManagementUser(12, 7L, "公司", "admin", "管理员", List.of("COMPANY_ADMIN"), List.of("*"), false, 1);
        when(auth.currentUser(any())).thenReturn(actor);
        when(reminders.enabled(7L)).thenReturn(true);
        mvc.perform(get(settings)).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
        mvc.perform(post(settings).param("enabled", "true")).andExpect(status().isOk());
        mvc.perform(post(nudge).param("node", "PENDING_FINAL")).andExpect(status().isOk());
        verify(reminders).configure(actor, true);
        verify(reminders).nudge(actor, Kind.LEAVE, 42L, "PENDING_FINAL");
    }
}
