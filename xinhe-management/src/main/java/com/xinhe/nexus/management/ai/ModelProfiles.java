package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.util.*;

@Service
class ModelProfiles {
    record Profile(
            String id,
            String provider,
            String baseUrl,
            String modelName,
            int revision,
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cachePrice,
            boolean hasKey) {}

    record Resolved(Profile profile, String key, boolean nativeApi) {
        @Override
        public String toString() {
            return profile.id();
        }
    }

    record Edit(
            String id,
            String provider,
            String baseUrl,
            String apiKey,
            String modelName,
            BigDecimal inputPrice,
            BigDecimal outputPrice,
            BigDecimal cachePrice,
            int expectedVersion) {
        @Override
        public String toString() {
            return "模型配置";
        }
    }

    private static final String SELECT =
            """
SELECT p.*,r.input_price,r.output_price,r.cache_price
FROM ai_model_profile p JOIN ai_model_price r ON p.id=r.profile_id AND p.revision=r.revision
""";
    private final JdbcTemplate db;
    private final ModelSecrets secrets;
    private final String envUrl, envKey;

    ModelProfiles(
            JdbcTemplate db,
            ModelSecrets secrets,
            @Value("${DASHSCOPE_API_KEY:}") String key,
            @Value("${xinhe.ai.dashscope-url:https://dashscope.aliyuncs.com}") String url) {
        this.db = db;
        this.secrets = secrets;
        envKey = key;
        envUrl = normalize(url);
    }

    static String normalize(String url) {
        return url.strip().replaceFirst("/+$", "");
    }

    private Profile profile(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Profile(
                r.getString("id"),
                r.getString("provider"),
                Objects.requireNonNullElse(r.getString("base_url"), envUrl),
                r.getString("model_name"),
                r.getInt("revision"),
                r.getBigDecimal("input_price"),
                r.getBigDecimal("output_price"),
                r.getBigDecimal("cache_price"),
                r.getString("key_cipher") != null || !envKey.isBlank());
    }

    List<Profile> list() {
        return db.query(SELECT + " WHERE NOT p.retired ORDER BY p.created_at,p.id", this::profile);
    }

    Resolved resolve(String id) {
        var rows =
                db.query(
                        SELECT
                                + (id == null
                                        ? " JOIN ai_model_setting s ON s.profile_id=p.id WHERE"
                                                + " s.id=1"
                                        : " WHERE p.id=?")
                                + " AND NOT p.retired",
                        (r, n) -> {
                            String encrypted = r.getString("key_cipher");
                            var config = profile(r, n);
                            String url = config.baseUrl();
                            boolean nativeApi =
                                    url.matches(
                                                    "https://dashscope(?:-[a-z0-9-]+)?[.]aliyuncs[.]com(?:/api/v1)?")
                                            || r.getString("base_url") == null
                                                    && (!url.endsWith("/v1")
                                                            || url.endsWith("/api/v1"));
                            return new Resolved(
                                    config,
                                    encrypted == null
                                            ? envKey
                                            : secrets.vault(false).decrypt(encrypted),
                                    nativeApi);
                        },
                        id == null ? new Object[] {} : new Object[] {id});
        if (rows.isEmpty()) throw new ManagementException(HttpStatus.NOT_FOUND, "模型配置不存在");
        return rows.getFirst();
    }

    private static void checkPrice(BigDecimal price) {
        if (price == null
                || price.signum() < 0
                || price.scale() > 8
                || price.compareTo(BigDecimal.valueOf(100000000)) >= 0)
            throw new IllegalArgumentException("请填写非负单价，最多8位整数和8位小数");
    }

    private static void checkUrl(String url) {
        try {
            URI uri = URI.create(url);
            if ("https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getQuery() == null
                    && uri.getFragment() == null
                    && url.length() <= 512
                    && !url.contains("\\")
                    && !uri.getHost().equalsIgnoreCase("localhost")
                    && !uri.getHost().matches("[0-9.]+|\\[.*\\]")) return;
        } catch (IllegalArgumentException ignored) {
        }
        throw new IllegalArgumentException("请填写不含密钥、参数的 HTTPS 模型服务域名及路径");
    }

    String edit(Edit c, long actor) {
        if (c.provider() == null
                || c.provider().isBlank()
                || c.provider().length() > 48
                || c.modelName() == null
                || !c.modelName().strip().matches("[a-zA-Z0-9_./:-]{1,64}")
                || c.baseUrl() == null) throw new IllegalArgumentException("请检查供应商、地址和模型名称");
        checkPrice(c.inputPrice());
        checkPrice(c.outputPrice());
        checkPrice(c.cachePrice());
        String url = normalize(c.baseUrl());
        Profile old =
                c.id() == null
                        ? null
                        : list().stream()
                                .filter(p -> p.id().equals(c.id()))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException("配置已删除"));
        boolean changed = old == null || !url.equals(old.baseUrl());
        if (changed) checkUrl(url);
        String key = Objects.toString(c.apiKey(), "").strip();
        if (key.length() > 4096
                || key.matches("(?s).*\\s.*")
                || key.isBlank() && (changed || !old.hasKey()))
            throw new IllegalArgumentException("新增配置或更换地址时请重新输入 API Key");
        String cipher = key.isEmpty() ? null : secrets.vault(true).encrypt(key);
        String id = old == null ? AiView.id() : old.id();
        int revision = old == null ? 1 : old.revision() + 1;
        if (old == null)
            db.update(
                    "INSERT INTO"
                        + " ai_model_profile(id,provider,base_url,key_cipher,model_name,revision)"
                        + " VALUES (?,?,?,?,?,?)",
                    id,
                    c.provider().strip(),
                    url,
                    cipher,
                    c.modelName().strip(),
                    revision);
        else
            db.update(
                    """
UPDATE ai_model_profile SET provider=?,base_url=IF(?, ?, base_url),key_cipher=COALESCE(?,key_cipher),
model_name=?,revision=? WHERE id=?
""",
                    c.provider().strip(),
                    changed || cipher != null,
                    url,
                    cipher,
                    c.modelName().strip(),
                    revision,
                    id);
        db.update(
                "INSERT INTO"
                    + " ai_model_price(profile_id,revision,input_price,output_price,cache_price,updated_by)"
                    + " VALUES(?,?,?,?,?,?)",
                id,
                revision,
                c.inputPrice(),
                c.outputPrice(),
                c.cachePrice(),
                actor);
        return id;
    }
}
