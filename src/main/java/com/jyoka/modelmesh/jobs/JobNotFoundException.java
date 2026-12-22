package com.jyoka.modelmesh.jobs;

/** No such job, or it belongs to another tenant (the two look the same on purpose). */
public class JobNotFoundException extends RuntimeException {
    public JobNotFoundException(String id) {
        super("no job " + id);
    }
}
