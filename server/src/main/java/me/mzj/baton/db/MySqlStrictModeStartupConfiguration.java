package me.mzj.baton.db;

import me.mzj.baton.lang.db.MySqlStrictModeChecker;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 服务启动时的主数据源严格模式守卫：
 * 主数据源为 MySQL 时（H2 测试数据源自动跳过），在 Flyway 迁移与业务 Bean 使用数据库之前核对
 * {@code @@SESSION.sql_mode} 必须含 {@code STRICT_TRANS_TABLES} 或 {@code STRICT_ALL_TABLES}，否则拒绝启动。
 */
@Configuration
public class MySqlStrictModeStartupConfiguration {

    public static final String VALIDATOR_BEAN_NAME = "mySqlStrictModeStartupValidator";

    @Bean(name = VALIDATOR_BEAN_NAME)
    public InitializingBean mySqlStrictModeStartupValidator(DataSource dataSource) {
        return () -> MySqlStrictModeChecker.verifyIfMySql(dataSource);
    }

    @Bean
    public static BeanFactoryPostProcessor orderStrictModeCheckBeforeFlyway() {
        return beanFactory -> {
            for (String targetBean : List.of("flyway", "flywayInitializer")) {
                if (!beanFactory.containsBeanDefinition(targetBean)) {
                    continue;
                }
                BeanDefinition bd = beanFactory.getBeanDefinition(targetBean);
                String[] existing = bd.getDependsOn();
                List<String> merged = new ArrayList<>();
                if (existing != null) {
                    merged.addAll(Arrays.asList(existing));
                }
                if (!merged.contains(VALIDATOR_BEAN_NAME)) {
                    merged.add(VALIDATOR_BEAN_NAME);
                    bd.setDependsOn(merged.toArray(String[]::new));
                }
            }
        };
    }
}
