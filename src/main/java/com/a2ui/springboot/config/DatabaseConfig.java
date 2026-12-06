package com.a2ui.springboot.config;

import com.a2ui.springboot.service.UserDatabaseRegistry;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UserDatabaseProperties.class)
public class DatabaseConfig {

    @Bean
    public UserDatabaseRegistry userDatabaseRegistry(
            UserDatabaseProperties properties,
            JdbcTemplate primaryJdbcTemplate,
            PlatformTransactionManager primaryTransactionManager
    ) {
        List<UserDatabaseRegistry.EntrySpec> specs = properties.getEntries().stream()
                .map(e -> new UserDatabaseRegistry.EntrySpec(
                        e.getKey(),
                        e.getLabel(),
                        e.getDescription(),
                        e.getTableName(),
                        e.getUrl(),
                        e.getUsername(),
                        e.getPassword()
                ))
                .toList();
        return new UserDatabaseRegistry(
                properties.getDefaultKey(),
                specs,
                primaryJdbcTemplate,
                primaryTransactionManager
        );
    }
}
