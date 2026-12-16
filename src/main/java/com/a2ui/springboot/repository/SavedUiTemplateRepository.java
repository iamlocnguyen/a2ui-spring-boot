package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.SavedUiTemplate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link SavedUiTemplate} records.
 */
public interface SavedUiTemplateRepository extends JpaRepository<SavedUiTemplate, UUID> {

    /**
     * Finds a saved UI template by its normalized prompt key.
     *
     * @param normalizedPrompt lowercase, whitespace-collapsed user prompt
     * @return matching saved template if present
     */
    Optional<SavedUiTemplate> findByNormalizedPrompt(String normalizedPrompt);
}
