package me.mzj.baton.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(BatonSecurityProperties.class)
public class SecurityConfiguration {
}
