package com.xinhe.nexus.management.controller;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/approval-center")
public class ApprovalReminderController {
    private final ApprovalReminderService service;
    public ApprovalReminderController(ApprovalReminderService service) { this.service = service; }

    @GetMapping("/feishu-reminders")
    public ApiResponse<Boolean> enabled(@RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user) {
        return ApiResponse.success(service.enabled(user.companyId()));
    }

    @PostMapping("/feishu-reminders")
    public ApiResponse<Void> configure(@RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
                                       @RequestParam boolean enabled) {
        service.configure(user, enabled);
        return ApiResponse.success(null);
    }

    @PostMapping("/reminders/{type}/{id}")
    public ApiResponse<Void> nudge(@RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
        @PathVariable ApprovalCenterService.Kind type, @PathVariable long id, @RequestParam String node) {
        service.nudge(user, type, id, node);
        return ApiResponse.success(null);
    }
}
