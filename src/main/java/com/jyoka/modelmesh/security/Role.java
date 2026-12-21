package com.jyoka.modelmesh.security;

/** USER may call the chat API. ADMIN may also call everything under /admin. */
public enum Role {
    USER,
    ADMIN
}
