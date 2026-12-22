package com.jyoka.modelmesh.mcp;

/** What the HTTP layer sends back: a status and a JSON body (null for "202 Accepted" with no body). */
public record McpResponse(int status, String body) {
    public static McpResponse accepted() {
        return new McpResponse(202, null);
    }
}
