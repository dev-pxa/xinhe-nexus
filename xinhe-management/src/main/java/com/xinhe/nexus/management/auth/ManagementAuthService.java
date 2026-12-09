package com.xinhe.nexus.management.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import com.xinhe.nexus.management.auth.UserAccountRepository.SwitchAccount;
import com.xinhe.nexus.management.service.ManagementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class ManagementAuthService {
    private static final Duration DEFAULT_SESSION_TTL = Duration.ofHours(12);
    private static final Duration REMEMBERED_SESSION_TTL = Duration.ofDays(30);

    private static final String REMEMBERED_SESSION_SUFFIX = ":remember";
    private static final DefaultRedisScript<Long> ROTATE_SESSION = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl <= 0 then return 0 end
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ttl)
            redis.call('DEL', KEYS[1])
            return ttl
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final UserAccountRepository userAccountRepository;
    private final PasswordEncoder passwordEncoder;
    @org.springframework.beans.factory.annotation.Value("${xinhe.secure-cookie:false}")
    private boolean forceSecureCookie;

    public ManagementAuthService(
            StringRedisTemplate redisTemplate,
            UserAccountRepository userAccountRepository,
            PasswordEncoder passwordEncoder
    ) {
        this.redisTemplate = redisTemplate;
        this.userAccountRepository = userAccountRepository;
        this.passwordEncoder = passwordEncoder;
    }

    public ManagementUser login(LoginRequest request, HttpServletRequest servletRequest, HttpServletResponse response) {
        return authenticate(request, servletRequest, response).user();
    }

    public LoginResult authenticate(LoginRequest request, HttpServletRequest servletRequest, HttpServletResponse response) {
        List<ManagementUser> choices;
        try {
            choices = verifyPassword(request);
        } catch (ManagementException failure) {
            return new LoginResult(null, failure.getMessage());
        }
        boolean remember = Boolean.TRUE.equals(request.remember());
        if (choices.size() == 1) return signIn(choices.getFirst(), remember, servletRequest, response);

        String ticket = UUID.randomUUID().toString();
        String candidates = choices.stream().map(this::sessionValue).collect(Collectors.joining(","));
        redisTemplate.opsForValue().set("xinhe:login-choice:" + ticket,
                remember + ";" + candidates, Duration.ofMinutes(5));
        return new LoginResult(null, null, ticket, choices.stream()
                .map(user -> new CompanyChoice(user.id(), user.companyName())).toList());
    }

    List<ManagementUser> verifyPassword(LoginRequest request) {
        if (request == null || request.password() == null || request.password().isBlank()) {
            throw new ManagementException(HttpStatus.UNAUTHORIZED, "请输入密码");
        }
        boolean legacyPhoneOnly = request.identifier() == null && request.phone() != null;
        String identifier = request.identifier() != null ? request.identifier()
                : (legacyPhoneOnly ? request.phone() : request.username());
        if (identifier == null || identifier.isBlank()) throw new ManagementException(HttpStatus.UNAUTHORIZED, "请输入登录账号");
        identifier = identifier.strip();
        List<UserAccount> accounts;
        if (UserPhone.isMobile(identifier)) {
            accounts = userAccountRepository.findByPhone(identifier);
        } else if (!legacyPhoneOnly) {
            UserAccount administrator = userAccountRepository.findByUsername(identifier);
            accounts = administrator == null ? List.of() : List.of(administrator);
        } else {
            throw new ManagementException(HttpStatus.UNAUTHORIZED, "当前用户不存在");
        }
        if (accounts.isEmpty()) throw new ManagementException(HttpStatus.UNAUTHORIZED, "当前用户不存在");

        var choices = new ArrayList<ManagementUser>();
        boolean verified = false;
        // Accounts created through the platform share a hash. Verify each distinct hash once.
        var verifiedHashes = new java.util.HashMap<String, Boolean>();
        for (UserAccount account : accounts) {
            if (!verifiedHashes.computeIfAbsent(account.passwordHash(),
                    hash -> passwordEncoder.matches(request.password(), hash))) continue;
            verified = true;
            if (!"ENABLED".equals(account.status())) continue;
            ManagementUser user = userAccountRepository.toManagementUser(account);
            if (user != null) choices.add(user);
        }
        if (!verified) {
            userAccountRepository.recordLoginFailure(accounts.getFirst().id());
            throw new ManagementException(HttpStatus.UNAUTHORIZED, "密码错误");
        }
        if (choices.isEmpty()) throw new ManagementException(HttpStatus.UNAUTHORIZED, "暂无可登录的账号，请联系管理员");
        return choices;
    }

    public LoginResult selectCompany(String ticket, long accountId, HttpServletRequest request,
                                     HttpServletResponse response) {
        if (ticket == null || !ticket.matches("[a-f0-9-]{36}")) return invalidChoice();
        String selection = redisTemplate.opsForValue().getAndDelete("xinhe:login-choice:" + ticket);
        if (selection == null) return invalidChoice();
        String[] parts = selection.split(";", 2);
        for (String candidate : parts[1].split(",")) {
            if (!candidate.startsWith(accountId + ":")) continue;
            ManagementUser user = restoreSession(candidate);
            if (user != null) return signIn(user, Boolean.parseBoolean(parts[0]), request, response);
        }
        return invalidChoice();
    }

    private LoginResult invalidChoice() {
        return new LoginResult(null, "登录选择已失效，请重新登录");
    }

    private String sessionValue(ManagementUser user) {
        return user.id() + ":" + user.authVersion() + ":" + (user.companyId() == null ? 0 : user.companyId());
    }

    LoginResult signIn(ManagementUser user, boolean remember, HttpServletRequest servletRequest,
                               HttpServletResponse response) {
        Duration ttl = remember ? REMEMBERED_SESSION_TTL : DEFAULT_SESSION_TTL;
        String token = UUID.randomUUID().toString().replace("-", "");
        redisTemplate.opsForValue().set(
                AuthConstants.SESSION_KEY_PREFIX + token,
                sessionValue(user) + (remember ? REMEMBERED_SESSION_SUFFIX : ""), ttl);
        userAccountRepository.recordLoginSuccess(user.id());
        response.addHeader(HttpHeaders.SET_COOKIE,
                sessionCookie(token, ttl, remember, servletRequest.isSecure()).toString());
        return new LoginResult(user, null);
    }

    public List<SwitchAccount> switchAccounts(ManagementUser current) {
        return userAccountRepository.switchAccounts(current);
    }

    public ManagementUser switchAccount(ManagementUser current, long accountId, long companyId,
                                        HttpServletRequest request, HttpServletResponse response) {
        if (accountId == current.id() || !switchAccounts(current).stream().anyMatch(
                account -> account.accountId() == accountId && Long.valueOf(companyId).equals(account.companyId()))) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "该公司账号暂不可切换");
        }
        UserAccount account = userAccountRepository.findById(accountId);
        ManagementUser target = account == null || !"ENABLED".equals(account.status())
                ? null : userAccountRepository.toManagementUser(account, companyId);
        // Verify the source and target are still linked for the same authentication versions.
        if (target == null || !userAccountRepository.canSwitch(current, target)) {
            throw new ManagementException(HttpStatus.FORBIDDEN, "该公司账号暂不可切换");
        }

        String oldToken = resolveToken(request);
        if (oldToken == null || oldToken.isBlank()) throw expiredSwitch();
        String oldKey = AuthConstants.SESSION_KEY_PREFIX + oldToken;
        String oldValue = redisTemplate.opsForValue().get(oldKey);
        String expected = sessionValue(current);
        boolean remembered = (expected + REMEMBERED_SESSION_SUFFIX).equals(oldValue);
        if (!remembered && !expected.equals(oldValue)) throw expiredSwitch();

        String nextToken = UUID.randomUUID().toString().replace("-", "");
        Long ttl = redisTemplate.execute(ROTATE_SESSION, List.of(oldKey, AuthConstants.SESSION_KEY_PREFIX + nextToken),
                oldValue, sessionValue(target) + (remembered ? REMEMBERED_SESSION_SUFFIX : ""));
        if (ttl == null || ttl <= 0) throw expiredSwitch();
        response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie(nextToken, Duration.ofMillis(ttl),
                remembered || ttl > DEFAULT_SESSION_TTL.toMillis(), request.isSecure()).toString());
        return target;
    }

    private ManagementException expiredSwitch() {
        return new ManagementException(HttpStatus.UNAUTHORIZED, "登录已过期，请重新登录");
    }

    public ManagementUser currentUser(HttpServletRequest request) {
        String token = resolveToken(request);
        if ("/api/ai/mcp".equals(request.getRequestURI()) && request.getHeader("X-Xinhe-Mcp-Grant") != null) {
            String grant = redisTemplate.opsForValue().getAndDelete("xinhe:mcp:grant:" + request.getHeader("X-Xinhe-Mcp-Grant"));
            if (grant == null) return null;
            String[] fields = grant.split("\n", -1);
            if (fields.length != 4 || !fields[1].equals(request.getHeader("X-Xinhe-Account"))) return null;
            token = fields[0];
            request.setAttribute("mcpScope", fields[2]);
            request.setAttribute("mcpTask", fields[3]);
        }
        if (token == null || token.isBlank()) {
            return null;
        }
        String session = redisTemplate.opsForValue().get(AuthConstants.SESSION_KEY_PREFIX + token);
        if (session == null) {
            return null;
        }
        ManagementUser user = restoreSession(session);
        if (user == null) redisTemplate.delete(AuthConstants.SESSION_KEY_PREFIX + token);
        return user;
    }

    /** Redeemable only at the local MCP endpoint for one method/tool and one task. */
    public String issueMcpGrant(String sessionToken, String account, String scope, String task) {
        String grant = UUID.randomUUID().toString();
        redisTemplate.opsForValue().set("xinhe:mcp:grant:" + grant,
                String.join("\n", sessionToken, account, scope, task), Duration.ofSeconds(25));
        return grant;
    }

    private ManagementUser restoreSession(String session) {
        String[] parts = session.split(":", 4);
        if (parts.length < 3) return null;
        try {
            long companyId = Long.parseLong(parts[2]);
            UserAccount account = userAccountRepository.findById(Long.parseLong(parts[0]));
            if (account == null || !"ENABLED".equals(account.status())
                    || account.authVersion() != Long.parseLong(parts[1])) return null;
            ManagementUser user = userAccountRepository.toManagementUser(account, companyId == 0 ? null : companyId);
            return user != null && (companyId != 0 || user.companyId() == null) ? user : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static String accountContext(ManagementUser user) {
        return user.id() + ":" + (user.companyId() == null ? 0 : user.companyId());
    }

    public void logout(HttpServletRequest request, HttpServletResponse response) {
        String expected = request.getHeader("X-Xinhe-Account");
        if (expected != null) {
            ManagementUser user = currentUser(request);
            if (user != null && !expected.equals(accountContext(user))) {
                throw new ManagementException(HttpStatus.CONFLICT, "登录账号已切换，请刷新页面后继续");
            }
        }
        String token = resolveToken(request);
        if (token != null && !token.isBlank()) {
            redisTemplate.delete(AuthConstants.SESSION_KEY_PREFIX + token);
        }
        response.addHeader(HttpHeaders.SET_COOKIE,
                ResponseCookie.from(AuthConstants.COOKIE_NAME, "")
                        .httpOnly(true).secure(forceSecureCookie || request.isSecure()).sameSite("Lax")
                        .path("/").maxAge(Duration.ZERO).build().toString());
    }

    public PersonalProfile getProfile(long userId) {
        return userAccountRepository.findProfile(userId);
    }

    public ManagementUser updateProfile(long userId, Long companyId, String displayName, String phone, String email) {
        String normalizedName = requireText(displayName, "姓名", 64);
        String normalizedPhone = optionalText(phone, "手机号", 32);
        String normalizedEmail = optionalText(email, "邮箱", 128);
        if (normalizedEmail != null
                && !normalizedEmail.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) {
            throw new IllegalArgumentException("邮箱格式不正确");
        }
        userAccountRepository.updateProfile(userId, normalizedName, normalizedPhone, normalizedEmail);
        UserAccount account = userAccountRepository.findById(userId);
        return account == null ? null : userAccountRepository.toManagementUser(account, companyId);
    }

    public boolean changePassword(
            long userId,
            String currentPassword,
            String newPassword,
            String confirmPassword
    ) {
        if (newPassword == null || !newPassword.equals(confirmPassword)) {
            throw new IllegalArgumentException("两次输入的新密码不一致");
        }
        UserAccount account = userAccountRepository.findById(userId);
        if (account == null || currentPassword == null
                || !passwordEncoder.matches(currentPassword, account.passwordHash())) {
            return false;
        }
        PasswordPolicy.validate(newPassword);
        return userAccountRepository.updatePassword(userId, account.passwordHash(), passwordEncoder.encode(newPassword));
    }

    public void validatePassword(String password) {
        PasswordPolicy.validate(password);
    }

    public record CompanyChoice(long accountId, String companyName) {
    }

    public record LoginResult(ManagementUser user, String message, String ticket, List<CompanyChoice> companies) {
        public LoginResult(ManagementUser user, String message) {
            this(user, message, null, List.of());
        }
    }

    private String requireText(String value, String label, int maxLength) {
        String normalized = optionalText(value, label, maxLength);
        if (normalized == null) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        return normalized;
    }

    private String optionalText(String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.length() > maxLength) {
            throw new IllegalArgumentException(label + "长度不能超过" + maxLength + "位");
        }
        return normalized;
    }

    private ResponseCookie sessionCookie(String token, Duration ttl, boolean remember, boolean secure) {
        ResponseCookie.ResponseCookieBuilder cookie = ResponseCookie.from(AuthConstants.COOKIE_NAME, token)
                .httpOnly(true).secure(forceSecureCookie || secure).sameSite("Lax").path("/");
        if (remember) {
            cookie.maxAge(ttl);
        }
        return cookie.build();
    }

    private String resolveToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        return Arrays.stream(cookies)
                .filter(cookie -> AuthConstants.COOKIE_NAME.equals(cookie.getName()))
                .map(Cookie::getValue).findFirst().orElse(null);
    }
}
