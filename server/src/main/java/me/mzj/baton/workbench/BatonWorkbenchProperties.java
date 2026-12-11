package me.mzj.baton.workbench;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 验证台配置项。
 */
@ConfigurationProperties(prefix = "baton.workbench")
public class BatonWorkbenchProperties {

    public static final String DEFAULT_CASES_DIR =
            "./server/src/test/resources/lang,./src/test/resources/lang";

    private String casesDir = DEFAULT_CASES_DIR;

    public String getCasesDir() {
        return casesDir;
    }

    public void setCasesDir(String casesDir) {
        this.casesDir = casesDir;
    }
}
