package me.mzj.baton.workbench;

import me.mzj.baton.lang.capability.CapabilityRegistry;
import me.mzj.baton.lang.cases.CaseRunner;
import me.mzj.baton.lang.cases.DefaultCapabilities;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 验证台 Spring Bean 装配：同源暴露产品默认能力注册表与用例运行器。
 */
@Configuration
@EnableConfigurationProperties(BatonWorkbenchProperties.class)
public class WorkbenchConfiguration {

    @Bean
    public CapabilityRegistry capabilityRegistry() {
        return DefaultCapabilities.registry();
    }

    @Bean
    public CaseRunner caseRunner(CapabilityRegistry capabilityRegistry) {
        return new CaseRunner(capabilityRegistry);
    }
}
