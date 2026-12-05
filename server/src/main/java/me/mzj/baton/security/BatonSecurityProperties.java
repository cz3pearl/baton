package me.mzj.baton.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "baton.security")
public class BatonSecurityProperties {

    /**
     * Optional shared token protecting /api/** (except /api/health and CORS OPTIONS).
     * When blank, authentication is not enforced (suitable for local 127.0.0.1 binding).
     */
    private String apiToken = "";

    /**
     * Optional master key (Base64 32-byte key or passphrase) for encrypting provider API keys at rest.
     * When blank, Baton falls back to the local key file specified by encryptionKeyFile.
     */
    private String encryptionKey = "";

    /**
     * Path to local auto-generated master key file when encryptionKey is not explicitly configured.
     */
    private String encryptionKeyFile = "";

    public String getApiToken() {
        return apiToken;
    }

    public void setApiToken(String apiToken) {
        this.apiToken = apiToken != null ? apiToken : "";
    }

    public String getEncryptionKey() {
        return encryptionKey;
    }

    public void setEncryptionKey(String encryptionKey) {
        this.encryptionKey = encryptionKey != null ? encryptionKey : "";
    }

    public String getEncryptionKeyFile() {
        return encryptionKeyFile;
    }

    public void setEncryptionKeyFile(String encryptionKeyFile) {
        this.encryptionKeyFile = encryptionKeyFile != null ? encryptionKeyFile : "";
    }
}
