package com.xinhe.nexus.management.service;

import java.util.List;

public final class ManagementDtos {
    private ManagementDtos() {
    }

    public record CompanyCreate(
            String companyName, Long upstreamCompanyId, String contactName, String contactPhone, String administratorPhone
    ) {
        public CompanyCreate(String companyName, Long upstreamCompanyId, String contactName, String contactPhone) {
            this(companyName, upstreamCompanyId, contactName, contactPhone, null);
        }
    }

    public record CompanyUpdate(
            String companyName, String contactName, String contactPhone, String status, int version
    ) {
    }

    public record OrgSave(
            String orgName, Long parentId, Long managerUserId, Long managerPositionId,
            String contactPhone, String description, String status, Integer version, List<Long> managerPositionIds
    ) {
        public OrgSave(String name, Long parent, Long manager, Long position, String phone,
                       String description, String status, Integer version) {
            this(name, parent, manager, position, phone, description, status, version, null);
        }
    }

    public record PositionSave(
            Long orgUnitId, String positionName, String responsibilities,
            String status, Integer version
    ) {
    }

    public record UserCreate(
            Long companyId, String username, String displayName,
            String phone, String email, boolean companyAdmin, Long positionId
    ) {
    }

    public record CrossCompanyCreate(String phone, long sourceUserId, long sourceCompanyId,
                                     Long sourceProfileId, long companyId, Long positionId, boolean companyAdmin) {
    }

    public record CrossCompanyPhoneChange(String phone, long sourceUserId, String newPhone) {
    }

    public record UserUpdate(
            String displayName, String phone, String email, String status,
            Boolean companyAdmin, Integer version
    ) {
    }

    public record StatusUpdate(String status, int version) {
    }

    public record PositionPermissions(List<Long> permissionIds) {
    }

    public record UserPosition(Long positionId) {
    }

    public record UserPermissions(List<Long> directPermissionIds) {
    }

    public record ResetPassword(String newPassword) {
    }

    public record OnboardingInvitationCreate(String candidateName, Long departmentId, Long positionId, Integer expiresInDays) {
    }

    public record OnboardingInvitationRegenerate(Integer expiresInDays) {
    }

    public record EducationInput(String startMonth, String endMonth, String educationLevel, String schoolName) {
    }

    public record OnboardingSubmit(
            String gender, String birthDate, String idType, String idNumber,
            String phone, String email, String address,
            String emergencyContactName, String emergencyContactRelation, String emergencyContactPhone,
            String username, String password, String confirmPassword,
            List<EducationInput> educations
    ) {
    }
}
