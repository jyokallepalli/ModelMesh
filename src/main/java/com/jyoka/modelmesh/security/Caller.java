package com.jyoka.modelmesh.security;

/** Who is calling: the tenant the API key belongs to, and the role of that key. */
public record Caller(String tenant, Role role) {

    /** Name of the request attribute the auth filter puts the caller in. */
    public static final String ATTRIBUTE = "mesh.caller";

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
