package com.xinhe.nexus.management.controller;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.AuthConstants;
import com.xinhe.nexus.management.auth.LoginRequest;
import com.xinhe.nexus.management.auth.ManagementAuthService;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.auth.PersonalProfile;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.List;
import com.xinhe.nexus.management.auth.UserAccountRepository.SwitchAccount;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final ManagementAuthService authService;

    public AuthController(ManagementAuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<?>> login(
            @RequestBody LoginRequest loginRequest,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        ManagementAuthService.LoginResult result = authService.authenticate(loginRequest, request, response);
        if (result.ticket() != null) {
            return ResponseEntity.ok(ApiResponse.success(Map.of(
                    "ticket", result.ticket(), "companies", result.companies())));
        }
        return loginResponse(result);
    }

    @PostMapping("/login/company")
    public ResponseEntity<ApiResponse<?>> selectCompany(@RequestBody CompanySelection selection,
                                                        HttpServletRequest request, HttpServletResponse response) {
        return loginResponse(authService.selectCompany(selection.ticket(), selection.accountId(), request, response));
    }

    private ResponseEntity<ApiResponse<?>> loginResponse(ManagementAuthService.LoginResult result) {
        if (result.user() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ApiResponse<>(401, result.message(), null, null, Instant.now()));
        }
        return ResponseEntity.ok(ApiResponse.success(result.user()));
    }

    @GetMapping("/current")
    public ApiResponse<ManagementUser> current(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser
    ) {
        return ApiResponse.success(currentUser);
    }

    @GetMapping("/switch-accounts")
    public ApiResponse<List<SwitchAccount>> switchAccounts(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser) {
        return ApiResponse.success(authService.switchAccounts(currentUser));
    }

    @PostMapping("/switch-account")
    public ApiResponse<ManagementUser> switchAccount(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser,
            @RequestBody AccountSelection selection, HttpServletRequest request, HttpServletResponse response) {
        return ApiResponse.success(authService.switchAccount(currentUser, selection.accountId(),
                selection.companyId(), request, response));
    }

    public record AccountSelection(long accountId, long companyId) {
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        authService.logout(request, response);
        return ApiResponse.success(null);
    }

    @GetMapping("/profile")
    public ApiResponse<PersonalProfile> profile(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser
    ) {
        return ApiResponse.success(authService.getProfile(currentUser.id()));
    }

    @PutMapping("/profile")
    public ResponseEntity<ApiResponse<ManagementUser>> updateProfile(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser,
            @RequestBody ProfileUpdateRequest body
    ) {
        try {
            ManagementUser updated = authService.updateProfile(
                    currentUser.id(), currentUser.companyId(), body.displayName(), body.phone(), body.email());
            return ResponseEntity.ok(ApiResponse.success(updated));
        } catch (IllegalArgumentException exception) {
            return ResponseEntity.badRequest()
                    .body(new ApiResponse<>(400, exception.getMessage(), null, null, Instant.now()));
        }
    }

    @PostMapping("/password")
    public ResponseEntity<ApiResponse<Void>> changePassword(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser currentUser,
            @RequestBody ChangePasswordRequest body
    ) {
        try {
            if (!authService.changePassword(
                    currentUser.id(), body.currentPassword(), body.newPassword(), body.confirmPassword())) {
                return ResponseEntity.badRequest().body(ApiResponse.failure(400, "当前密码不正确"));
            }
            return ResponseEntity.ok(ApiResponse.success(null));
        } catch (IllegalArgumentException exception) {
            return ResponseEntity.badRequest().body(ApiResponse.failure(400, exception.getMessage()));
        }
    }

    public record CompanySelection(String ticket, long accountId) {
    }

    public record ProfileUpdateRequest(String displayName, String phone, String email) {
    }

    public record ChangePasswordRequest(
            String currentPassword,
            String newPassword,
            String confirmPassword
    ) {
    }
}
