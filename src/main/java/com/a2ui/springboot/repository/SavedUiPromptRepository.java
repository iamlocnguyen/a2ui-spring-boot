package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.SavedUiPrompt;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link SavedUiPrompt} trigger variations.
 */
public interface SavedUiPromptRepository extends JpaRepository<SavedUiPrompt, UUID> {

    /**
     * Finds a saved UI trigger entry by its normalized prompt key.
     *
     * @param normalizedPrompt lowercase, whitespace-collapsed user prompt
     * @return matching {@link SavedUiPrompt} if present
     */
    Optional<SavedUiPrompt> findByNormalizedPrompt(String normalizedPrompt);

    /**
     * Lists all prompt variations currently bound to a template.
     *
     * @param templateId owning template identifier
     * @return ordered or stored list of prompt variations
     */
    List<SavedUiPrompt> findByTemplateId(UUID templateId);

    /**
     * Removes all prompt variations owned by {@code templateId}.
     *
     * @param templateId owning template identifier
     */
    void deleteByTemplateId(UUID templateId);

    /**
     * Removes any prompt entries colliding with newly generated normalized prompts so upserts remain
     * conflict-free.
     *
     * @param normalizedPrompts collection of normalized prompt keys to clear
     */
    void deleteByNormalizedPromptIn(Collection<String> normalizedPrompts);
}
