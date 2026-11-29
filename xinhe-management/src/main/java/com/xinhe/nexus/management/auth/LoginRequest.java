package com.xinhe.nexus.management.auth;

public record LoginRequest(String username, String password, Boolean remember, String phone, String identifier) {
    public LoginRequest(String username, String password, Boolean remember, String phone) {
        this(username, password, remember, phone, null);
    }

    public LoginRequest(String username, String password, Boolean remember) {
        this(username, password, remember, null, null);
    }
}
