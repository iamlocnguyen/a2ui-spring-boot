package com.a2ui.springboot.service;

import java.util.Collection;

/**
 * Extension point for registering domain-specific A2UI components at application startup.
 */
public interface A2uiComponentProvider {

    Collection<A2uiComponentSpec> components();
}
