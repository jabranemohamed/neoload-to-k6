package com.neotys.extensions.action.engine;

import com.neotys.extensions.action.ActionParameter;
import java.util.List;

/**
 * Stub interface for NeoLoad ActionEngine.
 */
public interface ActionEngine {
    SampleResult execute(Context context, List<ActionParameter> parameters);
    void stopExecute();
}
