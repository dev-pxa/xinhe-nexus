package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.management.service.ProfileDataCrypto;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;

/** Store the wrapping key separately from database backups. Shared deployments inject it. */
@Component
final class ModelSecrets {
    private final String secret;
    private final Path file;
    private ProfileDataCrypto crypto;

    ModelSecrets(
            @Value("${xinhe.ai.master-key:}") String secret,
            @Value("${xinhe.ai.key-file:${user.home}/.xinhe/ai-master}") String file) {
        this.secret = secret.strip();
        this.file = Path.of(file).toAbsolutePath();
    }

    synchronized ProfileDataCrypto vault(boolean create) {
        if (crypto != null) return crypto;
        try {
            String key = secret;
            if (key.isEmpty()) {
                if (create && Files.notExists(file)) {
                    Files.createDirectories(file.getParent());
                    byte[] random = new byte[32];
                    new SecureRandom().nextBytes(random);
                    try {
                        Files.createFile(
                                file,
                                PosixFilePermissions.asFileAttribute(
                                        PosixFilePermissions.fromString("rw-------")));
                        Files.writeString(file, Base64.getEncoder().encodeToString(random));
                    } catch (FileAlreadyExistsException ignored) {
                    }
                }
                key = Files.readString(file).strip();
            }
            if (key.length() < 32) throw new IllegalStateException("模型主密钥至少需要32个字符");
            return crypto = new ProfileDataCrypto(key);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取模型主密钥，请检查密钥文件或挂载目录");
        }
    }
}
