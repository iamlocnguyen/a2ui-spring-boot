package com.a2ui.springboot.config;

import java.time.Clock;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
@EnableJpaAuditing(dateTimeProviderRef = "auditingDateTimeProvider")
public class JpaConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public DateTimeProvider auditingDateTimeProvider(Clock clock) {
        return () -> Optional.of(clock.instant());
    }

    @Bean
    public ApplicationRunner syncEnumCheckConstraints(ObjectProvider<JdbcTemplate> jdbcProvider) {
        return args -> {
            JdbcTemplate jdbc = jdbcProvider.getIfAvailable();
            if (jdbc == null) {
                return;
            }
            jdbc.execute("ALTER TABLE IF EXISTS chat_message DROP CONSTRAINT IF EXISTS chat_message_sender_check");
            jdbc.execute("ALTER TABLE IF EXISTS chat_message ADD CONSTRAINT chat_message_sender_check CHECK (sender IN ('USER', 'ASSISTANT'))");
            jdbc.execute("ALTER TABLE IF EXISTS a2ui_log DROP CONSTRAINT IF EXISTS a2ui_log_operation_check");
            jdbc.execute("ALTER TABLE IF EXISTS a2ui_log ADD CONSTRAINT a2ui_log_operation_check CHECK (operation IN ('GENERATE_UI', 'SUBMIT_ACTION', 'EDIT_UI', 'UPDATE_STATE', 'SQL_QUERY'))");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS sql_query (
                        surface_message_id UUID NOT NULL,
                        query_key VARCHAR(16) NOT NULL DEFAULT 'q1',
                        db_key VARCHAR(32) NOT NULL DEFAULT 'dev',
                        session_id UUID NOT NULL,
                        sql_text TEXT NOT NULL,
                        title VARCHAR(120) NOT NULL,
                        created_at TIMESTAMPTZ NOT NULL,
                        PRIMARY KEY (surface_message_id, query_key)
                    )
                    """);
            jdbc.execute("ALTER TABLE IF EXISTS sql_query ADD COLUMN IF NOT EXISTS query_key VARCHAR(16) NOT NULL DEFAULT 'q1'");
            jdbc.execute("ALTER TABLE IF EXISTS sql_query ADD COLUMN IF NOT EXISTS db_key VARCHAR(32) NOT NULL DEFAULT 'dev'");
            jdbc.execute("ALTER TABLE IF EXISTS sql_query DROP CONSTRAINT IF EXISTS sql_query_pkey");
            jdbc.execute("ALTER TABLE IF EXISTS sql_query ADD CONSTRAINT sql_query_pkey PRIMARY KEY (surface_message_id, query_key)");
            jdbc.execute("CREATE INDEX IF NOT EXISTS ix_sql_query_session_id ON sql_query (session_id, surface_message_id)");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS sql_write_action (
                        surface_message_id UUID NOT NULL,
                        action_key VARCHAR(16) NOT NULL DEFAULT 'w1',
                        db_key VARCHAR(32) NOT NULL DEFAULT 'dev',
                        session_id UUID NOT NULL,
                        sql_text TEXT NOT NULL,
                        param_names TEXT NOT NULL DEFAULT '',
                        created_at TIMESTAMPTZ NOT NULL,
                        PRIMARY KEY (surface_message_id, action_key)
                    )
                    """);
            jdbc.execute("CREATE INDEX IF NOT EXISTS ix_sql_write_action_session_id ON sql_write_action (session_id, surface_message_id)");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ui_template (
                        id UUID PRIMARY KEY,
                        db_key VARCHAR(32) NOT NULL DEFAULT 'dev',
                        name VARCHAR(80) NOT NULL,
                        name_normalized VARCHAR(80) NOT NULL,
                        document JSONB NOT NULL,
                        initial_state JSONB NOT NULL DEFAULT '{}'::jsonb,
                        pinned BOOLEAN NOT NULL DEFAULT FALSE,
                        source_session_id UUID,
                        source_message_id UUID,
                        source_revision BIGINT NOT NULL DEFAULT 0,
                        client_request_id VARCHAR(128),
                        created_at TIMESTAMPTZ NOT NULL,
                        updated_at TIMESTAMPTZ NOT NULL
                    )
                    """);
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_ui_template_pinned ON ui_template (db_key) WHERE pinned");
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_ui_template_name ON ui_template (db_key, name_normalized)");
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_ui_template_request ON ui_template (client_request_id) WHERE client_request_id IS NOT NULL");
            jdbc.execute("CREATE INDEX IF NOT EXISTS ix_ui_template_list ON ui_template (db_key, updated_at DESC, id)");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS template_sql_query (
                        template_id UUID NOT NULL REFERENCES ui_template(id) ON DELETE CASCADE,
                        query_key VARCHAR(16) NOT NULL DEFAULT 'q1',
                        db_key VARCHAR(32) NOT NULL DEFAULT 'dev',
                        sql_text TEXT NOT NULL,
                        title VARCHAR(120) NOT NULL,
                        PRIMARY KEY (template_id, query_key)
                    )
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS template_sql_write_action (
                        template_id UUID NOT NULL REFERENCES ui_template(id) ON DELETE CASCADE,
                        action_key VARCHAR(16) NOT NULL DEFAULT 'w1',
                        db_key VARCHAR(32) NOT NULL DEFAULT 'dev',
                        sql_text TEXT NOT NULL,
                        param_names TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY (template_id, action_key)
                    )
                    """);
        };
    }
}
