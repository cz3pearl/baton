package me.mzj.baton.progress;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 构建进度 Spring 配置。
 */
@Configuration
@EnableConfigurationProperties(BatonProgressProperties.class)
public class ProgressConfiguration {
}
