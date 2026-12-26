package com.xinhe.nexus.management.service;

import com.xinhe.nexus.management.auth.AuthConstants;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.controller.CrmController;
import com.xinhe.nexus.management.service.CrmService.PlanPeriod;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CrmPlanItemsHttpTest {
    @Test
    void routesDailyAndWeeklyItemsToTheirOwnPeriod() throws Exception {
        var service = mock(CrmService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new CrmController(service)).build();
        var user = new ManagementUser(12, 7L, "公司", "admin", "管理员",
                List.of("COMPANY_ADMIN"), List.of("*"), false, 1L);
        for (var period : PlanPeriod.values()) {
            var base = "/api/crm/" + period.name().toLowerCase(Locale.ROOT) + "-plan-items";
            when(service.planItems(period, user, 2026, 12, 1, 20, null)).thenReturn(Map.of("total", 1));
            when(service.planItem(period, user, 42L)).thenReturn(Map.of("id", 42));
            mvc.perform(get(base).param("year", "2026").param("month", "12")
                    .requestAttr(AuthConstants.CURRENT_USER_ATTRIBUTE, user))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
            when(service.planItems(period,user,2026,12,1,20,user.id(),null,null,true))
                    .thenReturn(Map.of("total", 2));
            mvc.perform(get(base).param("year", "2026").param("month", "12")
                    .param("ownerMode","effective").param("ownerUserId",Long.toString(user.id()))
                    .requestAttr(AuthConstants.CURRENT_USER_ATTRIBUTE,user))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2));
            mvc.perform(get(base + "/42").requestAttr(AuthConstants.CURRENT_USER_ATTRIBUTE, user))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(42));
            mvc.perform(put(base + "/42/completion").requestAttr(AuthConstants.CURRENT_USER_ATTRIBUTE, user)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"completed\":true}"))
                    .andExpect(status().isOk());
            verify(service).completePlanItem(period, user, 42L, true);
        }
    }
}
