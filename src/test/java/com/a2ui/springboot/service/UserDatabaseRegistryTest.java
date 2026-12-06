package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.a2ui.springboot.service.UserDatabaseRegistry.EntrySpec;
import com.a2ui.springboot.service.UserDatabaseRegistry.UserDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class UserDatabaseRegistryTest {

    @Test
    void resolvesDefaultAndRejectsInvalidOrUnavailableKeys() {
        JdbcTemplate primaryJdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager primaryTx = mock(PlatformTransactionManager.class);

        List<EntrySpec> specs = List.of(
                new EntrySpec("retail", "Retail", "retail_orders", "retail_orders",
                        "jdbc:postgresql://127.0.0.1:54329/a2ui_user_retail", "a2ui_user_retail", ""),
                new EntrySpec("evil_host", "Evil", "bad", "bad",
                        "jdbc:postgresql://evil.example.com:5432/other", "user", "secret")
        );

        UserDatabaseRegistry registry = new UserDatabaseRegistry("dev", specs, primaryJdbc, primaryTx);
        try {
            UserDatabase def = registry.resolveOrDefault(null);
            assertThat(def.key()).isEqualTo("dev");
            assertThat(def.jdbcTemplate()).isSameAs(primaryJdbc);
            assertThat(registry.resolveOrDefault("   ").key()).isEqualTo("dev");

            // S1/S2: null, blank, invalid regex, or unknown key
            assertThatThrownBy(() -> registry.require(null)).isInstanceOf(UnknownDatabaseException.class);
            assertThatThrownBy(() -> registry.require("")).isInstanceOf(UnknownDatabaseException.class);
            assertThatThrownBy(() -> registry.require("bad-key!")).isInstanceOf(UnknownDatabaseException.class);
            assertThatThrownBy(() -> registry.require("unknown_db")).isInstanceOf(UnknownDatabaseException.class);

            // S5/S8: missing password or non-loopback host stays unavailable
            assertThatThrownBy(() -> registry.require("retail")).isInstanceOf(DatabaseUnavailableException.class);
            assertThatThrownBy(() -> registry.require("evil_host")).isInstanceOf(DatabaseUnavailableException.class);

            // S8: listDatabases exposes safe metadata only
            List<DatabaseInfoResponse> infos = registry.listDatabases();
            assertThat(infos).extracting(DatabaseInfoResponse::key).containsExactly("dev", "retail", "evil_host");
            assertThat(infos.get(0).available()).isTrue();
            assertThat(infos.get(1).available()).isFalse();
            assertThat(infos.get(2).available()).isFalse();
        } finally {
            registry.destroy();
        }
    }
}
