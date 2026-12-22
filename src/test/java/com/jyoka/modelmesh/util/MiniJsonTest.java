package com.jyoka.modelmesh.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MiniJsonTest {

    @Test
    void parsesObjectsArraysAndScalars() {
        Map<?, ?> root = (Map<?, ?>) MiniJson.parse(
                " {\"a\": [1, 2.5, -3e2], \"b\": {\"c\": true, \"d\": null, \"e\": false}, \"s\": \"x\"} ");

        assertThat((List<?>) root.get("a")).isEqualTo(List.of(1.0, 2.5, -300.0));
        Map<?, ?> b = (Map<?, ?>) root.get("b");
        assertThat(b.get("c")).isEqualTo(true);
        assertThat(b.get("d")).isNull();
        assertThat(b.get("e")).isEqualTo(false);
        assertThat(root.get("s")).isEqualTo("x");
    }

    @Test
    void parsesEscapesIncludingUnicode() {
        Object value = MiniJson.parse("\"line1\\nline2 \\\"quoted\\\" \\\\ \\u00e9 \\ud83d\\ude00 \\/\"");

        assertThat(value).isEqualTo("line1\nline2 \"quoted\" \\ \u00e9 \uD83D\uDE00 /");
    }

    @Test
    void parsesEmptyContainers() {
        assertThat((Map<?, ?>) MiniJson.parse("{}")).isEmpty();
        assertThat((List<?>) MiniJson.parse("[]")).isEmpty();
    }

    @Test
    void rejectsMalformedInput() {
        for (String bad : new String[] {"", "{", "[1,", "{\"a\" 1}", "{\"a\":}", "\"abc", "tru", "[1 2]", "{} x", "\"\\q\""}) {
            assertThatThrownBy(() -> MiniJson.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void quoteProducesJsonThatParsesBackToTheSameText() {
        String text = "He said \"hi\"\nnew line\ttab \\ backslash \u0001 control, unicode \u00e9 \uD83D\uDE00";

        assertThat(MiniJson.parse(MiniJson.quote(text))).isEqualTo(text);
        assertThat(MiniJson.quote("a\"b")).isEqualTo("\"a\\\"b\"");
    }

    @Test
    void writesMapsListsScalarsAndEscapes() {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("s", "a\"b\n");
        map.put("n", 3L);
        map.put("d", 2.5);
        map.put("b", true);
        map.put("z", null);
        map.put("l", List.of(1, "x"));

        assertThat(MiniJson.write(map)).isEqualTo("{\"s\":\"a\\\"b\\n\",\"n\":3,\"d\":2.5,\"b\":true,\"z\":null,\"l\":[1,\"x\"]}");
    }

    @Test
    void wholeNumberDoublesGoBackOutWithoutADecimalPoint() {
        Object parsed = MiniJson.parse("{\"id\": 7}");

        assertThat(MiniJson.write(parsed)).isEqualTo("{\"id\":7}");
        assertThat(MiniJson.write(Double.NaN)).isEqualTo("null");
    }

    record Sample(String name, int count) {}

    enum Color { RED }

    @Test
    void writesRecordsAndEnums() {
        assertThat(MiniJson.write(new Sample("x", 2))).isEqualTo("{\"name\":\"x\",\"count\":2}");
        assertThat(MiniJson.write(Color.RED)).isEqualTo("\"RED\"");
    }

    @Test
    void whatWriteProducesParsesBackToTheSameValue() {
        String text = "{\"a\":[1,2.5,{\"b\":\"q\\u00e9\\n\"}],\"c\":null,\"d\":false}";

        assertThat(MiniJson.write(MiniJson.parse(text))).isEqualTo(MiniJson.write(MiniJson.parse(MiniJson.write(MiniJson.parse(text)))));
    }
}
