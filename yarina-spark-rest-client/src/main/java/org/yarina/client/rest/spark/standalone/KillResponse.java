package org.yarina.client.rest.spark.standalone;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class KillResponse {

    private String action;
    private String message;
    private String submissionId;
    private String driverState;

    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public String getSubmissionId() { return submissionId; }
    public void setSubmissionId(String submissionId) { this.submissionId = submissionId; }

    public String getDriverState() { return driverState; }
    public void setDriverState(String driverState) { this.driverState = driverState; }

    @Override
    public String toString() {
        return "KillResponse{" +
                "action='" + action + '\'' +
                ", message='" + message + '\'' +
                ", submissionId='" + submissionId + '\'' +
                ", driverState='" + driverState + '\'' +
                '}';
    }
}