package com.neotys.extensions.action;

import com.neotys.extensions.action.engine.ActionEngine;
import javax.swing.Icon;
import java.util.List;

/**
 * Stub interface for NeoLoad Custom Action API.
 * Replace with actual neotys-custom-action-api JAR for production builds.
 */
public interface Action {
    String getType();
    List<ActionParameter> getDefaultActionParameters();
    Class<? extends ActionEngine> getEngineClass();
    Icon getIcon();
    String getDescription();
    String getDisplayName();
    String getDisplayPath();
    String getMinimumNeoLoadVersion();
    String getMaximumNeoLoadVersion();
    boolean getDefaultIsHit();
}
