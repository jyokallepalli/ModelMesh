package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.security.Caller;
import java.util.Map;

/** One tool the MCP server offers. Implementations hold no state of their own. */
public interface McpTool {

    /** What a tool call produced. An error here is a tool execution error (isError), not a protocol error. */
    record Result(String text, Map<String, Object> structured, boolean error) {
        public static Result ok(String text, Map<String, Object> structured) {
            return new Result(text, structured, false);
        }

        public static Result failure(String message) {
            return new Result(message, null, true);
        }
    }

    String name();

    /** The tool definition for tools/list: name, title, description, inputSchema, and so on. */
    Map<String, Object> definition();

    /** Admin-only tools are hidden from tools/list and rejected as unknown for other callers. */
    default boolean adminOnly() {
        return false;
    }

    Result call(Map<String, Object> arguments, Caller caller);
}
