package com.jyoka.modelmesh.jobs;

public enum JobStatus {
    QUEUED, RUNNING, SUCCEEDED, FAILED;

    public boolean finished() {
        return this == SUCCEEDED || this == FAILED;
    }

    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
