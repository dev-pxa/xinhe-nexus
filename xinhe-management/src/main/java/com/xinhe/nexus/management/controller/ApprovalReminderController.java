package com.xinhe.nexus.management.controller;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.*;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/approval-center")
public class ApprovalReminderController {
    private final ApprovalReminderService service;

    public ApprovalReminderController(ApprovalReminderService service) {
        this.service = service;
    }

    @GetMapping("/feishu-reminders")
    public ApiResponse<Boolean> enabled(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user) {
        return ApiResponse.success(service.enabled(user.companyId()));
    }

    @PostMapping("/feishu-reminders")
    public ApiResponse<Void> configure(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
            @RequestParam boolean enabled) {
        service.configure(user, enabled);
        return ApiResponse.success(null);
    }

    @GetMapping("/reminders/{type}/{id}")
    public ApiResponse<java.util.Map<String, Object>> history(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
            @PathVariable ApprovalCenterService.Kind type,
            @PathVariable long id,
            @RequestParam(required = false) Long company) {
        return ApiResponse.success(service.history(user, company, type, id));
    }

    @PostMapping("/reminders/{type}/{id}")
    public ApiResponse<String> nudge(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
            @PathVariable ApprovalCenterService.Kind type,
            @PathVariable long id,
            @RequestParam String node) {
        return ApiResponse.success(service.nudge(user, type, id, node));
    }
}
