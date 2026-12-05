package me.mzj.baton.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApiKeyCryptoServiceTest {

    @Test
    void encryptAndDecryptRoundTripUsesDistinctRandomIvAndHandlesLegacyPlaintext() {
        ApiKeyCryptoService crypto = ApiKeyCryptoService.withRawKeyMaterial("my-secret-passphrase-for-baton");

        String rawKey = "sk-ant-api03-secret-token-value-987654";
        String enc1 = crypto.encrypt(rawKey);
        String enc2 = crypto.encrypt(rawKey);

        assertThat(enc1).startsWith(ApiKeyCryptoService.CIPHERTEXT_PREFIX);
        assertThat(enc2).startsWith(ApiKeyCryptoService.CIPHERTEXT_PREFIX);
        assertThat(enc1).isNotEqualTo(enc2);
        assertThat(enc1).doesNotContain(rawKey);

        assertThat(crypto.decrypt(enc1)).isEqualTo(rawKey);
        assertThat(crypto.decrypt(enc2)).isEqualTo(rawKey);
        assertThat(crypto.encrypt(enc1)).isEqualTo(enc1);

        // Legacy plaintext & empty handling
        assertThat(crypto.decrypt("legacy-plain-key")).isEqualTo("legacy-plain-key");
        assertThat(crypto.encrypt(null)).isNull();
        assertThat(crypto.encrypt("   ")).isEmpty();
        assertThat(crypto.decrypt(null)).isNull();
        assertThat(crypto.decrypt("")).isEmpty();
    }

    @Test
    void decryptRejectsTamperedCiphertextOrWrongKey() {
        ApiKeyCryptoService cryptoA = ApiKeyCryptoService.withRawKeyMaterial("key-material-A");
        ApiKeyCryptoService cryptoB = ApiKeyCryptoService.withRawKeyMaterial("key-material-B");

        String encrypted = cryptoA.encrypt("sk-live-sensitive-key");

        assertThatThrownBy(() -> cryptoB.decrypt(encrypted))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to decrypt");

        assertThatThrownBy(() -> cryptoA.decrypt("enc:v1:not-valid-base64!!!"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void autoGeneratesOwnerOnlyKeyFileAndPersistsAcrossRestarts(@TempDir Path tempDir) throws Exception {
        Path keyFile = tempDir.resolve("nested").resolve("master.key");
        BatonSecurityProperties props = new BatonSecurityProperties();
        props.setEncryptionKeyFile(keyFile.toString());

        ApiKeyCryptoService firstInstance = new ApiKeyCryptoService(props);
        String ciphertext = firstInstance.encrypt("gemini-api-key-12345");

        assertThat(Files.isRegularFile(keyFile)).isTrue();
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(keyFile);
            assertThat(perms).containsExactlyInAnyOrder(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
        }

        ApiKeyCryptoService restartedInstance = new ApiKeyCryptoService(props);
        assertThat(restartedInstance.decrypt(ciphertext)).isEqualTo("gemini-api-key-12345");
    }
}
