package me.mzj.baton.security;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class ApiKeyCryptoService {

    public static final String CIPHERTEXT_PREFIX = "enc:v1:";

    private static final Logger log = LoggerFactory.getLogger(ApiKeyCryptoService.class);
    private static final String CIPHER_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;

    private final SecretKey secretKey;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired
    public ApiKeyCryptoService(BatonSecurityProperties properties) {
        this.secretKey = resolveSecretKey(properties);
    }

    public static ApiKeyCryptoService withRawKeyMaterial(String keyMaterial) {
        BatonSecurityProperties props = new BatonSecurityProperties();
        props.setEncryptionKey(keyMaterial);
        return new ApiKeyCryptoService(props);
    }

    public boolean isEncrypted(String storedValue) {
        return storedValue != null && storedValue.startsWith(CIPHERTEXT_PREFIX);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        if (plaintext.isBlank()) {
            return "";
        }
        if (isEncrypted(plaintext)) {
            return plaintext;
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            byte[] combined = new byte[iv.length + cipherBytes.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherBytes, 0, combined, iv.length, cipherBytes.length);
            return CIPHERTEXT_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to encrypt provider API key", ex);
        }
    }

    public String decrypt(String storedValue) {
        if (storedValue == null || storedValue.isBlank()) {
            return storedValue;
        }
        if (!isEncrypted(storedValue)) {
            // Legacy plaintext row before encryption migration
            return storedValue;
        }

        String encoded = storedValue.substring(CIPHERTEXT_PREFIX.length()).trim();
        try {
            byte[] combined = Base64.getDecoder().decode(encoded);
            if (combined.length <= GCM_IV_BYTES + GCM_TAG_BYTES) {
                throw new IllegalArgumentException("Encrypted API key payload is truncated");
            }
            byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_BYTES);
            byte[] cipherBytes = Arrays.copyOfRange(combined, GCM_IV_BYTES, combined.length);

            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Failed to decrypt stored provider API key; verify BATON_ENCRYPTION_KEY or key file",
                    ex
            );
        }
    }

    private static SecretKey resolveSecretKey(BatonSecurityProperties properties) {
        String explicitKey = properties != null && properties.getEncryptionKey() != null
                ? properties.getEncryptionKey().trim()
                : "";
        if (!explicitKey.isEmpty()) {
            return new SecretKeySpec(deriveAes256Bytes(explicitKey), "AES");
        }

        String configuredFile = properties != null && properties.getEncryptionKeyFile() != null
                ? properties.getEncryptionKeyFile().trim()
                : "";
        Path keyFile = !configuredFile.isEmpty()
                ? Path.of(configuredFile)
                : Path.of(System.getProperty("user.home", "."), ".baton", "master.key");

        String material = loadOrCreateKeyFile(keyFile);
        return new SecretKeySpec(deriveAes256Bytes(material), "AES");
    }

    private static String loadOrCreateKeyFile(Path keyFile) {
        try {
            if (Files.isRegularFile(keyFile)) {
                String existing = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
                if (!existing.isEmpty()) {
                    return existing;
                }
            }

            Path parent = keyFile.toAbsolutePath().getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
                applyDirectoryOwnerPermissions(parent);
            }

            byte[] randomKey = new byte[AES_KEY_BYTES];
            new SecureRandom().nextBytes(randomKey);
            String encoded = Base64.getEncoder().encodeToString(randomKey);

            boolean posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
            try {
                if (posix && !Files.exists(keyFile)) {
                    Files.createFile(
                            keyFile,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                    );
                    Files.writeString(keyFile, encoded + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
                } else {
                    Files.writeString(
                            keyFile,
                            encoded + "\n",
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING
                    );
                    applyFileOwnerPermissions(keyFile, posix);
                }
                log.info("Initialized local API key master key file at {}", keyFile.toAbsolutePath());
                return encoded;
            } catch (FileAlreadyExistsException raceEx) {
                String winner = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
                if (!winner.isEmpty()) {
                    return winner;
                }
                throw raceEx;
            }
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Unable to initialize or read Baton encryption key file at " + keyFile.toAbsolutePath()
                            + "; set BATON_ENCRYPTION_KEY or check file permissions",
                    ex
            );
        }
    }

    private static void applyDirectoryOwnerPermissions(Path dir) {
        try {
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
        } catch (IOException ignored) {
            // Best-effort permission tightening
        }
    }

    private static void applyFileOwnerPermissions(Path file, boolean posix) {
        try {
            if (posix) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } else {
                File f = file.toFile();
                f.setReadable(false, false);
                f.setReadable(true, true);
                f.setWritable(false, false);
                f.setWritable(true, true);
            }
        } catch (IOException ignored) {
            // Best-effort permission tightening
        }
    }

    private static byte[] deriveAes256Bytes(String material) {
        try {
            byte[] decoded = Base64.getDecoder().decode(material);
            if (decoded.length == AES_KEY_BYTES) {
                return decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to SHA-256 derivation for human-supplied passphrases
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
