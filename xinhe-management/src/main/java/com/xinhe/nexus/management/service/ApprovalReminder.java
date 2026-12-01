package com.xinhe.nexus.management.service;

record ApprovalReminder(
        long company,
        ApprovalCenterService.Kind kind,
        long id,
        String node,
        Trigger trigger,
        int revision,
        String attempt) {
    ApprovalReminder(
            long company,
            ApprovalCenterService.Kind kind,
            long id,
            String node,
            Trigger trigger,
            int revision) {
        this(company, kind, id, node, trigger, revision, null);
    }

    ApprovalReminder(
            long company, ApprovalCenterService.Kind kind, long id, String node, Trigger trigger) {
        this(company, kind, id, node, trigger, 0);
    }

    boolean result() {
        return trigger == Trigger.RESULT;
    }

    enum Trigger {
        AUTOMATIC,
        NUDGE,
        RESULT
    }
}
