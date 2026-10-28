package com.neotys.extensions.action.engine;

/**
 * Stub for NeoLoad SampleResult.
 */
public class SampleResult {
    private String statusCode;
    private String responseContent;
    private String requestContent;
    private long duration;
    private boolean error;

    public void setStatusCode(String statusCode) { this.statusCode = statusCode; }
    public void setResponseContent(String responseContent) { this.responseContent = responseContent; }
    public void setRequestContent(String requestContent) { this.requestContent = requestContent; }
    public void setDuration(long duration) { this.duration = duration; }
    public void setError(boolean error) { this.error = error; }

    public String getStatusCode() { return statusCode; }
    public String getResponseContent() { return responseContent; }
    public String getRequestContent() { return requestContent; }
    public long getDuration() { return duration; }
    public boolean isError() { return error; }
}
