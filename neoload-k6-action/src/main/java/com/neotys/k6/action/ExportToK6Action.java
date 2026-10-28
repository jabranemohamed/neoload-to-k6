package com.neotys.k6.action;

import com.google.auto.service.AutoService;
import com.neotys.extensions.action.Action;
import com.neotys.extensions.action.ActionParameter;
import com.neotys.extensions.action.engine.ActionEngine;

import javax.swing.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NeoLoad Custom Action: Export to K6.
 *
 * This action appears in the NeoLoad action palette under "Tools".
 * When executed (via a Check or Run), it reads the NeoLoad project files
 * and generates K6 scripts.
 *
 * Parameters:
 * - outputDir: output directory for K6 scripts (default: ./k6-export)
 * - userPathFilter: comma-separated list of User Path names to export (empty = all)
 * - scenarioName: scenario to use for K6 options (empty = first found)
 *
 * NOTE: The NeoLoad Custom Action API does not support adding context menu
 * items to the User Path tree. This action is added to the action palette
 * and can be dragged into a User Path or run standalone.
 */
@AutoService(Action.class)
public class ExportToK6Action implements Action {

    private static final String TYPE = "ExportToK6";
    private static final String DISPLAY_NAME = "Export to K6";
    private static final String DESCRIPTION =
            "Exports the NeoLoad project's User Paths to K6 load testing scripts. "
                    + "Configure the output directory and optionally filter specific User Paths.";

    @Override
    public String getType() {
        return TYPE;
    }

    @Override
    public List<ActionParameter> getDefaultActionParameters() {
        List<ActionParameter> parameters = new ArrayList<>();
        parameters.add(new ActionParameter("outputDir", "./k6-export",
                ActionParameter.Type.TEXT));
        parameters.add(new ActionParameter("userPathFilter", "",
                ActionParameter.Type.TEXT));
        parameters.add(new ActionParameter("scenarioName", "",
                ActionParameter.Type.TEXT));
        parameters.add(new ActionParameter("projectDir", "",
                ActionParameter.Type.TEXT));
        return parameters;
    }

    @Override
    public Class<? extends ActionEngine> getEngineClass() {
        return ExportToK6ActionEngine.class;
    }

    @Override
    public Icon getIcon() {
        // Use default icon — override with custom icon if desired
        return null;
    }

    @Override
    public String getDescription() {
        return DESCRIPTION;
    }

    @Override
    public String getDisplayName() {
        return DISPLAY_NAME;
    }

    @Override
    public String getDisplayPath() {
        return "Tools";
    }

    @Override
    public String getMinimumNeoLoadVersion() {
        return "7.0";
    }

    @Override
    public String getMaximumNeoLoadVersion() {
        return "";
    }

    @Override
    public boolean getDefaultIsHit() {
        return false;
    }
}
