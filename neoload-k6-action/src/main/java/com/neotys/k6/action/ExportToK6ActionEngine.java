package com.neotys.k6.action;

import com.neotys.extensions.action.ActionParameter;
import com.neotys.extensions.action.engine.ActionEngine;
import com.neotys.extensions.action.engine.Context;
import com.neotys.extensions.action.engine.SampleResult;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

import com.neotys.k6.converter.ConversionConfig;
import com.neotys.k6.converter.ConversionPipeline;
import com.neotys.k6.converter.ConversionReport;
import com.neotys.k6.output.ReportGenerator;

/**
 * Execution engine for the Export to K6 custom action.
 *
 * When triggered during a NeoLoad check or run, this engine:
 * 1. Reads parameters (outputDir, userPathFilter, projectDir)
 * 2. Locates the NeoLoad project directory
 * 3. Invokes the ConversionPipeline
 * 4. Returns a SampleResult with the conversion summary
 *
 * IMPORTANT: The Context object provided by NeoLoad during execution has
 * limited access to the project model. The engine reads project YAML files
 * directly from the file system. The 'projectDir' parameter should point
 * to the NeoLoad project directory containing YAML files.
 *
 * If projectDir is empty, the engine attempts to infer it from the Context.
 */
public class ExportToK6ActionEngine implements ActionEngine {

    @Override
    public SampleResult execute(Context context, List<ActionParameter> parameters) {
        SampleResult result = new SampleResult();
        long startTime = System.currentTimeMillis();

        try {
            // Read parameters
            Map<String, String> paramMap = parameters.stream()
                    .collect(Collectors.toMap(
                            ActionParameter::getName,
                            p -> p.getValue() != null ? p.getValue() : "",
                            (a, b) -> b
                    ));

            String outputDirStr = paramMap.getOrDefault("outputDir", "./k6-export");
            String userPathFilterStr = paramMap.getOrDefault("userPathFilter", "");
            String scenarioName = paramMap.getOrDefault("scenarioName", "");
            String projectDirStr = paramMap.getOrDefault("projectDir", "");

            // Resolve project directory
            Path projectDir;
            if (!projectDirStr.isEmpty()) {
                projectDir = Paths.get(projectDirStr);
            } else {
                // Try to get from context
                // NOTE: The exact Context method depends on NeoLoad version.
                // This is a best-effort approach — may need adjustment.
                try {
                    String projectPath = context.getProjectPath();
                    projectDir = Paths.get(projectPath);
                } catch (Exception e) {
                    // Fallback to current directory
                    projectDir = Paths.get(".");
                }
            }

            // Parse user path filter
            Set<String> userPathFilter = new HashSet<>();
            if (!userPathFilterStr.isEmpty()) {
                for (String name : userPathFilterStr.split(",")) {
                    String trimmed = name.trim();
                    if (!trimmed.isEmpty()) {
                        userPathFilter.add(trimmed);
                    }
                }
            }

            // Build config
            ConversionConfig config = new ConversionConfig(
                    projectDir,
                    Paths.get(outputDirStr),
                    userPathFilter,
                    scenarioName.isEmpty() ? null : scenarioName,
                    true,  // generateHelpers
                    true,  // generateReadme
                    true,  // generateReport
                    true,  // includeThresholds
                    null   // baseUrlOverride
            );

            // Execute conversion
            ConversionPipeline pipeline = new ConversionPipeline();
            ConversionReport report = pipeline.execute(config);

            // Build result
            long duration = System.currentTimeMillis() - startTime;
            String summary = ReportGenerator.INSTANCE.generateConsoleSummary(report);

            result.setStatusCode("200");
            result.setResponseContent(summary);
            result.setRequestContent("Export to K6: " + report.getUserPathsConverted().size() + " User Paths converted");
            result.setDuration(duration);

            if (report.getUserPathsConverted().isEmpty()) {
                result.setError(true);
                result.setStatusCode("404");
                result.setResponseContent("No User Paths found to convert. "
                        + "Check projectDir parameter and ensure YAML files exist.");
            }

        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            result.setError(true);
            result.setStatusCode("500");
            result.setResponseContent("Export to K6 failed: " + e.getMessage());
            result.setDuration(duration);
        }

        return result;
    }

    @Override
    public void stopExecute() {
        // No async operations to stop
    }
}
