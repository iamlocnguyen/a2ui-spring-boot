package com.a2ui.springboot.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Ensures PostgreSQL 1-to-1 foreign keys with {@code ON DELETE CASCADE} exist between
 * {@code chat_messages}, {@code chat_ui}, and {@code chat_state}.
 *
 * <p>Hibernate's {@code ddl-auto: update} creates the tables from JPA entities but does not add
 * DB-level cascade constraints when entities intentionally store raw UUIDs instead of
 * {@code @OneToOne} associations. Running this idempotent DDL block at startup guarantees zero
 * orphaned rows when a session or message is deleted.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatUiSchemaInitializer implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    /**
     * Adds {@code fk_chat_ui_message} and {@code fk_chat_state_ui} if they do not already exist.
     *
     * @param args application startup arguments (unused)
     */
    @Override
    public void run(ApplicationArguments args) {
        jdbcTemplate.execute("""
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_chat_ui_message') THEN
                        ALTER TABLE chat_ui
                            ADD CONSTRAINT fk_chat_ui_message
                            FOREIGN KEY (message_id) REFERENCES chat_messages(id) ON DELETE CASCADE;
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_chat_state_ui') THEN
                        ALTER TABLE chat_state
                            ADD CONSTRAINT fk_chat_state_ui
                            FOREIGN KEY (message_id) REFERENCES chat_ui(message_id) ON DELETE CASCADE;
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_saved_ui_prompt_template') THEN
                        ALTER TABLE saved_ui_prompts
                            ADD CONSTRAINT fk_saved_ui_prompt_template
                            FOREIGN KEY (template_id) REFERENCES saved_ui_templates(id) ON DELETE CASCADE;
                    END IF;
                    -- Drop legacy NOT NULL version columns if present so Last-Write-Wins inserts succeed.
                    ALTER TABLE chat_ui DROP COLUMN IF EXISTS version;
                    ALTER TABLE chat_state DROP COLUMN IF EXISTS version;
                END $$;
                """);
        log.info("Verified 1-to-1 CASCADE foreign keys for chat_ui and chat_state");
    }
}
