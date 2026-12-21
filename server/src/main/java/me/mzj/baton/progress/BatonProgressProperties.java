package me.mzj.baton.progress;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 构建进度配置项。
 */
@ConfigurationProperties(prefix = "baton.progress")
public class BatonProgressProperties {

    private String repoRoot = "";

    public String getRepoRoot() {
        return repoRoot;
    }

    public void setRepoRoot(String repoRoot) {
        this.repoRoot = repoRoot;
    }
}
